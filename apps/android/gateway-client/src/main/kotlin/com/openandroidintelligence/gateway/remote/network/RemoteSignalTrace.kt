package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.rpc.rpcCloseReason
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
    private var nextBeat = 0L

    fun ready(interval: Long, negotiated: Set<String>) {
        nextBeat = SystemClock.elapsedRealtime() + interval
        GatewayLog.connectionEvent("CONTROL_READY", 0, "HELLO_ACK", result = "READY",
            fields = common + mapOf("intervalMs" to interval,
                "rtcResume" to ("transport.webrtc.resume.v1" in negotiated),
                "relayAttach" to ("transport.relay.attach" in negotiated)))
    }

    fun heartbeat(interval: Long, arrival: Long, processed: Long, timedOut: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val late = (now - nextBeat).coerceAtLeast(0L)
        nextBeat = now + interval
        GatewayLog.connectionEvent("CONTROL_HEARTBEAT", 0, "TIMER",
            result = if (timedOut) "TIMEOUT" else "PROBE",
            fields = common + mapOf("lateMs" to late, "sinceArrivalMs" to (now - arrival).coerceAtLeast(0),
                "sinceProcessedMs" to (now - processed).coerceAtLeast(0)))
    }

    fun inbound(ping: Boolean) {
        GatewayLog.connectionEvent("CONTROL_HEARTBEAT", 0, if (ping) "PING" else "PONG",
            result = "RECEIVED", fields = common)
    }

    fun closed(code: String, tunnels: Int) {
        GatewayLog.connectionEvent("CONTROL_END", 0, rpcCloseReason(code, null), result = "CLOSED",
            fields = common + ("tunnels" to tunnels))
    }

    fun tunnelReady(generation: Long, route: RemoteTransportType?) {
        GatewayLog.connectionEvent("TUNNEL_READY", generation, "NOISE", result = "AUTHENTICATED",
            fields = common + ("route" to (route?.name ?: "UNKNOWN")))
    }

    fun ended(generation: Long, route: RemoteTransportType?, source: TunnelEnd, code: String) {
        GatewayLog.connectionEvent("TUNNEL_END", generation, rpcCloseReason(code, null), result = "CLOSED",
            fields = common + mapOf("route" to (route?.name ?: "UNKNOWN"), "source" to source.name))
    }

    private companion object { val nextEpoch = AtomicLong() }
}

internal enum class TunnelEnd { CONTROL, REMOTE_ERROR, SELECTION, RTC, RELAY, RPC, DECRYPT, SEND, LOCAL, NEGOTIATION }
