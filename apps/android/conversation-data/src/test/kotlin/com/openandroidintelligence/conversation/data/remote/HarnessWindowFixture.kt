package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue
import org.junit.Assert.assertEquals

internal fun harnessWindowHistory(request: JsonValue): JsonValue {
    val latest = archiveTurn(10, "latest")
    val before = request.number("beforeSeq")
    assertEquals(50L, request.number("maxMessages"))
    if (before == null) return historyPage(latest, more = true)
    assertEquals(11L, before)
    assertEquals(13L, request.number("throughSeq"))
    return historyPage(archiveTurn(4, "previous") + latest.first(), more = false)
}

private fun historyPage(records: List<JsonValue>, more: Boolean) =
    obj("cursor" to 13, "records" to records, "hasMore" to more, "activeTurnId" to null)

private fun archiveTurn(seq: Long, id: String) = listOf(
    archiveEvent(seq, "turn/start", obj("turnId" to id)),
    historyMessage(seq + 1, id, "user", "user"),
    historyMessage(seq + 2, id, "assistant", "answer"),
    archiveEvent(seq + 3, "turn/end", obj("turnId" to id, "reason" to obj("kind" to "completed"))),
)

private fun historyMessage(seq: Long, turnId: String, role: String, suffix: String) = archiveEvent(seq, "$role/message", obj(
    "id" to "$turnId-$suffix", "turnId" to turnId, "role" to role,
    "source" to obj("kind" to if (role == "user") "user" else "model"),
    "content" to listOf(obj("type" to "text", "text" to suffix)),
))

private fun archiveEvent(seq: Long, type: String, data: JsonValue) =
    obj("type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to seq, "data" to data))
