package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.READING_PROGRESS_MARK_LIMIT
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchUiState
import com.openandroidintelligence.conversation.state.readingPrefixDigest
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.delay
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.timelineLoadResult

/** 只校验已经由正式时间线投影为可见思考的内容，绝不从未过滤的消息猜测范围。 */
internal fun TimelineEntry.readableThoughtText(key: String): String? {
    if (key.substringBeforeLast(":thought:", "") != this.key) return null
    val ordinal = key.substringAfterLast(":thought:").toIntOrNull()?.takeIf { it >= 0 } ?: return null
    return structuredTimelineBlocks(this).filterIsInstance<TimelineBlock.ThoughtBlock>()
        .getOrNull(ordinal)?.visibleThought()?.thought
}

/** 进度只记录已布局的原文边界，禁止拿预取进度代替用户看到的内容。 */
internal class TimelineReadingPlayback(
    initial: ConversationReadingProgress?,
    private val save: (ConversationReadingProgress, Boolean) -> Unit,
) {
    var canRecord: (TimelineEntry) -> Boolean = { true }
    var canRecordThought: (TimelineEntry) -> Boolean = { true }
    private val marks = initial?.marks.orEmpty().associateByTo(linkedMapOf()) { it.key }
    private val thoughts = initial?.thoughtMarks.orEmpty().associateByTo(linkedMapOf()) { it.key }
    private var rows = emptyList<TimelineEntry>()
    private var latestReplyKey: String? = null
    private var openedWithoutReply = initial?.openedWithoutReply == true
    private val visited get() = openedWithoutReply || marks.isNotEmpty()
    private var dirty = false
    private var order = emptyMap<String, Int>()
    private var lastEntry: TimelineEntry? = null
    private var lastOffset = -1
    private var stagedKeys = emptyList<String>()
    private var stagedTail: String? = null
    private var continuation: TimelineEntry? = null
    private var continuationOffset = 0
    val waitingForReply get() = nextTurn == 0 && continuation != null
    val turnDelayMillis get() = if (waitingForReply) {
        ReplyCatchUp.ResumeMillis + 115
    } else 280L
    private var insertedKeys = emptySet<String>()
    private var nextTurn by mutableStateOf(0)
    val nextKey get() = stagedKeys.getOrNull(nextTurn)
    var sharedRevision by mutableIntStateOf(0)
        private set

    /** 其他会话窗口可能已经展示更多内容，沿用存储层的合并顺序保留双方最新位置。 */
    fun mergeAvailableProgress(progress: ConversationReadingProgress?): Boolean {
        val previous = currentMarks()
        val merged = progress?.retainingNewerMarks(previous) ?: return false
        if (merged == previous) return false
        marks.clear()
        merged.marks.associateByTo(marks) { it.key }
        thoughts.clear()
        merged.thoughtMarks.associateByTo(thoughts) { it.key }
        openedWithoutReply = merged.openedWithoutReply
        if (merged.marks != previous.marks) {
            stagedKeys = emptyList()
            insertedKeys = emptySet()
            stagedTail = null
            continuation = null
            continuationOffset = 0
            nextTurn = 0
        }
        sharedRevision++
        return true
    }

    fun revealTurn(key: String) {
        if (key == nextKey) nextTurn++
    }

    fun entering(item: TimelineDisplayItem) = when (item) {
        is TimelineDisplayItem.Single -> item.entry.key in insertedKeys
        is TimelineDisplayItem.Execution -> item.run.finalEntry.key in insertedKeys
        is TimelineDisplayItem.Question -> false
    }

    fun visible(entries: List<TimelineEntry>, interactive: Boolean): List<TimelineEntry> {
        val key = nextKey ?: return entries
        val index = order[key] ?: return entries
        // 新发送、审批、提问、执行和错误出现时立即结束分轮过渡，避免后续更新时重新隐藏。
        if (interactive || stagedTail != entries.lastOrNull()?.key || entries.asSequence().drop(index).any(::needsImmediateDelivery)) {
            stagedKeys = emptyList()
            return entries
        }
        val older = entries.take(index)
        if (!waitingForReply) return older
        return older.map { entry ->
            if (entry.key == continuation?.key) entry.copy(presentation = entry.presentation?.copy(resumeOffset = continuationOffset))
            else entry
        }
    }

    private fun needsImmediateDelivery(entry: TimelineEntry) = entry.isStreaming || entry.approval != null ||
        entry.failureDiagnostic || entry.pendingAcceptance || entry.executionGenerationState.isActiveExecution() ||
        entry.executionSteps.any { it.status == NativeExecutionStatus.RUNNING } ||
        entry.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().any { it.step.status == NativeExecutionStatus.RUNNING }

    fun openedQuestions(entries: List<TimelineEntry>) {
        if (entries.isNotEmpty() && entries.none { it.isAnswerEligible() && it.text.isNotBlank() }) openedEmpty()
    }

    fun openedEmpty() {
        if (visited) return
        openedWithoutReply = true
        dirty = true
        save(currentMarks(), false)
    }

    fun prepare(entries: List<TimelineEntry>): List<TimelineEntry> {
        rows = entries
        order = entries.mapIndexed { i, entry -> entry.key to i }.toMap()
        val latest = entries.lastOrNull { it.isAnswerEligible() && it.text.isNotBlank() && !it.executionFact }
        latestReplyKey = latest?.key
        if (!visited || latest == null) return entries
        return resumeLatest(entries, latest)
    }

    private fun resumeLatest(entries: List<TimelineEntry>, latest: TimelineEntry): List<TimelineEntry> {
        val meta = latest.presentation ?: return entries
        if (meta.origin != StreamPresentationOrigin.SNAPSHOT && meta.snapshotTextLength == 0) return entries
        val mark = marks[latest.key] ?: upgradedMark(latest, entries)
        val offset = (if (mark == null) unseenStart(latest) else resumeOffset(latest, mark)) ?: return entries
        // 终答的局部位置为零，也可能刚读到同一回复的分段处。只有全新回复才分轮带入。
        if (mark == null && stagedTail == null) stageEarlierTurns(entries, latest)
        return entries.map { if (it === latest) it.copy(presentation = meta.copy(resumeOffset = offset)) else it }
    }

    private fun stageEarlierTurns(entries: List<TimelineEntry>, latest: TimelineEntry) {
        val seen = marks.values.lastOrNull()?.key?.let(order::get) ?: -1
        val previous = entries.getOrNull(seen)
        if (previous != null && previous.key != latest.key) {
            val priorOffset = marks[previous.key]?.let { resumeOffset(previous, it) }
            if (priorOffset != null && priorOffset > 0) {
                continuation = previous
                continuationOffset = maxOf(priorOffset, StreamingReplySource().start(previous))
            }
        }
        val fresh = entries.drop(seen + 1).takeWhile { it.key != latest.key }
        insertedKeys = fresh.mapTo(mutableSetOf(latest.key)) { it.key }
        stagedKeys = fresh.filter { it.isUser }.drop(if (continuation == null) 1 else 0).map { it.key }
        stagedTail = entries.lastOrNull()?.key
    }

    private fun resumeOffset(entry: TimelineEntry, mark: ReplyReadingMark): Int? {
        val meta = entry.presentation ?: return null
        if (!matchesPrefix(mark, entry)) return null
        if (mark.offset !in 0 until entry.text.length || meta.origin == StreamPresentationOrigin.LIVE && mark.offset >= meta.snapshotTextLength) return null
        return mark.offset
    }

    private fun matchesPrefix(mark: ReplyReadingMark, entry: TimelineEntry) =
        (mark.key != entry.key || mark.identity().matchesMessage(entry)) &&
            mark.offset <= entry.text.length && readingPrefixDigest(entry.text, mark.offset) == mark.prefixDigest

    fun visibleOffset(entry: TimelineEntry): Int? = (marks[entry.key] ?: upgradedMark(entry, rows))
        ?.takeIf { canRecord(entry) && matchesPrefix(it, entry) }?.offset

    /** 切出期间列表模型已释放，只有通过同轮身份和前缀核验的占位回复能转交滚动位置。 */
    fun resumesArchivedReply(key: String, entry: TimelineEntry): Boolean {
        val previous = marks[key] ?: return false
        if (!previous.placeholder || !previous.identity().isUpgrade(entry)) return false
        val mark = upgradedMark(entry, rows) ?: return false
        return mark.key == key && mark.offset > 0 && matchesPrefix(mark, entry)
    }

    fun earlierOffset(entry: TimelineEntry): Int? {
        if (entry.key == latestReplyKey || !entry.isAnswerEligible() || entry.executionFact) return null
        return visibleOffset(entry)?.takeIf { it in 1 until entry.text.length }
    }

    private fun unseenStart(entry: TimelineEntry): Int? {
        val latest = marks.values.lastOrNull() ?: return 0.takeIf { openedWithoutReply }
        val index = order[entry.key] ?: return null
        val boundary = order[latest.key]
        if (boundary != null) return 0.takeIf { index > boundary }
        return 0.takeIf { comparePosition(entry, latest) > 0 }
    }

    private fun comparePosition(entry: TimelineEntry, previous: ReplyReadingMark): Int = when {
        previous.historySequence != null && entry.historySequence != null -> entry.historySequence.compareTo(previous.historySequence)
        previous.orderSequence != null && entry.orderSequence != null -> entry.orderSequence.compareTo(previous.orderSequence)
        else -> -1
    }

    private fun hasComparablePosition(entry: TimelineEntry, previous: ReplyReadingMark): Boolean =
        (previous.historySequence != null && entry.historySequence != null) ||
            (previous.orderSequence != null && entry.orderSequence != null)

    private fun upgradedMark(entry: TimelineEntry, entries: List<TimelineEntry>): ReplyReadingMark? =
        marks.values.asSequence().filter { it.placeholder && it.key !in order && it.identity().isUpgrade(entry) }
            .mapNotNull { mark ->
                // 过程回答和终答可能有同样的开头，先核验整段，再考虑单行接替。
                val offset = mark.splitOffset(entry, entries)
                    ?: return@mapNotNull mark.takeIf { uniqueSuccessor(mark, entries)?.key == entry.key }
                mark.copy(offset = offset, prefixDigest = readingPrefixDigest(entry.text, offset))
            }.singleOrNull()

    private fun ReplyReadingMark.splitOffset(entry: TimelineEntry, entries: List<TimelineEntry>): Int? {
        val matches = { text: String -> readingPrefixDigest(text, offset) == prefixDigest }
        val source = identity()
        source.archivedReplyOffset(entry, entries, offset, marks.keys, matches)?.let { return it }
        // 前一段归档可能先完成排版。归档首段可沿用原序号或缺失序号，仍需核验同轮身份、全文与原合并前缀。
        val earlier = marks.keys.filterNotTo(mutableSetOf()) { key ->
            val row = order[key]?.let(entries::getOrNull) ?: return@filterNotTo false
            val part = marks.getValue(key)
            val eligibleOrder = comparePosition(row, this) >= 0 || (!hasComparablePosition(row, this) && source.isUpgrade(row))
            eligibleOrder && part.offset == row.text.length && matchesPrefix(part, row)
        }
        if (earlier.size == marks.size) return null
        return source.archivedReplyOffset(entry, entries, offset, earlier, matches)
    }

    private fun uniqueSuccessor(mark: ReplyReadingMark, entries: List<TimelineEntry>): TimelineEntry? {
        // 已独立阅读的同轮播报和空工具行都不能接手占位回复。多条新正文只认唯一匹配的已读前缀。
        val identity = mark.identity()
        val candidates = entries.filter {
            it.key !in marks && it.isAnswerEligible() && !it.executionFact && it.text.isNotBlank() && identity.isUpgrade(it)
        }
        return candidates.singleOrNull() ?: candidates.singleOrNull { matchesPrefix(mark, it) }
    }

    private fun ReplyReadingMark.identity() = TimelineReplyIdentity(key, generationId, clientId, placeholder)

    fun drawn(entry: TimelineEntry, offset: Int) {
        if (!newPosition(entry, offset)) return
        lastEntry = entry
        lastOffset = offset
        val previous = marks[entry.key]
        if (previous != null && alreadyRead(previous, entry, offset)) return
        val mark = ReplyReadingMark(
            entry.key, entry.generationId, entry.clientMessageId?.value, offset, readingPrefixDigest(entry.text, offset),
            entry.historySequence, entry.orderSequence, entry.presentation?.revision ?: 0L, TimelineReplyIdentity(entry).placeholder,
        )
        if (mark == previous) return
        openedWithoutReply = false
        dirty = true
        marks[entry.key] = mark
        val ordered = marks.values.sortedBy { order[it.key] ?: -1 }.takeLast(READING_PROGRESS_MARK_LIMIT)
        marks.clear()
        ordered.associateByTo(marks) { it.key }
        save(currentMarks(), false)
    }

    private fun newPosition(entry: TimelineEntry, offset: Int) =
        (lastEntry !== entry || lastOffset != offset) && entry.key in order &&
            offset in 0..entry.text.length && entry.isAnswerEligible() && canRecord(entry)

    private fun alreadyRead(previous: ReplyReadingMark, entry: TimelineEntry, offset: Int) =
        previous.identity().matchesMessage(entry) && previous.offset > offset && previous.offset <= entry.text.length &&
            readingPrefixDigest(entry.text, previous.offset) == previous.prefixDigest

    private fun currentMarks() = ConversationReadingProgress(marks.values.toList(), thoughts.values.toList(), openedWithoutReply)

    private fun thoughtOwner(key: String): TimelineEntry? =
        order[key.substringBeforeLast(":thought:")]?.let(rows::getOrNull)?.takeIf(canRecord)?.takeIf(canRecordThought)

    fun thoughtOffset(key: String, text: String): Int? {
        val mark = thoughts[key] ?: return null
        val owner = thoughtOwner(key) ?: return null
        if (!mark.matchesThoughtOwner(owner) || mark.offset !in 0..text.length) return null
        return mark.offset.takeIf { readingPrefixDigest(text, it) == mark.prefixDigest }
    }

    fun thoughtDrawn(key: String, text: String, fullText: String = text) {
        val owner = thoughtOwner(key) ?: return
        if (text.isBlank() || !fullText.startsWith(text)) return
        val revision = owner.presentation?.revision ?: 0L
        val previous = thoughts[key]
        if (previous != null && previous.matchesThoughtOwner(owner) &&
            previous.retainsThoughtPosition(revision, text.length, fullText)) return
        val mark = ReplyReadingMark(key, owner.generationId, owner.clientMessageId?.value,
            text.length, readingPrefixDigest(text, text.length), owner.historySequence, owner.orderSequence,
            revision, TimelineReplyIdentity(owner).placeholder)
        if (previous == mark) return
        thoughts.remove(key)
        thoughts[key] = mark
        if (thoughts.size > READING_PROGRESS_MARK_LIMIT) thoughts.remove(thoughts.keys.first())
        dirty = true
        save(currentMarks(), false)
    }

    private fun ReplyReadingMark.matchesThoughtOwner(owner: TimelineEntry) =
        TimelineReplyIdentity(owner.key, generationId, clientId, placeholder).matchesMessage(owner)

    private fun ReplyReadingMark.retainsThoughtPosition(currentRevision: Long, visibleOffset: Int, text: String): Boolean {
        if (revision > currentRevision) return true
        if (offset <= visibleOffset) return false
        return revision == currentRevision || offset <= text.length && readingPrefixDigest(text, offset) == prefixDigest
    }

    fun flush() {
        if (!dirty) return
        dirty = false
        save(currentMarks(), true)
    }

}

@Composable
internal fun rememberReadingPlayback(
    controller: WorkbenchController, thread: String?, empty: Boolean, enabled: Boolean,
): TimelineReadingPlayback? {
    val save = remember(controller, thread) {
        { progress: ConversationReadingProgress, flush: Boolean ->
            if (thread != null) controller.recordReadingProgress(thread, progress, flush)
        }
    }
    var playback by remember(controller, thread) {
        val cached = thread?.let(controller::cachedReadingProgress)
        mutableStateOf(cached?.let { TimelineReadingPlayback(it, save) })
    }
    LaunchedEffect(controller, thread) {
        if (thread == null || playback != null) return@LaunchedEffect
        val result = timelineLoadResult { controller.loadReadingProgress(thread) }
        playback = TimelineReadingPlayback(result.getOrNull()) { progress, flush -> if (result.isSuccess) save(progress, flush) }
    }
    val current = playback
    DisposableEffect(current) { onDispose { current?.flush() } }
    SideEffect { if (enabled && empty) current?.openedEmpty() }
    return current
}

@Composable
internal fun rememberReadingEntries(
    state: WorkbenchUiState, reading: TimelineReadingPlayback?, enabled: Boolean,
): List<TimelineEntry> {
    val received = (state.displayedTimeline as? Loadable.Ready)?.value.orEmpty()
    val prepared = remember(reading, reading?.sharedRevision, received, state.activeThreadId) {
        if (state.activeThreadId == null) received else reading?.prepare(received) ?: state.openingSubmissionRows
    }
    // 已经在看的提问即使尚无助手行，也要把之后抵达的首答当作新增内容。
    SideEffect {
        if (enabled && state.historyHydrated) reading?.openedQuestions((state.timeline as? Loadable.Ready)?.value.orEmpty())
    }
    return rememberReadingTurns(reading, prepared, state.agentQuestions.isNotEmpty(), enabled)
}

@Composable
internal fun rememberReadingTurns(
    reading: TimelineReadingPlayback?, entries: List<TimelineEntry>, interactive: Boolean, enabled: Boolean = true,
): List<TimelineEntry> {
    val next = reading?.nextKey
    val reduced = LocalMotionPolicy.current.isReduced
    LaunchedEffect(reading, next, enabled, reduced) {
        if (enabled && next != null) {
            if (!reduced) delay(reading.turnDelayMillis)
            reading.revealTurn(next)
        }
    }
    return reading?.visible(entries, reduced || interactive) ?: entries
}
