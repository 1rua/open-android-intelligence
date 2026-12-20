package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

private const val DEVICE_CONTEXT_OPEN = "<device_context>"
private const val DEVICE_CONTEXT_CLOSE = "</device_context>"

// 固定 ACP 宿主限制每个文本块最多 262144 个字符，每次最多 16 个块。
private const val ACP_PROMPT_TEXT_LIMIT = 256 * 1024
private const val ACP_PROMPT_BLOCK_LIMIT = 16

/** 设备来源只随当前原生提交发送，保留 Android 原稿和附件内容。 */
internal suspend fun RemoteConversationRepository.withDeviceContext(
    message: OutgoingMessage, content: List<JsonValue>,
): List<JsonValue> {
    val context = deviceContextFor(message) ?: return content
    val combined = "$context\n\n${message.text}"
    val isAcp = carrier is AcpSessionCarrier
    if (message.text.isNotEmpty() && (!isAcp || combined.length <= ACP_PROMPT_TEXT_LIMIT)) {
        return listOf(obj("type" to "text", "text" to combined)) + content.drop(1)
    }
    // 已满的 ACP 请求保留正文与独立附件块，避免新增信息令整条消息被拒绝。
    if (isAcp && content.size >= ACP_PROMPT_BLOCK_LIMIT) return content
    return listOf(obj("type" to "text", "text" to context)) + content
}

internal suspend fun RemoteConversationRepository.deviceContextFor(message: OutgoingMessage): String? {
    val nameProvider = deviceNameProvider ?: return null
    if (message.command != null || message.text.trimStart().startsWith("/")) return null
    return deviceContext(nameProvider(), connectionScope.clientDeviceId)
}

private fun deviceContext(name: String, id: String): String {
    // 在 JSON 字符串中转义 XML 边界及 Markdown 代码标记，完整保留实际名称和标识。
    val payload = Json.canonical(obj("source" to "oai-android", "deviceName" to name, "deviceId" to id))
        .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026").replace("`", "\\u0060")
    return "$DEVICE_CONTEXT_OPEN$payload$DEVICE_CONTEXT_CLOSE"
}

/** 只暂缓设备来源开头，不把其他用户消息当作正在生成的回复。 */
internal fun List<JsonValue>.hasPartialDeviceContext(): Boolean {
    val first = firstOrNull()?.text("text")?.trimStart()?.takeIf { it.isNotEmpty() } ?: return false
    if (DEVICE_CONTEXT_CLOSE in first) return false
    if (!first.startsWith(DEVICE_CONTEXT_OPEN) && !DEVICE_CONTEXT_OPEN.startsWith(first)) return false
    val text = takeWhile { it.text("type") in TEXT_BLOCK_TYPES }.joinToString("") { it.text("text").orEmpty() }.trimStart()
    return ContextInjectionFilter.hasIncompleteOaiDeviceContext(text)
}
