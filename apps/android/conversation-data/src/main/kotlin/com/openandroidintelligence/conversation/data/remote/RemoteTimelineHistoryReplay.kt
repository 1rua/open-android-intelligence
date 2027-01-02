package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.inTimelineOrder
import com.openandroidintelligence.conversation.ports.PageRequest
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

internal data class ReplayedRemoteTimeline(
    val page: TimelinePage, val messages: List<TimelineMessage>, val recovered: RecoveredGeneration? = null,
    val harnessQuestionTurn: String? = null,
    val replyReplacements: List<VerifiedConversationEvent> = emptyList(),
) {
    fun eventsForPublication(): List<VerifiedConversationEvent> =
        replyReplacements + recovered?.takeIf { it.outsideRecentWindow }?.events.orEmpty()
}

internal data class FinishedHistoricalReplay(
    val events: List<VerifiedConversationEvent>, val ended: RemoteFollowTurnEnd?, val codexActive: String?,
)

internal data class NumberedTurnEnd(
    val number: Long, val state: GenerationState, val occurredAt: Long, val failure: ConversationFailure?,
)

internal fun isNumericTurnId(turnId: String?): Boolean =
    !turnId.isNullOrEmpty() && turnId.all(Char::isDigit)

internal data class HistoricalTurnTail(
    val openTurn: String?, val openCodexTurn: Boolean, val codexEnd: NumberedTurnEnd?, val previousCodexEnd: NumberedTurnEnd?,
) {
    fun matchingEnd(reportedActive: String?, verifiedReplacement: Boolean, matches: (String) -> Boolean): NumberedTurnEnd? = when {
        reportedActive == null -> codexEnd?.takeIf { matches(it.number.toString()) }
        verifiedReplacement -> previousCodexEnd
        else -> null
    }
}

/** 单页分别保留数字尾部和读取时已映射的活动轮终态。 */
internal class HistoricalNumberedTurnEnds {
    private var last: NumberedTurnEnd? = null
    private var mappedActive: NumberedTurnEnd? = null

    fun record(end: NumberedTurnEnd, mappedTurnId: String?, generationId: String?) {
        last = end
        if (mappedTurnId != null && mappedTurnId == generationId) mappedActive = end
    }

    fun finish(open: String?, latest: Long?, verifiedNumber: Long?, inferTrailingAlias: Boolean): HistoricalTurnTail {
        val openNumber = latest?.takeUnless { it == last?.number }
        val openTurn = open ?: openNumber?.toString().takeUnless { inferTrailingAlias }
        val openCodexTurn = verifiedNumber != null && openNumber == verifiedNumber && openTurn == verifiedNumber.toString()
        val previous = verifiedNumber?.let { number -> mappedActive?.takeIf { it.number < number } }
        val tail = HistoricalTurnTail(openTurn, openCodexTurn, last?.takeIf { it.number == verifiedNumber }, previous)
        last = null
        mappedActive = null
        return tail
    }
}

internal data class RecoveredGeneration(
    val generationId: String, val ended: RemoteFollowTurnEnd?, val events: List<VerifiedConversationEvent>,
    val outsideRecentWindow: Boolean = false,
)

internal fun historyNotifiesSnapshot(enabled: Boolean, page: PageRequest, backend: String): Boolean =
    enabled && page.cursor == null && backend in setOf("harness", "codex")

internal fun RemoteHistoryPage.publishReconciledSnapshot(
    enabled: Boolean, hasPending: () -> Boolean, target: RemoteTimelineProjection, publish: () -> Unit,
) {
    if (!enabled || hasPending()) return
    val state = synchronized(target) { target.generationState }
    val authoritative = (revision != null && activityKnown) || activeGenerationId != null
    if (authoritative || state !in setOf(GenerationState.QUEUED, GenerationState.RUNNING)) publish()
}

/** 同会话的镜像证据，正文候选由调用方核验身份和可见性。 */
data class CodexArchiveEvidence(
    val retractions: Map<String, Long> = emptyMap(),
    val visibleRows: Map<String, TimelineMessage> = emptyMap(),
    val unavailableRows: Set<String> = emptySet(),
    /** 后续证据只恢复已核验的内容，旧归档中无独立来源的块仍受历史撤回保护。 */
    val previouslyRetractedIds: Set<String> = emptySet(),
)

/** 在仓储的会话锁和投影锁内回放历史，并读取同一时点的可见消息和轮次补丁。 */
internal fun RemoteTimelineProjection.replayTimelinePage(
    history: RemoteHistoryPage,
    mediaRead: Long?,
    requestCursor: String?,
    inferTrailingActiveTurnAlias: Boolean,
    archiveEvidence: CodexArchiveEvidence? = null,
    generationRead: RemoteIdleHistory.Read? = null,
): ReplayedRemoteTimeline {
    val acceptedPageIds = linkedSetOf<String>()
    val retractions = linkedMapOf<String, Long>()
    val firstPage = requestCursor == null
    val archiveCompletion = codexArchivePagination.completion(history, requestCursor)
    verifyArchiveTurns(history, firstPage)
    val croppedReplacements = replayCroppedHarnessArchives(history, mediaRead)
    lateQuestions.beginWindow(requestCursor, history.nextCursor)
    val replacements = replayHistoryRecords(history, mediaRead, firstPage, archiveEvidence, archiveCompletion, acceptedPageIds, retractions)
    lateQuestions.finishWindow(this)
    // 同一次首屏校验约束轮次对账与空闲发布。
    val reconcileActivity = generationRead?.let { applyHistoryActivity(it, history) } == true
    val finished = finishHistoricalReplay(
        historyRead = mediaRead,
        activeGenerationId = history.activeGenerationId ?: inferredActiveTurn(history),
        inferTrailingActiveTurnAlias = inferTrailingActiveTurnAlias,
        latestTurnNumber = history.latestTurnNumber.takeIf { reconcileActivity },
    )
    finished.events.forEach { recordPageVisibility(it, acceptedPageIds, retractions) }
    val recovered = if (reconcileActivity) recoverReplayedGeneration(history, mediaRead, finished) else null
    recovered?.pageEvents().orEmpty().forEach { recordPageVisibility(it, acceptedPageIds, retractions) }

    val pageIds = acceptedPageIds + history.records.flatMap { durableMessageIds(it) }
    harnessReplyAttempts.observeCursor(history.revision)
    retractions.putAll(harnessReplyAttempts.retractionsFor(pageIds))
    val matchedEchoes = matchCodexUserEcho()
    if (history.origin == RemoteHistoryOrigin.ACP_SESSION_HISTORY) {
        retractions.putAll(acpHistoryRetractions(pageIds, idle = history.windowActivity == false, recent = firstPage,
            complete = history.hasCompleteAcpWindow(firstPage)))
    }
    val visibleRows = visibleHistoryRows(retractions)
    return ReplayedRemoteTimeline(
        TimelinePage(visibleRows.filter { it.id in pageIds }, history.nextCursor, history.revision,
            projectionRetractions = retractions, turnFileChanges = authoritativeTurnFileChanges(),
            hasCompleteHistory = history.windowStartReached ?: true, hasRecentHistory = true,
            recentTurnStartId = history.windowRecentTurnStartId?.takeIf(pageIds::contains),
            earlierTurnStartIds = history.windowEarlierTurnStartIds.filter(pageIds::contains)),
        visibleRows,
        recovered,
        history.explicitActiveGenerationId?.takeIf { reconcileActivity && acceptsQuestionTurn(it) },
        (croppedReplacements + replacements).mapNotNull { it.currentHarnessArchive(rows) } + matchedEchoes,
    )
}

private fun RemoteHistoryPage.hasCompleteAcpWindow(firstPage: Boolean): Boolean =
    firstPage && nextCursor == null && windowStartReached != false

private fun RecoveredGeneration.pageEvents(): List<VerifiedConversationEvent> =
    events.takeUnless { outsideRecentWindow }.orEmpty()

/** 只回放已有归档回执指向的窗口外正文。替换事件单独发布，首屏仍保留原有边界。 */
private fun RemoteTimelineProjection.replayCroppedHarnessArchives(
    history: RemoteHistoryPage, mediaRead: Long?,
): List<VerifiedConversationEvent.TimelineUpsert> = buildList {
    for (record in history.windowHarnessEvidence) {
        val evidence = record.historyEvent()
        if (evidence.text("type") != "assistant/message") continue
        if (evidence.number("seq")?.let(harnessReplyAttempts::awaitsArchive) != true) continue
        val events = accept(record, history = true, historyRead = mediaRead, historyOrigin = history.origin, projectQuickControl = false)
        addAll(events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().filter { it.projectionRetractions.isNotEmpty() })
    }
}

private fun RemoteTimelineProjection.visibleHistoryRows(retractions: MutableMap<String, Long>): List<TimelineMessage> {
    retractions.entries.removeAll { (id, revision) -> rows[id]?.let { it.bodyVisibilityRevision > revision } == true }
    val waiting = harnessReplyAttempts.waitingArchiveIds()
    return rows.values.filterNot { it.id in retractions || it.id in waiting || hiddenCodexItems.hidesArchiveRow(it) }
        .inTimelineOrder()
}

private fun RemoteTimelineProjection.recoverReplayedGeneration(
    history: RemoteHistoryPage, historyRead: Long?, finished: FinishedHistoricalReplay,
): RecoveredGeneration? {
    // 已收口的旧轮仍需回执，首屏上的新轮独立更新活动投影。
    val activity = reconcileHistoryActivity(history, historyRead, finished.codexActive)
    return finished.ended?.let { RecoveredGeneration(it.generationId, it, emptyList()) } ?: activity
}

private fun RemoteTimelineProjection.replayHistoryRecords(
    history: RemoteHistoryPage, mediaRead: Long?, firstPage: Boolean, archiveEvidence: CodexArchiveEvidence?,
    archiveCompletion: CodexArchiveCompletion?, acceptedPageIds: MutableSet<String>, retractions: MutableMap<String, Long>,
): List<VerifiedConversationEvent.TimelineUpsert> = buildList {
    hiddenCodexItems.rememberArchiveEvidence(archiveEvidence)
    history.records.forEachIndexed { index, record ->
        val id = history.codexArchiveFallbackMessageId(index)
        val replay: (JsonValue) -> List<VerifiedConversationEvent> = { value ->
            accept(value, history = true, historyRead = mediaRead, historyOrigin = history.origin, projectQuickControl = firstPage)
        }
        if (history.origin != RemoteHistoryOrigin.DEFAULT) observeArchivedUserEcho(record, firstPage)
        val events = if (id == null) replay(record) else {
            replayCodexArchiveFallback(
                id, record, history.codexArchiveFallbackRecords[index], mediaRead, archiveEvidence, retractions, archiveCompletion, replay,
            )
        }
        events.forEach { event -> recordPageVisibility(event, acceptedPageIds, retractions) }
        addAll(events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().filter { it.projectionRetractions.isNotEmpty() })
    }
}

private fun RemoteTimelineProjection.acceptsQuestionTurn(id: String): Boolean =
    generationId == id && generationState == GenerationState.RUNNING

/** 首屏的活动身份和结束记录分别使用各后端的身份规则。 */
internal fun RemoteTimelineProjection.reconcileHistoryActivity(
    backend: String, history: RemoteHistoryPage, historyRead: Long?, codexActive: String?,
): RecoveredGeneration? {
    val id = generationId
    if (id == null || terminal(id) != null) {
        if (codexActive != null) confirmGeneration(codexActive)
        else adoptHistoryTurn(history.explicitActiveGenerationId)
        return null
    }
    if (!mayRetireHistoryTurn(id, history.activeGenerationId)) return null
    return when (backend) {
        "harness" -> reconcileHarnessActivity(id, history, historyRead)
        "codex" -> reconcileCodexActivity(id, history, historyRead, codexActive)
        else -> null
    }
}

private fun RemoteTimelineProjection.adoptHistoryTurn(id: String?) {
    if (id != null && terminal(id) == null) confirmGeneration(id)
}

private fun RemoteTimelineProjection.mayRetireHistoryTurn(id: String, reportedActive: String?): Boolean =
    id != reportedActive && !isUnconfirmedGeneration(id) && cancellationGeneration(id) != null

private fun RemoteTimelineProjection.reconcileCodexActivity(
    id: String, history: RemoteHistoryPage, historyRead: Long?, verifiedActive: String?,
): RecoveredGeneration? {
    if (history.activeGenerationId != null && verifiedActive == null) return null
    // 无法关联结束记录时，只撤销活动状态。新轮的数字尾部已独立核对。
    return retireHistoryTurn(id, historyRead).also { verifiedActive?.let(::confirmGeneration) }
}

private fun RemoteTimelineProjection.reconcileHarnessActivity(
    id: String, history: RemoteHistoryPage, historyRead: Long?,
): RecoveredGeneration? {
    val matches: (String) -> Boolean = { resolveGeneration(it) == id }
    val visibleEnd = history.records.harnessTurnEnd(matches)
    val end = visibleEnd ?: history.windowHarnessEvidence.harnessTurnEnd(matches)
    if (!history.canReconcileHarnessTurn(end)) return null
    val recovered = if (end != null) recoverHarnessTurnEnd(id, end, historyRead) else retireHistoryTurn(id, historyRead)
    history.explicitActiveGenerationId?.let(::confirmGeneration)
    // 窗口外终态单独更新已经显示的旧流式行。
    if (end != null && visibleEnd == null) return recovered.copy(outsideRecentWindow = true)
    return recovered
}

private fun RemoteTimelineProjection.replayCodexArchiveFallback(
    id: String,
    record: JsonValue,
    independentlySourced: JsonValue?,
    mediaRead: Long?,
    evidence: CodexArchiveEvidence?,
    retractions: MutableMap<String, Long>,
    archiveCompletion: CodexArchiveCompletion?,
    replay: (JsonValue) -> List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    // 单行镜像无法核验时，回放和对账都不能重新展示该候选。
    if (hiddenCodexItems.isArchiveRowUnavailable(id)) return emptyList()
    val previous = verifiedCodexArchiveBaseline(id, evidence?.visibleRows?.get(id))
    val revision = maxOf(hiddenCodexItems.retraction(id), retractions[id] ?: -1L)
    if (revision >= 0L) {
        // 只用已验证正文的原版本比较撤回，避免附件补齐抬高可见性版本。
        retractions[id] = revision
        if (revision >= (previous?.bodyVisibilityRevision ?: 0L)) {
            return independentlySourced?.let(replay).orEmpty().filterNot { it is TimelineTombstoned && it.projectionOnly }
        }
    }
    val canUseFallback = revision < 0L && id !in evidence?.previouslyRetractedIds.orEmpty()
    val sourceRecord = if (canUseFallback) record else independentlySourced
    return applyCodexArchiveRecord(previous, sourceRecord, mediaRead, archiveCompletion, replay)
}

private fun RemoteTimelineProjection.applyCodexArchiveRecord(
    previous: TimelineMessage?,
    sourceRecord: JsonValue?,
    mediaRead: Long?,
    archiveCompletion: CodexArchiveCompletion?,
    replay: (JsonValue) -> List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    if (sourceRecord == null) {
        if (previous != null) rows[previous.id] = previous
        return emptyList()
    }
    // 明确隐藏正文时沿用普通历史的逐块过滤，不沿用此前的已验证正文。
    if (previous == null || sourceRecord.hasHiddenCodexArchiveBody()) return replay(sourceRecord)
    if (previous.needsArchiveBody(sourceRecord)) {
        return replayCodexArchiveBody(previous) { replay(sourceRecord) }
    }
    val completed = completeCodexArchiveStream(previous, sourceRecord, archiveCompletion)
    val merged = mergeCodexArchiveAttachments(completed ?: previous, sourceRecord, mediaRead)
    rows[previous.id] = archiveTimelineFacts(merged, sourceRecord)
    return emptyList()
}

private fun RemoteTimelineProjection.replayCodexArchiveBody(
    previous: TimelineMessage,
    replay: () -> List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    // 冷启动时先让普通回放读取已核验的镜像基线，沿用时间、发送身份和工具结果。
    val before = rows.getOrPut(previous.id) { previous }
    val events = replay()
    val restored = rows[previous.id] ?: return events
    if (restored !== before) rows[restored.id] = restored.withPriorCodexAttachments(previous)
    return events
}

private fun RemoteTimelineProjection.verifiedCodexArchiveBaseline(id: String, cached: TimelineMessage?): TimelineMessage? =
    rows[id]?.takeIf {
        hasLiveTimelineRow(id) || (cached?.let { row -> it.bodyVisibilityRevision >= row.bodyVisibilityRevision }
            ?: it.lacksVerifiedCodexBody())
    } ?: cached

/** 原生条目过滤沿用已有身份，已发出的实时显式撤回可供历史分页复用。 */
internal class CodexHiddenItems {
    private val hidden = mutableMapOf<String, Long?>()
    private val archiveRetractions = mutableMapOf<String, Long>()
    private val unavailableArchiveRows = mutableSetOf<String>()

    operator fun contains(id: String?): Boolean = id != null && hidden.containsKey(id)

    operator fun plusAssign(id: String) {
        hidden.putIfAbsent(id, null)
    }

    fun retraction(id: String): Long = maxOf(hidden[id] ?: -1L, archiveRetractions[id] ?: -1L)

    /** 已观察到的屏障不随首页滑动消失。重新读到核验过的镜像行才能解除不可读状态。 */
    fun rememberArchiveEvidence(evidence: CodexArchiveEvidence?) {
        if (evidence == null) return
        evidence.retractions.forEach { (id, revision) -> archiveRetractions.merge(id, revision, ::maxOf) }
        unavailableArchiveRows.removeAll(evidence.visibleRows.keys)
        unavailableArchiveRows.addAll(evidence.unavailableRows)
    }

    fun isArchiveRowUnavailable(id: String): Boolean = id in unavailableArchiveRows

    fun hidesArchiveRow(row: TimelineMessage): Boolean =
        isArchiveRowUnavailable(row.id) || retraction(row.id) >= row.bodyVisibilityRevision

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
    if (type == "user/message" || type == "assistant/message") {
        return listOfNotNull((data.at("message") ?: data).nonBlankText("id"))
    }
    // 标题、会话和步骤记录中的 id 不是消息身份，不能将同名旧气泡纳入当前页。
    if (type != "tool/call" && type != "tool/result") return emptyList()
    val turn = data.nonBlankText("turnId") ?: data.number("turn")?.toString()
    return extractToolCallIdsForDurableEvent(type, data).mapNotNull { callId -> ownerMessageIdForTool(callId, turn) }
}
