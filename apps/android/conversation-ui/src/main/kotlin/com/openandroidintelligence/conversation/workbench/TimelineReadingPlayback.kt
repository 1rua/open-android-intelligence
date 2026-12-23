package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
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
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.delay
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.timelineLoadResult
import java.security.MessageDigest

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
    private var visited = initial != null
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
        val remaining = requireNotNull(continuation).text.length - continuationOffset
        (ReplyCatchUp.durationFor(remaining) * 1000).toLong() + 115
    } else 280L
    private var insertedKeys = emptySet<String>()
    private var nextTurn by mutableStateOf(0)
    val nextKey get() = stagedKeys.getOrNull(nextTurn)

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
        visited = true
        dirty = true
        save(ConversationReadingProgress(emptyList()), false)
    }

    fun prepare(entries: List<TimelineEntry>): List<TimelineEntry> {
        rows = entries
        order = entries.mapIndexed { i, entry -> entry.key to i }.toMap()
        if (!visited) return entries
        val latest = entries.lastOrNull { it.isAnswerEligible() && it.text.isNotBlank() && !it.executionFact }
            ?: return entries
        latestReplyKey = latest.key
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
                continuationOffset = priorOffset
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
        val mark = marks[entry.key] ?: upgradedMark(entry, entries)
        if (mark == null) return unseenStart(entry)
        if (!matchesPrefix(mark, entry)) return null
        if (mark.offset !in 0 until entry.text.length || meta.origin == StreamPresentationOrigin.LIVE && mark.offset >= meta.snapshotTextLength) return null
        return mark.offset
    }

    private fun matchesPrefix(mark: ReplyReadingMark, entry: TimelineEntry) =
        (mark.key != entry.key || mark.identity().matchesMessage(entry)) &&
            mark.offset <= entry.text.length && digest(entry.text, mark.offset) == mark.prefixDigest

    fun visibleOffset(entry: TimelineEntry): Int? = marks[entry.key]?.takeIf { matchesPrefix(it, entry) }?.offset

    fun earlierOffset(entry: TimelineEntry): Int? {
        if (entry.key == latestReplyKey || !entry.isAnswerEligible() || entry.executionFact) return null
        return visibleOffset(entry)?.takeIf { it in 1 until entry.text.length }
    }

    fun resumeWhenVisible(entry: TimelineEntry, baseline: Int): Int {
        visibleOffset(entry)?.let { return it }
        // 未上屏的新增行没有阅读位置。原先完整显示的旧历史仍作为基线。
        return if (entry.presentation?.resumeOffset != null || entry.presentation?.origin == StreamPresentationOrigin.LIVE) 0 else baseline
    }

    private fun unseenStart(entry: TimelineEntry): Int? {
        val latest = marks.values.lastOrNull() ?: return 0
        val index = order[entry.key] ?: return null
        val boundary = order[latest.key]
        if (boundary != null) return 0.takeIf { index > boundary }
        return 0.takeIf { isAfter(entry, latest) }
    }

    private fun isAfter(entry: TimelineEntry, previous: ReplyReadingMark): Boolean = when {
        previous.historySequence != null && entry.historySequence != null -> entry.historySequence > previous.historySequence
        previous.orderSequence != null && entry.orderSequence != null -> entry.orderSequence > previous.orderSequence
        else -> true
    }

    private fun upgradedMark(entry: TimelineEntry, entries: List<TimelineEntry>): ReplyReadingMark? =
        marks.values.singleOrNull { mark ->
            mark.placeholder && mark.key !in order && mark.identity().isUpgrade(entry) &&
                entries.count { it.isAnswerEligible() && mark.identity().isUpgrade(it) } == 1
        }

    private fun ReplyReadingMark.identity() = TimelineReplyIdentity(key, generationId, clientId, placeholder)

    fun drawn(entry: TimelineEntry, offset: Int) {
        if (!newPosition(entry, offset)) return
        lastEntry = entry
        lastOffset = offset
        val previous = marks[entry.key]
        if (previous != null && alreadyRead(previous, entry, offset)) return
        val mark = ReplyReadingMark(
            entry.key, entry.generationId, entry.clientMessageId?.value, offset, digest(entry.text, offset),
            entry.historySequence, entry.orderSequence, entry.presentation?.revision ?: 0L, TimelineReplyIdentity(entry).placeholder,
        )
        if (mark == previous) return
        visited = true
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
            digest(entry.text, previous.offset) == previous.prefixDigest

    private fun currentMarks() = ConversationReadingProgress(marks.values.toList(), thoughts.values.toList())

    private fun thoughtOwner(key: String): TimelineEntry? =
        order[key.substringBeforeLast(":thought:")]?.let(rows::getOrNull)?.takeIf(canRecord)?.takeIf(canRecordThought)

    fun thoughtOffset(key: String, text: String): Int? {
        val mark = thoughts[key] ?: return null
        val owner = thoughtOwner(key) ?: return null
        val identity = TimelineReplyIdentity(owner.key, mark.generationId, mark.clientId, mark.placeholder)
        if (!identity.matchesMessage(owner) || mark.offset !in 0 until text.length) return null
        return mark.offset.takeIf { digest(text, it) == mark.prefixDigest }
    }

    fun thoughtDrawn(key: String, text: String) {
        val owner = thoughtOwner(key) ?: return
        if (text.isBlank()) return
        val mark = ReplyReadingMark(key, owner.generationId, owner.clientMessageId?.value,
            text.length, digest(text, text.length), owner.historySequence, owner.orderSequence,
            owner.presentation?.revision ?: 0L, TimelineReplyIdentity(owner).placeholder)
        if (thoughts[key] == mark) return
        thoughts.remove(key)
        thoughts[key] = mark
        if (thoughts.size > READING_PROGRESS_MARK_LIMIT) thoughts.remove(thoughts.keys.first())
        dirty = true
        save(currentMarks(), false)
    }

    fun flush() {
        if (!dirty) return
        dirty = false
        save(currentMarks(), true)
    }

    private fun digest(text: String, offset: Int): String =
        android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()),
            android.util.Base64.NO_WRAP,
        )
}

@Composable
internal fun rememberReadingPlayback(
    controller: WorkbenchController, thread: String?, empty: Boolean, enabled: Boolean,
): TimelineReadingPlayback? {
    var playback by remember(controller, thread) { mutableStateOf<TimelineReadingPlayback?>(null) }
    LaunchedEffect(controller, thread) {
        if (thread == null) return@LaunchedEffect
        val result = timelineLoadResult { controller.loadReadingProgress(thread) }
        playback = TimelineReadingPlayback(result.getOrNull()) { progress, flush ->
            if (result.isSuccess) controller.recordReadingProgress(thread, progress, flush)
        }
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
    val prepared = remember(reading, received, state.activeThreadId) {
        if (state.activeThreadId == null) received else reading?.prepare(received).orEmpty()
    }
    // 已经在看的提问即使尚无助手行，也要把之后抵达的首答当作新增内容。
    SideEffect {
        if (enabled && state.historyHydrated) reading?.openedQuestions((state.timeline as? Loadable.Ready)?.value.orEmpty())
    }
    val next = reading?.nextKey
    val reduced = LocalMotionPolicy.current.isReduced
    LaunchedEffect(reading, next, enabled, reduced) {
        if (enabled && next != null) {
            if (!reduced) delay(reading.turnDelayMillis)
            reading.revealTurn(next)
        }
    }
    return reading?.visible(prepared, reduced || state.agentQuestions.isNotEmpty()) ?: prepared
}
