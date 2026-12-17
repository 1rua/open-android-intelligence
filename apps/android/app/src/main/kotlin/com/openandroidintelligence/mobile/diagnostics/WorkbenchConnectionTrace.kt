package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** 将工作台的关闭、重连和真实路由写到现有 Logcat 出口。 */
internal class WorkbenchConnectionTrace {
    enum class CloseReason {
        NETWORK_LOST, FOREGROUND_SERVICE_STOPPED, MANUAL_RECONNECT, AUTOMATIC_RECONNECT,
        CLIENT_ROLE_REVOKED, ACCOUNT_REPLACED, LOGOUT, WORKSPACE_SELECTION, HOST_SWITCH,
        HOST_DISCOVERY, RUNTIME_STOPPED,
    }

    enum class ReconnectReason(val closeReason: CloseReason = CloseReason.AUTOMATIC_RECONNECT) {
        MANUAL_RETRY(CloseReason.MANUAL_RECONNECT), MANUAL_REFRESH(CloseReason.MANUAL_RECONNECT),
        WORKSPACE_SELECTION(CloseReason.WORKSPACE_SELECTION), NETWORK_AVAILABLE, NETWORK_ROUTE_CHANGED,
        HOST_ONLINE, CLIENT_CONTROL_READY, APP_FOREGROUND, ASSISTANT_VISIBLE, DATA_CHANNEL_CLOSED,
        BACKGROUND_RETRY,
    }

    enum class ReconnectResult { RESTORED, CANCELLED, AUTH_REVOKED, TIMEOUT, TRANSPORT_CLOSED, UNAVAILABLE, FAILED }
    private enum class CloseEvent(val result: String) {
        WORKBENCH_CLOSE_REQUESTED("REQUESTED"), WORKBENCH_CLOSE_OBSERVED("OBSERVED"),
    }

    // 通道回收后无需继续保留关闭记录。
    private val firstClosure = WeakHashMap<RemoteRpcChannel, Unit>()
    private val attempts = AtomicLong()
    private var lastRoute: Pair<Long, RemoteTransportType?>? = null

    fun closeRequested(channel: RemoteRpcChannel?, reason: CloseReason) {
        if (channel != null) recordClose(channel, CloseEvent.WORKBENCH_CLOSE_REQUESTED, reason)
    }

    fun closeObserved(channel: RemoteRpcChannel, code: String) {
        recordClose(channel, CloseEvent.WORKBENCH_CLOSE_OBSERVED, observedClose(code))
    }

    private fun recordClose(channel: RemoteRpcChannel, event: CloseEvent, reason: Enum<*>) {
        synchronized(firstClosure) {
            if (firstClosure.put(channel, Unit) == null) {
                GatewayLog.connectionEvent(event.name, channel.scope.generation, reason.name, result = event.result)
            }
        }
    }

    fun reconnecting(reason: ReconnectReason, channel: RemoteRpcChannel?): ReconnectAttempt {
        val attempt = attempts.incrementAndGet()
        GatewayLog.connectionEvent(
            "WORKBENCH_RECONNECT_TRIGGERED", channel?.scope?.generation ?: 0, reason.name, attempt, "STARTED",
        )
        return ReconnectAttempt(reason, attempt, System.nanoTime())
    }

    class ReconnectAttempt(
        private val reason: ReconnectReason,
        private val attempt: Long,
        private val startedAt: Long,
    ) {
        fun finish(channel: RemoteRpcChannel?, result: ReconnectResult) {
            GatewayLog.connectionEvent(
                "WORKBENCH_RECONNECT_FINISHED", channel?.scope?.generation ?: 0, reason.name, attempt, result.name,
                fields = mapOf("durationMs" to (System.nanoTime() - startedAt) / 1_000_000),
            )
        }
    }

    fun route(channel: RemoteRpcChannel, transport: RemoteTransportType?) {
        val key = channel.scope.generation to transport
        if (lastRoute == key) return
        lastRoute = key
        if (transport != null) GatewayLog.connectionEvent(
            "WORKBENCH_ROUTE_CHANGED", key.first, "ACTIVE_TRANSPORT", result = "OBSERVED",
            fields = mapOf("route" to transport.name),
        )
    }

    private enum class ObservedClose { CONNECTION_REPLACED, HEARTBEAT_TIMEOUT, SERVER_SHUTDOWN, TRANSPORT_CLOSED, OTHER }

    private fun observedClose(code: String): ObservedClose = when (code) {
        "CONNECTION_REPLACED" -> ObservedClose.CONNECTION_REPLACED
        "HEARTBEAT_TIMEOUT" -> ObservedClose.HEARTBEAT_TIMEOUT
        "SERVER_SHUTDOWN" -> ObservedClose.SERVER_SHUTDOWN
        "TRANSPORT_CLOSED", "RTC_CLOSED", "WS_CLOSED" -> ObservedClose.TRANSPORT_CLOSED
        else -> ObservedClose.OTHER
    }
}
