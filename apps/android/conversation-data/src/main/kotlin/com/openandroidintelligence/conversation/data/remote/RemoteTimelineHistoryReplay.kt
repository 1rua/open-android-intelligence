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

/** 同会话的镜像证据，正文候选由调用方核验身份和可见性。 */
data class CodexArchiveEvidence(
    val retractions: Map<String, Long> = emptyMap(),
    val visibleRows: Map<String, TimelineMessage> = emptyMap(),
)

/** 在仓储的会话锁和投影锁内回放历史，并读取同一时点的可见消息和轮次补丁。 */
internal fun RemoteTimelineProjection.replayTimelinePage(
    history: RemoteHistoryPage,
    mediaRead: Long?,
    firstPage: Boolean,
    inferTrailingActiveTurnAlias: Boolean,
    archiveEvidence: CodexArchiveEvidence? = null,
): ReplayedRemoteTimeline {
    val acceptedPageIds = linkedSetOf<String>()
    val retractions = linkedMapOf<String, Long>()
    history.records.forEachIndexed { index, record ->
        val id = history.codexArchiveFallbackMessageId(index)
        if (id != null && replayCodexArchiveFallback(id, record, mediaRead, archiveEvidence, retractions)) {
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

private fun RemoteTimelineProjection.replayCodexArchiveFallback(
    id: String,
    record: JsonValue,
    mediaRead: Long?,
    evidence: CodexArchiveEvidence?,
    retractions: MutableMap<String, Long>,
): Boolean {
    val previous = verifiedCodexArchiveBaseline(id, evidence?.visibleRows?.get(id))
    val revision = codexArchiveRetraction(id, evidence, retractions)
    if (revision >= 0L) {
        // 只用已验证正文的原版本比较撤回，避免附件补齐抬高可见性版本。
        retractions[id] = revision
        if (revision >= (previous?.bodyVisibilityRevision ?: 0L)) return true
    }
    // 明确隐藏正文时沿用普通历史的逐块过滤，不沿用此前的已验证正文。
    if (previous == null || record.hasHiddenCodexArchiveBody()) return false
    rows[id] = mergeCodexArchiveAttachments(previous, record, mediaRead)
    return true
}

private fun RemoteTimelineProjection.verifiedCodexArchiveBaseline(id: String, cached: TimelineMessage?): TimelineMessage? =
    rows[id]?.takeIf {
        hasLiveTimelineRow(id) || (cached != null && it.bodyVisibilityRevision >= cached.bodyVisibilityRevision)
    } ?: cached

private fun RemoteTimelineProjection.codexArchiveRetraction(
    id: String,
    evidence: CodexArchiveEvidence?,
    recorded: Map<String, Long>,
): Long = maxOf(hiddenCodexItems.retraction(id) ?: -1L, evidence?.retractions?.get(id) ?: -1L, recorded[id] ?: -1L)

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
