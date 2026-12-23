package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 一次已经提交给正文的推进；不会把临时文本写回会话事实。 */
internal data class StreamingPresentationFrame(
    val text: String,
    val active: Boolean = false,
    val batchId: Long = 0L,
    val start: Int = 0,
    val end: Int = 0,
    val hapticEligible: Boolean = false,
    val advancedGraphemes: Int = 0,
    val liveSourceRanges: List<IntRange> = emptyList(),
    val sourceStart: Int = 0,
)

/** 宿主向时间线子组件透传共享流式呈现注册表，供思考卡接入同一帧时钟与生命周期。 */
internal val LocalStreamingPresentationRegistry = staticCompositionLocalOf<StreamingPresentationRegistry?> { null }

/** 列表外只保存当前活跃正文，列表项回收和执行容器切换不重新播放。 */
class StreamingPresentationRegistry internal constructor(initial: List<TimelineEntry>) {
    internal var reading: TimelineReadingPlayback? = null
    private class ThoughtSlot(
        val state: StreamingPresentationState,
        var revision: Long = 0L,
        var nextBatch: Long = 0L,
        var lastText: String = "",
        var lastLive: Boolean = false,
    ) {
        var frame by mutableStateOf<StreamingPresentationFrame?>(null)
    }

    private data class Observation(val identity: TimelineReplyIdentity, val revision: Long, val text: String) {
        constructor(entry: TimelineEntry) : this(TimelineReplyIdentity(entry), entry.presentation?.revision ?: -1L, entry.text)
        val length: Int get() = text.length
        fun isPrefixOf(entry: TimelineEntry): Boolean = entry.text.length > length && entry.text.startsWith(text)
    }
    private val observed = initial.associate { it.key to Observation(it) }.toMutableMap()
    private val initialThoughtBaselines = mutableMapOf<String, String>()
    private val thoughtSlots = linkedMapOf<String, ThoughtSlot>()
    private var thoughtSlotRevision by mutableIntStateOf(0)
    private var currentIdentity: TimelineReplyIdentity? = null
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
    internal var frame by mutableStateOf<StreamingPresentationFrame?>(null)
        private set
    internal var hasPending by mutableStateOf(false)
        private set

    init {
        extractThoughts(initial).forEach { (key, text, _) ->
            initialThoughtBaselines[key] = text
        }
    }

    internal fun prepare(entries: List<TimelineEntry>, pageVisible: Boolean) {
        surfaceVisible = pageVisible
        if (pageVisible && !visible) {
            returning = true
            visible = true
        }
        prepared = true
        preparedEntries = entries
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
        acceptThoughts(entries, pageVisible && visible, now, generation)
        if (!pageVisible) return hide()
        if (!visible) prepare(entries, true)
        val (incoming, upgraded) = selectIncomingReply(entries)
        val metadata = incoming?.let { metadataFor(it, upgraded) }
        if (incoming == null || metadata == null) {
            returning = false
            clearActive()
            rememberAll(entries)
            return
        }
        syncReplyIdentity(incoming, metadata, upgraded)
        returning = false
        val state = requireNotNull(engine)
        if (generation.isActiveExecution()) generationOwner = TimelineReplyIdentity(incoming)
        val streaming = incoming.isStreaming && !isReplyTerminal(incoming, entries, generation)
        sourceStart = source.start(incoming)
        val advance = state.update(incoming.text, metadata.revision, metadata.origin,
            streaming, now, revealFromOffset = sourceStart, snapshotTextLength = metadata.snapshotTextLength,
            resume = metadata.resumeOffset != null)
        publish(state, advance)
        refreshHasPending()
        rememberAll(entries)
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
        return if (prepared) upgradeFor(identity, preparedEntries)?.key == entry.key else identity.isUpgrade(entry)
    }

    private fun metadataFor(incoming: TimelineEntry, upgraded: Boolean): StreamPresentationMetadata? {
        if (!eligible(incoming) || incoming.replyPhase == ReplyPhase.PROGRESS) return null
        if (incoming.presentation != null) {
            val offset = returnOffset(incoming) ?: return incoming.presentation
            return incoming.presentation.copy(resumeOffset = offset)
        }
        val revision = observationFor(incoming)?.revision ?: 0L.takeIf { upgraded } ?: return null
        return StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, revision.coerceAtLeast(0L))
    }

    private fun syncReplyIdentity(incoming: TimelineEntry, metadata: StreamPresentationMetadata, upgraded: Boolean) {
        val identity = TimelineReplyIdentity(incoming)
        if (currentIdentity == identity) return
        if (currentIdentity?.matchesMessage(incoming) == true) {
            currentIdentity = identity
            return
        }
        if (upgraded && engine != null) {
            // 同一条临时回复接纳宿主修订号，并沿用已经显示的进度。
            engine?.adoptRevision(metadata.revision)
        } else {
            consumedHapticBatch = nextBatch
            val prefix = baselineText(incoming)
            visibleBaseline = prefix.length
            engine = StreamingPresentationState(prefix, observationFor(incoming)?.revision ?: -1L)
            frame = null
        }
        currentIdentity = identity
    }

    private fun isReplyTerminal(entry: TimelineEntry, entries: List<TimelineEntry>, generation: GenerationState?): Boolean {
        if (entry.executionGenerationState?.isTerminal() == true) return true
        if (entry.generationId != null && entries.any {
                it.generationId == entry.generationId && it.executionGenerationState?.isTerminal() == true
            }
        ) return true
        // 全局终态只结束此前确实观察到的同一份正在生成的正文。
        return generation?.isTerminal() == true && generationOwner?.let {
            it.matchesMessage(entry) || it.isUpgrade(entry)
        } == true
    }

    internal fun advance(now: Long) {
        if (!visible || !surfaceVisible) return
        engine?.let { publish(it, it.advance(now)) }
        thoughtSlots.values.forEach { slot ->
            if (slot.state.needsFrame) {
                publishThought(slot, slot.state.advance(now))
            }
        }
        refreshHasPending()
    }

    internal fun recordDrawn(entry: TimelineEntry, offset: Int) {
        if (visible && surfaceVisible) reading?.drawn(entry, offset)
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
            val length = if (reading == null) frame?.text?.length ?: prior.length else visibleBaseline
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
        entries.singleOrNull { eligible(it) && it.replyPhase != ReplyPhase.PROGRESS && identity.isUpgrade(it) }

    private fun returnOffset(entry: TimelineEntry): Int? {
        if (!returning || !entry.isAnswerEligible() || entry.executionFact || entry.text.isEmpty()) return null
        val old = observationFor(entry) ?: return entry.presentation?.resumeOffset ?: 0.takeIf { observed.isNotEmpty() }
        val seen = reading?.resumeWhenVisible(entry, old.length) ?: old.length
        return seen.takeIf { it < entry.text.length && entry.text.startsWith(old.text.take(it)) }
    }

    private fun canStart(entry: TimelineEntry): Boolean {
        if (returning) return returnOffset(entry) != null
        if (entry.presentation?.resumeOffset != null && !ownsFrame(entry)) return true
        if (!eligible(entry) || entry.replyPhase == ReplyPhase.PROGRESS || entry.presentation?.origin != StreamPresentationOrigin.LIVE) {
            return false
        }
        val previous = observationFor(entry) ?: return entry.text.isNotEmpty()
        return entry.presentation.revision >= previous.revision && previous.isPrefixOf(entry)
    }

    private fun baselineText(entry: TimelineEntry): String {
        (returnOffset(entry) ?: entry.presentation?.resumeOffset)?.let { return entry.text.take(it) }
        val previous = observationFor(entry) ?: return ""
        if (entry.text.length < previous.length) return entry.text
        val prefix = entry.text.substring(0, previous.length)
        return if (prefix == previous.text) prefix else entry.text
    }

    private fun observationFor(entry: TimelineEntry): Observation? = observed[entry.key]
        ?.takeIf { it.identity.matchesMessage(entry) }

    private fun rememberAll(entries: List<TimelineEntry>) {
        observed.clear()
        entries.forEach { observed[it.key] = Observation(it) }
    }

    private fun clearActive() {
        consumedHapticBatch = nextBatch
        currentIdentity = null
        engine = null
        frame = null
        sourceStart = 0
        refreshHasPending()
    }

    private fun refreshHasPending() {
        hasPending = (engine?.needsFrame == true) || thoughtSlots.values.any { it.state.needsFrame }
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

    private fun streamingThought(entry: TimelineEntry, entries: List<TimelineEntry>, generation: GenerationState?): Boolean {
        val scopedTerminal = entry.executionGenerationState?.isTerminal() == true ||
            entry.generationId?.let { id ->
                entries.any { it.generationId == id && it.executionGenerationState?.isTerminal() == true }
            } == true
        val ownedTerminal = generation?.isTerminal() == true && generationOwner?.let {
            it.matchesMessage(entry) || it.isUpgrade(entry)
        } == true
        return entry.isStreaming && !scopedTerminal && !ownedTerminal
    }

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

    private fun startThought(key: String, text: String, origin: StreamPresentationOrigin, live: Boolean): ThoughtSlot? {
        val baseline = initialThoughtBaselines[key]
        val canStart = baseline == null && origin != StreamPresentationOrigin.SNAPSHOT && live
        val canContinue = canContinueThought(baseline, origin, live, text)
        if (!canStart && !canContinue) {
            initialThoughtBaselines[key] = text
            return null
        }
        return ThoughtSlot(StreamingPresentationState(initialText = baseline ?: "", initialRevision = 0L))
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
        updateThoughtSlot(slot, text, origin, live, now, restored)
        return existing == null
    }

    private fun updateThoughtSlot(
        slot: ThoughtSlot,
        text: String,
        origin: StreamPresentationOrigin,
        live: Boolean,
        now: Long,
        snapshotTextLength: Int,
    ) {
        if (text == slot.lastText && live == slot.lastLive && !slot.state.needsFrame) {
            if (!live && !slot.state.isPresenting && slot.frame?.active == true) {
                slot.frame = slot.frame?.copy(active = false)
            }
            return
        }
        if (text != slot.lastText) slot.revision++
        slot.lastText = text
        slot.lastLive = live
        val advance = slot.state.update(
            text = text,
            revision = slot.revision,
            origin = origin,
            streaming = live,
            nowNanos = now,
            snapshotTextLength = snapshotTextLength,
        )
        publishThought(slot, advance)
    }

    private fun publishThought(slot: ThoughtSlot, advance: StreamingRevealAdvance) {
        val previous = slot.frame
        val active = slot.state.isPresenting || slot.lastLive
        if (advance.changed) {
            slot.frame = StreamingPresentationFrame(
                text = slot.state.displayedText,
                active = active,
                batchId = ++slot.nextBatch,
                start = if (advance.corrected) slot.state.revealOffset else advance.startOffset,
                end = slot.state.revealOffset,
            )
        } else if (previous == null || previous.active != active || previous.text != slot.state.displayedText) {
            slot.frame = (previous ?: StreamingPresentationFrame(slot.state.displayedText)).copy(
                text = slot.state.displayedText,
                active = active,
            )
        }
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
