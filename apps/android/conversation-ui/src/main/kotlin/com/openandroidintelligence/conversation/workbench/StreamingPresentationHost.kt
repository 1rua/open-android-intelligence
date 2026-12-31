package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 列表外只保存当前活跃正文，列表项回收和执行容器切换不重新播放。 */
class StreamingPresentationRegistry internal constructor(initial: List<TimelineEntry>) {
    internal var reading: TimelineReadingPlayback? = null
    private data class Observation(
        val identity: TimelineReplyIdentity, val revision: Long, val text: String, val answer: Boolean,
    ) {
        constructor(entry: TimelineEntry) : this(
            TimelineReplyIdentity(entry), entry.presentation?.revision ?: -1L, entry.text,
            entry.isAnswerEligible() && !entry.executionFact,
        )
        val length: Int get() = text.length
        fun isPrefixOf(entry: TimelineEntry): Boolean = entry.text.length > length && entry.text.startsWith(text)
    }
    private val observed = initial.associate { it.key to Observation(it) }.toMutableMap()
    private val initialThoughtBaselines = mutableMapOf<String, String>()
    private val thoughtSlots = linkedMapOf<String, LocalStreamingPresentationDriver>()
    private var thoughtSlotRevision by mutableIntStateOf(0)
    private var currentIdentity: TimelineReplyIdentity? = null
    private var acceptedReply: TimelineEntry? = null
    private var engine: StreamingPresentationState? = null
    private val source = StreamingReplySource()
    private var sourceStart = 0
    private var visibleBaseline = 0
    private var generationOwner: TimelineReplyIdentity? = null
    private var nextBatch = 0L
    private var consumedHapticBatch = 0L
    private var returning = false
    internal var foregroundEpoch by mutableIntStateOf(0)
    internal val canRecord get() = visible && surfaceVisible
    private var visible = true
    private var surfaceVisible = true
    private var prepared = false
    private var preparedKey: String? = null
    private var preparedEntries = initial
    private data class SplitArchive(val key: String, val offset: Int, val source: TimelineReplyIdentity)
    private var splitArchive: SplitArchive? = null
    internal var frame by mutableStateOf<StreamingPresentationFrame?>(null)
        private set
    internal var hasPending by mutableStateOf(false)
        private set

    init {
        extractThoughts(initial).forEach { (key, text, _) ->
            initialThoughtBaselines[key] = text
        }
    }

    internal fun prepare(
        entries: List<TimelineEntry>, pageVisible: Boolean, readSharedProgress: (() -> ConversationReadingProgress?)? = null,
    ) {
        surfaceVisible = pageVisible
        if (pageVisible && !visible) {
            readSharedProgress?.let { mergeAvailableProgress(it()) }
            returning = true
            visible = true
        }
        prepared = true
        preparedEntries = entries
        splitArchive = splitArchivePosition(entries)
        preparedKey = entries.lastOrNull(::canStart)?.key
    }

    internal fun isBaseline(entry: TimelineEntry): Boolean = frameFor(entry) == null

    internal fun frameFor(entry: TimelineEntry): StreamingPresentationFrame? {
        // 临时首帧也订阅进度，防止空投影一直停留。
        val committed = frame
        if (!visible || !surfaceVisible || prepared && preparedKey != null && preparedKey != entry.key) return null
        if (ownsFrame(entry)) {
            val start = source.start(entry)
            return if (committed != null && committed.sourceStart != start) committed.copy(sourceStart = start) else committed
        }
        if (!canStart(entry)) return null
        // accept 在组合提交后运行；先给新 LIVE 一个仅含旧前缀的投影，首帧不能闪现整段全文。
        return StreamingPresentationFrame(baselineText(entry), active = true, sourceStart = source.start(entry))
    }

    internal fun thoughtFrameFor(thoughtKey: String?, live: Boolean = true): StreamingPresentationFrame? {
        // 订阅槽位创建/回收，使 acceptThoughts 新建槽位时对应思考卡能立即重组订阅 slot.frame。
        thoughtSlotRevision
        if (thoughtKey == null || !visible || !surfaceVisible) return null
        val slot = thoughtSlots[thoughtKey]
        if (slot != null) return slot.frame
        if (!live || thoughtKey in initialThoughtBaselines) return null
        // 组合会先于帧驱动运行。快照中的在途思考直接显示已收到的内容。
        val ownerKey = thoughtKey.substringBeforeLast(":thought:")
        if (preparedEntries.lastOrNull { it.key == ownerKey }?.presentation?.origin == StreamPresentationOrigin.SNAPSHOT) return null
        return StreamingPresentationFrame("", active = true, batchId = 0L, start = 0, end = 0)
    }

    internal fun accept(entries: List<TimelineEntry>, pageVisible: Boolean, now: Long, generation: GenerationState? = null) {
        if (pageVisible && !visible) prepare(entries, true)
        acceptThoughts(entries, pageVisible, now, generation)
        if (!pageVisible) return hide()
        val (incoming, upgraded) = selectIncomingReply(entries)
        val metadata = incoming?.let { metadataFor(it, upgraded) }
        if (incoming == null || metadata == null) {
            returning = false
            clearActive()
            rememberAll(entries)
            return
        }
        val split = isActiveSplit(incoming)
        val terminal = stoppedStreaming(incoming, upgraded || split, entries, generation)
        syncReplyIdentity(incoming, upgraded, split)
        acceptedReply = incoming
        val wasReturning = returning
        returning = false
        val state = requireNotNull(engine)
        if (generation.isActiveExecution()) generationOwner = TimelineReplyIdentity(incoming)
        val streaming = incoming.isStreaming && !terminal
        sourceStart = source.start(incoming)
        val advance = state.update(incoming.text, metadata.revision, metadata.origin,
            streaming, now, revealFromOffset = sourceStart, snapshotTextLength = metadata.snapshotTextLength,
            resume = metadata.resumeOffset != null)
        publish(state, state.finishLiveReply(advance, terminal, wasReturning))
        rememberAll(entries)
    }

    private fun isActiveSplit(entry: TimelineEntry) =
        splitArchive?.let { it.key == entry.key && it.source == currentIdentity } == true

    // 部分后端只在同一条实时消息上撤下流式标记，并无单独轮次事件。
    private fun stoppedStreaming(
        incoming: TimelineEntry, upgraded: Boolean, entries: List<TimelineEntry>, generation: GenerationState?,
    ): Boolean {
        if (incoming.hasConfirmedReplyTerminal(entries, generation, generationOwner)) return true
        return !incoming.isStreaming && acceptedReply?.isStreaming == true &&
            (upgraded || currentIdentity?.matchesMessage(incoming) == true)
    }

    private fun selectIncomingReply(entries: List<TimelineEntry>): Pair<TimelineEntry?, Boolean> {
        val identity = currentIdentity
        val current = identity?.let { current -> entries.firstOrNull(current::matchesMessage) }
        val upgrade = if (current == null && identity != null) upgradeFor(identity, entries) else null
        val incoming = entries.lastOrNull(::canStart) ?: current ?: upgrade
        return incoming to (upgrade != null && upgrade == incoming)
    }

    private fun ownsFrame(entry: TimelineEntry): Boolean {
        val identity = currentIdentity ?: return false
        if (identity.matchesMessage(entry)) return true
        if (!prepared) return identity.isUpgrade(entry)
        // 替换提交前仍有临时气泡时，正式消息不能同时领取它的呈现帧。
        return preparedEntries.none(identity::matchesMessage) && upgradeFor(identity, preparedEntries)?.key == entry.key
    }

    private fun metadataFor(incoming: TimelineEntry, upgraded: Boolean): StreamPresentationMetadata? {
        if (!eligible(incoming) || incoming.replyPhase == ReplyPhase.PROGRESS) return null
        if (incoming.presentation != null) {
            val offset = returnOffset(incoming) ?: return incoming.presentation
            return incoming.presentation.copy(resumeOffset = offset, snapshotTextLength = incoming.text.length)
        }
        val revision = observationFor(incoming)?.revision ?: 0L.takeIf { upgraded } ?: return null
        return StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, revision.coerceAtLeast(0L))
    }

    private fun syncReplyIdentity(incoming: TimelineEntry, upgraded: Boolean, splitLiveSource: Boolean) {
        val identity = TimelineReplyIdentity(incoming)
        if (currentIdentity == identity) return
        if (currentIdentity?.matchesMessage(incoming) == true) {
            currentIdentity = identity
            return
        }
        if (upgraded && engine != null) {
            // 同一条临时回复接纳宿主修订号，并沿用已经显示的进度。
            engine?.beginHostRevision()
        } else {
            consumedHapticBatch = nextBatch
            val prefix = baselineText(incoming)
            visibleBaseline = prefix.length
            // 只有分拆前正文与本窗口身份、已读前缀都吻合，才能沿用它的实时标记。
            val previous = engine?.takeIf { splitLiveSource }
            engine = StreamingPresentationState(prefix, observationFor(incoming)?.revision ?: -1L).also {
                if (previous != null) it.inheritLiveSource(previous)
            }
            frame = null
        }
        currentIdentity = identity
    }

    internal fun advance(now: Long) {
        if (!visible || !surfaceVisible) return
        engine?.let { publish(it, it.advance(now)) }
        thoughtSlots.values.forEach { slot -> if (slot.hasPending) slot.advance(now) }
        refreshHasPending()
    }

    internal fun recordDrawn(entry: TimelineEntry, offset: Int) {
        if (visible && surfaceVisible) reading?.drawn(entry, offset)
    }

    internal fun mergeAvailableProgress(progress: ConversationReadingProgress?) {
        val playback = reading ?: return
        if (!playback.mergeAvailableProgress(progress)) return
        for ((key, slot) in thoughtSlots) {
            playback.thoughtOffset(key, slot.receivedText)?.let(slot::moveToReadOffset)
        }
        moveToReadOffset(playback)
        refreshHasPending()
    }

    private fun moveToReadOffset(playback: TimelineReadingPlayback) {
        val state = engine ?: return
        val entry = acceptedReply ?: return
        if (!entry.text.startsWith(state.receivedText)) return
        val seen = playback.visibleOffset(entry) ?: return
        publish(state, state.moveToReadOffset(seen))
    }

    internal fun close() {
        surfaceVisible = false
        visible = false
        clearActive()
        thoughtSlots.clear()
        initialThoughtBaselines.clear()
        thoughtSlotRevision++
        refreshHasPending()
        observed.clear()
        generationOwner = null
    }

    internal fun hide() {
        if (!visible) return
        foregroundEpoch++
        reading?.flush()
        // 退到后台后只承认已经显示的前缀，接收层仍可自由更新全文。
        currentIdentity?.key?.let { key ->
            val prior = observed[key] ?: return@let
            val entry = acceptedReply
            val progress = reading
            val length = if (progress == null || entry != null && !progress.canRecord(entry)) {
                frame?.text?.length ?: prior.length
            } else {
                maxOf(visibleBaseline, entry?.let(progress::visibleOffset) ?: 0)
            }
            observed[key] = prior.copy(text = prior.text.take(length))
        }
        surfaceVisible = false
        visible = false
        clearActive()
        thoughtSlots.clear()
        thoughtSlotRevision++
        refreshHasPending()
    }

    internal fun consumeHaptic(batchId: Long, drawn: StreamingPresentationFrame? = frame): Boolean {
        // 排版通常落后帧时钟一帧，以实际可见的批次为准。切换消息和更正正文时退役旧范围。
        if (drawn == null || frame == null) return false
        if (!visible || !surfaceVisible || prepared && preparedKey != null && preparedKey != currentIdentity?.key ||
            drawn.batchId != batchId || batchId <= consumedHapticBatch) return false
        consumedHapticBatch = batchId
        return drawn.hapticEligible
    }

    private fun eligible(entry: TimelineEntry): Boolean = !entry.isUser && entry.sender == "assistant" &&
        !entry.executionFact && entry.approval == null && entry.systemThreadId == null

    private fun upgradeFor(identity: TimelineReplyIdentity, entries: List<TimelineEntry>): TimelineEntry? =
        // 同轮先前已独立出现的气泡有自己的身份，只有新到的正式消息才可能接替临时回复。
        entries.singleOrNull {
            observed[it.key]?.text.isNullOrBlank() && eligible(it) && it.replyPhase != ReplyPhase.PROGRESS &&
                it.text.isNotBlank() && identity.isUpgrade(it)
        }?.takeUnless { it.key == splitArchive?.key }

    // 聚合气泡被多行归档替换时，先换算终答的局部位置，避免把过程文字也挂到终答上。
    private fun splitArchivePosition(entries: List<TimelineEntry>): SplitArchive? {
        val tail = entries.lastOrNull { it.isAnswerEligible() && !it.executionFact && it.text.isNotBlank() } ?: return null
        if (!observed[tail.key]?.text.isNullOrBlank()) return null
        val offsets = observed.values.asSequence().filter { it.answer && it.identity.isUpgrade(tail) }.mapNotNull { old ->
            val shown = if (old.identity == currentIdentity) frame?.text.orEmpty() else old.text
            val known = observed.filterValues { it.text.isNotBlank() }.keys
            val offset = old.identity.archivedReplyOffset(tail, entries, shown.length, known) { it == shown }
                ?: return@mapNotNull null
            SplitArchive(tail.key, maxOf(offset, reading?.visibleOffset(tail) ?: 0), old.identity)
        }
        return offsets.singleOrNull()
    }

    // 重开时首屏的临时消息只建立了静态基线，没有正在播放的帧可交接。
    private fun previousReply(entry: TimelineEntry): Observation? {
        val existing = observationFor(entry)
        // 只有思考、还没有正文的正式行，可以接替同一轮已显示的临时回答。
        if (!existing?.text.isNullOrBlank() || !entry.isAnswerEligible() || entry.executionFact) return existing
        return observed.values.singleOrNull { old ->
            old.answer && old.identity.isUpgrade(entry) && preparedEntries.none(old.identity::matchesMessage) &&
                upgradeFor(old.identity, preparedEntries)?.key == entry.key
        } ?: existing
    }

    private fun returnOffset(entry: TimelineEntry): Int? {
        val split = splitArchive
        if (split?.key == entry.key) return split.offset.takeIf { it < entry.text.length }
        if (!returning || !entry.isAnswerEligible() || entry.executionFact || entry.text.isEmpty()) return null
        return unseenSuffixStart(entry)
    }

    private fun unseenSuffixStart(entry: TimelineEntry): Int? {
        val offset = reading?.visibleOffset(entry)
        val old = previousReply(entry) ?: return (offset ?: entry.presentation?.resumeOffset ?: 0.takeIf { observed.isNotEmpty() })
            ?.takeIf { it < entry.text.length }
        val seen = maxOf(old.length, offset ?: 0)
        return seen.takeIf { it < entry.text.length && entry.text.startsWith(old.text.take(it)) }
    }

    private fun canStart(entry: TimelineEntry): Boolean {
        if (returning || splitArchive?.key == entry.key) return returnOffset(entry) != null
        if (entry.presentation?.resumeOffset != null && !ownsFrame(entry)) return true
        if (!eligible(entry) || entry.replyPhase == ReplyPhase.PROGRESS || entry.presentation?.origin != StreamPresentationOrigin.LIVE) {
            return false
        }
        val previous = observationFor(entry) ?: return entry.text.isNotEmpty()
        return entry.presentation.revision >= previous.revision && previous.isPrefixOf(entry)
    }

    private fun baselineText(entry: TimelineEntry): String {
        (returnOffset(entry) ?: entry.presentation?.resumeOffset)?.let { return entry.text.take(it) }
        val previous = previousReply(entry)
        if (previous != null && !entry.text.startsWith(previous.text)) return entry.text
        // 实时事件可能先于本地快照到达。只复用身份和正文前缀都通过校验的已读位置。
        val seen = reading?.visibleOffset(entry) ?: 0
        return entry.text.take(maxOf(previous?.length ?: 0, seen))
    }

    private fun observationFor(entry: TimelineEntry): Observation? = observed[entry.key]
        ?.takeIf { it.identity.matchesMessage(entry) }

    private fun rememberAll(entries: List<TimelineEntry>) {
        splitArchive = null
        observed.clear()
        entries.forEach { observed[it.key] = Observation(it) }
    }

    private fun clearActive() {
        consumedHapticBatch = nextBatch
        currentIdentity = null
        acceptedReply = null
        engine = null
        frame = null
        sourceStart = 0
        refreshHasPending()
    }

    private fun refreshHasPending() {
        hasPending = (engine?.needsFrame == true) || thoughtSlots.values.any { it.hasPending }
    }

    private fun extractThoughts(entries: List<TimelineEntry>): List<Triple<String, String, Boolean>> {
        val result = mutableListOf<Triple<String, String, Boolean>>()
        entries.forEach { entry ->
            if (!eligible(entry)) return@forEach
            val hasStructuredThought = entry.reasoning.isNotEmpty() ||
                entry.timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }
            if (!hasStructuredThought && !entry.text.contains("<think", ignoreCase = true)) return@forEach
            var ordinal = 0
            structuredTimelineBlocks(entry).forEach { block ->
                if (block is TimelineBlock.ThoughtBlock) {
                    result += Triple("${entry.key}:thought:${ordinal++}", block.thought, entry.isStreaming && !block.isComplete)
                }
            }
        }
        return result
    }

    private fun acceptThoughts(
        entries: List<TimelineEntry>,
        activeSurface: Boolean,
        now: Long,
        generation: GenerationState?,
    ) {
        if (!activeSurface) {
            if (thoughtSlots.isNotEmpty()) {
                thoughtSlots.clear()
                thoughtSlotRevision++
            }
            initialThoughtBaselines.clear()
            extractThoughts(entries).forEach { (key, text, _) ->
                initialThoughtBaselines[key] = text
            }
            return
        }
        val activeKeys = HashSet<String>()
        var structureChanged = false
        entries.forEach { entry ->
            if (!hasThoughts(entry)) return@forEach
            val live = streamingThought(entry, entries, generation)
            if (updateEntryThoughts(entry, live, activeKeys, now)) structureChanged = true
        }
        if (thoughtSlots.keys.retainAll(activeKeys)) {
            structureChanged = true
        }
        if (structureChanged) {
            thoughtSlotRevision++
        }
    }

    private fun hasThoughts(entry: TimelineEntry): Boolean = eligible(entry) && (
        entry.reasoning.isNotEmpty() || entry.timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep } ||
            entry.text.contains("<think", ignoreCase = true)
        )

    private fun streamingThought(entry: TimelineEntry, entries: List<TimelineEntry>, generation: GenerationState?) =
        entry.isStreaming && !entry.hasConfirmedReplyTerminal(entries, generation, generationOwner)

    private fun updateEntryThoughts(entry: TimelineEntry, entryStreaming: Boolean, activeKeys: MutableSet<String>, now: Long): Boolean {
        var changed = false
        val origin = entry.presentation?.origin ?: StreamPresentationOrigin.LIVE
        val nativeSteps = if (entry.timelineSteps.isNotEmpty()) entry.executionSteps else emptyList()
        val restoredThoughts = restoredThoughts(entry, origin, nativeSteps)
        var ordinal = 0
        var inlineOrdinal = 0
        for (thought in buildOrderedEntryBlocks(entry, nativeSteps)) {
            if (thought !is OrderedTimelineBlock.Thought) continue
            val block = thought.block
            val key = "${entry.key}:thought:${ordinal++}"
            val live = entryStreaming && !block.isComplete
            val restoredLength = if (thought.stepId == null) {
                restoredLength(restoredThoughts, inlineOrdinal++, block.thought)
            } else 0
            activeKeys += key
            if (acceptThought(key, block.thought, origin, live, now, restoredLength)) changed = true
        }
        return changed
    }

    private fun restoredThoughts(
        entry: TimelineEntry, origin: StreamPresentationOrigin,
        nativeSteps: List<com.openandroidintelligence.conversation.model.NativeExecutionStep>,
    ): List<String> {
        val snapshotEnd = entry.presentation?.snapshotTextLength ?: 0
        val previousLength = observationFor(entry)?.length ?: 0
        return if (origin == StreamPresentationOrigin.LIVE &&
            snapshotEnd in (previousLength + 1)..entry.text.length && entry.text.contains("<think", ignoreCase = true)) {
            // 按同一正文解析规则投影恢复前缀。原生思考的独立文本不使用正文偏移。
            buildOrderedEntryBlocks(entry.copy(text = entry.text.take(snapshotEnd)), nativeSteps)
                .mapNotNull { (it as? OrderedTimelineBlock.Thought)?.takeIf { it.stepId == null }?.block?.thought }
        } else emptyList()
    }

    private fun startThought(key: String, text: String, origin: StreamPresentationOrigin, live: Boolean): LocalStreamingPresentationDriver? {
        val baseline = initialThoughtBaselines[key]
        val canStart = baseline == null && origin != StreamPresentationOrigin.SNAPSHOT && live
        val canContinue = canContinueThought(baseline, origin, live, text)
        if (!canStart && !canContinue) {
            initialThoughtBaselines[key] = text
            return null
        }
        return LocalStreamingPresentationDriver(initialText = baseline.orEmpty(), initialLive = false)
            .also { thoughtSlots[key] = it }
    }

    private fun restoredLength(thoughts: List<String>, ordinal: Int, text: String): Int =
        thoughts.getOrNull(ordinal)?.takeIf { text.startsWith(it) }?.length ?: 0

    private fun canContinueThought(baseline: String?, origin: StreamPresentationOrigin, live: Boolean, text: String) =
        baseline != null && origin == StreamPresentationOrigin.LIVE && live && text.length > baseline.length && text.startsWith(baseline)

    private fun acceptThought(
        key: String, text: String, origin: StreamPresentationOrigin, live: Boolean, now: Long, restored: Int,
    ): Boolean {
        val existing = thoughtSlots[key]
        val slot = existing ?: startThought(key, text, origin, live) ?: return false
        slot.sync(text, live, now, origin, snapshotTextLength = restored)
        return existing == null
    }

    private fun publish(state: StreamingPresentationState, advance: StreamingRevealAdvance) {
        val previous = frame
        if (advance.corrected) consumedHapticBatch = nextBatch
        if (advance.changed) {
            frame = StreamingPresentationFrame(
                state.displayedText, state.isPresenting, ++nextBatch,
                if (advance.corrected) state.revealOffset else advance.startOffset,
                state.revealOffset, advance.hapticEligible && !advance.corrected,
                advance.advancedGraphemes,
                advance.liveSourceRanges, sourceStart,
            )
        } else if (previous == null || previous.active != state.isPresenting || previous.text != state.displayedText || previous.sourceStart != sourceStart) {
            frame = (previous ?: StreamingPresentationFrame(state.displayedText)).copy(
                text = state.displayedText, active = state.isPresenting, sourceStart = sourceStart,
            )
        }
        refreshHasPending()
    }
}
