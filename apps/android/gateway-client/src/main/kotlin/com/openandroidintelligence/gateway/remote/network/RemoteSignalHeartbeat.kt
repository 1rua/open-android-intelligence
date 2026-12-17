package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

internal data class RemoteSignalHeartbeatTiming(
    val lateMs: Long,
    val sinceArrivalMs: Long,
    val sinceProcessedMs: Long,
)

/** 判断已完成 hello 的应用信令是否仍能处理请求。 */
internal class RemoteSignalHeartbeat(
    private val trace: RemoteSignalTrace,
    private val lastArrivalMs: () -> Long,
    private val isOpen: () -> Boolean,
    private val ping: (String) -> Unit,
    private val onHeartbeat: () -> Unit,
    private val fail: (String) -> Unit,
) {
    @Volatile private var lastProcessedMs = SystemClock.elapsedRealtime()
    @Volatile private var pendingProbe: RecoveryProbe? = null

    fun frameProcessed() {
        lastProcessedMs = SystemClock.elapsedRealtime()
    }

    fun pong(nonce: String) {
        val probe = pendingProbe ?: return
        if (probe.nonce == nonce && SystemClock.elapsedRealtime() - probe.startedMs < probe.graceMs) {
            probe.matched.complete(Unit)
        }
    }

    suspend fun run(intervalMs: Long) = runSignalOperation(onFailure = { failure ->
        logRtcFailure("CONTROL_HEARTBEAT_FAILED", failure)
        fail((failure as? RemoteRpcException)?.code ?: "TRANSPORT_CLOSED")
    }) {
        val idleLimitMs = maxOf(15_000L, intervalMs * 3)
        while (isOpen()) {
            val expectedMs = SystemClock.elapsedRealtime() + intervalMs
            delay(intervalMs)
            currentCoroutineContext().ensureActive()
            if (!isOpen()) break
            val timing = timing(expectedMs)
            if (timing.sinceProcessedMs >= idleLimitMs) {
                if (!recover(intervalMs, idleLimitMs, timing)) break
            } else {
                trace.heartbeat(timing, "PROBE")
                ping(UUID.randomUUID().toString())
                onHeartbeat()
            }
        }
    }

    private fun timing(expectedMs: Long): RemoteSignalHeartbeatTiming {
        val processedMs = lastProcessedMs
        val arrivalMs = lastArrivalMs()
        val now = SystemClock.elapsedRealtime()
        return RemoteSignalHeartbeatTiming(
            lateMs = (now - expectedMs).coerceAtLeast(0L),
            sinceArrivalMs = (now - arrivalMs).coerceAtLeast(0L),
            sinceProcessedMs = (now - processedMs).coerceAtLeast(0L),
        )
    }

    private suspend fun recover(intervalMs: Long, idleLimitMs: Long, timing: RemoteSignalHeartbeatTiming): Boolean {
        val graceMs = minOf(intervalMs, MAX_RECOVERY_GRACE_MS)
        // 回调时刻早于解析。新到的帧只能触发探活，恢复必须收到本轮应用 Pong。
        if (timing.lateMs < graceMs && timing.sinceArrivalMs >= idleLimitMs) {
            trace.heartbeat(timing, "TIMEOUT")
            fail("HEARTBEAT_TIMEOUT")
            return false
        }
        val probe = RecoveryProbe(SystemClock.elapsedRealtime(), graceMs)
        pendingProbe = probe
        try {
            trace.heartbeat(timing, "PROBE", graceMs)
            val recovered = withTimeoutOrNull(graceMs) {
                ping(probe.nonce)
                probe.matched.await()
                true
            } ?: false
            currentCoroutineContext().ensureActive()
            if (!isOpen()) return false
            trace.heartbeat(timing, if (recovered) "RESTORED" else "TIMEOUT", graceMs,
                SystemClock.elapsedRealtime() - probe.startedMs)
            if (recovered) onHeartbeat() else fail("HEARTBEAT_TIMEOUT")
            return recovered
        } finally {
            pendingProbe = null
        }
    }

    private class RecoveryProbe(val startedMs: Long, val graceMs: Long) {
        val nonce = UUID.randomUUID().toString()
        val matched = CompletableDeferred<Unit>()
    }

    private companion object {
        const val MAX_RECOVERY_GRACE_MS = 3_000L
    }
}
