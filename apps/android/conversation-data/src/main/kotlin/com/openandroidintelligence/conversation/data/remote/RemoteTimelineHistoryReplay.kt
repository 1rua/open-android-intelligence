package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.TimelineTombstoned
import com.openandroidintelligence.gateway.schema.JsonValue

/** 历史快照对账视图：显式区分“远端已证明空闲”与“分页响应缺失活跃轮次元数据”。 */
data class RemoteReconciliationSnapshot(
    val activeGenerationId: String?,
    val activityKnown: Boolean,
    val messages: List<TimelineMessage>,
)

internal data class ReplayedRemoteTimeline(val page: TimelinePage, val messages: List<TimelineMessage>)

/** 在仓储的会话锁和投影锁内回放历史，并读取同一时点的可见消息和轮次补丁。 */
internal fun RemoteTimelineProjection.replayTimelinePage(
    history: RemoteHistoryPage,
    mediaRead: Long?,
    firstPage: Boolean,
    inferTrailingActiveTurnAlias: Boolean,
    persistedRetractions: Map<String, Long> = emptyMap(),
): ReplayedRemoteTimeline {
    val acceptedPageIds = linkedSetOf<String>()
    val retractions = linkedMapOf<String, Long>()
    history.records.forEachIndexed { index, record ->
        val id = history.codexArchiveFallbackMessageId(index)
        // 旧归档只能补历史缺口，不能覆盖同 ID 的实时正文或撤回。
        if (id != null && (keepCodexRetraction(id, persistedRetractions, retractions) || hasLiveTimelineRow(id))) {
            return@forEachIndexed
        }
        accept(record, history = true, historyRead = mediaRead, historyOrigin = history.origin, projectQuickControl = firstPage)
            .forEach { event -> recordPageVisibility(event, acceptedPageIds, retractions) }
    }
    finishHistoricalReplay(
        historyRead = mediaRead,
        activeGenerationId = history.activeGenerationId ?: inferredActiveTurn(history),
        inferTrailingActiveTurnAlias = inferTrailingActiveTurnAlias,
        latestTurnNumber = history.latestTurnNumber.takeIf { history.activityKnown && firstPage },
    ).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().forEach { acceptedPageIds += it.message.id }

    val pageIds = acceptedPageIds + history.records.flatMap { durableMessageIds(it) }
    retractions.entries.removeAll { (id, revision) -> rows[id]?.let { it.bodyVisibilityRevision > revision } == true }
    val visibleRows = rows.values.filterNot { it.id in retractions }
    return ReplayedRemoteTimeline(
        TimelinePage(visibleRows.filter { it.id in pageIds }, history.nextCursor, history.revision,
            projectionRetractions = retractions, turnFileChanges = authoritativeTurnFileChanges()),
        visibleRows,
    )
}

private fun RemoteTimelineProjection.keepCodexRetraction(
    id: String,
    persisted: Map<String, Long>,
    retractions: MutableMap<String, Long>,
): Boolean {
    val revision = maxOf(hiddenCodexItems.retraction(id) ?: -1L, persisted[id] ?: -1L)
    if (revision < 0L) return false
    // 沿用原始撤回版本，最后统一和该页可见正文的版本比较。
    retractions[id] = maxOf(retractions[id] ?: -1L, revision)
    return true
}

/** 原生条目过滤沿用已有身份，已发出的实时显式撤回可供历史分页复用。 */
internal class CodexHiddenItems {
    private val hidden = mutableMapOf<String, Long?>()

    operator fun contains(id: String?): Boolean = id != null && hidden.containsKey(id)

    operator fun plusAssign(id: String) {
        hidden.putIfAbsent(id, null)
    }

    fun retraction(id: String): Long? = hidden[id]

    fun remember(id: String, live: Boolean, events: List<VerifiedConversationEvent>): List<VerifiedConversationEvent> {
        this += id
        if (live) (events.singleOrNull() as? TimelineTombstoned)?.let { hidden[id] = it.revision }
        return events
    }
}

private fun RemoteTimelineProjection.inferredActiveTurn(history: RemoteHistoryPage): String? =
    generationId?.takeIf { !history.activityKnown && generationState in setOf(GenerationState.QUEUED, GenerationState.RUNNING) }

private fun recordPageVisibility(
    event: VerifiedConversationEvent,
    pageIds: MutableSet<String>,
    retractions: MutableMap<String, Long>,
) {
    when (event) {
        is VerifiedConversationEvent.TimelineUpsert -> pageIds += event.message.id
        is VerifiedConversationEvent.TimelineTombstoned -> if (event.projectionOnly) {
            retractions[event.messageId] = event.revision
        }
        else -> Unit
    }
}

private fun RemoteTimelineProjection.durableMessageIds(record: JsonValue): List<String> {
    val event = record.at("event") ?: record
    val data = event.at("data") ?: return emptyList()
    val type = event.text("type")
    if (type != "tool/call" && type != "tool/result") {
        return listOfNotNull((data.at("message") ?: data).nonBlankText("id"))
    }
    val turn = data.nonBlankText("turnId") ?: data.number("turn")?.toString()
    return extractToolCallIdsForDurableEvent(type, data).mapNotNull { callId -> ownerMessageIdForTool(callId, turn) }
}
