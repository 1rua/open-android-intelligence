package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.runtime.longValue
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val RTC_RESUME = "transport.webrtc.resume.v1"
private const val LIFETIME = 300_000L

internal class LeaseStamp(val attempt: Long) {
    private val elapsed = SystemClock.elapsedRealtime()
    private val wall = System.currentTimeMillis()
    fun age() = maxOf(SystemClock.elapsedRealtime() - elapsed, System.currentTimeMillis() - wall)
}

/** 本机执行和网络帧共用同一时限。只读复核不触发清理回调，避免在内核授权锁内拆线。 */
internal class RemotePeerAuthority {
    private var since: LeaseStamp? = null
    private var revoked = false

    @Synchronized
    fun age() = since?.age() ?: 0L

    @Synchronized
    fun valid(): Boolean {
        if (age() >= LIFETIME) revoked = true
        return !revoked
    }

    @Synchronized
    fun renew(sent: LeaseStamp) {
        if (valid()) since = sent
    }

    @Synchronized
    fun revoke() { revoked = true }
}

/** 对齐固定 control-lease.ts。只有匹配的确认才能更新授权，期限从请求发出时起算。 */
internal class RemoteControlLease(
    private val connection: RemoteRpcConnectionScope,
    initialTicket: String,
    private val trace: RemoteSignalTrace,
    private val authority: RemotePeerAuthority,
    private val request: (JsonValue.JObject) -> Unit,
    private val expired: () -> Unit,
) {
    private var ticket = initialTicket
    private var sequence = 0L
    private var confirmed = false
    private var stopped = false
    init { authority.renew(LeaseStamp(0)) }
    private val pending = linkedMapOf<Long, LeaseStamp>()

    @Synchronized
    fun valid() = !stopped && authority.valid()

    @Synchronized
    fun canDetach() = confirmed && valid()

    @Synchronized
    fun recoveryTicket() = ticket.takeIf { canDetach() }

    @Synchronized
    fun stop() {
        stopped = true
        ticket = ""
        pending.clear()
    }

    fun monitor(scope: CoroutineScope, online: () -> Long?) = scope.launch {
        while (isActive && valid()) {
            online()?.let { renew(it) }
            delay(1_000)
        }
        if (isActive && !synchronized(this@RemoteControlLease) { stopped }) expired()
    }

    /** 请求状态先登记再发送，避免回环响应抢先到达。跨控制代次不复用旧确认。 */
    fun renew(attempt: Long, force: Boolean = false) {
        val payload = synchronized(this) {
            if (!valid()) return
            val latest = pending.values.lastOrNull()
            if (!force && latest != null && latest.age() < ACK_WINDOW) return
            if (!force && confirmed && authority.age() < RENEW && pending.isEmpty()) return
            val id = ++sequence
            pending[id] = LeaseStamp(attempt)
            if (pending.size > MAX_IN_FLIGHT) pending.remove(pending.keys.first())
            obj("connectionId" to connection.connectionId, "requestId" to id.toString(), "ticket" to ticket)
        }
        trace.lease(connection, attempt, "REQUESTED")
        request(payload)
    }

    @Synchronized
    fun acknowledge(payload: JsonValue.JObject, attempt: Long) {
        val raw = payload.requiredText("requestId")
        val id = raw.toLongOrNull()
        val sent = pending[id]
        val next = payload.requiredText("ticket")
        if (id == null || raw != id.toString() || sent == null || !accepts(sent, attempt, payload, next)) {
            trace.lease(connection, attempt, "REJECTED")
            return
        }
        pending.keys.removeAll { it <= id }
        authority.renew(sent)
        confirmed = true
        ticket = next
        trace.lease(connection, attempt, "AUTHENTICATED")
    }

    private fun accepts(sent: LeaseStamp, attempt: Long, payload: JsonValue.JObject, next: String) =
        valid() && sent.attempt == attempt && sent.age() < ACK_WINDOW && next.isNotEmpty() &&
            payload.longValue("leaseMs") == LIFETIME && payload.requiredText("connectionId") == connection.connectionId

    private companion object {
        const val ACK_WINDOW = 30_000L
        const val RENEW = 25_000L
        const val MAX_IN_FLIGHT = 16
    }
}
