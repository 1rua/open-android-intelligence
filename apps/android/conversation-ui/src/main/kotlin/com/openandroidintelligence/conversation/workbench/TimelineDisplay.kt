package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry

/**
 * 时间线展示模型：把连续的助手执行消息整理为按真实发生顺序展平的统一异构执行段，其余条目保持单条呈现。
 *
 * 核心原则：
 * 1. 用户消息、审批行、系统回执行打断助手段；已完成的正常回答也关闭当前段，
 *    后续消息不能再把它降级为过程叙述；
 * 2. 同一回合（同 `generationId`）内相邻的思考条目、工具条目与混合条目全部进入同一个有序列表，
 *    不再拆分 `nativeSegment` 与 `segment` 导致同类卡片归堆；
 * 3. 单条消息内部严格按 [TimelineEntry.timelineSteps] 的 `(bodyOffset, orderIndex)` 顺序交错归并，
 *    严禁把思考与工具拆分成两个独立循环分别渲染；
 * 4. 普通多条助手消息（无执行块）不聚合；
 * 5. 解析结果按内容摘要与步骤摘要缓存，上限 [MaxCachedEntries] 条；解析异常安全回退。
 */
class TimelineDisplayModel(
    internal val parse: (String) -> List<TimelineBlock> = MarkdownParser::parse,
) {
    /**
     * 解析缓存：accessOrder = true 让「最近用过的」留在尾部，
     * 超出上限时从最久未用的开始淘汰。
     */
    private val parsedCache = LinkedHashMap<String, List<OrderedTimelineBlock>>(16, 0.75f, true)

    /** 当前会话中无身份冲突的用户行，沿用首次出现的展示键。 */
    internal val userItemKeys = mutableMapOf<String, String>()

    private val answerKeys = TimelineAnswerKeys()

    internal data class ProcessKey(val generationId: String?, val key: String)

    internal var processKeysByAnchor = emptyMap<String, List<ProcessKey>>()

    internal data class ThoughtHandoff(val generationId: String, val boundaryKey: String?)

    internal var thoughtHandoffKeys = emptyMap<ThoughtHandoff, String>()

    internal data class ToolTimingAnchor(val userKey: String?, val callId: String)

    internal data class ToolTimingAlias(val anchor: ToolTimingAnchor, val provisional: Boolean, val key: String)

    internal var toolTimingAliases = emptyMap<String, ToolTimingAlias>()

    /** 当前缓存条数（测试用于验证上限）。 */
    internal val cachedEntryCount: Int get() = parsedCache.size

    internal data class TurnSegmentItem(
        val entry: TimelineEntry,
        val sourceSteps: List<NativeExecutionStep>,
        val nativeOnly: Boolean,
        val analysis: EntryAnalysis?,
        val isLastInTurn: Boolean = false,
    ) {
        val isProgress: Boolean get() = entry.replyPhase == ReplyPhase.PROGRESS
        val isFinal: Boolean get() = entry.replyPhase == ReplyPhase.FINAL
        val isProcessAttachment: Boolean get() = !isFinal && (!isLastInTurn || isProgress) && entry.attachments.isNotEmpty()
        val hasFinalText: Boolean get() = !isProgress && !isProcessAttachment && analysis?.finalVisible == true
        val hasEffectiveProcess: Boolean
            get() = sourceSteps.isNotEmpty() || (analysis?.executionCount ?: 0) > 0 || hasVisibleProgress
        val hasVisibleProgress: Boolean
            get() = isProgress && (analysis?.finalVisible == true || entry.attachments.isNotEmpty())
        fun hasVisiblePayload(): Boolean = hasEffectiveProcess || hasFinalText || entry.attachments.isNotEmpty()
        fun hasExplicitAnswer(): Boolean = isFinal && (hasFinalText || entry.attachments.isNotEmpty())
    }

    /** 不依赖 Compose，测试可直接驱动展示身份与执行段矩阵。 */
    fun build(
        entries: List<TimelineEntry>,
        generation: GenerationState? = null,
        generationId: String? = null,
        turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
        threadId: String? = null,
        agentQuestions: List<AgentQuestionCard> = emptyList(),
    ): List<TimelineDisplayItem> {
        if (entries.isEmpty()) resetTrackingState()
        if (entries.isEmpty() && turnFileChangesByGeneration.values.none { it.files.isNotEmpty() }) {
            return timelineQuestionPositions(entries, threadId, agentQuestions)[0].orEmpty().map { TimelineDisplayItem.Question(it) }
        }
        val stepIndex = collectTimelineNativeStepIndex(entries)
        val currentTurnKeys = resolveCurrentTurnKeys(entries, generation, generationId, stepIndex)
        val lastMessageIndexByTurn = computeLastMessageIndexByTurn(entries, stepIndex)
        val questionPositions = timelineQuestionPositions(entries, threadId, agentQuestions, stepIndex)
        val displayed = entries.withReplyQuestions(threadId, generation, questionPositions.values.flatten())
        val items = assembleDisplayItems(displayed, generation, stepIndex, currentTurnKeys, lastMessageIndexByTurn, questionPositions)
        val withCompletionFlags = markCompletedFinalAnswers(
            items,
            activeTurnKeys = if (generation.isActiveExecution()) currentTurnKeys else emptySet(),
        )
        val withTurnFileChanges = attachTurnFileChanges(
            items = withCompletionFlags,
            entries = entries,
            latestNativeSteps = stepIndex.latestNativeSteps,
            effectiveGenerationId = stepIndex::effectiveGenerationId,
            rawGenerationAliases = stepIndex.rawGenerationAliases(),
            generation = generation,
            currentTurnKeys = currentTurnKeys,
            turnFileChangesByGeneration = turnFileChangesByGeneration,
            activeGenerationId = generationId,
        )
        return answerKeys.retain(retainToolTimingKeys(retainUserItemKeys(retainProcessKeys(withTurnFileChanges))))
    }

    private fun resetTrackingState() {
        userItemKeys.clear()
        answerKeys.reset()
        processKeysByAnchor = emptyMap()
        thoughtHandoffKeys = emptyMap()
        toolTimingAliases = emptyMap()
    }

    private fun assembleDisplayItems(
        entries: List<TimelineEntry>,
        generation: GenerationState?,
        stepIndex: TimelineNativeStepIndex,
        currentTurnKeys: Set<String>,
        lastMessageIndexByTurn: Map<String, Int>,
        questionPositions: Map<Int, List<AgentQuestionCard>>,
    ): List<TimelineDisplayItem> {
        val items = mutableListOf<TimelineDisplayItem>()
        val turnSegment = mutableListOf<TurnSegmentItem>()
        fun flush() {
            if (turnSegment.isEmpty()) return
            val turnGen = generation.takeIf { turnSegment.last().entry.key in currentTurnKeys }
            items += buildTurnSegment(mergeUnboundToolUpdates(turnSegment), turnGen)
            turnSegment.clear()
        }
        fun appendQuestions(index: Int) {
            val atPosition = questionPositions[index] ?: return
            flush()
            items += atPosition.map { TimelineDisplayItem.Question(it) }
        }
        entries.forEachIndexed { index, rawEntry ->
            appendQuestions(index)
            if (!isExecutionEligible(rawEntry)) {
                flush()
                items += TimelineDisplayItem.Single(rawEntry)
            } else {
                appendEligibleEntry(
                    entries, index, rawEntry, generation, stepIndex, currentTurnKeys,
                    lastMessageIndexByTurn, items, turnSegment, ::flush,
                )
                if (rawEntry.endsExecutionSegment) flush()
            }
        }
        flush()
        appendQuestions(entries.size)
        return items
    }

    private fun appendEligibleEntry(
        entries: List<TimelineEntry>,
        index: Int,
        rawEntry: TimelineEntry,
        generation: GenerationState?,
        stepIndex: TimelineNativeStepIndex,
        currentTurnKeys: Set<String>,
        lastMessageIndexByTurn: Map<String, Int>,
        items: MutableList<TimelineDisplayItem>,
        turnSegment: MutableList<TurnSegmentItem>,
        flush: () -> Unit,
    ) {
        val rawGenerationId = rawEntry.generationId?.takeIf(String::isNotBlank)
        val resolvedGen = stepIndex.effectiveGenerationId(rawGenerationId)
        val isLastInTurn = resolvedGen == null || lastMessageIndexByTurn[resolvedGen] == index
        val entry = if (rawGenerationId != null && resolvedGen != null && resolvedGen != rawGenerationId) {
            rawEntry.copy(generationId = resolvedGen)
        } else {
            rawEntry
        }
        if (opensNewSegment(entry, turnSegment)) flush()
        val allEntryNative = extractCandidateNativeSteps(rawEntry, entry, rawGenerationId)
        val sourceSteps = stepIndex.sourceStepsForEntry(index, rawGenerationId, allEntryNative)
        val turnGen = generation.takeIf { entry.key in currentTurnKeys }
        val isProcessAttachment = entry.replyPhase != ReplyPhase.FINAL && !isLastInTurn && entry.attachments.isNotEmpty()
        val trailingSameGen = hasTrailingContentInSameGeneration(entries, index, resolvedGen, stepIndex)

        if (isPureNativeToolEntry(resolvedGen, allEntryNative, entry)) {
            appendPureNativeToolEntry(
                entry, sourceSteps, isLastInTurn, isProcessAttachment, turnGen, trailingSameGen, items, turnSegment, flush,
            )
            return
        }
        appendRichExecutionEntry(
            entry, resolvedGen, sourceSteps, isLastInTurn, isProcessAttachment, turnGen, trailingSameGen, turnSegment, flush,
        )
    }

    private fun opensNewSegment(entry: TimelineEntry, segment: List<TurnSegmentItem>): Boolean {
        val previous = segment.lastOrNull() ?: return false
        return previous.entry.generationId != entry.generationId ||
            entry.replyPhase == ReplyPhase.FINAL && segment.any(TurnSegmentItem::isFinal)
    }

    private fun extractCandidateNativeSteps(
        rawEntry: TimelineEntry,
        entry: TimelineEntry,
        rawGenerationId: String?,
    ): List<NativeExecutionStep> {
        val eligible = rawGenerationId != null || entry.executionFact || entry.timelineSteps.isNotEmpty() || entry.text.isBlank()
        return if (eligible) rawEntry.allNativeSteps() else emptyList()
    }

    private fun isPureNativeToolEntry(
        resolvedGen: String?,
        allEntryNative: List<NativeExecutionStep>,
        entry: TimelineEntry,
    ): Boolean = resolvedGen != null &&
        allEntryNative.isNotEmpty() &&
        !entry.hasReasoningSteps &&
        !mayContainExecutionMarkup(entry.text) &&
        entry.timelineSteps.none { it.bodyOffset > 0 }

    private fun appendPureNativeToolEntry(
        entry: TimelineEntry,
        sourceSteps: List<NativeExecutionStep>,
        isLastInTurn: Boolean,
        isProcessAttachment: Boolean,
        turnGen: GenerationState?,
        trailingSameGen: Boolean,
        items: MutableList<TimelineDisplayItem>,
        turnSegment: MutableList<TurnSegmentItem>,
        flush: () -> Unit,
    ) {
        if (sourceSteps.isNotEmpty()) {
            turnSegment += buildPureNativeToolSegmentItem(entry, sourceSteps)
        }
        if (entry.text.isBlank() && entry.attachments.isEmpty()) return
        val stripped = entry.copy(executionSteps = emptyList(), timelineSteps = emptyList())
        if (entry.replyPhase != ReplyPhase.PROGRESS && canEmitStandaloneAnswerAfterNative(turnSegment, isProcessAttachment, trailingSameGen)) {
            flush()
            items += TimelineDisplayItem.Single(
                entry = stripped,
                key = if (sourceSteps.isNotEmpty()) "final-answer:${stripped.key}" else stripped.key,
            )
            return
        }
        val analysis = analyse(stripped, emptyList(), turnGen)
        turnSegment += TurnSegmentItem(stripped, emptyList(), nativeOnly = false, analysis = analysis, isLastInTurn = isLastInTurn)
        if (shouldFlushSegmentAfterAnswer(stripped, analysis, emptyList(), isLastInTurn, isProcessAttachment, turnGen, trailingSameGen)) {
            flush()
        }
    }

    private fun buildPureNativeToolSegmentItem(
        entry: TimelineEntry,
        sourceSteps: List<NativeExecutionStep>,
    ): TurnSegmentItem {
        val sourceStepById = sourceSteps.associateBy { normalizeNativeStepId(it.stepId) }
        val toolTimelineSteps = entry.timelineSteps.mapNotNull { step ->
            (step as? ExecutionTimelineStep.ToolCallStep)?.let { toolStep ->
                sourceStepById[normalizeNativeStepId(toolStep.stepId)]?.let { updated -> toolStep.copy(step = updated) }
            }
        }
        val toolOnly = entry.copy(text = "", attachments = emptyList(), executionSteps = sourceSteps, timelineSteps = toolTimelineSteps)
        return TurnSegmentItem(toolOnly, sourceSteps, nativeOnly = true, analysis = null)
    }

    private fun canEmitStandaloneAnswerAfterNative(
        turnSegment: List<TurnSegmentItem>,
        isProcessAttachment: Boolean,
        trailingSameGen: Boolean,
    ): Boolean = turnSegment.isNotEmpty() && turnSegment.all { it.nativeOnly } && !isProcessAttachment && !trailingSameGen

    private fun appendRichExecutionEntry(
        entry: TimelineEntry,
        resolvedGen: String?,
        sourceSteps: List<NativeExecutionStep>,
        isLastInTurn: Boolean,
        isProcessAttachment: Boolean,
        turnGen: GenerationState?,
        trailingSameGen: Boolean,
        turnSegment: MutableList<TurnSegmentItem>,
        flush: () -> Unit,
    ) {
        val sourceStepById = sourceSteps.associateBy { normalizeNativeStepId(it.stepId) }
        val filteredTimelineSteps = filterEntryTimelineSteps(entry, resolvedGen, sourceStepById)
        val cleanedEntry = entry.copy(executionSteps = sourceSteps, timelineSteps = filteredTimelineSteps)
        val isPlainAnswer = !entry.hasReasoningSteps && !mayContainExecutionMarkup(entry.text) &&
            sourceSteps.isEmpty() && filteredTimelineSteps.isEmpty()
        if (isPlainAnswer && entry.replyPhase != ReplyPhase.PROGRESS &&
            canEmitStandaloneAnswerAfterNative(turnSegment, isProcessAttachment, trailingSameGen)
        ) {
            flush()
        }
        val analysis = analyse(cleanedEntry, sourceSteps, turnGen)
        turnSegment += TurnSegmentItem(cleanedEntry, sourceSteps, nativeOnly = false, analysis = analysis, isLastInTurn = isLastInTurn)
        if (shouldFlushSegmentAfterAnswer(cleanedEntry, analysis, sourceSteps, isLastInTurn, isProcessAttachment, turnGen, trailingSameGen)) {
            flush()
        }
    }

    private fun shouldFlushSegmentAfterAnswer(
        entry: TimelineEntry,
        analysis: EntryAnalysis,
        sourceSteps: List<NativeExecutionStep>,
        isLastInTurn: Boolean,
        isProcessAttachment: Boolean,
        turnGen: GenerationState?,
        trailingSameGen: Boolean,
    ): Boolean {
        if (entry.replyPhase == ReplyPhase.PROGRESS) return false
        if (isProcessAttachment || trailingSameGen) return false
        if (entry.replyPhase == ReplyPhase.FINAL) return hasSuppliedFinalAnswer(entry, analysis)
        val effectiveGen = entry.executionGenerationState ?: turnGen
        if (entry.isStreaming && effectiveGen?.isTerminal() != true) return false
        return analysis.finalVisible || isCompletedAttachmentAnswer(entry, analysis, sourceSteps, isLastInTurn, effectiveGen)
    }

    private fun hasSuppliedFinalAnswer(entry: TimelineEntry, analysis: EntryAnalysis): Boolean =
        analysis.finalVisible || entry.attachments.isNotEmpty()

    private fun isCompletedAttachmentAnswer(
        entry: TimelineEntry,
        analysis: EntryAnalysis,
        sourceSteps: List<NativeExecutionStep>,
        isLastInTurn: Boolean,
        effectiveGen: GenerationState?,
    ): Boolean = isLastInTurn && !effectiveGen.isActiveExecution() &&
        entry.attachments.isNotEmpty() && sourceSteps.isEmpty() && analysis.executionCount == 0

    /** 单条助手消息的解析结果与「尾部正文」定位。 */
    internal data class EntryAnalysis(
        val entry: TimelineEntry,
        /** null 表示没有执行标记、尚未完整解析；只在段包含执行块时解析。 */
        val blocks: List<OrderedTimelineBlock>?,
        val executionCount: Int,
        val tailStartIndex: Int,
        val finalBlocks: List<TimelineBlock>,
        val finalVisible: Boolean,
    )

    /**
     * 先做廉价预扫描：没有执行标记和结构化步骤的消息只记录“是否有可见正文”，不解析 Markdown。
     */
    private fun analyse(
        entry: TimelineEntry,
        sourceSteps: List<NativeExecutionStep>,
        generation: GenerationState?,
    ): EntryAnalysis {
        if (isPlainMessage(entry, sourceSteps)) {
            return EntryAnalysis(
                entry = entry,
                blocks = null,
                executionCount = 0,
                tailStartIndex = 0,
                finalBlocks = emptyList(),
                finalVisible = entry.text.isNotBlank(),
            )
        }
        val generationState = entry.executionGenerationState ?: generation
        val terminalGeneration = generationState?.isTerminal() == true
        val streamActive = !terminalGeneration && (
            entry.isStreaming ||
                generationState == GenerationState.RUNNING ||
                generationState == GenerationState.QUEUED ||
                generationState == GenerationState.CANCEL_REQUESTED ||
                sourceSteps.any { it.status == NativeExecutionStatus.RUNNING }
            )
        return analyseParsed(entry, sourceSteps, terminalGeneration, streamActive)
    }

    private fun isPlainMessage(entry: TimelineEntry, sourceSteps: List<NativeExecutionStep>) =
        entry.timelineSteps.isEmpty() && entry.reasoning.isEmpty() && sourceSteps.isEmpty() && !mayContainExecutionMarkup(entry.text)

    internal fun analyseParsed(
        entry: TimelineEntry,
        sourceSteps: List<NativeExecutionStep>,
        terminalGeneration: Boolean,
        streamActive: Boolean,
    ): EntryAnalysis {
        val blocks = parseEntry(entry, sourceSteps, terminalGeneration, streamActive)
        var lastExecutionIndex = -1
        var executionCount = 0
        blocks.forEachIndexed { index, ordered ->
            if (isExecutionBlock(ordered.block)) {
                lastExecutionIndex = index
                executionCount++
            }
        }
        val tailStartIndex = if (lastExecutionIndex < 0) 0 else lastExecutionIndex + 1
        val finalBlocks = if (entry.explicitWholeBodyAnswer()) blocks.filterIsInstance<OrderedTimelineBlock.Other>().map { it.block }
        else blocks.drop(tailStartIndex).map { it.block }
        return EntryAnalysis(
            entry = entry,
            blocks = blocks,
            executionCount = executionCount,
            tailStartIndex = tailStartIndex,
            finalBlocks = finalBlocks,
            finalVisible = hasVisibleMarkdownContent(finalBlocks),
        )
    }

    private fun parseEntry(
        entry: TimelineEntry,
        sourceSteps: List<NativeExecutionStep>,
        terminalGeneration: Boolean,
        streamActive: Boolean,
    ): List<OrderedTimelineBlock> {
        val cacheKey = "${entry.key}@${entry.text.length}@${entry.text.hashCode()}@" +
            "${entry.reasoning.hashCode()}@${entry.timelineSteps.hashCode()}@${sourceSteps.hashCode()}@" +
            "$terminalGeneration@$streamActive@${entry.presentation?.snapshotTextLength ?: 0}"
        parsedCache[cacheKey]?.let { return it }

        val blocks = runCatching {
            buildOrderedEntryBlocks(
                entry = entry,
                nativeSteps = sourceSteps,
                terminalGeneration = terminalGeneration,
                streamActive = streamActive,
                splitReplies = parse == MarkdownParser::parse,
                parse = parse,
            )
        }.getOrElse {
            if (entry.text.isBlank()) emptyList() else listOf(OrderedTimelineBlock.Other(TimelineBlock.Paragraph(entry.text)))
        }

        parsedCache[cacheKey] = blocks
        while (parsedCache.size > MaxCachedEntries) {
            val eldest = parsedCache.keys.iterator()
            if (!eldest.hasNext()) break
            eldest.next()
            eldest.remove()
        }
        return blocks
    }

    private companion object {
        /** 解析缓存上限：够覆盖一屏多的历史消息，又不会随会话无限增长。 */
        const val MaxCachedEntries = 128
    }
}
