package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/** 工作区成员和归档清单都使用原生会话标识。 */
internal fun JsonValue.sessionIds(field: String): Set<String> = requiredArray(field).mapTo(hashSetOf()) {
    it.stringValue() ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
}

/** 保留当前工作区的根会话。旧宿主仅在会话摘要中提供归档状态。 */
internal fun List<JsonValue>.workspaceSessions(allowed: Set<String>, archived: Set<String>?): List<RemoteSessionRow> =
    filter { it.text("sessionId") in allowed && it.text("parentSessionId") == null && it.text("origin") != "subagent" }
        .map { row ->
            val id = row.requiredText("sessionId")
            RemoteSessionRow(
                id, ContextInjectionFilter.sanitizeTitleText(row.text("title")),
                millis(row, "createdAt"), millis(row, "updatedAt"),
                archived?.contains(id) ?: (row.flag("archived") == true),
            )
        }

internal fun sessionHistoryPage(result: JsonValue): RemoteHistoryPage {
    val records = result.requiredArray("records")
    val cursor = result.number("cursor") ?: throw RemoteSessionException("REMOTE_INVALID_HISTORY")
    val before = records.mapNotNull { it.at("event")?.number("seq") }.minOrNull()
    val next = if (result.flag("hasMore") == true) {
        if (before == null || before <= 0) throw RemoteSessionException("REMOTE_INVALID_HISTORY_CURSOR")
        Json.canonical(obj("throughSeq" to cursor, "beforeSeq" to before))
    } else null
    val activeTurnId = result.text("activeTurnId")?.takeIf { it.isNotBlank() }
    return RemoteHistoryPage(records, next, cursor, activeTurnId, activityKnown = true)
}
