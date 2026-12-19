package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import android.util.Log
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun RemoteRuntime.buildOnlineWorkspaceBinding(
    target: WorkspaceConnection,
    local: LocalWorkspaceHandles,
    ownedScope: CoroutineScope,
    attachmentDraftState: RemoteAttachmentCoordinator.DraftState = RemoteAttachmentCoordinator.DraftState(),
    isPreparingMedia: () -> Boolean = { false },
): OnlineWorkspaceBinding {
    fun hasAuthenticatedPeer(): Boolean =
        local.owner.isActive && accountRuntime.account.value == target.account && matchesWorkspacePeer(target.channel, target.peer)
    val mediaSource = RemoteAuthenticatedMediaSource(target.carrier, target.workspace) {
        (channel === target.channel || isPreparingMedia()) && hasAuthenticatedPeer()
    }
    val stagingKey = endpointId(target.workspace.endpoint.key)
    val staging = EncryptedAttachmentStagingStore(
        File(context.noBackupFilesDir, "remote-attachment-staging/$stagingKey"),
        (localDocumentKeyProvider ?: AndroidKeystoreOutboxKeyProvider("remote_attachment_$stagingKey")).getOrCreate(),
        stagingKey,
        persistent = true,
    )
    val realAttachments = RemoteAttachmentCoordinator(
        target.carrier,
        ownedScope,
        staging,
        EncryptedAttachmentRecovery(context, local.scope, localDocumentKeyProvider),
        mediaSource,
        target.workspace.endpoint.key.workspaceId,
        Json.canonical(Json.of(listOf(target.account.epoch, target.peer.localFingerprint, target.peer.peerFingerprint, target.peer.role.name))),
        { channel === target.channel && hasAuthenticatedPeer() },
        draftState = attachmentDraftState,
    )
    val repo = RemoteConversationRepository(
        target.carrier,
        target.workspace,
        ownedScope,
        local.activeThread::get,
        realAttachments::promptContent,
        mediaSource = mediaSource,
        onEvent = { key, event ->
            local.mirror.commitNativeEvents(listOf(event))
            nativeNotificationInput(local.scope.profileId, local.scope.accountId, endpointId(key), event)?.let {
                nativeConversationNotifications.accept(it)
            }
        },
        prepareTimelineSnapshot = { key, conversationId ->
            nativeConversationNotifications.prepareTimelineSnapshotReconciliation(local.scope, endpointId(key), conversationId)
        },
        allocateProjectionRevision = local.mirror.openRemoteProjectionSource(),
    ).apply { bindCodexArchiveEvidence(local.mirror::readCodexArchiveEvidence) }
    return OnlineWorkspaceBinding(mediaSource, realAttachments, repo, attachmentDraftState)
}

private fun RemoteRuntime.matchesWorkspacePeer(target: RemoteRpcChannel, peer: AuthenticatedRemotePeer): Boolean = try {
    accountRuntime.authenticatedPeer(target.scope.connectionId) == peer
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    // 连接退役后，认证绑定查询会抛出 CONNECTION_BINDING_MISMATCH。
    android.util.Log.w("RemoteRuntime", "WORKSPACE_PEER_BINDING_LOST", failure)
    false
}

internal fun RemoteRuntime.buildAssistantWorkspace(
    local: ConversationScope,
    confirmed: RemoteWorkspace,
    ownedScope: CoroutineScope,
) = AssistantConversationWorkspace(
    local.profileId,
    local.accountId,
    endpointId(confirmed.endpoint.key),
    ownedScope,
    create = ::createAssistantOwned,
    onSessionReleased = { token ->
        assistantControllers.remove(token)
        synchronized(assistantHandoffLock) { handoffReceivers.remove(token) }
        assistantWrappers.remove(token)?.close(scope)
        val old = synchronized(assistantSurfaceLock) {
            assistantSurfaces.remove(token)?.also { it.repo.detachOnline(); it.catalog.detach() }?.online
        }
        old?.close()
    },
)

/** 原地热升级当前控制器为在线状态，保留滚动位置和草稿。 */
internal suspend fun RemoteRuntime.connectAndUpgradeCurrentWorkspaceLocked(
    account: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
    forceFreshChannel: Boolean = false,
    closeReason: CloseReason = CloseReason.WORKSPACE_SELECTION,
) {
    val key = targetWorkspace.endpoint.key
    val nextChannel = obtainOrConnectChannelLocked(key.hostId, forceFreshChannel, closeReason = closeReason)
    val carrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
        ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
    val confirmed = confirmWorkspace(carrier, targetWorkspace)
    val known = (workspaceContext.value.workspaces + confirmed).distinctBy { it.endpoint.key }
    val organizations = loadWorkspaceOrganizationsSnapshot(known)
    val peer = accountRuntime.authenticatedPeer(nextChannel.scope.connectionId)
    val target = WorkspaceConnection(account, nextChannel, carrier, confirmed, peer)
    val current = mutableController.value
    val local = currentLocalWorkspaceHandles()
    val swappable = swappableWorkspace
    val identity = assistantIdentity
    if (current == null || local == null || swappable == null || (identity != null && identity != target.assistantIdentity())) {
        switchWorkspaceControllerLocked(account, nextChannel, carrier, confirmed, null)
        publishConnectedWorkspace(target, organizations)
        refreshBackgroundWork()
        return
    }
    reattachWorkspaceOnline(target, current, local, swappable)
    publishConnectedWorkspace(target, organizations)
    observeBackgroundWork()
    // 热升级后重开当前会话订阅以继续接收实时流。
    current.retryTimeline()
}

private fun RemoteRuntime.currentLocalWorkspaceHandles(): LocalWorkspaceHandles? {
    val owner = workspaceOwnerJob?.takeIf { it.isActive } ?: return null
    val local = ownerConversationScope ?: return null
    val mirror = ownerMirror ?: return null
    val media = ownerMedia ?: return null
    val active = activeThreadRef ?: return null
    return LocalWorkspaceHandles(owner, local, mirror, media, active)
}

private suspend fun RemoteRuntime.reattachWorkspaceOnline(
    target: WorkspaceConnection,
    controller: WorkbenchController,
    local: LocalWorkspaceHandles,
    swappable: SwappableWorkspaceHandles,
) {
    // 先释放旧在线子句柄，并保留控制器、本地镜像和媒体缓存。
    retireOnlineHandlesOnly()
    val ownedScope = CoroutineScope(scope.coroutineContext + local.owner)
    val binding = buildOnlineWorkspaceBinding(
        target, local, ownedScope,
        attachmentDraftState = ownerAttachmentDraftState ?: RemoteAttachmentCoordinator.DraftState(),
    )
    swappable.mediaSource.attach(binding.mediaSource)
    ownerMediaSource = binding.mediaSource
    ownerAttachmentDraftState = binding.attachmentDraftState
    swappable.attachments.attach(binding.attachments)
    repository = binding.repo
    swappable.catalog.attach(binding.repo.commandCatalog)

    if (!hasPendingNetworkLoss()) networkConnected = true
    swappable.repository.attachOnline(MirroredConversationRepository(binding.repo, local.mirror, local.media))
    if (assistantWorkspace == null) assistantWorkspace = buildAssistantWorkspace(local.scope, target.workspace, ownedScope)
    assistantIdentity = target.assistantIdentity()
    attachAssistantSurfaces(binding.repo, local.mirror, local.media)
    workspaceCatalogCache.saveSelection(target.workspace)
    controller.applyOnlineCapabilities(target.carrier.capabilities)
}

private fun RemoteRuntime.publishConnectedWorkspace(target: WorkspaceConnection, organizations: Map<EndpointKey, ConversationOrganization>) {
    val key = target.workspace.endpoint.key
    val agent = AgentKey.fromEndpointKey(key)
    updateLayerStates(
        agentTransform = { current -> connectedAgentState(current, target.account, agent) },
        workspaceTransform = { current ->
            val workspaces = if (current.containsWorkspace(key)) current.workspaces
                else current.workspaces + target.workspace
            current.copy(
                agentKey = agent,
                workspaces = workspaces,
                activeWorkspace = key,
                organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
            )
        },
    )
    remotePhone?.adoptedByChat(target.channel)
    remotePhone?.select(target.account, agent.hostId)
    historyPrefetch?.confirm(target.account, agent)
    observeChannelTransport(target.channel)
    quickControl.refreshQuickControlBinding(activeThreadRef?.get())
}

private fun RemoteRuntime.connectedAgentState(current: AgentConnectionState, account: RemoteActiveAccount, agent: AgentKey): AgentConnectionState {
    val hostName = current.activeHostName
        ?: current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name
        ?: current.agents.firstOrNull { it.key == agent }?.hostName
    val discovered = buildHostDiscoveredAgents(account, agent.hostId, hostName ?: agent.hostId, activeCarriers)
    val agentName = discovered.firstOrNull { it.key == agent }?.displayName ?: backendDisplayName(agent.backendId.value)
    return mergeHostAgents(current, account, agent.hostId, discovered).copy(
        account = account,
        activeAgent = agent,
        activeHostName = hostName,
        activeAgentName = agentName,
        phase = AgentConnectionPhase.CONNECTED,
        offlineConfirmed = false,
        reconnectingInPlace = false,
        busy = false,
        errorCode = null,
    )
}
