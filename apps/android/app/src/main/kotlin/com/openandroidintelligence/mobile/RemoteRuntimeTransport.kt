package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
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

/** 复用或重建 Host 通道（仅跨 Host 或当前通道失效时连接，同 Host 复用当前通道）。 */
internal suspend fun RemoteRuntime.obtainOrConnectChannelLocked(
    hostId: String,
    forceFresh: Boolean = false,
    publish: Boolean = true,
    closeReason: CloseReason = CloseReason.WORKSPACE_SELECTION,
): RemoteRpcChannel {
    val existing = channel?.takeIf {
        it.scope.hostDeviceId == hostId && (!forceFresh || remotePhone?.ownsIdleChannel(it) == true)
    }
    if (existing != null && isReusableChannel(existing)) {
        if (activeCarriers.isEmpty()) activeCarriers = carriers(existing)
        if (publish) observeChannelTransport(existing)
        diagnostics?.tunnel(RuntimeLogEvent.CONNECTION_REUSED, existing)
        return existing
    }
    if (publish) closeChannelOnly(closeReason = closeReason)
    val opened = openDiagnosticChannel(hostId)
    if (publish) publishMainChannel(opened, carriers(opened))
    return opened
}

internal suspend fun RemoteRuntime.openDiagnosticChannel(hostId: String): RemoteRpcChannel =
    diagnostics?.connect { accountRuntime.connect(hostId) } ?: accountRuntime.connect(hostId)

internal fun RemoteRuntime.publishMainChannel(opened: RemoteRpcChannel, available: List<RemoteSessionCarrier>) {
    synchronized(stateLock) {
        channel = opened
        remotePhone?.channelChanged(opened)
        activeCarriers = available
        // 已认证通道本身就能确认恢复；更晚到达的断网事件仍优先。
        if (!hasPendingNetworkLoss()) publishNetworkAvailability(true, false)
    }
    workspaceHydration.clearFreshness()
    observeChannelTransport(opened)
}

internal fun RemoteRuntime.observeChannelTransport(opened: RemoteRpcChannel) {
    val (previous, observer) = synchronized(stateLock) {
        if (channel !== opened || hasPendingNetworkLoss()) return
        if (observedChannel === opened && channelTransportObserver?.isCompleted == false) return
        val previous = channelTransportObserver
        val next = scope.launch(start = CoroutineStart.LAZY) {
            val observerJob = currentCoroutineContext().job
            opened.activeTransport.collect { transport ->
                synchronized(stateLock) {
                    if (channel === opened && channelTransportObserver === observerJob && !hasPendingNetworkLoss()) {
                        publishChannelTransport(opened, transport)
                    }
                }
            }
        }
        channelTransportObserver = next
        observedChannel = opened
        publishChannelTransport(opened, opened.activeTransport.value)
        previous to next
    }
    previous?.cancel()
    observer.start()
}

internal fun RemoteRuntime.clearChannelTransport(expected: RemoteRpcChannel? = null) {
    val previous = synchronized(stateLock) {
        if (expected != null && channel !== expected) return
        val previous = channelTransportObserver
        channelTransportObserver = null
        observedChannel = null
        updateLayerStates(agentTransform = { it.copy(activeTransport = null) })
        previous
    }
    previous?.cancel()
}

private fun RemoteRuntime.publishChannelTransport(opened: RemoteRpcChannel, active: RemoteTransportType?) {
    connectionTrace.route(opened, active)
    updateLayerStates(agentTransform = { it.copy(activeTransport = active?.toDomainRoute()) })
}
