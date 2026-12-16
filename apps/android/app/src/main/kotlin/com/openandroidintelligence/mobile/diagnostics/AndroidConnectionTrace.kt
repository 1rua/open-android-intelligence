package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Android 回调只输出固定分类和进程内序号。 */
internal object AndroidConnectionTrace {
    enum class NetworkCallback { AVAILABLE, LOST, CAPABILITIES_CHANGED, LINK_PROPERTIES_CHANGED }
    enum class Lifecycle { APP_FOREGROUND, APP_BACKGROUND, FOREGROUND_SERVICE_RESTARTED, FOREGROUND_SERVICE_STOPPED }
    enum class PrefetchEnd {
        SYSTEM_STOP, NETWORK_CHANGED, CONDITIONS_LOST, REPLACED, SERVICE_DESTROYED, WORKER_EXITED,
    }

    private val prefetchAttempts = AtomicLong()

    fun networkCallback(callback: NetworkCallback, sequence: Long) {
        GatewayLog.connectionEvent(
            type = "ANDROID_NETWORK_CALLBACK",
            generation = 0,
            reason = callback.name,
            result = "OBSERVED",
            fields = mapOf("networkSequence" to sequence),
        )
    }

    fun lifecycle(event: Lifecycle, generation: Long) {
        GatewayLog.connectionEvent("ANDROID_LIFECYCLE", generation, event.name, result = "OBSERVED")
    }

    fun startHistoryPrefetch(): HistoryPrefetch {
        val attempt = prefetchAttempts.incrementAndGet()
        GatewayLog.connectionEvent("HISTORY_PREFETCH_JOB", 0, "STARTED", attempt, "STARTED")
        return HistoryPrefetch(attempt, System.nanoTime())
    }

    class HistoryPrefetch(private val attempt: Long, private val startedAt: Long) {
        private val finished = AtomicBoolean()

        fun finish(reason: PrefetchEnd) {
            if (!finished.compareAndSet(false, true)) return
            GatewayLog.connectionEvent(
                "HISTORY_PREFETCH_JOB", 0, reason.name, attempt, "ENDED",
                fields = mapOf("durationMs" to (System.nanoTime() - startedAt) / 1_000_000),
            )
        }
    }
}
