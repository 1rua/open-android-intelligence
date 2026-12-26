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
        val offset = resumeOffset(latest, entries) ?: return entries
        val meta = latest.presentation ?: return entries
        if (offset == 0 && stagedTail == null) stageEarlierTurns(entries, latest)
        return entries.map { if (it === latest) it.copy(presentation = meta.copy(resumeOffset = offset)) else it }
    }

    private fun stageEarlierTurns(entries: List<TimelineEntry>, latest: TimelineEntry) {
        val seen = marks.values.lastOrNull()?.key?.let(order::get) ?: -1
        val previous = entries.getOrNull(seen)
        if (previous != null && previous.key != latest.key) {
            val priorOffset = resumeOffset(previous, entries)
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

    private fun resumeOffset(entry: TimelineEntry, entries: List<TimelineEntry>): Int? {
        val meta = entry.presentation ?: return null
        if (meta.origin != StreamPresentationOrigin.SNAPSHOT && meta.snapshotTextLength == 0) return null
        val resolved = resolveReadingMark(entry, entries)
        if (resolved == null) return unseenStart(entry)
        val localOffset = resolved.offset ?: return null
        if (localOffset !in 0 until entry.text.length ||
            meta.origin == StreamPresentationOrigin.LIVE && localOffset >= meta.snapshotTextLength
        ) return null
        return localOffset
    }

    private data class ResolvedReadingMark(val offset: Int?)

    private fun resolveReadingMark(entry: TimelineEntry, entries: List<TimelineEntry>): ResolvedReadingMark? {
        marks[entry.key]?.let { mark ->
            return ResolvedReadingMark(mark.offset.takeIf { matchesPrefix(mark, entry) })
        }
        return upgradedOffset(entry, entries)
    }

    private fun matchesPrefix(mark: ReplyReadingMark, entry: TimelineEntry) =
        (mark.key != entry.key || mark.identity().matchesMessage(entry)) &&
            mark.offset <= entry.text.length && readingPrefixDigest(entry.text, mark.offset) == mark.prefixDigest

    fun visibleOffset(entry: TimelineEntry): Int? =
        if (!canRecord(entry)) null else resolveReadingMark(entry, rows)?.offset

    fun earlierOffset(entry: TimelineEntry): Int? {
        if (entry.key == latestReplyKey || !entry.isAnswerEligible() || entry.executionFact) return null
        return visibleOffset(entry)?.takeIf { it in 1 until entry.text.length }
    }

    private fun unseenStart(entry: TimelineEntry): Int? {
        val latest = marks.values.lastOrNull() ?: return 0.takeIf { openedWithoutReply }
        val index = order[entry.key] ?: return null
        val boundary = order[latest.key]
        if (boundary != null) return 0.takeIf { index > boundary }
        return 0.takeIf { isAfter(entry, latest) }
    }

    private fun isAfter(entry: TimelineEntry, previous: ReplyReadingMark): Boolean = when {
        previous.historySequence != null && entry.historySequence != null -> entry.historySequence > previous.historySequence
        previous.orderSequence != null && entry.orderSequence != null -> entry.orderSequence > previous.orderSequence
        else -> false
    }

    private fun upgradedOffset(entry: TimelineEntry, entries: List<TimelineEntry>): ResolvedReadingMark? =
        marks.values.mapNotNull { mark -> resolveUpgradeForMark(mark, entry, entries) }.singleOrNull()

    private fun resolveUpgradeForMark(
        mark: ReplyReadingMark,
        entry: TimelineEntry,
        entries: List<TimelineEntry>,
    ): ResolvedReadingMark? {
        val identity = mark.identity()
        if (!mark.placeholder || mark.key in order || !identity.isUpgrade(entry)) return null
        val candidates = upgradeCandidates(identity, entries)
        if (candidates.isEmpty()) return null
        // 单行升级或唯一匹配前缀优先保留既有语义，避免无关同身份消息被当作拆分尾段。
        candidates.singleOrNull()?.value?.let { single ->
            return if (single.key == entry.key) ResolvedReadingMark(mark.offset.takeIf { matchesPrefix(mark, single) })
            else null
        }
        candidates.singleOrNull { matchesPrefix(mark, it.value) }?.value?.let { unique ->
            return if (unique.key == entry.key) ResolvedReadingMark(mark.offset) else null
        }
        return segmentOffsetFor(mark, candidates, entries, entry.key)?.let(::ResolvedReadingMark)
    }

    private fun upgradeCandidates(
        identity: TimelineReplyIdentity,
        entries: List<TimelineEntry>,
    ): List<IndexedValue<TimelineEntry>> = entries.withIndex().filter { (_, item) ->
        item.key !in marks && item.isAnswerEligible() && !item.executionFact &&
            item.text.isNotBlank() && identity.isUpgrade(item)
    }

    // 归档把已读实时回复拆成连续多段时，按拼接总正文核验摘要并把偏移折算到各段局部位置。
    private fun segmentOffsetFor(
        mark: ReplyReadingMark,
        candidates: List<IndexedValue<TimelineEntry>>,
        entries: List<TimelineEntry>,
        targetKey: String,
    ): Int? {
        if (mark.offset <= 0 || !isContiguousGroup(candidates, entries, mark.identity())) return null
        val joined = candidates.joinToString(separator = "") { it.value.text }
        if (mark.offset > joined.length || readingPrefixDigest(joined, mark.offset) != mark.prefixDigest) return null
        var segStart = 0
        for ((_, seg) in candidates) {
            val localOffset = (mark.offset - segStart).coerceIn(0, seg.text.length)
            if (seg.key == targetKey) return localOffset
            segStart += seg.text.length
        }
        return null
    }

    private fun isContiguousGroup(
        candidates: List<IndexedValue<TimelineEntry>>,
        entries: List<TimelineEntry>,
        identity: TimelineReplyIdentity,
    ): Boolean {
        val first = candidates.first().index
        val last = candidates.last().index
        for (idx in first..last) {
            val row = entries[idx]
            val ignorable = !row.isAnswerEligible() || row.executionFact || row.text.isBlank()
            if (row.isUser || (!ignorable && (row.key in marks || !identity.isUpgrade(row)))) return false
        }
        return true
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
