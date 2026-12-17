package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.rpc.rpcCloseReason
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

/** 同一控制连接可承载多个隧道。此处只使用进程内代次，外部标识不进日志。 */
internal class RemoteSignalTrace(role: RemoteRole, push: Boolean, prefetch: Boolean) {
    val epoch = nextEpoch.incrementAndGet()
    private val owner = when {
        push -> "PUSH"
        prefetch -> "PREFETCH"
        role == RemoteRole.HOST -> "VIRTUAL_HOST"
        else -> "CLIENT"
    }
    private val common = mapOf("controlEpoch" to epoch, "role" to owner)

    fun ready(interval: Long, negotiated: Set<String>, attempt: Long) {
        GatewayLog.connectionEvent("CONTROL_READY", 0, "HELLO_ACK", attempt, result = "READY",
            fields = common + mapOf("intervalMs" to interval,
                "rtcResume" to ("transport.webrtc.resume.v1" in negotiated),
                "relayAttach" to ("transport.relay.attach" in negotiated)))
    }

    fun heartbeat(timing: RemoteSignalHeartbeatTiming, result: String, graceMs: Long? = null, waitMs: Long? = null) {
        val fields = common + mapOf("lateMs" to timing.lateMs, "sinceArrivalMs" to timing.sinceArrivalMs,
            "sinceProcessedMs" to timing.sinceProcessedMs, "graceMs" to graceMs, "waitMs" to waitMs)
        GatewayLog.connectionEvent("CONTROL_HEARTBEAT", 0, if (graceMs == null) "TIMER" else "PROBE_GRACE",
            result = result, fields = fields)
    }

    fun inbound(ping: Boolean) {
        GatewayLog.connectionEvent("CONTROL_HEARTBEAT", 0, if (ping) "PING" else "PONG",
            result = "RECEIVED", fields = common)
    }

    fun lease(scope: RemoteRpcConnectionScope, attempt: Long, result: String) {
        GatewayLog.connectionEvent("CONTROL_LEASE", scope.generation, "WEBRTC", attempt, result, common)
    }

    fun closed(code: String, tunnels: Int) {
        GatewayLog.connectionEvent("CONTROL_END", 0, rpcCloseReason(code, null), result = "CLOSED",
            fields = common + ("tunnels" to tunnels))
    }

    fun tunnelReady(scope: RemoteRpcConnectionScope, route: RemoteTransportType?) {
        GatewayLog.connectionEvent("TUNNEL_READY", scope.generation, "NOISE", result = "AUTHENTICATED",
            fields = link(scope, route))
    }

    fun ended(scope: RemoteRpcConnectionScope, route: RemoteTransportType?, source: TunnelEnd, code: String) {
        GatewayLog.connectionEvent("TUNNEL_END", scope.generation, rpcCloseReason(code, null), result = "CLOSED",
            fields = link(scope, route) + ("source" to source.name))
    }

    // 电脑日志只保留前八和后四字符。对同一表示取摘要，禁止输出原始连接标识。
    private fun link(scope: RemoteRpcConnectionScope, route: RemoteTransportType?): Map<String, Any> {
        val id = scope.connectionId
        val shortened = if (id.length <= 12) id else id.take(8) + "…" + id.takeLast(4)
        val digest = MessageDigest.getInstance("SHA-256").digest(shortened.encodeToByteArray())
        val token = digest.take(12).joinToString("") { "%02x".format(it) }
        return common + mapOf("linkDigest" to token, "route" to (route?.name ?: "UNKNOWN"))
    }

    private companion object { val nextEpoch = AtomicLong() }
}

internal enum class TunnelEnd { CONTROL, REMOTE_ERROR, SELECTION, RTC, RELAY, RPC, DECRYPT, SEND, LOCAL, NEGOTIATION }
