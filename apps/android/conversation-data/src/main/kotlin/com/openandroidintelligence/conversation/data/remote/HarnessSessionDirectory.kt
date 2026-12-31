package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue

/** 工作区成员和归档清单都使用原生会话标识。 */
internal fun JsonValue.sessionIds(field: String): Set<String> = requiredArray(field).mapTo(hashSetOf()) {
    it.stringValue() ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
}

/** 归档登记和工作区成员必须来自同一次基线，会话摘要可能只有标题。 */
internal class HarnessWorkspaceDirectory(val workspaces: List<RemoteWorkspace>, val archived: Set<String>?) {
    fun members(workspace: RemoteWorkspace): Set<String> =
        workspaces.firstOrNull { it.endpoint.key == workspace.endpoint.key }?.sessionIds
            ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")

    fun sessionRowsById(rows: List<JsonValue>): Map<String, RemoteSessionRow> {
        val allowed = workspaces.flatMapTo(hashSetOf()) { it.sessionIds.orEmpty() }
        return rows.workspaceSessions(allowed, archived).associateBy(RemoteSessionRow::id)
    }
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

/** 归档与活动目录各有宿主行数上限。旧宿主只接受不带筛选的请求。 */
internal suspend fun RemoteCarrierWire.readHarnessSessionDirectory(supportsArchive: Boolean): List<JsonValue> {
    if (!supportsArchive) return readHarnessSessionList()
    val active = readHarnessSessionList("active")
    val archived = readHarnessSessionList("archived")
    return (active + archived).distinctBy { it.text("sessionId") }
}

private suspend fun RemoteCarrierWire.readHarnessSessionList(archivedFilter: String? = null): List<JsonValue> {
    val fields = listOf("endpoint" to "session/list", "payload" to obj("args" to obj("_request" to obj()))) +
        listOfNotNull(archivedFilter?.let { "archivedFilter" to it })
    return call(obj(*fields.toTypedArray())).unwrapResult().unwrapResult().requiredArray("items")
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
