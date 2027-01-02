package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

private val PI_HISTORY_LOG_CODES = setOf(
    "REMOTE_INVALID_RESPONSE", "REMOTE_INVALID_TRANSFER", "INVALID_WIRE_JSON", "REMOTE_RESPONSE_UNAVAILABLE",
    "TRANSPORT_CLOSED", "RPC_TIMEOUT", "ACP_WORKSPACE_UNAVAILABLE", "METHOD_NOT_ALLOWED", "CURSOR_EXPIRED",
    "CURSOR_SESSION_OWNED", "INVALID_MESSAGE",
)

/** 只解析协议明确标为错误的内容，不把正文、工具输入或整帧当作诊断。 */
internal fun remoteConversationFailure(value: JsonValue, fallbackCode: String? = null): ConversationFailure {
    val error = value.present("error") ?: value.present("failure") ?: value
    val upstream = error.at("details")?.present("upstream") ?: error.present("upstream")
    val fields = listOfNotNull(upstream, error, value).distinct()
    fun first(vararg keys: String): String? = fields.firstNotNullOfOrNull { node ->
        keys.firstNotNullOfOrNull { key -> node.present(key)?.diagnosticText() }
    }
    val code = first("code") ?: fallbackCode
    val message = fields.firstNotNullOfOrNull { it.text("message")?.takeIf(String::isNotBlank) }
    val reason = first("reason")
    val rawText = fields.firstNotNullOfOrNull { it.stringValue()?.takeIf(String::isNotBlank) }
        ?: first("rawText", "rawError", "errorText", "raw", "text")
    val shown = listOfNotNull(code, message, reason, rawText).toSet()
    val details = failureDetails(fields, value, error, upstream, shown)
    return ConversationFailure(ConversationFailureOrigin.REMOTE, code, message, reason, details, rawText)
}

private fun failureDetails(
    fields: List<JsonValue>, value: JsonValue, error: JsonValue, upstream: JsonValue?, shown: Set<String>,
): String? = buildList {
    val keys = listOf("detail", "details", "data", "additionalDetails", "codexErrorInfo", "httpStatusCode",
        "status", "statusCode", "requestId", "request_id", "codex_error_info",
        "message", "reason", "code", "rawText", "rawError", "errorText", "raw", "text")
    for (node in fields) {
        for (key in keys) {
            if (skipEnvelopeField(node, value, error, key)) continue
            val field = node.present(key) ?: continue
            // 上游子树已按字段展开，仅保留外层附带的其他详情。
            val detail = if (key == "details" && field is JsonValue.JObject && upstream != null) {
                JsonValue.JObject(field.fields.filter { it.first != "upstream" }).takeIf { it.fields.isNotEmpty() }
            } else field
            detail?.diagnosticText()?.takeUnless { it in shown }?.let(::add)
        }
    }
}.distinct().joinToString("\n").takeIf(String::isNotBlank)

private fun skipEnvelopeField(node: JsonValue, value: JsonValue, error: JsonValue, key: String) =
    node == value && node != error && key in setOf("status", "requestId", "request_id")

/** 只有普通的远端读写错误可交给调用方呈现，取消及系统错误继续传递。 */
internal inline fun <T> remoteOperation(block: () -> T): Result<T> = runCatching(block).onFailure { failure ->
    if (failure is kotlinx.coroutines.CancellationException || failure !is Exception) throw failure
}

internal fun Throwable.conversationFailure(): ConversationFailure? = when (this) {
    is RemoteSessionException -> failure ?: ConversationFailure(ConversationFailureOrigin.LOCAL, code)
    is RemoteProtocolException -> ConversationFailure(ConversationFailureOrigin.LOCAL, code)
    is RemoteRpcException -> rpcConversationFailure()
    else -> null
}

private fun RemoteRpcException.rpcConversationFailure(): ConversationFailure = when (origin) {
    RemoteRpcFailureOrigin.REMOTE -> diagnostic?.let { remoteConversationFailure(it.fields, it.wireCode) }
        ?: ConversationFailure(ConversationFailureOrigin.REMOTE, code)
    RemoteRpcFailureOrigin.LOCAL_TRANSPORT -> ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, code)
    RemoteRpcFailureOrigin.LOCAL -> ConversationFailure(ConversationFailureOrigin.LOCAL, code)
}

/** 历史和开流各自交付失败。只采信当前助手在远端明确报告的历史错误。 */
internal suspend fun RemoteSessionCarrier.readTimelineHistory(sessionId: String, page: PageRequest): RemoteHistoryPage {
    return try {
        history(sessionId, page)
    } catch (failure: RemoteSessionException) {
        throw failure.asHistoryFailure(backend)
    } catch (failure: RemoteRpcException) {
        throw failure.asHistoryFailure(backend)
    } catch (failure: RemoteProtocolException) {
        throw failure.asHistoryFailure(backend)
    }
}

private val historyFailureCodes = mapOf(
    "pi" to "PI_UPSTREAM_ERROR",
    "hermes" to "HERMES_UPSTREAM_ERROR",
    "opencode" to "OPENCODE_UPSTREAM_ERROR",
    "cursor" to "CURSOR_SESSION_OWNED",
)

private fun Exception.asHistoryFailure(backend: String): Exception {
    val expected = historyFailureCodes[backend] ?: return this
    val parsed = conversationFailure() ?: return this
    // 内层进程的数字码不能覆盖已确认的读取原因，其余助手的通用失败沿用原处理。
    val wireCode = (this as? RemoteRpcException)?.diagnostic?.wireCode
    val reported = parsed.origin == ConversationFailureOrigin.REMOTE && (parsed.code == expected || wireCode == expected)
    if (!reported && backend != "pi") return this
    val detail = if (reported) parsed.copy(code = expected) else parsed
    if (backend == "pi") logPiHistoryFailure(detail)
    return ConversationHistoryFailureException(detail).apply { initCause(this@asHistoryFailure) }
}

private fun logPiHistoryFailure(detail: ConversationFailure) {
    val code = detail.code?.takeIf(PI_HISTORY_LOG_CODES::contains) ?: "OTHER"
    GatewayLog.w("RemotePiHistory", "stage=history.read origin=${detail.origin} code=$code")
}

private fun JsonValue.present(key: String): JsonValue? = at(key)?.takeUnless { it == JsonValue.JNull }

private fun JsonValue.diagnosticText(): String? = when (this) {
    is JsonValue.JString -> value.takeIf(String::isNotBlank)
    is JsonValue.JNumber -> raw
    JsonValue.JNull -> null
    else -> Json.canonical(this)
}

internal fun mergeConversationFailures(previous: ConversationFailure?, incoming: ConversationFailure): ConversationFailure {
    if (previous == null || previous == incoming) return incoming
    val code = incoming.code ?: previous.code
    val message = incoming.message ?: previous.message
    val reason = incoming.reason ?: previous.reason
    val rawText = incoming.rawText ?: previous.rawText
    val primary = setOf(code, message, reason, rawText)
    val details = listOfNotNull(incoming.details, previous.details, previous.code, previous.message, previous.reason, previous.rawText)
        .distinct().filterNot { it in primary }.joinToString("\n").takeIf(String::isNotBlank)
    return incoming.copy(code = code, message = message, reason = reason, details = details, rawText = rawText)
}
