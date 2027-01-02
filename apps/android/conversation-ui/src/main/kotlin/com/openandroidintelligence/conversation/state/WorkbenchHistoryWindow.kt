package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.Job

/** 工作台首屏和向上续读的状态。 */
data class WorkbenchHistoryWindowState(
    val canLoadOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    val samePageTurnStartId: String? = null,
    val prependVersion: Long = 0L,
    val olderFailureId: Long? = null,
)

/** 请求号只用于缩小候选范围。先核对会话、发送方和归档证据，再要求唯一匹配。 */
private class HistoryRequests(rows: Collection<TimelineMessage>) {
    private val candidates = rows.filter { it.clientMessageId != null && !it.conflictsWithRequest(it.clientMessageId) }
        .groupBy { it.clientMessageId }

    // 同一轮的多段回复可以一起显示，跨轮同号时不能凭一个旧占位展开多轮。
    fun placeholderReplacements(archive: List<TimelineMessage>): Set<String> = archive.asSequence()
        .filter { it.historySequence != null && replacesPlaceholder(it) }
        .groupBy { Triple(it.conversationId, it.sender, it.clientMessageId) }
        .values.filter { rows ->
            val turn = rows.first().generationId
            rows.size == 1 || !turn.isNullOrBlank() && rows.all { it.generationId == turn }
        }.flatten().mapTo(hashSetOf()) { it.id }

    private fun replacesPlaceholder(row: TimelineMessage): Boolean {
        if (row.conflictsWithRequest(row.clientMessageId)) return false
        val old = candidates[row.clientMessageId]?.singleOrNull {
            it.conversationId == row.conversationId && it.sender == row.sender && it.canRetainPosition()
        }
        return old?.localPlaceholder == true
    }

    fun containsSubmission(atom: LocalSendAtom) =
        candidates[atom.clientMessageId]?.singleOrNull(atom::matchesTimelineIdentity) != null
}

/** 历史重读会把临时消息换成归档编号。只沿用同一会话、同一发送身份已经展示的轮次。 */
private fun TimelinePage.retainVisibleTurnIds(current: Map<String, TimelineMessage>): Set<String> {
    if (recentTurnStartId == null || current.isEmpty()) return current.keys
    val eligible = messages.filter { it.canRetainPosition() }
    val replacements = HistoryRequests(current.values).placeholderReplacements(eligible)
    val anchors = eligible.filter { row -> row.id in replacements || row.retainsVisiblePosition(current[row.id]) }
    // 轮次编号只在各自会话内有效。没有轮次时只保留已核对的消息本身。
    val turns = anchors.filterNot { it.generationId.isNullOrBlank() }.mapTo(hashSetOf()) { it.conversationId to it.generationId }
    return current.keys + eligible.filter { (it.conversationId to it.generationId) in turns }.map { it.id } + anchors.map { it.id }
}

private fun TimelineMessage.canRetainPosition() = conversationId != null && !isDeleted && !hasUnverifiedBody && !hasHiddenBodyBlocks

private fun TimelineMessage.retainsVisiblePosition(previous: TimelineMessage?): Boolean =
    historySequence != null && previous != null && previous.canRetainPosition() &&
        previous.conversationId == conversationId && previous.sender == sender

/** 未展开的同页消息保持原始形态，直到界面确实需要投影它们。 */
internal class WorkbenchHistoryWindow {
    var initialized = false
        private set
    var isWindowed = false
        private set
    private var deferred: HistoryBatch? = null
    private var recentIds: Set<String> = emptySet()
    private var olderSendMessageIds: Set<String> = emptySet()
    private val visibleExecutionSteps = mutableMapOf<Pair<String, String>, MutableSet<String>>()
    private var nextCursor: String? = null
    private var advanced = false
    private var reachedStart = false
    // 单轮首屏也会带最近轮次标记。只有读到起点且没有折叠行，才可用空历史作发送边界。
    val showsCompleteHistory: Boolean get() = initialized && reachedStart && deferred == null && nextCursor == null

    private val offlineCursors = hashSetOf<String>()
    private val onlineCursors = hashSetOf<String>()
    private var prependVersion = 0L
    private var requestVersion = 0L
    private var request: OlderHistoryRead? = null
    private var job: Job? = null
    private var failureId: Long? = null

    /** 已归入折叠历史的发送只在展开所属轮次时显示，完整发送记录仍供回执和失败恢复使用。 */
    fun defersSubmission(atom: LocalSendAtom, visible: Map<String, TimelineMessage>): Boolean {
        if (atom.submissionState != LocalSubmissionState.ACCEPTED || atom.messageId in visible) return false
        return atom.messageId in olderSendMessageIds || deferred?.containsSubmission(atom) == true
    }

    fun uiState(visible: Boolean): WorkbenchHistoryWindowState = if (!visible) WorkbenchHistoryWindowState() else
        WorkbenchHistoryWindowState(
            canLoadOlder = deferred != null || nextCursor != null,
            loadingOlder = request != null,
            samePageTurnStartId = deferred?.page?.earlierTurnStartIds?.lastOrNull(),
            prependVersion = prependVersion,
            olderFailureId = failureId,
        )

    fun selectRecent(
        page: TimelinePage, current: Map<String, TimelineMessage>, diffVersion: Long, online: Boolean,
        progress: ConversationReadingProgress? = null,
    ): TimelinePage {
        val visibleIds = page.retainVisibleTurnIds(current)
        val start = page.recentStartAfterReading(progress)
        val hidden = page.messages.take(start).filterNot { it.isDeleted || it.id in visibleIds }
        val hiddenIds = hidden.mapTo(hashSetOf()) { it.id }
        val visible = page.messages.filterNot { it.id in hiddenIds }
        if (online || !initialized) installBoundary(page, hidden, diffVersion, online)
        return page.withHistoryRows(visible, hidden)
    }

    private fun installBoundary(page: TimelinePage, hidden: List<TimelineMessage>, diffVersion: Long, online: Boolean) {
        initialized = true
        isWindowed = page.recentTurnStartId != null || page.nextCursor != null || !page.hasCompleteHistory
        // 相交的首屏刷新保留用户已经向上推进的边界。没有交集时回到新首页的游标，由仓储续读中间缺口。
        val reuseDepth = advanced && page.messages.any { it.id in recentIds }
        if (!reuseDepth) {
            advanced = false
            clearConsumedCursors()
        }
        // 缓存读尽仍可恢复在线续读。联网后的镜像游标可以通往远端，不沿用离线去重记录。
        if (!reuseDepth || online && nextCursor == null && !reachedStart) {
            nextCursor = page.nextCursor?.takeUnless { it in consumedCursors(online) }
            reachedStart = page.reachesHistoryStart()
        }
        val previous = deferred?.takeIf { reuseDepth }
        deferred = deferredHistory(page, hidden, previous, diffVersion)
        recentIds = page.messages.mapTo(hashSetOf()) { it.id }
        olderSendMessageIds = page.olderSendMessageIds
    }

    fun beginOlder(online: Boolean): OlderHistoryRead? {
        if (request != null || deferred == null && nextCursor == null) return null
        val slice = deferred?.let { batch ->
            batch.page.earlierTurnStartIds.lastOrNull()?.let { splitDeferred(batch, it) } ?: DeferredHistorySlice(batch, null)
        }
        val read = OlderHistoryRead(++requestVersion, slice, nextCursor.takeIf { slice == null }, online)
        request = read
        failureId = null
        return read
    }

    fun owns(read: OlderHistoryRead): Boolean = request === read

    fun track(read: OlderHistoryRead, pendingJob: Job) {
        if (owns(read)) job = pendingJob
    }

    fun verifyNext(read: OlderHistoryRead, page: TimelinePage) {
        val next = page.nextCursor ?: return
        check(next != read.cursor && next !in consumedCursors(read.online)) { "TIMELINE_CURSOR_CYCLE" }
    }

    fun finishOlder(read: OlderHistoryRead, page: TimelinePage) {
        if (read.slice != null) deferred = read.slice.remaining
        else {
            read.cursor?.let(consumedCursors(read.online)::add)
            nextCursor = page.nextCursor
            reachedStart = page.reachesHistoryStart()
            advanced = true
        }
        prependVersion++
        request = null
    }

    fun abandonOlder(read: OlderHistoryRead): Boolean {
        if (!owns(read)) return false
        request = null
        return true
    }

    fun failOlder(read: OlderHistoryRead) {
        request = null
        failureId = read.id
    }

    fun dismissFailure(id: Long): Boolean {
        if (failureId != id) return false
        failureId = null
        return true
    }

    fun cancelOlder() {
        job?.cancel()
        job = null
        request = null
    }

    fun invalidateBoundary() {
        cancelOlder()
        initialized = false
        deferred = null
        recentIds = emptySet()
        olderSendMessageIds = emptySet()
        nextCursor = null
        advanced = false
        reachedStart = false
        clearConsumedCursors()
    }

    private fun consumedCursors(online: Boolean) = if (online) onlineCursors else offlineCursors

    private fun clearConsumedCursors() {
        offlineCursors.clear()
        onlineCursors.clear()
    }

    fun reset() {
        invalidateBoundary()
        visibleExecutionSteps.clear()
        isWindowed = false
        prependVersion = 0L
        failureId = null
    }

    /** 只记录已展开的页实际返回的调用。实时订阅不会赋予历史展示资格。 */
    fun includeExecutionSteps(event: VerifiedConversationEvent.ExecutionStepsUpdated) {
        val identity = event.conversationId.value to event.generationId
        val known = visibleExecutionSteps.getOrPut(identity) { hashSetOf() }
        event.steps.mapTo(known) { workbenchCanonicalStepId(it.stepId) }
    }

    fun moveExecutionSteps(from: Pair<String, String>, to: Pair<String, String>, stepIds: Set<String>) {
        val known = visibleExecutionSteps[from] ?: return
        val moved = stepIds.filter(known::remove)
        if (moved.isEmpty()) return
        visibleExecutionSteps.getOrPut(to) { hashSetOf() }.addAll(moved)
        if (known.isEmpty()) visibleExecutionSteps.remove(from)
    }

    fun executionStepsInWindow(identity: Pair<String, String>, steps: List<NativeExecutionStep>): List<NativeExecutionStep> {
        val known = visibleExecutionSteps[identity] ?: return emptyList()
        return steps.filter { workbenchCanonicalStepId(it.stepId) in known }
    }

    fun takeSamePageTurn(startId: String): HistoryBatch? {
        if (request != null) return null
        val batch = deferred ?: return null
        if (batch.page.earlierTurnStartIds.lastOrNull() != startId) return null
        val slice = splitDeferred(batch, startId) ?: return null
        deferred = slice.remaining
        return slice.visible
    }
}

/** 上次阅读之后的完整新轮只取自本次已加载的页，不额外请求旧页。 */
private fun TimelinePage.recentStartAfterReading(progress: ConversationReadingProgress?): Int {
    val recent = messages.indexOfFirst { it.id == recentTurnStartId }.coerceAtLeast(0)
    if (progress == null || recent == 0) return recent
    val last = progress.marks.lastOrNull()
    if (last == null && !progress.openedWithoutReply) return recent
    val seen = seenReply(last)
    unfinishedTurnStart(last, seen, recent)?.let { return it }
    val firstUnseen = firstUnseenIndex(last, seen)
    if (firstUnseen !in 0 until recent) return recent
    val starts = earlierTurnStartIds.toSet()
    return (firstUnseen until recent).firstOrNull { messages[it].id in starts } ?: recent
}

private fun TimelinePage.firstUnseenIndex(last: ReplyReadingMark?, seen: Int): Int = when {
    seen >= 0 -> seen + 1
    last == null -> 0
    last.historySequence != null -> messages.indexOfFirst { (it.historySequence ?: -1) > last.historySequence }
    last.orderSequence != null -> messages.indexOfFirst { (it.orderSequence ?: -1) > last.orderSequence }
    else -> -1
}

private fun TimelinePage.seenReply(mark: ReplyReadingMark?): Int = messages.indexOfLast { it.id == mark?.key }

// 上次离开的位置可能在旧轮正文中途，这一轮也要留在当前窗口。
private fun TimelinePage.unfinishedTurnStart(last: ReplyReadingMark?, seen: Int, recent: Int): Int? {
    if (last == null || seen !in 0 until recent || last.offset >= messageTextOf(messages[seen]).length) return null
    return (seen downTo 0).firstOrNull { messages[it].id in earlierTurnStartIds } ?: seen
}

private fun splitDeferred(batch: HistoryBatch, startId: String): DeferredHistorySlice? {
    val index = batch.page.messages.indexOfFirst { it.id == startId }
    if (index < 0) return null
    val earlier = batch.page.messages.take(index)
    val turn = batch.page.messages.drop(index)
    val remaining = deferredHistory(batch.page, earlier, null, batch.diffVersion)
    return DeferredHistorySlice(HistoryBatch(batch.page.withHistoryRows(turn, earlier), batch.diffVersion), remaining)
}

internal data class HistoryBatch(val page: TimelinePage, val diffVersion: Long) {
    // 仅在折叠页需要核对本机回执时建立索引，流式更新不再逐条扫描整页。
    private val messages by lazy { page.messages.associateBy { it.id } }
    private val requests by lazy { HistoryRequests(page.messages) }

    fun containsSubmission(atom: LocalSendAtom): Boolean {
        val exact = messages[atom.messageId]
        return exact?.let(atom::matchesTimelineIdentity) == true || requests.containsSubmission(atom)
    }
}

internal data class DeferredHistorySlice(val visible: HistoryBatch, val remaining: HistoryBatch?)

internal data class OlderHistoryRead(val id: Long, val slice: DeferredHistorySlice?, val cursor: String?, val online: Boolean)

private fun TimelinePage.reachesHistoryStart() = nextCursor == null && hasCompleteHistory

private fun deferredHistory(
    page: TimelinePage,
    hidden: List<TimelineMessage>,
    previous: HistoryBatch?,
    diffVersion: Long,
): HistoryBatch? {
    val pageIds = page.messages.mapTo(hashSetOf()) { it.id }
    val preserved = previous?.page?.messages.orEmpty().filterNot { it.id in pageIds || it.id in page.deletedMessageIds }
    val messages = preserved + hidden
    if (messages.isEmpty()) return null
    val starts = hidden.mapTo(hashSetOf()) { it.id }
    val generations = messages.mapNotNullTo(hashSetOf()) { it.generationId }
    val diffs = previous?.page?.turnFileChanges.orEmpty() + page.turnFileChanges
    val events = previous?.page?.executionEvents.orEmpty() + page.executionEvents
    val anchors = HistoryExecutionAnchors(messages)
    val history = TimelinePage(messages, null, turnFileChanges = diffs.filterKeys { it in generations },
        executionEvents = events.filter(anchors::matches).distinctBy { it.eventId },
        earlierTurnStartIds = page.earlierTurnStartIds.filter { it in starts })
    return HistoryBatch(history, minOf(diffVersion, previous?.diffVersion ?: diffVersion))
}

private fun TimelinePage.withHistoryRows(visible: List<TimelineMessage>, hidden: List<TimelineMessage>): TimelinePage {
    if (hidden.isEmpty()) return copy(messages = visible)
    val hiddenGenerations = hidden.mapNotNullTo(hashSetOf()) { it.generationId }
    val visibleGenerations = visible.mapNotNullTo(hashSetOf()) { it.generationId }
    val hiddenAnchors = HistoryExecutionAnchors(hidden)
    val visibleAnchors = HistoryExecutionAnchors(visible)
    return copy(messages = visible,
        executionEvents = executionEvents.filter { !hiddenAnchors.matches(it) || visibleAnchors.explicitlyMatches(it) },
        turnFileChanges = turnFileChanges.filterKeys { it !in hiddenGenerations || it in visibleGenerations })
}

/** 没有轮次编号时也可通过提示、来源消息和已嵌入的工具定位历史。 */
private class HistoryExecutionAnchors(rows: List<TimelineMessage>) {
    private val generations = rows.mapNotNullTo(hashSetOf()) { it.generationId }
    private val clientIds = rows.mapNotNullTo(hashSetOf()) { it.clientMessageId?.value }
    private val messageIds = rows.mapTo(hashSetOf()) { it.id }
    private val embeddedStepIds = rows.flatMapTo(hashSetOf()) { row ->
        row.executionSteps.map { workbenchCanonicalStepId(it.stepId) } +
            row.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { workbenchCanonicalStepId(it.stepId) }
    }

    fun matches(event: VerifiedConversationEvent.ExecutionStepsUpdated): Boolean =
        explicitlyMatches(event) || event.steps.any { workbenchCanonicalStepId(it.stepId) in embeddedStepIds }

    fun explicitlyMatches(event: VerifiedConversationEvent.ExecutionStepsUpdated): Boolean =
        event.generationId in generations || event.clientMessageId in clientIds || event.userMessageId in messageIds ||
            event.steps.any { it.sourceMessageId in messageIds }
}


internal data class CachedTimeline(
    val messages: List<TimelineMessage>,
    val revisions: Map<String, Long>,
    val statusRevisions: Map<String, Long>,
    val statusesById: Map<String, MessageStatusReceipt>,
    val statusesByClient: Map<String, MessageStatusReceipt>,
    val hydrated: Boolean,
    val arrivalOrders: Map<String, Long> = emptyMap(),
) {
    val weight: Long get() = 256L + messages.sumOf { row ->
        256L + row.executionSteps.sumOf { step -> step.arguments.length * 2L + (step.output?.length ?: 0) * 2L + 128L } + row.parts.sumOf { part -> when (part) {
            is MessagePart.Text -> part.value.length * 2L
            is MessagePart.Command -> part.rawText.length * 2L
            is MessagePart.Attachment -> 256L
        } }
    }
}

internal data class RecentHistoryRead(
    val epoch: Long, val diffVersion: Long, val generationRevision: Long, val firstOpen: Boolean,
)

internal data class OlderHistoryTarget(val threadId: String, val epoch: Long, val scope: ConversationScope)
