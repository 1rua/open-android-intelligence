package com.openandroidintelligence.conversation.data.remote

/** 折叠归档使用 Host 去掉公开路由前缀后的原生会话 ID。 */
internal fun acpFoldedHistoryIdPrefix(backend: String, sessionId: String): String {
    val routingPrefix = if (backend == "antigravity" && sessionId.startsWith("acp:")) "acp:" else "$backend:"
    return "$backend-history:${sessionId.removePrefix(routingPrefix)}:"
}

/** 消息保留创建时的计数，Host 截断旧轮次后可独立重排事件序号。 */
internal fun String.hasAcpFoldedHistoryId(prefix: String): Boolean {
    if (!startsWith(prefix)) return false
    val counter = substring(prefix.length)
    return counter.all { it in '0'..'9' } && counter.toLongOrNull() != null
}
