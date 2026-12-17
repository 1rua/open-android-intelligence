package com.openandroidintelligence.gateway.diagnostics

import kotlin.coroutines.cancellation.CancellationException

/**
 * Diagnostic outlet for the Gateway transport.
 *
 * `android.util.Log` throws in a local JVM unit test, so the transport never
 * touches it directly: it writes here, and the app installs a sink that
 * forwards to Logcat. With no sink installed everything is a no-op, which
 * keeps the module usable from tests and from non-Android hosts.
 */
object GatewayLog {
    /** 只允许调用点显式选择已审核的传输事件。 */
    enum class RtcWarning {
        RTC_TEXT_DECODE_FAILED,
        RTC_CLOSE_NOTIFICATION_FAILED,
        RTC_PORT_UNREGISTER_FAILED,
        RTC_PORT_CLOSE_FAILED,
        RTC_PORT_DISPOSE_FAILED,
        RTC_CHANNEL_CREATE_FAILED,
        RTC_CHANNEL_LABEL_INVALID,
        RTC_CLOSE_CALLBACK_FAILED,
        SECURE_RTC_CLOSE_FAILED,
    }

    @Volatile var rtcWarningSink: ((RtcWarning) -> Unit)? = null

    internal fun rtcWarning(warning: RtcWarning) {
        w("RtcTransport", warning.name)
        runCatching { rtcWarningSink?.invoke(warning) }.onFailure { failure ->
            when (failure) {
                is CancellationException -> throw failure
                is Exception -> w("RtcTransport", "RTC_DIAGNOSTIC_SINK_FAILED")
                else -> throw failure
            }
        }
    }

    private val bootId = java.util.UUID.randomUUID().toString()
    private val sequence = java.util.concurrent.atomic.AtomicLong()

    // Android 主进程安装包含休眠时间的计时源，纯 JVM 保留空值。
    @Volatile var elapsedTime: (() -> Long)? = null

    /** 只记录内部状态、计数与耗时；调用处不得传入凭据、正文、原始游标或异常消息。 */
    fun connectionEvent(
        type: String,
        generation: Long,
        reason: String,
        attempt: Long = 0,
        result: String,
        fields: Map<String, Any?> = emptyMap(),
    ) {
        if (sink == null) return
        val order = sequence.incrementAndGet()
        runCatching {
            emit("OaiConnection", com.openandroidintelligence.gateway.schema.Json.canonical(
                com.openandroidintelligence.gateway.schema.Json.of(fields + mapOf(
                    "type" to type, "at" to System.currentTimeMillis(),
                    "monotonicMs" to System.nanoTime() / 1_000_000, "bootId" to bootId,
                    "sequence" to order, "elapsedMs" to elapsedTime?.invoke(),
                    "generation" to generation, "reason" to reason, "attempt" to attempt, "result" to result,
                )),
            ))
        }
    }
    /** Explicitly enabled by debug builds; contains IDs/timestamps, never tokens or message text. */
    var protocolEvidenceEnabled = false

    fun protocolEvidence(type: String, fields: Map<String, Any?>) {
        if (protocolEvidenceEnabled) emit("OaiE2E", com.openandroidintelligence.gateway.schema.Json.canonical(
            com.openandroidintelligence.gateway.schema.Json.of(fields + mapOf("type" to type, "at" to System.currentTimeMillis(),
                "monotonicNs" to System.nanoTime(), "bootId" to bootId)),
        ))
    }
    /** `(tag, message)` — installed by the app, absent in tests. */
    @Volatile var sink: ((String, String) -> Unit)? = null

    fun d(tag: String, message: String) = emit(tag, message)

    fun w(tag: String, message: String) = emit(tag, message)

    fun e(tag: String, message: String) = emit(tag, message)

    private fun emit(tag: String, message: String) {
        // A logging sink must never be able to break the transport that called it.
        runCatching { sink?.invoke(tag, message) }
    }
}
