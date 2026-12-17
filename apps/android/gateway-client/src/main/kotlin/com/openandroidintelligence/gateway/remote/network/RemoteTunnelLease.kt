package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.optionalText
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job

/** 每条隧道单独持有授权。没有获得票据时，仍使用原来的随信令结束的生命周期。 */
internal class RemoteTunnelLease(
    private val connection: RemoteRpcConnectionScope,
    private val authority: RemotePeerAuthority,
    private val control: RemoteControlLink,
    private val trace: RemoteSignalTrace,
    private val scope: CoroutineScope,
    private val send: (String, JsonValue.JObject) -> Unit,
    private val end: (String) -> Unit,
) {
    @Volatile private var active: RemoteControlLease? = null
    private var monitor: Job? = null
    private var stopped = false

    @Synchronized
    fun start(assignment: JsonValue.JObject, rtc: Boolean) {
        if (stopped || !rtc || RTC_RESUME !in control.negotiated) return
        val ticket = assignment.optionalText("recoveryTicket") ?: return
        val value = RemoteControlLease(connection, ticket, trace, authority, ::request, ::expire)
        active = value
        monitor = value.monitor(scope) { control.number.takeIf { control.ready } }
    }

    fun authorize(): Boolean {
        if (active?.valid() != false) return true
        expire()
        return false
    }

    private fun expire() {
        trace.lease(connection, control.number, "TIMEOUT")
        end("TRANSPORT_CLOSED")
    }

    fun ticket() = active?.recoveryTicket()
    fun acknowledge(payload: JsonValue.JObject, attempt: Long) = active?.acknowledge(payload, attempt)
    fun renew(attempt: Long) = active?.renew(attempt, force = true)

    private fun request(payload: JsonValue.JObject) {
        if (!control.ready) return
        try {
            send("connection.lease.request", payload)
        } catch (failure: RemoteRpcException) {
            if (control.ready) end(failure.code)
        }
    }

    fun stop(notify: Boolean) {
        val held = synchronized(this) {
            authority.revoke()
            stopped = true
            monitor?.cancel()
            active?.also { it.stop() }
        }
        if (held != null && notify && control.ready) {
            try {
                send("connection.lease.close", obj("connectionId" to connection.connectionId))
            } catch (failure: RemoteRpcException) {
                logRtcFailure("LEASE_CLOSE_FAILED", failure)
            }
        }
    }
}
