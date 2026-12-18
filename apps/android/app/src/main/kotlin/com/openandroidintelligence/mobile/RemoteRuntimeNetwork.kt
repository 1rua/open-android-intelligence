package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace
import com.openandroidintelligence.mobile.diagnostics.AndroidConnectionTrace.Lifecycle
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import com.openandroidintelligence.mobile.push.PushDirectoryNetwork
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteRuntime.runtimeOnNetworkAvailable(routeChanged: Boolean = false) {
    pushDirectoryNetwork.update { it.copy(online = true) }
    networkConnected = true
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

internal fun RemoteRuntime.runtimeOnNetworkLost() {
    pushDirectoryNetwork.update { PushDirectoryNetwork(online = false, generation = it.generation + 1) }
    disconnectWorkbenchForNetworkLoss(CloseReason.NETWORK_LOST)
}

private fun RemoteRuntime.disconnectWorkbenchForNetworkLoss(reason: CloseReason) {
    connectionTrace.closeRequested(channel, reason)
    controller.value?.setRemoteConversationOnline(false, recoveryWindow(reason.name, foreground))
    networkConnected = false
    val lossEpoch = networkLossEpoch.incrementAndGet()
    clearChannelTransport()
    quickControl.clearQuickControlBinding()
    reconcileObserver?.cancel()
    ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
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
    val wasOnline = hotRepository?.isOnline == true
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
    disconnectWorkbenchForNetworkLoss(CloseReason.FOREGROUND_SERVICE_STOPPED)
}
