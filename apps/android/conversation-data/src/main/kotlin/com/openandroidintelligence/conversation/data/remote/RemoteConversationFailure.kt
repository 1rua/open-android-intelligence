package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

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
    val details = buildList {
        val keys = listOf("detail", "details", "data", "additionalDetails", "codexErrorInfo", "httpStatusCode",
            "status", "statusCode", "requestId", "request_id", "codex_error_info",
            "message", "reason", "code", "rawText", "rawError", "errorText", "raw", "text")
        for (node in fields) {
            for (key in keys) {
                if (node == value && node != error && key in setOf("status", "requestId", "request_id")) continue
                val field = node.present(key) ?: continue
                // 上游子树已按字段展开，仅保留外层附带的其他详情。
                val detail = if (key == "details" && field is JsonValue.JObject && upstream != null) {
                    JsonValue.JObject(field.fields.filter { it.first != "upstream" }).takeIf { it.fields.isNotEmpty() }
                } else field
                detail?.diagnosticText()?.takeUnless { it in shown }?.let(::add)
            }
        }
    }.distinct().joinToString("\n").takeIf(String::isNotBlank)
    return ConversationFailure(ConversationFailureOrigin.REMOTE, code, message, reason, details, rawText)
}

internal fun Throwable.conversationFailure(): ConversationFailure? = when (this) {
    is RemoteSessionException -> failure ?: ConversationFailure(ConversationFailureOrigin.LOCAL, code)
    is RemoteRpcException -> when (origin) {
        RemoteRpcFailureOrigin.REMOTE -> diagnostic?.let { remoteConversationFailure(it.fields, it.wireCode) }
            ?: ConversationFailure(ConversationFailureOrigin.REMOTE, code)
        RemoteRpcFailureOrigin.LOCAL_TRANSPORT -> ConversationFailure(ConversationFailureOrigin.LOCAL_TRANSPORT, code)
        RemoteRpcFailureOrigin.LOCAL -> ConversationFailure(ConversationFailureOrigin.LOCAL, code)
    }
    else -> null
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
