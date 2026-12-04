package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue

internal data class ReplayedRemoteTimeline(val page: TimelinePage, val messages: List<TimelineMessage>)

/** 在仓储的会话锁和投影锁内回放历史，并读取同一时点的可见消息和轮次补丁。 */
internal fun RemoteTimelineProjection.replayTimelinePage(
    history: RemoteHistoryPage,
    mediaRead: Long?,
    firstPage: Boolean,
    inferTrailingActiveTurnAlias: Boolean,
): ReplayedRemoteTimeline {
    val acceptedPageIds = linkedSetOf<String>()
    val retractions = linkedMapOf<String, Long>()
    for (record in history.records) {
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
