package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantWorkspaceIdentity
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
    val staging = remoteAttachmentStaging(target.workspace.endpoint.key)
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
        metadataCache = workspaceMetadata,
        canPrewarmDraft = { isLocalDraft(local) },
        draftSettings = draftSettingsFor(target, local),
        onDraftApplied = draftConfirmation(local, target),
        mediaSource = mediaSource,
        onEvent = { key, event ->
            nativeNotificationInput(local.scope.profileId, local.scope.accountId, endpointId(key), event)?.let {
                nativeConversationNotifications.accept(it)
            }
        },
        prepareTimelineSnapshot = { key, conversationId ->
            nativeConversationNotifications.prepareTimelineSnapshotReconciliation(local.scope, endpointId(key), conversationId)
        },
        allocateProjectionRevision = local.mirror.openRemoteProjectionSource(),
        deviceNameProvider = { remoteDeviceName(context) },
        // 一个工作区只提交一次，落盘后再通知各界面。独立生成终态不改动消息游标。
        commitEvent = local::commitWorkspaceEvent,
        readPriorStreams = local.mirror::readPriorStreams,
        hasMirroredHistory = local.mirror.progressiveHistory::hasSavedHistory,
        isImageAttachment = realAttachments::isImage,
    ).apply { bindCodexArchiveEvidence(local.mirror::readCodexArchiveEvidence) }
    return OnlineWorkspaceBinding(mediaSource, realAttachments, repo, attachmentDraftState)
}

private fun RemoteRuntime.remoteAttachmentStaging(key: EndpointKey): EncryptedAttachmentStagingStore {
    val stagingKey = endpointId(key)
    return EncryptedAttachmentStagingStore(
        File(context.noBackupFilesDir, "remote-attachment-staging/$stagingKey"),
        (localDocumentKeyProvider ?: AndroidKeystoreOutboxKeyProvider("remote_attachment_$stagingKey")).getOrCreate(),
        stagingKey,
        persistent = true,
    )
}

/** 连接代次变化只重读同一草稿的目录。更换身份后不再持有旧身份的回执。 */
internal fun RemoteRuntime.retainWorkspaceDraft(
    local: LocalWorkspaceHandles, identity: AssistantWorkspaceIdentity, repo: RemoteConversationRepository,
) {
    val previous = local.draftMetadata
    if (isLocalDraft(local)) {
        if (previous?.first == identity) repo.restoreOpenDraft(previous.second)
        if (local.prepareDraftOnAttach) repo.prepareNewDraft()
    }
    local.prepareDraftOnAttach = false
    local.draftMetadata = identity to repo.metadata
}

private fun RemoteRuntime.isLocalDraft(local: LocalWorkspaceHandles) =
    activeThreadRef === local.activeThread && controller.value?.state?.value?.isDraftSession == true

private fun RemoteRuntime.draftSettingsFor(target: WorkspaceConnection, local: LocalWorkspaceHandles) =
    pendingDrafts.computeIfAbsent(target.assistantIdentity()) {
        RemoteDraftSettings(RemoteDraftRecovery(context, local.scope, target, localDocumentKeyProvider))
    }

private fun RemoteRuntime.draftConfirmation(
    local: LocalWorkspaceHandles,
    target: WorkspaceConnection,
): (String, RemoteModelSelection?, SessionPermissionState?) -> Unit = { id, model, permission ->
    if (activeThreadRef === local.activeThread && channel === target.channel) {
        if (model != null) confirmDraftModel(local.activeThread, id, model)
        if (permission != null) quickControl.confirmDraftPermission(target.carrier, id, permission)
    }
}

internal suspend fun LocalWorkspaceHandles.commitWorkspaceEvent(event: VerifiedConversationEvent, checkpoint: Boolean) {
    if (checkpoint) {
        mirror.applyAndCommit(event)
        mirror.applyPendingStreamMedia(media)
    } else withContext(mirror.ioDispatcher) { mirror.commitNativeEvents(listOf(event)) }
}

private fun RemoteRuntime.matchesWorkspacePeer(target: RemoteRpcChannel, peer: AuthenticatedRemotePeer): Boolean = try {
    accountRuntime.authenticatedPeer(target.scope.connectionId) == peer
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    // 连接退役后，认证绑定查询会抛出 CONNECTION_BINDING_MISMATCH。
    logRemoteRuntimeFailure("WORKSPACE_PEER_BINDING_LOST", failure)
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
    retryStaleClientControl: Boolean = false,
) {
    val ticket = switchGeneration.get()
    val key = targetWorkspace.endpoint.key
    retireReplacingDataConnection(forceFreshChannel, closeReason)
    val nextChannel = obtainRecoveryChannel(key.hostId, forceFreshChannel, closeReason, retryStaleClientControl)
    var installed = false
    try {
        val target = confirmRecoveryWorkspace(account, targetWorkspace, nextChannel)
        val known = (workspaceContext.value.workspaces + target.workspace).distinctBy { it.endpoint.key }
        val organizations = loadWorkspaceOrganizationsSnapshot(known)
        currentCoroutineContext().ensureActive()
        verifyRecoveryWorkspace(target, ticket)
        val reattached = installRecoveredWorkspace(target, ticket)
        currentCoroutineContext().ensureActive()
        synchronized(selectionRequestLock) {
            verifyRecoveryWorkspace(target, ticket)
            if (reattached != null) finishWorkspaceReattachment(target, reattached)
            publishConnectedWorkspace(target, organizations)
            installed = true
        }
        if (reattached == null) refreshBackgroundWork() else {
            observeBackgroundWork()
            // 热升级后重开当前会话订阅以继续接收实时流。
            reattached.retryTimeline()
        }
    } finally {
        // 通道已建立但工作区仍未就绪时不得留下可发送的半挂载状态。
        if (!installed && channel === nextChannel) {
            withContext(NonCancellable) { rollbackWorkspaceRecovery(nextChannel) }
        }
    }
}

private suspend fun RemoteRuntime.rollbackWorkspaceRecovery(opened: RemoteRpcChannel) {
    // 待命也可能在工作区挂载期间首次拿到新通道，回滚时以当前持有者为准。
    if (!hasPendingNetworkLoss() && remotePhone?.retainForStandby(opened) == true) {
        logWorkspaceCleanupFailure("WORKSPACE_RECOVERY_ROLLBACK_FAILED") {
            detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
        }
        observeChannelTransport(opened)
    } else {
        retireDataConnectionForRecovery("WORKSPACE_RECOVERY_ROLLBACK_FAILED")
    }
}

private suspend fun RemoteRuntime.retireReplacingDataConnection(forceFresh: Boolean, closeReason: CloseReason) {
    if (!forceFresh || channel?.let { remotePhone?.ownsIdleChannel(it) } == true) return
    retireDataConnectionForRecovery("WORKSPACE_RECOVERY_CLEANUP_FAILED", closeReason)
}

private suspend fun RemoteRuntime.confirmRecoveryWorkspace(
    account: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
    nextChannel: RemoteRpcChannel,
): WorkspaceConnection {
    val key = targetWorkspace.endpoint.key
    val carrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
        ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
    val confirmed = confirmWorkspace(carrier, targetWorkspace)
    val peer = accountRuntime.authenticatedPeer(nextChannel.scope.connectionId)
    return WorkspaceConnection(account, nextChannel, carrier, confirmed, peer)
}

private fun RemoteRuntime.verifyRecoveryWorkspace(target: WorkspaceConnection, ticket: Long) {
    if (switchGeneration.get() != ticket || workspaceContext.value.activeWorkspace != target.workspace.endpoint.key) {
        throw CancellationException()
    }
    if (hasPendingNetworkLoss()) throw RemoteRpcException("NETWORK_LOST")
    check(channel === target.channel && accountRuntime.account.value == target.account &&
        accountRuntime.authenticatedPeer(target.channel.scope.connectionId) == target.peer) { "REMOTE_CONNECTION_REPLACED" }
}

private suspend fun RemoteRuntime.installRecoveredWorkspace(target: WorkspaceConnection, ticket: Long): WorkbenchController? {
    val current = mutableController.value
    val local = localWorkspace?.takeIf { it.owner.isActive }
    val swappable = swappableWorkspace
    val identity = assistantIdentity
    if (current == null || local == null || swappable == null || (identity != null && identity != target.assistantIdentity())) {
        switchWorkspaceControllerLocked(target.account, target.channel, target.carrier, target.workspace, null, selectionTicket = ticket)
        return null
    }
    reattachWorkspaceOnline(target, local, swappable, ticket)
    return current
}

private suspend fun RemoteRuntime.obtainRecoveryChannel(
    hostId: String,
    forceFreshChannel: Boolean,
    closeReason: CloseReason,
    retryStaleClientControl: Boolean,
): RemoteRpcChannel {
    val ticket = switchGeneration.get()
    return runWorkspaceOperation(onFailure = { failure ->
        currentCoroutineContext().ensureActive()
        if (!retryStaleClientControl || switchGeneration.get() != ticket || !canReopenClientControl(failure)) throw failure
        // 仅明确失效的 Client 可以额外恢复一次控制面，普通 Host 请求失败仍走原重试策略。
        accountRuntime.forceClientControlReconnect()
        obtainOrConnectChannelLocked(hostId, forceFreshChannel, closeReason = closeReason)
    }) {
        obtainOrConnectChannelLocked(hostId, forceFreshChannel, closeReason = closeReason)
    }
}

private fun RemoteRuntime.canReopenClientControl(failure: Throwable): Boolean {
    if (workspaceAuthorizationFailure(errorCodeOf(failure)) != null) return false
    return when (failure) {
        is RemoteRpcException -> failure.origin != RemoteRpcFailureOrigin.REMOTE &&
            failure.code in setOf("CLIENT_CLOSED", "CONNECTION_REPLACED")
        is TimeoutCancellationException -> accountRuntime.state.value != RemoteAccountConnectionState.CONNECTED
        else -> false
    }
}

private suspend fun RemoteRuntime.reattachWorkspaceOnline(
    target: WorkspaceConnection,
    local: LocalWorkspaceHandles,
    swappable: SwappableWorkspaceHandles,
    ticket: Long,
) {
    // 先释放旧在线子句柄，并保留控制器、本地镜像和媒体缓存。
    retireOnlineHandlesOnly()
    currentCoroutineContext().ensureActive()
    verifyRecoveryWorkspace(target, ticket)
    val ownedScope = CoroutineScope(scope.coroutineContext + local.owner)
    val binding = buildOnlineWorkspaceBinding(
        target, local, ownedScope,
        attachmentDraftState = ownerAttachmentDraftState ?: RemoteAttachmentCoordinator.DraftState(),
    )
    ownerMediaSource = binding.mediaSource
    repository = binding.repo
    ownerAttachmentDraftState = binding.attachmentDraftState
    // 候选句柄先登记所有权，后续任何挂载失败都能由统一清理释放。
    currentCoroutineContext().ensureActive()
    verifyRecoveryWorkspace(target, ticket)
    swappable.mediaSource.attach(binding.mediaSource)
    swappable.attachments.attach(binding.attachments)
    swappable.catalog.attach(binding.repo.commandCatalog)
    swappable.repository.attachOnline(MirroredConversationRepository(binding.repo, local.mirror, local.media, eventCommitsByDelegate = true))
    if (assistantWorkspace == null) assistantWorkspace = buildAssistantWorkspace(local.scope, target.workspace, ownedScope)
    assistantIdentity = target.assistantIdentity()
    workspaceCatalogCache.saveSelection(target.workspace)
}

private fun RemoteRuntime.finishWorkspaceReattachment(target: WorkspaceConnection, controller: WorkbenchController) {
    val local = requireNotNull(localWorkspace)
    val repo = requireNotNull(repository)
    attachAssistantSurfaces(repo, local.mirror, local.media)
    retainWorkspaceDraft(local, target.assistantIdentity(), repo)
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
    if (controller.value?.state?.value?.isDraftSession == true) refreshModels()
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
    ).withConnectedWorkspace(busy = false)
}
