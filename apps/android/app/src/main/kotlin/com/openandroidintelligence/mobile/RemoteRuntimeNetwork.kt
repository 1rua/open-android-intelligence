package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace.Lifecycle
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteRuntime.runtimeOnNetworkAvailable(routeChanged: Boolean = false) {
    synchronized(stateLock) { publishNetworkAvailability(true, routeChanged) }
    accountRuntime.refreshControlConnection()
    val generation = switchGeneration.get()
    val activeKey = workspaceContext.value.activeWorkspace ?: return
    val phase = agentConnection.value.phase
    if (phase == AgentConnectionPhase.AUTH_REVOKED || phase == AgentConnectionPhase.DISCONNECTED) return
    if (agentConnection.value.shouldRecoverAfterNetworkChange(hasPendingNetworkLoss(), hotRepository?.isOnline == true,
            startupRecoveryJob?.isActive == true || activeOperationJob?.isActive == true)) {
        reconnectAfterNetworkEvent(generation, networkReconnectReason(routeChanged))
    } else {
        refreshBackgroundWork()
        if (nativeConversationNotifications.hasPendingReconciliation()) {
            scope.launch { reconcileActiveNotifications(repository, activeKey) }
        }
    }
}

/** 调用方持有状态锁，共享连接的聊天和手机待命同时获知可达性。 */
internal fun RemoteRuntime.publishNetworkAvailability(online: Boolean, routeChanged: Boolean) {
    if (!online) controlGenerationAtLoss = accountRuntime.clientControlGeneration.value
    networkConnected = online
    remotePhone?.networkChanged(online, routeChanged)
}

/** 只承认断网后完成的新握手，避免旧的在线通知重新放行失效通道。 */
internal fun RemoteRuntime.onClientControlReady(generation: Long) {
    synchronized(stateLock) {
        if (generation != accountRuntime.clientControlGeneration.value || generation <= 0L) return
        if (!networkConnected && generation != controlGenerationAtLoss && accountRuntime.clientWorkEnabled &&
            accountRuntime.account.value != null && accountRuntime.clientFailureSnapshot.value == null
        ) publishNetworkAvailability(true, false)
    }
    requestImmediateDataReconnect(ReconnectReason.CLIENT_CONTROL_READY)
}

internal fun RemoteRuntime.runtimeOnNetworkLost(checked: RemoteRpcChannel? = null, defaultLost: Boolean = true) {
    val reason = CloseReason.NETWORK_LOST
    val lossEpoch = synchronized(stateLock) {
        // 与发布新通道共用状态锁。老探测不得拆新通道；若原通道先关闭，仍须记住默认网络已丢失。
        if (checked != null && channel !== checked && !(defaultLost && channel == null)) return
        noteWorkbenchDataLoss(reason = reason.name)
        connectionTrace.closeRequested(channel, reason)
        val epoch = networkLossEpoch.incrementAndGet()
        publishNetworkAvailability(false, true)
        // 新连接发布前同步关闭发送资格和旧路由展示。订阅和通知由选择锁内的退役流程统一清理。
        controller.value?.setRemoteConversationOnline(false, recoveryWindow(reason.name))
        clearChannelTransport()
        epoch
    }
    refreshBackgroundWork()
    // 首次建链仍可能处于 DISCONNECTED，也需要消费断网代际。
    if (agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED) return
    // 先推进断网代际再读取选择代际，保证后续选择能在锁内看到本次断网。
    val ticket = switchGeneration.get()
    scope.launch { handleNetworkLoss(lossEpoch, ticket) }
}

private suspend fun RemoteRuntime.handleNetworkLoss(lossEpoch: Long, ticket: Long) {
    val result = selection.withLock { consumeNetworkLossForRecoveryLocked(lossEpoch, ticket) }
    if (result !is NetworkLossResult.Handled) return
    val target = result.graceTarget
    // 排队或关闭句柄期间若网络已恢复，立即补发就地重连。
    if (networkConnected) {
        if (switchGeneration.get() == ticket && (target != null || agentConnection.value.phase == AgentConnectionPhase.OFFLINE)) {
            reconnectAfterNetworkEvent(ticket, ReconnectReason.NETWORK_AVAILABLE)
        }
        return
    }
    if (target != null) awaitNetworkLossGracePeriod(target, ticket)
}

private suspend fun RemoteRuntime.consumeNetworkLossForRecoveryLocked(lossEpoch: Long, ticket: Long): NetworkLossResult {
    if (lossEpoch <= handledNetworkLossEpoch.get() || lossEpoch < networkLossEpoch.get()) return NetworkLossResult.Superseded
    // 已离线的工作区保留最后一次错误。恢复中即使句柄已回滚，也要消费本次断网。
    val current = agentConnection.value
    val wasOnline = current.phase != AgentConnectionPhase.OFFLINE &&
        (hotRepository?.isOnline == true || current.dataLossStartedAtMs != null)
    consumePendingNetworkLossLocked(lossEpoch)
    if (!wasOnline) {
        controller.value?.setRemoteConversationOnline(false)
        return NetworkLossResult.Handled()
    }
    if (switchGeneration.get() != ticket) return NetworkLossResult.Handled()
    updateLayerStates(agentTransform = {
        it.copy(phase = AgentConnectionPhase.RECONNECTING, offlineConfirmed = true, reconnectingInPlace = false, errorCode = null)
    })
    return NetworkLossResult.Handled(currentWorkspace(agentConnection.value.account ?: accountRuntime.account.value))
}

private suspend fun RemoteRuntime.awaitNetworkLossGracePeriod(workspace: RemoteWorkspace, ticket: Long) {
    // 倒计时在选择锁外，避免阻塞就地重试或切换工作区。
    delayFn(recoveryPolicy.offlineGracePeriodMillis)
    if (switchGeneration.get() != ticket || agentConnection.value.phase != AgentConnectionPhase.RECONNECTING ||
        hotRepository?.isOnline == true
    ) return
    updateLayerStates(agentTransform = {
        it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true, reconnectingInPlace = false)
    })
    startBackgroundReconnectLoop(workspace, ticket)
}

internal fun RemoteRuntime.runtimeOnBackgroundSessionRestarted() {
    AndroidConnectionTrace.lifecycle(Lifecycle.FOREGROUND_SERVICE_RESTARTED, channel?.scope?.generation ?: 0)
    restoreSessionIfAvailable()
}

internal fun RemoteRuntime.runtimeOnBackgroundSessionStopped() {
    AndroidConnectionTrace.lifecycle(Lifecycle.FOREGROUND_SERVICE_STOPPED, channel?.scope?.generation ?: 0)
    // 通知服务到期只重算后台工作资格，前台会话和独立待命仍可使用原通道。
    clientActivity.refresh()
}
