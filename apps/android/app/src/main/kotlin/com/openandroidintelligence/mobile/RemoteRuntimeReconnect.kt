package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectResult
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteRuntime.reconnectInPlaceInternal(
    reason: ReconnectReason, forceClientControl: Boolean, automaticGeneration: Long? = null,
): Job = synchronized(selectionRequestLock) {
    val currentAgentState = agentConnection.value
    if (automaticGeneration != null && !allowsAutomaticReconnect(automaticGeneration, currentAgentState, reason)) {
        return CompletableDeferred(Unit)
    }
    val previousOp = activeOperationJob
    if (canReuseReconnect(previousOp, currentAgentState, forceClientControl)) {
        return requireNotNull(previousOp)
    }
    val targetWorkspace = currentWorkspace(currentAgentState.account) ?: return refreshHosts()
    val expectedAccount = currentAgentState.account ?: accountRuntime.account.value ?: accountRuntime.peekRestorableAccount()
    if (expectedAccount == null) {
        return scope.launch {
            selection.withLock { handleAuthRevoked("ACCOUNT_AUTH_REQUIRED") }
        }
    }
    scheduleInPlaceReconnect(expectedAccount, targetWorkspace, reason, forceClientControl, previousOp)
}.also { it.start() }

private fun RemoteRuntime.allowsAutomaticReconnect(generation: Long, state: AgentConnectionState, reason: ReconnectReason) =
    switchGeneration.get() == generation && state.phase != AgentConnectionPhase.AUTH_REVOKED &&
        !reconnectWorker.canContinueBackgroundConnection(reason) {
            backgroundConnectionKey(generation, networkLossEpoch.get(), accountRuntime.account.value, workspaceContext.value.activeWorkspace)
        }

private fun RemoteRuntime.backgroundConnectionKey(ticket: Long, lossEpoch: Long, account: RemoteActiveAccount?, workspace: EndpointKey?) =
    BackgroundConnectionKey(ticket, lossEpoch, accountRuntime.clientControlGeneration.value, account, workspace,
        controller.value?.state?.value?.activeThreadId)

private fun RemoteRuntime.canReuseReconnect(previous: Job?, state: AgentConnectionState, force: Boolean): Boolean {
    if (previous == null || previous.isCompleted) return false
    // 重连只接管当前连接恢复，不能抢走用户已经发起的工作区选择。
    if (previous === userSelectionJob) return true
    return previous === forcedReconnectJob || !force && state.reconnectingInPlace
}

private fun RemoteRuntime.scheduleInPlaceReconnect(
    expectedAccount: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
    reason: ReconnectReason,
    forceClientControl: Boolean,
    previousOp: Job?,
): Job {
    val ticket = switchGeneration.incrementAndGet()
    val lossEpochAtStart = networkLossEpoch.get()
    val previousLoop = reconnectWorker.loop

    return reconnectWorker.scope().launch(start = CoroutineStart.LAZY) {
        try {
            // 明确的用户重试在执行期间占用 Client，后台空闲时仍由现有规则释放。
            if (reason.isManual()) {
                clientActivity.refresh()
            }
            previousLoop?.cancel()
            previousOp?.cancel()
            selection.withLock {
                if (switchGeneration.get() != ticket) return@withLock
                launchInPlaceReconnectUnderLock(
                    expectedAccount,
                    targetWorkspace,
                    ticket,
                    lossEpochAtStart,
                    forceClientControl,
                    reason,
                )
            }
        } finally {
            withContext(NonCancellable) {
                if (switchGeneration.get() == ticket) {
                    updateLayerStates(agentTransform = AgentConnectionState::finishInPlaceReconnect)
                }
            }
        }
    }.also {
        activeOperationJob = it
        if (forceClientControl) forcedReconnectJob = it
        hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
        updateLayerStates(
            agentTransform = { state ->
                state.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = true)
            },
        )
    }
}

private fun RemoteRuntime.dataRecoveryAvailable() = networkConnected && !historyPrefetchLease && accountRuntime.clientWorkEnabled

internal fun RemoteRuntime.reconnectAfterNetworkEvent(generation: Long, reason: ReconnectReason) {
    if (dataRecoveryAvailable()) reconnectInPlaceInternal(reason, forceClientControl = false, automaticGeneration = generation)
}

/** Presence、控制面代际或前台恢复只触发一次即时恢复；连接健康时保持幂等。 */
internal fun RemoteRuntime.requestImmediateDataReconnect(reason: ReconnectReason) {
    if (!dataRecoveryAvailable()) return
    val generation = switchGeneration.get()
    val state = agentConnection.value
    if (canStartImmediateReconnect(state)) reconnectAfterNetworkEvent(generation, reason)
}

private fun RemoteRuntime.canStartImmediateReconnect(state: AgentConnectionState): Boolean {
    if (state.activeAgent == null || workspaceContext.value.activeWorkspace == null) return false
    if (!state.permitsImmediateReconnect(startupRecoveryJob?.isActive == true, hotRepository?.isOnline == true)) return false
    return !state.reconnectingInPlace || activeOperationJob?.isActive != true
}

/** 只处理当前数据通道的终止；迟到旧连接或主动拆线不得覆盖新工作区。 */
internal fun RemoteRuntime.handleDataConnectionClosure(
    closure: RemoteDataConnectionClosure, probeStartedAtMs: Long? = null, resumeForeground: Boolean = false,
) {
    val closing = channel?.takeIf { it.scope == closure.scope } ?: return
    noteWorkbenchDataLoss(closing, closure.code, probeStartedAtMs)
    connectionTrace.closeObserved(closing, closure.code)
    controller.value?.setRemoteConversationOnline(false, recoveryWindow(closure.code))
    clearChannelTransport(closing)
    reconnectWorker.scope().launch { selection.withLock { recoverClosedDataConnection(closure, resumeForeground) } }
}

private suspend fun RemoteRuntime.recoverClosedDataConnection(closure: RemoteDataConnectionClosure, resumeForeground: Boolean) {
    // 用户选择期间等待新工作区就绪，再核对关闭的是否仍是当前通道。
    if (channel?.scope != closure.scope) return
    val target = currentWorkspace(agentConnection.value.account)
    if (target == null) {
        logWorkspaceCleanupFailure("IDLE_CHANNEL_CLEANUP_FAILED") { closeChannelOnly(closure.code) }
        return
    }
    val ticket = switchGeneration.get()
    updateLayerStates(agentTransform = {
        it.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = false, offlineConfirmed = false)
    })
    logWorkspaceCleanupFailure("DATA_CONNECTION_DETACH_FAILED") { detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING) }
    logWorkspaceCleanupFailure("DATA_CONNECTION_CLEANUP_FAILED") { closeChannelOnly(closure.code) }
    if (switchGeneration.get() != ticket) return
    // 关闭理由可能只是旧访问票被拒。控制面确认不可恢复时才清空工作台。
    updateLayerStates(agentTransform = {
        it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true,
            errorCode = if (closure.code == "CONNECTION_REPLACED") it.errorCode ?: closure.code else closure.code)
    })
    if (resumeForeground && foreground) reconnectAfterNetworkEvent(ticket, ReconnectReason.APP_FOREGROUND)
    else if (dataRecoveryAvailable()) startBackgroundReconnectLoop(target, ticket, ReconnectReason.DATA_CHANNEL_CLOSED)
}

internal suspend fun RemoteRuntime.launchInPlaceReconnectUnderLock(
    expectedAccount: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
    ticket: Long,
    lossEpochAtStart: Long,
    forceClientControl: Boolean,
    reason: ReconnectReason = ReconnectReason.WORKSPACE_SELECTION,
) {
    hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
    updateLayerStates(
        agentTransform = { it.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = true) },
    )
    val attempt = connectionTrace.reconnecting(reason, channel)
    var result = ReconnectResult.CANCELLED
    try {
        runCatching {
            consumePendingNetworkLossLocked(lossEpochAtStart)
            if (forceClientControl) reopenClientControl()
            val account = prepareWorkspaceReconnect(expectedAccount, wakeControl = reason.isManual())
            connectAndUpgradeCurrentWorkspaceLocked(account, targetWorkspace, forceFreshChannel = true,
                closeReason = reason.closeReason, retryStaleClientControl = reason.isManual() && !forceClientControl)
            if (switchGeneration.get() == ticket) {
                hydrateWorkspaces(force = true)
                refreshModels()
                result = ReconnectResult.RESTORED
            }
        }.onFailure { failure ->
            if (failure !is Exception || failure.isTrueCancellation()) throw failure
            if (switchGeneration.get() == ticket) result = handleInPlaceReconnectFailure(failure, targetWorkspace, ticket)
        }
    } finally {
        attempt.finish(channel, result)
    }
}

private suspend fun RemoteRuntime.reopenClientControl() {
    // 先退出旧数据通道，再重建 Client 控制连接。
    controller.value?.setRemoteConversationOnline(false, 0L)
    retireDataConnectionForRecovery("MANUAL_RECONNECT_CLEANUP_FAILED", CloseReason.MANUAL_RECONNECT)
    accountRuntime.forceClientControlReconnect()
}

private fun ReconnectReason.isManual() = this == ReconnectReason.MANUAL_RETRY || this == ReconnectReason.MANUAL_REFRESH

private suspend fun RemoteRuntime.prepareWorkspaceReconnect(account: RemoteActiveAccount?, wakeControl: Boolean = false): RemoteActiveAccount {
    val restored = accountRuntime.restore() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
    if (account != null && restored != account && accountRuntime.account.value != restored) {
        throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
    }
    if (wakeControl) accountRuntime.refreshControlConnection()
    refreshRecoveryDirectory(channel?.scope?.generation ?: 0L) { refreshHostsInternal() }
    return restored
}

internal suspend fun RemoteRuntime.handleInPlaceReconnectFailure(failure: Exception, target: RemoteWorkspace, ticket: Long): ReconnectResult {
    val code = errorCodeOf(failure)
    val terminal = workspaceAuthorizationFailure(code)
    if (terminal != null) {
        handleAuthRevoked(terminal)
        return ReconnectResult.AUTH_REVOKED
    }
    // 建链前后都可能失败。确认没有残留在线代理后再发布离线状态。
    if (repository != null || hotRepository?.isOnline == true) {
        retireDataConnectionForRecovery("WORKSPACE_RECOVERY_FAILURE_CLEANUP_FAILED")
    }
    hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
    // 新断网已使本次挂载失效。让排队的断网处理接管原工作区，避免先发布离线再误判为重复断网。
    if (code == CloseReason.NETWORK_LOST.name && hasPendingNetworkLoss() && agentConnection.value.dataLossStartedAtMs != null) {
        updateLayerStates(agentTransform = { it.copy(reconnectingInPlace = false) })
        return ReconnectResult.CANCELLED
    }
    updateLayerStates(agentTransform = {
        it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true, reconnectingInPlace = false, errorCode = code)
    })
    startBackgroundReconnectLoop(target, ticket)
    return reconnectFailure(failure)
}

internal fun RemoteRuntime.startBackgroundReconnectLoop(
    target: RemoteWorkspace, ticket: Long, reason: ReconnectReason = ReconnectReason.BACKGROUND_RETRY,
) = reconnectWorker.startLoop(
    eligible = { switchGeneration.get() == ticket && !agentConnection.value.reconnectingInPlace && isOfflineWorkspace(target) },
    attemptReconnect = {
        val lossEpoch = networkLossEpoch.get()
        val outcome = selection.withLock {
            if (switchGeneration.get() != ticket || !isOfflineWorkspace(target)) AttemptResult.CANCELLED
            else attemptBackgroundReconnect(target, ticket, lossEpoch, reason)
        }
        if (outcome == AttemptResult.SUCCESS) {
            hydrateWorkspaces(force = true)
            refreshModels()
        }
        outcome == AttemptResult.FAILED
    },
)

private fun RemoteRuntime.isOfflineWorkspace(target: RemoteWorkspace) =
    dataRecoveryAvailable() && agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
        workspaceContext.value.activeWorkspace == target.endpoint.key

private suspend fun RemoteRuntime.attemptBackgroundReconnect(
    target: RemoteWorkspace, ticket: Long, lossEpoch: Long, reason: ReconnectReason,
): AttemptResult {
    val attempt = connectionTrace.reconnecting(reason, channel)
    var result = ReconnectResult.CANCELLED
    try {
        runCatching {
            consumePendingNetworkLossLocked(lossEpoch)
            val account = prepareWorkspaceReconnect(null)
            val key = backgroundConnectionKey(ticket, lossEpoch, account, target.endpoint.key)
            reconnectWorker.connectInBackground(key) {
                connectAndUpgradeCurrentWorkspaceLocked(account, target, forceFreshChannel = true, closeReason = reason.closeReason)
            }
        }.onFailure { failure ->
            if (failure !is Exception || failure.isTrueCancellation()) throw failure
            if (switchGeneration.get() != ticket) return AttemptResult.CANCELLED
            val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
            if (terminal != null) {
                handleAuthRevoked(terminal)
                result = ReconnectResult.AUTH_REVOKED
                return AttemptResult.AUTH_REVOKED
            }
            updateLayerStates(agentTransform = { it.copy(errorCode = errorCodeOf(failure)) })
            result = reconnectFailure(failure)
            return AttemptResult.FAILED
        }
        result = ReconnectResult.RESTORED
        return AttemptResult.SUCCESS
    } finally {
        attempt.finish(channel, result)
    }
}
