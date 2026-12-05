package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

// 固定 Host 以 JavaScript 整数写入归档序号。
private const val MAX_FOLDED_HISTORY_SEQUENCE = 9_007_199_254_740_991L

/** 折叠归档使用 Host 去掉公开路由前缀后的原生会话 ID。 */
internal class AcpFoldedHistoryOrder(backend: String, sessionId: String) {
    private val routingPrefix = if (backend == "antigravity" && sessionId.startsWith("acp:")) "acp:" else "$backend:"
    private val messagePrefix = "$backend-history:${sessionId.removePrefix(routingPrefix)}:"
    private var removedEvents: Long? = null

    fun messageCounter(id: String): Long? {
        if (!id.startsWith(messagePrefix)) return null
        val suffix = id.substring(messagePrefix.length)
        val counter = suffix.toLongOrNull() ?: return null
        return counter.takeIf { it in 0L..MAX_FOLDED_HISTORY_SEQUENCE && it.toString() == suffix }
    }

    /** Host 截断前缀后从零重排同一份记录，所有保留的消息都应有同一个非负差值。 */
    fun observe(counter: Long, sequence: Long?) {
        if (sequence == null || sequence !in 0L..counter) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        val removed = counter - sequence
        if (removedEvents?.let { it != removed } == true) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        removedEvents = removed
    }

    /** 让归档和已经存在于本地的旧轮次以同一套序号排列。 */
    fun restore(records: List<JsonValue>): List<JsonValue> {
        val removed = removedEvents ?: 0L
        return records.map { it.restoreFoldedHistoryOrder(removed) }
    }
}

private val foldedHistoryEventTypes = setOf(
    "turn/start", "step/start", "user/message", "assistant/message", "tool/call", "tool/result", "step/end", "turn/end",
)

private fun JsonValue.restoreFoldedHistoryOrder(removedEvents: Long): JsonValue {
    val envelope = this as? JsonValue.JObject ?: return this
    if (envelope.text("type") != "event") return this
    val event = envelope.at("event") as? JsonValue.JObject ?: return this
    if (event.text("type") !in foldedHistoryEventTypes) return this
    val sequence = event.number("seq") ?: return this
    if (sequence > MAX_FOLDED_HISTORY_SEQUENCE - removedEvents || (removedEvents > 0L && sequence < 0L)) {
        throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    }
    if (removedEvents == 0L) return this
    val stableSequence = JsonValue.JNumber((sequence + removedEvents).toString())
    return envelope.replacingArchiveField("event", event.replacingArchiveField("seq", stableSequence))
}
