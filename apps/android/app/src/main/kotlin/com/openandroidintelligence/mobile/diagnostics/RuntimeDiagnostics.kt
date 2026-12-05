package com.openandroidintelligence.mobile.diagnostics

import android.content.Context
import com.openandroidintelligence.gateway.diagnostics.GatewayLog.RtcWarning
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.assistant.AssistantHandoffResult
import com.openandroidintelligence.mobile.assistant.AssistantHandoffRejectKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** 产品运行时到本地日志的映射，原始错误与操作数据留在业务路径。 */
internal class RuntimeDiagnostics(private val store: RuntimeLogStore) {
    fun record(level: RuntimeLogLevel, event: RuntimeLogEvent, code: RuntimeLogCode? = null) {
        store.record(level, event, code)
    }

    suspend fun connect(open: suspend () -> RemoteRpcChannel): RemoteRpcChannel {
        record(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_ATTEMPT)
        return runCatching { open().also { tunnel(RuntimeLogEvent.CONNECTION_ESTABLISHED, it) } }.getOrElse { failure ->
            // 使用固定错误分类，调用者仍收到原异常。
            if (failure is Exception) {
                val code = connectionCode(failure, currentCoroutineContext().isActive)
                val level = if (code == RuntimeLogCode.CANCELLED) RuntimeLogLevel.WARN else RuntimeLogLevel.ERROR
                record(level, RuntimeLogEvent.CONNECTION_FAILED, code)
            }
            throw failure
        }
    }

    fun tunnel(event: RuntimeLogEvent, channel: RemoteRpcChannel) {
        val code = when (channel.activeTransport.value) {
            RemoteTransportType.LAN -> RuntimeLogCode.LAN
            RemoteTransportType.P2P -> RuntimeLogCode.P2P
            RemoteTransportType.TURN -> RuntimeLogCode.TURN
            RemoteTransportType.RELAY -> RuntimeLogCode.RELAY
            null -> null
        }
        record(RuntimeLogLevel.INFO, event, code)
    }

    fun disconnected(code: String? = null) {
        record(RuntimeLogLevel.INFO, RuntimeLogEvent.CONNECTION_DISCONNECTED, code?.let(::knownConnectionCode))
    }

    fun sessionSelected(replacing: Boolean) {
        val event = if (replacing) RuntimeLogEvent.SESSION_SWITCHED else RuntimeLogEvent.SESSION_ACTIVATED
        record(RuntimeLogLevel.INFO, event)
    }

    fun handoff(result: AssistantHandoffResult) {
        val code = when (result) {
            is AssistantHandoffResult.Prepared -> return
            is AssistantHandoffResult.Accepted -> RuntimeLogCode.SUCCESS
            is AssistantHandoffResult.Rejected -> result.kind.toLogCode()
        }
        val level = if (code == RuntimeLogCode.SUCCESS) RuntimeLogLevel.INFO else RuntimeLogLevel.WARN
        record(level, RuntimeLogEvent.ASSISTANT_HANDOFF_RESULT, code)
    }

    fun rtc(warning: RtcWarning) {
        record(RuntimeLogLevel.WARN, RuntimeLogEvent.RTC_DIAGNOSTIC, warning.toLogCode())
    }

    companion object {
        fun from(context: Context): RuntimeDiagnostics? =
            (context.applicationContext as? OpenAndroidIntelligenceApplication)?.runtimeDiagnostics
    }
}

// 调用协程仍有效时，取消型超时才来自建链内部，而非外层请求的取消。
private fun connectionCode(failure: Exception, callerActive: Boolean): RuntimeLogCode = when {
    failure is TimeoutCancellationException && callerActive -> RuntimeLogCode.TIMEOUT
    failure is CancellationException -> RuntimeLogCode.CANCELLED
    failure is RemoteRpcException && failure.localTransportTimedOut -> RuntimeLogCode.TIMEOUT
    failure is RemoteRpcException -> knownConnectionCode(failure.code)
    else -> RuntimeLogCode.FAILED
}

internal fun knownConnectionCode(code: String): RuntimeLogCode = when (code) {
    "ACCOUNT_AUTH_REQUIRED", "AUTH_INVALID", "DEVICE_REVOKED", "TOKEN_EXPIRED" -> RuntimeLogCode.AUTH_REQUIRED
    "HOST_UNAVAILABLE", "HOST_OFFLINE", "DEVICE_NOT_ONLINE", "PEER_OFFLINE" -> RuntimeLogCode.HOST_UNAVAILABLE
    "TIMEOUT", "CONNECT_TIMEOUT", "HELLO_TIMEOUT", "DATA_CHANNEL_TIMEOUT", "REQUEST_TIMEOUT", "RPC_TIMEOUT", "HEARTBEAT_TIMEOUT" ->
        RuntimeLogCode.TIMEOUT
    else -> RuntimeLogCode.FAILED
}

private fun AssistantHandoffRejectKind.toLogCode(): RuntimeLogCode = when (this) {
    AssistantHandoffRejectKind.REJECTED -> RuntimeLogCode.DENIED
    AssistantHandoffRejectKind.TIMEOUT -> RuntimeLogCode.TIMEOUT
    AssistantHandoffRejectKind.CONFLICT -> RuntimeLogCode.CONFLICT
}

private fun RtcWarning.toLogCode(): RuntimeLogCode = when (this) {
    RtcWarning.RTC_TEXT_DECODE_FAILED -> RuntimeLogCode.RTC_TEXT_DECODE_FAILED
    RtcWarning.RTC_CLOSE_NOTIFICATION_FAILED -> RuntimeLogCode.RTC_CLOSE_NOTIFICATION_FAILED
    RtcWarning.RTC_PORT_UNREGISTER_FAILED -> RuntimeLogCode.RTC_PORT_UNREGISTER_FAILED
    RtcWarning.RTC_PORT_CLOSE_FAILED -> RuntimeLogCode.RTC_PORT_CLOSE_FAILED
    RtcWarning.RTC_PORT_DISPOSE_FAILED -> RuntimeLogCode.RTC_PORT_DISPOSE_FAILED
    RtcWarning.RTC_CHANNEL_CREATE_FAILED -> RuntimeLogCode.RTC_CHANNEL_CREATE_FAILED
    RtcWarning.RTC_CHANNEL_LABEL_INVALID -> RuntimeLogCode.RTC_CHANNEL_LABEL_INVALID
    RtcWarning.RTC_CLOSE_CALLBACK_FAILED -> RuntimeLogCode.RTC_CLOSE_CALLBACK_FAILED
    RtcWarning.SECURE_RTC_CLOSE_FAILED -> RuntimeLogCode.SECURE_RTC_CLOSE_FAILED
}

/** 已准备的交接继续由实际接管终态记录，准备阶段只记录当前请求的拒绝。 */
internal inline fun RuntimeDiagnostics?.recordHandoffPreparation(
    isRequestCurrent: () -> Boolean,
    prepare: () -> AssistantHandoffResult,
): AssistantHandoffResult = prepare().also { result ->
    if (this != null && result is AssistantHandoffResult.Rejected && isRequestCurrent()) handoff(result)
}
