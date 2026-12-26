package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.sanitizer.OaiDeviceContext
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/** 设备来源只随当前原生提交发送，保留 Android 原稿和附件内容。 */
internal suspend fun RemoteConversationRepository.withDeviceContext(
    message: OutgoingMessage, content: List<JsonValue>,
): List<JsonValue> {
    val context = deviceContextFor(message) ?: return content
    val combined = "$context\n\n${message.text}"
    val isAcp = carrier is AcpSessionCarrier
    // Codex 达到单块上限时省略来源，避免改变用户输入的块顺序。
    if (carrier is CodexSessionCarrier && combined.length > PROMPT_TEXT_LIMIT) return content
    if (message.text.isNotEmpty() && (!isAcp || combined.length <= PROMPT_TEXT_LIMIT)) {
        return listOf(obj("type" to "text", "text" to combined)) + content.drop(1)
    }
    // 用户块优先。设备信息需要另起一块时不能挤占最后一个名额。
    if ((isAcp || carrier is CodexSessionCarrier) && content.size >= PROMPT_BLOCK_LIMIT) return content
    return listOf(obj("type" to "text", "text" to context)) + content
}

internal suspend fun RemoteConversationRepository.deviceContextFor(message: OutgoingMessage): String? {
    val nameProvider = deviceNameProvider ?: return null
    // 保持宿主要求的行首触发符，手输命令可能没有单独的命令元数据。
    val text = message.text.trimStart()
    if (message.command != null || text.startsWith("/") || text.startsWith("$")) return null
    return deviceContext(nameProvider(), connectionScope.clientDeviceId)
}

private fun deviceContext(name: String, id: String): String {
    // 在 JSON 字符串中转义 XML 边界及 Markdown 代码标记，完整保留实际名称和标识。
    val payload = Json.canonical(Json.of(OaiDeviceContext.fields(id, name)))
        .replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026").replace("`", "\\u0060")
    return "${OaiDeviceContext.OPEN}$payload${OaiDeviceContext.CLOSE}"
}

/** 只暂缓设备来源开头，不把其他用户消息当作正在生成的回复。 */
internal fun List<JsonValue>.hasPartialDeviceContext(): Boolean {
    // 附件会结束相邻文本段。此时已能分别过滤来源、展示附件和后续说明。
    if (any { it.text("type") !in TEXT_BLOCK_TYPES }) return false
    val text = joinToString("") { it.text("text").orEmpty() }
    return ContextInjectionFilter.hasIncompleteOaiDeviceContext(text)
}
