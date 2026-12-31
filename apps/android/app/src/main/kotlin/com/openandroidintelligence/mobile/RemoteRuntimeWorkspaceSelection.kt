package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal suspend fun RemoteRuntime.selectWorkspaceLocked(
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
    startDraft: Boolean = false,
) {
    val targetAgent = AgentKey.fromEndpointKey(workspace.endpoint.key)
    val account = agentConnection.value.account ?: accountRuntime.account.value
    if (account == null) {
        fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
        return
    }
    // 新建始终先挂本地空白页。普通切换保留上次会话和显式会话的恢复语义。
    if (startDraft) {
        val target = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == workspace.endpoint.key }
        openWorkspaceDraft(account, target ?: workspace, ticket)
        return
    }
    if (agentConnection.value.activeAgent != targetAgent) {
        selectAgentLocked(targetAgent, preferredWorkspace = workspace, initialThreadId = initialThreadId, ticket = ticket)
        return
    }
    if (resumeCurrentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)) return
    switchSameAgentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)
}

private suspend fun RemoteRuntime.resumeCurrentWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
): Boolean {
    if (workspaceContext.value.activeWorkspace != workspace.endpoint.key) return false
    val activeController = controller.value ?: return false
    if (hotRepository?.isOnline == true) {
        updateLayerStates(agentTransform = { it.withConnectedWorkspace() })
        initialThreadId?.let(activeController::openThread)
    } else {
        launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
    }
    return true
}

private suspend fun RemoteRuntime.switchSameAgentWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
) {
    updateLayerStates(
        agentTransform = { it.copy(busy = true, reconnectingInPlace = false, errorCode = null) },
        workspaceTransform = { it.copy(models = null, modelBusy = false) },
    )
    try {
        runWorkspaceOperation(onFailure = { failure ->
            if (switchGeneration.get() != ticket) return
            val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
            if (terminal != null) handleAuthRevoked(terminal) else fail(failure)
        }) {
            if (reuseOnlineWorkspaceLocked(account, workspace, initialThreadId)) return
            switchOfflineWorkspaceOnlyLocked(workspace, initialThreadId)
            launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
        }
    } finally {
        withContext(NonCancellable) {
            if (switchGeneration.get() == ticket) updateLayerStates(agentTransform = { it.copy(busy = false) })
        }
    }
}

private suspend fun RemoteRuntime.reuseOnlineWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
): Boolean {
    val key = workspace.endpoint.key
    val reusableChannel = channel?.takeIf {
        it.scope.hostDeviceId == key.hostId && it.scope.accountId == account.accountId &&
            (hotRepository?.isOnline == true || agentConnection.value.phase == AgentConnectionPhase.CONNECTED)
    } ?: return false
    val reusableCarrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
        ?: carriers(reusableChannel).firstOrNull { it.backend == key.backendId.value } ?: return false
    val resolved = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key } ?: workspace
    switchWorkspaceControllerLocked(account, reusableChannel, reusableCarrier, resolved, initialThreadId)
    updateLayerStates(
        agentTransform = { it.withConnectedWorkspace(busy = false) },
        workspaceTransform = { current ->
            val workspaces = if (current.containsWorkspace(key)) current.workspaces else current.workspaces + resolved
            current.copy(agentKey = AgentKey.fromEndpointKey(key), workspaces = workspaces, activeWorkspace = key)
        },
    )
    controller.value?.let { refreshModels(it.state.value.activeThreadId) }
    hydrateWorkspaces(force = false)
    return true
}

internal fun RemoteRuntime.runtimeCreateSessionInWorkspace(workspace: RemoteWorkspace): Job =
    if (startActiveDraft(workspace.endpoint.key)) CompletableDeferred(Unit) else selectWorkspace(workspace, startDraft = true)

private fun RemoteRuntime.startActiveDraft(key: EndpointKey): Boolean {
    if (workspaceContext.value.activeWorkspace != key) return false
    val current = controller.value ?: return false
    current.createThread()
    return true
}

/** 切换目录时先挂本机草稿，再在同一控制器上恢复认证和发送能力。 */
internal suspend fun RemoteRuntime.openWorkspaceDraft(
    account: RemoteActiveAccount, workspace: RemoteWorkspace, ticket: Long, transfer: RejectedDraft? = null,
) {
    val key = workspace.endpoint.key
    if (key.accountId != account.accountId || key.origin.value != account.origin) return
    if (startActiveDraft(key)) return
    runWorkspaceOperation(onFailure = { failure ->
        if (switchGeneration.get() != ticket) return
        if (workspaceContext.value.activeWorkspace == key && failure is Exception) {
            handleInPlaceReconnectFailure(failure, workspace, ticket)
        } else if (transfer != null && controller.value != null) {
            // 切换尚未完成，目录冲突等失败只交回原草稿弹窗。发布后断线仍走正常重连。
            throw failure
        } else fail(failure)
    }) {
        activateWorkspaceDraft(account, workspace, ticket, transfer)
    }
}

private suspend fun RemoteRuntime.activateWorkspaceDraft(
    account: RemoteActiveAccount, workspace: RemoteWorkspace, ticket: Long, transfer: RejectedDraft?,
) {
    val key = workspace.endpoint.key
    val switchingAgent = AgentKey.fromEndpointKey(key) != agentConnection.value.activeAgent
    val refreshCatalog = switchingAgent || !workspaceContext.value.containsWorkspace(key)
    if (switchingAgent) workspaceHydration.invalidate()?.cancel()
    installLocalDraft(workspace, ticket, transfer)
    if (switchGeneration.get() != ticket || workspaceContext.value.activeWorkspace != key) return
    // 离线入口也须确认仍是原账号，不能把本地草稿绑定给新登录。
    val restored = accountRuntime.account.value ?: accountRuntime.restore()
    if (restored != account) throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
    connectAndUpgradeCurrentWorkspaceLocked(account, workspace)
    if (switchGeneration.get() != ticket) return
    if (transfer == null) prepareActiveWorkspaceDraft(key)
    refreshActivatedDraftCatalog(account, key, switchingAgent, refreshCatalog)
}

private fun RemoteRuntime.refreshActivatedDraftCatalog(
    account: RemoteActiveAccount, key: EndpointKey, switchingAgent: Boolean, refreshCatalog: Boolean,
) {
    if (switchingAgent) preferences.edit().putString(lastHostBackendKey(account, key.hostId), key.backendId.value).apply()
    if (refreshCatalog) hydrateWorkspaces(force = true)
    refreshModels()
}

/** 恢复失败草稿仍由用户发送。常规跨目录新建可以读取目标会话的公开设置。 */
private fun RemoteRuntime.prepareActiveWorkspaceDraft(key: EndpointKey) {
    val active = activeThreadRef ?: return
    if (controller.value?.state?.value?.isDraftSession != true) return
    if (workspaceContext.value.activeWorkspace != key || hotRepository?.isOnline != true) return
    repository?.prepareNewDraft()
    refreshDraftSelection(active)
}

/** 先构造本地候选，旧仓储断开后发布。取消时只释放尚未接管的候选。 */
private suspend fun RemoteRuntime.installLocalDraft(workspace: RemoteWorkspace, ticket: Long, transfer: RejectedDraft?) {
    val key = workspace.endpoint.key
    val preparation = RemoteWorkspacePreparation(context, localDocumentKeyProvider, conversationScope(key), scope)
    var published = false
    try {
        val handles = withContext(Dispatchers.IO) {
            val mirror = preparation.openMirror()
            if (transfer != null) checkRecoveryDestination(key, mirror)
            val local = preparation.openLocalHandles(mirror)
            val hot = preparation.openSwappableHandles(local, StreamHealth.CONNECTING)
            val controller = createPrimaryController(preparation, local, hot, initialOnline = false, startDraft = true)
            preparation.ready(local, hot, controller)
        }
        currentCoroutineContext().ensureActive()
        if (ticket != switchGeneration.get()) return
        // 注册目录和打开本地存储期间，用户可能已切页或修改文字。
        if (transfer != null && !transfer.isCurrent(this)) return
        withContext(NonCancellable) {
            var presented = false
            try {
                runWorkspaceOperation(onFailure = { failure ->
                    // 仅允许旧流释放失败，草稿自身发布失败必须传给调用方。
                    if (!presented) throw failure
                    logRecoverableWorkspaceCleanupFailure("DRAFT_WORKSPACE_CLEANUP_FAILED", failure)
                }) {
                    retireWorkspaceContextKeepingChannel {
                        presentWorkspaceDraft(handles, key, transfer)
                        presented = true
                    }
                }
                publishOfflineWorkspaceHandle(handles)
                published = true
            } finally {
                if (!published) rollbackWorkspaceDraft(handles)
            }
        }
    } finally {
        if (!published) preparation.discardOffline()
    }
}

/** 候选可能已经可见，但通知绑定或观察者尚未就绪。先撤下本次候选，再由准备方释放。 */
private fun RemoteRuntime.rollbackWorkspaceDraft(handles: PreparedWorkspaceHandles) {
    if (!mutableController.compareAndSet(handles.controller, null)) return
    if (localWorkspace === handles.local) localWorkspace = null
    if (swappableWorkspace === handles.swappable) swappableWorkspace = null
    workObserver?.cancel()
    workObserver = null
    synchronized(backgroundOwnership) { ownerActive = false }
    mainSessionDiagnostics?.retire(clearSelection = true)
    quickControl.clearQuickControlBinding()
    updateLayerStates(workspaceTransform = { it.copy(activeWorkspace = null, models = null, modelBusy = false) })
}

private fun RemoteRuntime.presentWorkspaceDraft(handles: PreparedWorkspaceHandles, key: EndpointKey, transfer: RejectedDraft?) {
    val cached = channel?.let { workspaceMetadata.existing(key, it.scope) }
    val agent = AgentKey.fromEndpointKey(key)
    cached?.enterDraft(discardPrevious = false)
    handles.controller.startWorkspaceDraft(cached?.draftCommands)
    transfer?.copyTextTo(handles.controller)
    mutableController.value = handles.controller
    updateLayerStates(
        agentTransform = { it.withDraftAgent(agent) },
        workspaceTransform = { current ->
            // 跨 Agent 时只使用目标的缓存，不把原目录和会话列表带入新工作区。
            val target = if (current.agentKey == agent) current else WorkspaceContextState(
                agentKey = agent, workspaces = cachedWorkspacesByAgent[agent].orEmpty(),
            )
            target.copy(activeWorkspace = key, models = cached?.draftModels, modelBusy = false)
        },
    )
    quickControl.refreshQuickControlBinding(null)
}

private fun AgentConnectionState.withDraftAgent(agent: AgentKey): AgentConnectionState {
    if (activeAgent == agent) return copy(errorCode = null)
    val discovered = agents.firstOrNull { it.key == agent }
    val host = hosts.firstOrNull { it.deviceId == agent.hostId }?.name ?: discovered?.hostName
    return copy(
        activeAgent = agent, activeHostName = host, activeAgentName = discovered?.displayName ?: backendDisplayName(agent.backendId.value),
        phase = AgentConnectionPhase.CONNECTING, offlineConfirmed = false, errorCode = null,
    )
}

internal fun RemoteRuntime.cachedDraftMetadata(): WorkspaceMetadata? {
    if (controller.value?.state?.value?.isDraftSession != true || hasPendingNetworkLoss()) return null
    val key = workspaceContext.value.activeWorkspace ?: return null
    val connection = channel?.scope ?: return null
    if (accountRuntime.account.value != agentConnection.value.account) return null
    return workspaceMetadata.existing(key, connection)
}
