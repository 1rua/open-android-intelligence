package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantWorkspaceIdentity

/** 切换至新工作区上下文并原子发布新控制器（新上下文就绪前保留旧控制器存活，切换失败不波及旧工作台）。 */
internal suspend fun RemoteRuntime.switchWorkspaceControllerLocked(
    account: RemoteActiveAccount,
    channel: RemoteRpcChannel,
    carrier: RemoteSessionCarrier,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    preparedHost: PreparedHostSelection? = null,
    selectionTicket: Long? = null,
) {
    val peer = accountRuntime.authenticatedPeer(channel.scope.connectionId)
    val confirmed = if (preparedHost != null) workspace else confirmWorkspace(carrier, workspace)
    val local = conversationScope(confirmed.endpoint.key)
    val sameLocalScope = ownerConversationScope == local
    // 复用存储路径时先释放旧句柄，避免并发持锁。
    if (sameLocalScope && preparedHost == null) retireWorkspaceContextKeepingChannel()
    val target = WorkspaceConnection(account, channel, carrier, confirmed, peer)
    val preparation = RemoteWorkspacePreparation(context, localDocumentKeyProvider, local, scope)
    val preparingMedia = AtomicBoolean(preparedHost?.channel === channel && selectionTicket != null)
    var installed = false
    try {
        val (handles, binding) = prepareOnlineWorkspace(preparation, target) {
            preparingMedia.get() && ownsPreparingWorkspaceMedia(selectionTicket)
        }
        currentCoroutineContext().ensureActive()
        validatePreparedWorkspace(target, selectionTicket, preparedHost)
        withContext(NonCancellable) {
            retireBeforeWorkspaceInstall(sameLocalScope, preparedHost)
            publishPreparedHost(preparedHost)
            // 明确指定会话时，界面与日志的第一次观察就应拿到用户选中的会话。
            initialThreadId?.let { handles.controller.openThreadAndAwaitSelection(it) }
            publishOnlineWorkspace(target, preparation.ownedScope, handles, binding)
        }
        installed = true
    } finally {
        preparingMedia.set(false)
        if (!installed) preparation.discardOnline()
    }
}

internal data class WorkspaceConnection(
    val account: RemoteActiveAccount,
    val channel: RemoteRpcChannel,
    val carrier: RemoteSessionCarrier,
    val workspace: RemoteWorkspace,
    val peer: AuthenticatedRemotePeer,
) {
    fun assistantIdentity() = AssistantWorkspaceIdentity(account, workspace.endpoint.key, peer.localFingerprint, peer.peerFingerprint)
}

internal suspend fun RemoteRuntime.confirmWorkspace(carrier: RemoteSessionCarrier, expected: RemoteWorkspace): RemoteWorkspace {
    val confirmed = carrier.workspaces().firstOrNull { it.endpoint.key == expected.endpoint.key }
        ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
    return confirmed.copy(endpoint = expected.endpoint)
}

private suspend fun RemoteRuntime.prepareOnlineWorkspace(
    preparation: RemoteWorkspacePreparation,
    target: WorkspaceConnection,
    isPreparingMedia: () -> Boolean,
): Pair<PreparedWorkspaceHandles, OnlineWorkspaceBinding> {
    val mirror = withContext(Dispatchers.IO) { preparation.openMirror() }
    val local = preparation.openLocalHandles(mirror)
    val binding = buildOnlineWorkspaceBinding(
        target, local, preparation.ownedScope, isPreparingMedia = isPreparingMedia,
    )
    val swappable = preparation.openSwappableHandles(local, StreamHealth.LIVE, binding)
    val controller = createPrimaryController(preparation, local, swappable, initialOnline = true, capabilities = target.carrier.capabilities)
    return preparation.ready(local, swappable, controller) to binding
}

// 候选媒体只接受本次选择且已通过认证的通道。

private fun RemoteRuntime.ownsPreparingWorkspaceMedia(ticket: Long?): Boolean =
    switchGeneration.get() == ticket && !hasPendingNetworkLoss()

private fun RemoteRuntime.publishPreparedHost(prepared: PreparedHostSelection?) {
    if (prepared != null && channel !== prepared.channel) publishMainChannel(prepared.channel, prepared.carriers)
}

private fun RemoteRuntime.validatePreparedWorkspace(target: WorkspaceConnection, ticket: Long?, preparedHost: PreparedHostSelection?) {
    if (ticket != null && switchGeneration.get() != ticket) throw CancellationException()
    if (preparedHost != null) {
        check(accountRuntime.account.value == target.account && !hasPendingNetworkLoss() &&
            accountRuntime.authenticatedPeer(target.channel.scope.connectionId) == target.peer) { "REMOTE_CONNECTION_REPLACED" }
    }
}

private suspend fun RemoteRuntime.retireBeforeWorkspaceInstall(sameLocalScope: Boolean, preparedHost: PreparedHostSelection?) {
    if (preparedHost != null) {
        logWorkspaceCleanupFailure("HOST_SWITCH_WORKSPACE_CLEANUP_FAILED") { retireWorkspaceContextKeepingChannel() }
    } else if (!sameLocalScope) {
        retireWorkspaceContextKeepingChannel()
    }
}

private fun RemoteRuntime.publishOnlineWorkspace(
    target: WorkspaceConnection,
    ownedScope: CoroutineScope,
    handles: PreparedWorkspaceHandles,
    binding: OnlineWorkspaceBinding,
) {
    installWorkspaceHandles(handles, binding)
    retainWorkspaceDraft(handles.local, target.assistantIdentity(), binding.repo)
    assistantWorkspace = buildAssistantWorkspace(handles.local.scope, target.workspace, ownedScope)
    assistantIdentity = target.assistantIdentity()
    mutableAssistantVersion.update { it + 1 }
    mainSessionDiagnostics?.observe(scope, handles)
    handles.controller.state.value.activeThreadId?.let { binding.repo.activeConversationChanged() }
    logWorkspaceCleanupFailure("WORKSPACE_SELECTION_SAVE_FAILED") { workspaceCatalogCache.saveSelection(target.workspace) }
    quickControl.refreshQuickControlBinding(handles.local.activeThread.get())
    observeBackgroundWork()
}

internal fun RemoteRuntime.createPrimaryController(
    preparation: RemoteWorkspacePreparation,
    local: LocalWorkspaceHandles,
    swappable: SwappableWorkspaceHandles,
    initialOnline: Boolean,
    capabilities: Set<SessionCapability>? = null,
    startDraft: Boolean = false,
) = workspaceControllerFactory.create(
    startDraft = startDraft,
    ownedScope = preparation.ownedScope,
    repo = swappable.repository,
    catalogRepo = swappable.catalog,
    mirror = local.mirror,
    media = local.media,
    attachments = swappable.attachments,
    local = local.scope,
    active = local.activeThread,
    primarySurface = true,
    initialOnline = initialOnline,
    canReadConversations = { swappable.repository.isOnline },
    capabilitiesOverride = capabilities,
)

internal suspend fun RemoteRuntime.switchOfflineWorkspaceOnlyLocked(
    workspace: RemoteWorkspace,
    initialThreadId: String?,
) {
    val targetScope = conversationScope(workspace.endpoint.key)
    val sameLocalScope = ownerConversationScope == targetScope
    val handle = if (sameLocalScope) {
        retireWorkspaceContextKeepingChannel()
        buildOfflineWorkspaceHandle(workspace, StreamHealth.RECONNECTING)
    } else {
        val prepared = buildOfflineWorkspaceHandle(workspace, StreamHealth.RECONNECTING)
        retireWorkspaceContextKeepingChannel()
        prepared
    }
    withContext(NonCancellable) {
        initialThreadId?.let { handle.controller.openThreadAndAwaitSelection(it) }
        publishOfflineWorkspaceHandle(handle)
    }
    workspaceCatalogCache.saveSelection(workspace)
    val agentKey = AgentKey.fromEndpointKey(workspace.endpoint.key)
    agentConnection.value.account?.let { historyPrefetch?.offlineSelection(it, agentKey) }
    updateLayerStates(
        workspaceTransform = { current ->
            current.copy(
                agentKey = agentKey,
                activeWorkspace = workspace.endpoint.key,
            )
        },
    )
}
