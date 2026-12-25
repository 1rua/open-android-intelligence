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
) {
    val targetAgent = AgentKey.fromEndpointKey(workspace.endpoint.key)
    if (agentConnection.value.activeAgent != targetAgent) {
        selectAgentLocked(targetAgent, preferredWorkspace = workspace, initialThreadId = initialThreadId, ticket = ticket)
        return
    }
    val account = agentConnection.value.account ?: accountRuntime.account.value
    if (account == null) {
        fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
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

internal fun RemoteRuntime.runtimeCreateSessionInWorkspace(workspace: RemoteWorkspace): Job {
    val activeKey = workspaceContext.value.activeWorkspace
    if (activeKey == workspace.endpoint.key) {
        controller.value?.createThread()
        return CompletableDeferred(Unit)
    }
    return launchWorkspaceSelection { ticket, lossEpoch ->
        val key = workspace.endpoint.key
        val target = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key }
        val account = accountRuntime.account.value
        if (target != null && account != null && agentConnection.value.activeAgent == AgentKey.fromEndpointKey(key)) {
            openWorkspaceDraft(account, target, ticket)
        } else {
            // 不在当前已知目录的目标仍须先完成身份与工作区确认。
            selectWorkspaceLocked(workspace, null, ticket, lossEpoch)
            if (switchGeneration.get() == ticket && workspaceContext.value.activeWorkspace == key) {
                controller.value?.createThread()
            }
        }
    }
}

/** 切换目录时先挂本机草稿，再在同一控制器上恢复认证和发送能力。 */
private suspend fun RemoteRuntime.openWorkspaceDraft(account: RemoteActiveAccount, workspace: RemoteWorkspace, ticket: Long) {
    val key = workspace.endpoint.key
    if (key.accountId != account.accountId || key.origin.value != account.origin) return
    runWorkspaceOperation(onFailure = { failure ->
        if (switchGeneration.get() != ticket) return
        if (workspaceContext.value.activeWorkspace == key && failure is Exception) {
            handleInPlaceReconnectFailure(failure, workspace, ticket)
        } else fail(failure)
    }) {
        installLocalDraft(workspace, ticket)
        if (switchGeneration.get() != ticket) return
        connectAndUpgradeCurrentWorkspaceLocked(account, workspace)
        if (switchGeneration.get() == ticket) refreshModels()
    }
}

/** 先构造本地候选，旧仓储断开后发布。取消时只释放尚未接管的候选。 */
private suspend fun RemoteRuntime.installLocalDraft(workspace: RemoteWorkspace, ticket: Long) {
    val key = workspace.endpoint.key
    val preparation = RemoteWorkspacePreparation(context, localDocumentKeyProvider, conversationScope(key), scope)
    var published = false
    try {
        val handles = withContext(Dispatchers.IO) {
            val local = preparation.openLocalHandles(preparation.openMirror())
            val hot = preparation.openSwappableHandles(local, StreamHealth.CONNECTING)
            val controller = createPrimaryController(preparation, local, hot, initialOnline = false, startDraft = true)
            preparation.ready(local, hot, controller)
        }
        currentCoroutineContext().ensureActive()
        if (ticket != switchGeneration.get()) return
        withContext(NonCancellable) {
            // 已切换的草稿即使遇到旧流释放失败也仍须接管本地句柄。
            logWorkspaceCleanupFailure("DRAFT_WORKSPACE_CLEANUP_FAILED") {
                retireWorkspaceContextKeepingChannel { presentWorkspaceDraft(handles, key) }
            }
            publishOfflineWorkspaceHandle(handles)
            published = true
        }
    } finally {
        if (!published) preparation.discardOffline()
    }
}

private fun RemoteRuntime.presentWorkspaceDraft(handles: PreparedWorkspaceHandles, key: EndpointKey) {
    val cached = channel?.let { workspaceMetadata.existing(key, it.scope) }
    cached?.enterDraft(discardPrevious = false)
    handles.controller.startWorkspaceDraft(cached?.draftCommands)
    mutableController.value = handles.controller
    updateLayerStates(
        agentTransform = { it.copy(errorCode = null) },
        workspaceTransform = { it.copy(activeWorkspace = key, models = cached?.draftModels, modelBusy = false) },
    )
    quickControl.refreshQuickControlBinding(null)
}

internal fun RemoteRuntime.cachedDraftMetadata(): WorkspaceMetadata? {
    if (controller.value?.state?.value?.isDraftSession != true || hasPendingNetworkLoss()) return null
    val key = workspaceContext.value.activeWorkspace ?: return null
    val connection = channel?.scope ?: return null
    if (accountRuntime.account.value != agentConnection.value.account) return null
    return workspaceMetadata.existing(key, connection)
}
