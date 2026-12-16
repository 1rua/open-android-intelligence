package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry

/**
 * 时间线展示项：要么是单条消息（普通回答 / 用户消息 / 审批 / 系统回执），
 * 一段按真实时序平铺的助手执行过程（规格 §3.1 / R3），或一张独立问答卡。
 */
sealed interface TimelineDisplayItem {
    val key: String

    /**
     * LazyColumn 的复用分池标识：同一个 key 的呈现类型变化时（单条消息转为执行段），
     * 必须让 Compose 重建子组合，而不是复用类型已经不匹配的旧节点。
     */
    val contentType: String

    data class Single(
        val entry: TimelineEntry,
        /** 仅用于列表复用；用户行升级服务端身份时，entry.key 仍保留真实消息 ID。 */
        override val key: String = entry.key,
        /** 该轮结束后归属到本条最终助手展示项的文件变动汇总；未结束或无变动时为空。 */
        val turnFileChanges: TurnFileChangeSummary? = null,
        val finalOnly: Boolean = false,
    ) : TimelineDisplayItem {
        override val contentType: String get() = "single"
    }

    data class Question(val card: AgentQuestionCard) : TimelineDisplayItem {
        override val key: String get() = "agent-question:${card.conversationId.length}:${card.conversationId}:${card.id.value}"
        override val contentType: String get() = "agent-question"
    }

    data class Execution(val run: AssistantExecutionRun, private val listKey: String? = null) : TimelineDisplayItem {
        /**
         * 原生步骤用任务与公共来源身份固定段 key，旧 markup 沿用首条消息的 key。
         * 流式增量与事实行替换成历史来源消息时，展示身份保持稳定。
         */
        override val key: String get() = listKey ?: run.segmentKey

        override val contentType: String get() = "execution"
    }
}

/**
 * 一段连续助手执行过程的聚合结果；同一 generation 可有多个展示段。
 *
 * [finalBlocks] 是 [finalEntry] 里「尾部正文之前」的最终回答块；
 * 没有最终正文时为空，宿主不应伪造回答占位。
 */
data class AssistantExecutionRun(
    /**
     * 段身份：原生步骤取任务与公共来源身份，旧 markup 取段内首条消息 key。
     *
     * LazyColumn 的展示项 key 用这个字段，而不是随最终回答变化的 [key]；
     * 否则多消息回合里 finalEntry 换成后一条时，展示项会被当成新项。
     */
    val segmentKey: String,
    val finalEntry: TimelineEntry,
    val finalBlocks: List<TimelineBlock>,
    val steps: List<ExecutionStep>,
    val stepCount: Int,
    val failedStepCount: Int,
    val interrupted: Boolean,
    val isStreaming: Boolean,
    /** 只有最终回答所在消息仍在流式时，才在最终正文末尾画光标。 */
    val finalEntryIsStreaming: Boolean,
    val hasFinalAnswer: Boolean,
    /**
     * 本回合是否已结束且输出了最终回答，与过程卡是否挂载无关：
     * 当 `!isStreaming` 且满足以下任一条件时为 `true`：
     * 1. 本执行段内部已包含最终回答（`hasFinalAnswer == true`）；
     * 2. 纯原生工具执行段紧随同回合已完成的独立最终助手回答（兼容 `[Execution, Single(final)]` 拆分契约）。
     */
    val hasCompletedFinalAnswer: Boolean = !isStreaming && hasFinalAnswer,
    /** 宿主明确提供的任务身份，与连续展示段的身份分开保存。 */
    val generationId: String? = null,
    /** 首个执行步骤的来源，后续新增步骤不改变入场资格。 */
    val processOrigin: StreamPresentationOrigin? = null,
    /** 该轮结束后归属到本执行段的文件变动汇总；未结束、无变动或已挂到后续终答气泡时为空。 */
    val turnFileChanges: TurnFileChangeSummary? = null,
    val finalAnswerKey: String = finalEntry.key,
    val answerShownSeparately: Boolean = false,
) {
    val toolCallCount: Int = steps.count { it is ExecutionStep.ToolCall }
}

/**
 * 助手执行段中的一个步骤，按真实发生时间顺序展平。
 *
 * [stepKey] 保留既有步骤标识。原生工具用 [ToolCall.timingKey] 独立记录耗时，叙述与附件不参与计时。
 */
sealed interface ExecutionStep {
    val stepKey: String?
    val entryKey: String

    data class Thought(
        val block: TimelineBlock.ThoughtBlock,
        override val entryKey: String,
        val blockIndex: Int,
        val entryIsStreaming: Boolean,
        val thoughtKey: String = "$entryKey:thought:$blockIndex",
        val stepId: String? = null,
    ) : ExecutionStep {
        override val stepKey: String
            get() = stepId?.takeIf { it.isNotBlank() }?.let { "$entryKey:thought:$it" } ?: "$entryKey#$blockIndex"
    }

    data class ToolCall(
        val block: TimelineBlock.ToolCallBlock,
        override val entryKey: String,
        val blockIndex: Int,
        val entryIsStreaming: Boolean,
        val nativeStepId: String? = null,
        val presentationOrigin: StreamPresentationOrigin? = null,
        internal val timingKey: String = toolTimingKey(entryKey, blockIndex, nativeStepId),
    ) : ExecutionStep {
        override val stepKey: String get() = nativeStepId?.let { "$entryKey:$it" } ?: "$entryKey#$blockIndex"
        val isSnapshot: Boolean get() = presentationOrigin == StreamPresentationOrigin.SNAPSHOT

        internal fun toolCallKey(segmentKey: String): String =
            toolCallPresentationKey(segmentKey, entryKey, blockIndex, nativeStepId)

        /** 原生调用已知身份但没有名称时，只参与计数。 */
        val hasVisibleCard: Boolean get() = nativeStepId == null || block.toolName.isNotBlank()
    }

    data class Narrative(
        val block: TimelineBlock,
        override val entryKey: String,
    ) : ExecutionStep {
        override val stepKey: String? get() = null
    }

    data class Attachments(val entry: TimelineEntry) : ExecutionStep {
        override val stepKey: String? get() = null
        override val entryKey: String get() = entry.key
    }
}

/** 单条消息经统一有序构建后的异构块表示，同时服务于 [TimelineDisplayModel] 与 [AssistantMessageContent]。 */
internal sealed interface OrderedTimelineBlock {
    val block: TimelineBlock

    data class Thought(
        override val block: TimelineBlock.ThoughtBlock,
        val stepId: String? = null,
    ) : OrderedTimelineBlock

    data class ToolCall(
        override val block: TimelineBlock.ToolCallBlock,
        val nativeStepId: String? = null,
        val entryStreamingOverride: Boolean? = null,
        val fromSnapshotText: Boolean = false,
    ) : OrderedTimelineBlock {
        val hasVisibleCard: Boolean get() = nativeStepId == null || block.toolName.isNotBlank()

        fun toolCallKey(entryKey: String, blockIndex: Int): String =
            toolCallPresentationKey(entryKey, entryKey, blockIndex, nativeStepId)
    }

    data class Other(
        override val block: TimelineBlock,
    ) : OrderedTimelineBlock
}

/** 步骤是否「没有成功完成」（思考未闭合、工具仍在运行但流已结束）。 */
internal fun ExecutionStep.isInterruptedStep(): Boolean = when (this) {
    is ExecutionStep.Thought -> !block.isComplete && !entryIsStreaming
    is ExecutionStep.ToolCall -> block.isRunning && !entryIsStreaming
    else -> false
}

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
    private val parse: (String) -> List<TimelineBlock> = MarkdownParser::parse,
) {
    /**
     * 解析缓存：accessOrder = true 让「最近用过的」留在尾部，
     * 超出上限时从最久未用的开始淘汰。
     */
    private val parsedCache = LinkedHashMap<String, List<OrderedTimelineBlock>>(16, 0.75f, true)

    /** 当前会话中无身份冲突的用户行，沿用首次出现的展示键。 */
    private val userItemKeys = mutableMapOf<String, String>()
    private val answerKeys = TimelineAnswerKeys()
    private data class ProcessKey(val generationId: String?, val key: String)
    private var processKeysByAnchor = emptyMap<String, List<ProcessKey>>()
    private data class ThoughtHandoff(val generationId: String, val boundaryKey: String?)
    private var thoughtHandoffKeys = emptyMap<ThoughtHandoff, String>()
    private data class ToolTimingAnchor(val userKey: String?, val callId: String)
    private data class ToolTimingAlias(val anchor: ToolTimingAnchor, val provisional: Boolean, val key: String)
    private var toolTimingAliases = emptyMap<String, ToolTimingAlias>()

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
        val hasStandaloneTurnDiff = turnFileChangesByGeneration.values.any { it.files.isNotEmpty() }
        if (entries.isEmpty() && !hasStandaloneTurnDiff) {
            resetTrackingState()
            return timelineQuestionPositions(entries, threadId, agentQuestions)[0].orEmpty().map { TimelineDisplayItem.Question(it) }
        }
        if (entries.isEmpty()) resetTrackingState()
        val stepIndex = collectTimelineNativeStepIndex(entries)
        val currentTurnKeys = resolveCurrentTurnKeys(entries, generation, generationId, stepIndex)
        val lastMessageIndexByTurn = computeLastMessageIndexByTurn(entries, stepIndex)
        val questionPositions = timelineQuestionPositions(entries, threadId, agentQuestions)
        val items = assembleDisplayItems(entries, generation, stepIndex, currentTurnKeys, lastMessageIndexByTurn, questionPositions)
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

    /** 旧消息没有任务标识时，仅在已经划定的执行段内合并同一个调用。 */
    private fun mergeUnboundToolUpdates(segment: List<TurnSegmentItem>): List<TurnSegmentItem> {
        if (segment.size < 2 || !segment.first().entry.generationId.isNullOrBlank()) return segment

        val latest = mutableMapOf<String, NativeExecutionStep>()
        var hasUpdates = false
        segment.forEach { item ->
            item.sourceSteps.forEach { step ->
                if (step.stepId.isNotBlank()) {
                    val previous = latest[step.stepId]
                    if (previous != null) hasUpdates = true
                    latest[step.stepId] = previous?.mergeDisplaySnapshot(step) ?: step
                }
            }
        }
        if (!hasUpdates) return segment

        return segment.mapNotNull { item ->
            // 首次出现的位置接纳最新内容，后续重复位置只保留其它合法内容。
            val steps = item.sourceSteps.mapNotNull { step ->
                if (step.stepId.isBlank()) step else latest.remove(step.stepId)
            }
            if (steps == item.sourceSteps) return@mapNotNull item
            val ids = steps.mapTo(hashSetOf()) { it.stepId }
            val entry = item.entry.copy(
                executionSteps = steps,
                timelineSteps = item.entry.timelineSteps.filter {
                    it !is ExecutionTimelineStep.ToolCallStep || normalizeNativeStepId(it.stepId) in ids
                },
            )
            if (steps.isEmpty() && !entry.hasReasoningSteps && entry.text.isBlank() && entry.attachments.isEmpty()) {
                null
            } else {
                item.copy(entry = entry, sourceSteps = steps, analysis = null)
            }
        }
    }

    /** 优先按共享消息或步骤衔接相邻快照，纯思考缺少共同锚点时只允许确证回合一对一交接。 */
    private fun retainProcessKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
        val usedKeys = items.filterIsInstance<TimelineDisplayItem.Single>().mapTo(hashSetOf()) { it.key }
        val segmentCounts = items.asSequence().filterIsInstance<TimelineDisplayItem.Execution>()
            .mapNotNull { it.run.generationId }.groupingBy { it }.eachCount()
        val keysFromPreviousFrame = processKeysByAnchor
        val nextKeysByAnchor = mutableMapOf<String, MutableList<ProcessKey>>()
        val nextThoughtHandoffKeys = mutableMapOf<ThoughtHandoff, String>()
        var boundaryKey: String? = null
        val resolvedItems = items.map { item ->
            if (item !is TimelineDisplayItem.Execution) {
                boundaryKey = item.segmentBoundaryKey() ?: boundaryKey
                return@map item
            }
            val run = item.run
            val anchors = processAnchors(item)
            val previousKey = anchors.firstNotNullOfOrNull { anchor ->
                previousProcessKey(keysFromPreviousFrame[anchor].orEmpty(), run.generationId, usedKeys)
            }
            val handoff = thoughtHandoff(item, segmentCounts, boundaryKey)
            val handoffKey = previousHandoffKey(item, handoff, usedKeys)
            val key = reserveProcessKey(previousKey ?: handoffKey ?: item.key, run, usedKeys)
            anchors.forEach { nextKeysByAnchor.getOrPut(it) { mutableListOf() }.add(ProcessKey(run.generationId, key)) }
            if (handoff != null && item.key.startsWith("remote-stream:")) nextThoughtHandoffKeys[handoff] = key
            if (key == item.key) item else item.copy(run = run.copy(segmentKey = key))
        }
        processKeysByAnchor = nextKeysByAnchor
        thoughtHandoffKeys = nextThoughtHandoffKeys
        return resolvedItems
    }

    private fun previousProcessKey(candidates: List<ProcessKey>, generation: String?, usedKeys: Set<String>): String? {
        val sameGeneration = candidates.filter { it.generationId == generation }
        val matches = sameGeneration.ifEmpty {
            candidates.filter { it.generationId.canShareProcessWith(generation) }
        }
        return matches.singleOrNull()?.key?.takeUnless { it in usedKeys }
    }

    private fun thoughtHandoff(
        item: TimelineDisplayItem.Execution,
        segmentCounts: Map<String, Int>,
        boundary: String?,
    ): ThoughtHandoff? {
        val run = item.run
        val generation = run.generationId ?: return null
        if (segmentCounts[generation] != 1 || generation.isBlank() || ToolCallPairing.isProvisionalGenerationId(generation)) return null
        if (run.stepCount == 0 || run.toolCallCount > 0) return null
        return ThoughtHandoff(generation, boundary)
    }

    private fun previousHandoffKey(
        item: TimelineDisplayItem.Execution,
        handoff: ThoughtHandoff?,
        usedKeys: Set<String>,
    ): String? {
        if (handoff == null || NativeExecutionStep.isTemporarySourceMessageId(item.key)) return null
        if (item.run.finalEntry.localPlaceholder || item.run.finalEntry.pendingAcceptance) return null
        return thoughtHandoffKeys[handoff]?.takeUnless { it in usedKeys }
    }

    /** 与过程键一样按相邻快照保留原生调用别名，计时以整轮为范围，允许步骤移到另一展示段。 */
    private fun retainToolTimingKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
        val current = mutableMapOf<String, ToolTimingAlias>()
        var userKey: String? = null
        for (item in items) {
            if (item is TimelineDisplayItem.Single && item.entry.isUser) userKey = item.key
            if (item !is TimelineDisplayItem.Execution) continue
            val turn = item.run.generationId
            val provisional = turn == null || ToolCallPairing.isProvisionalGenerationId(turn)
            for (step in item.run.steps) {
                if (step !is ExecutionStep.ToolCall) continue
                val callId = ToolCallPairing.normalizeCallId(step.nativeStepId) ?: continue
                current[step.timingKey] = ToolTimingAlias(ToolTimingAnchor(userKey, callId), provisional, step.timingKey)
            }
        }

        val previous = toolTimingAliases
        // 先保留还在当前快照里的身份。只在同一用户轮次内匹配一对一的临时键到正式键，审批行不改变该边界。
        val replaced = previous.filter { (key, alias) -> alias.provisional && key !in current }
            .values.groupBy { it.anchor }
        val confirmed = current.filter { (key, alias) -> !alias.provisional && key !in previous }
            .values.groupingBy { it.anchor }.eachCount()
        toolTimingAliases = current.mapValues { (key, alias) ->
            val retainedKey = previous[key]?.key ?: if (!alias.provisional && confirmed[alias.anchor] == 1) {
                replaced[alias.anchor]?.singleOrNull()?.key
            } else null
            if (retainedKey == null) alias else alias.copy(key = retainedKey)
        }

        val changedKeys = toolTimingAliases.filter { (key, alias) -> key != alias.key }
        if (changedKeys.isEmpty()) return items
        return items.map { item ->
            if (item !is TimelineDisplayItem.Execution) return@map item
            val steps = item.run.steps.map { step ->
                val alias = (step as? ExecutionStep.ToolCall)?.let { changedKeys[it.timingKey] }
                if (step is ExecutionStep.ToolCall && alias != null) step.copy(timingKey = alias.key) else step
            }
            if (steps == item.run.steps) item else item.copy(run = item.run.copy(steps = steps))
        }
    }

    /**
     * 为执行段补齐 [AssistantExecutionRun.hasCompletedFinalAnswer]：
     * 既覆盖段内自带最终正文，也覆盖纯原生工具段紧随同回合独立最终助手气泡（`[Execution, Single(final)]`）的契约。
     */
    private fun markCompletedFinalAnswers(
        items: List<TimelineDisplayItem>,
        activeTurnKeys: Set<String>,
    ): List<TimelineDisplayItem> {
        return items.mapIndexed { index, item ->
            if (item !is TimelineDisplayItem.Execution) return@mapIndexed item
            val run = item.run
            if (run.isStreaming) {
                return@mapIndexed if (run.hasCompletedFinalAnswer) {
                    item.copy(run = run.copy(hasCompletedFinalAnswer = false))
                } else {
                    item
                }
            }
            if (run.hasFinalAnswer) {
                return@mapIndexed if (run.hasCompletedFinalAnswer) {
                    item
                } else {
                    item.copy(run = run.copy(hasCompletedFinalAnswer = true))
                }
            }
            val nextSingle = items.getOrNull(index + 1) as? TimelineDisplayItem.Single
            val nextEntry = nextSingle?.entry
            val sameTurnGeneration = when {
                nextEntry == null -> false
                run.generationId != null && nextEntry.generationId != null ->
                    nextEntry.generationId == run.generationId ||
                        ToolCallPairing.isProvisionalGenerationId(run.generationId) ||
                        ToolCallPairing.isProvisionalGenerationId(nextEntry.generationId)
                else -> true
            }
            val followedByCompletedSameTurnAnswer = nextEntry != null &&
                nextEntry.isAnswerEligible() &&
                sameTurnGeneration &&
                (nextEntry.text.isNotBlank() || nextEntry.attachments.isNotEmpty()) &&
                !nextEntry.isStreaming &&
                (nextEntry.executionGenerationState == null || nextEntry.executionGenerationState.isTerminal()) &&
                !(nextEntry.key in activeTurnKeys && nextEntry.executionGenerationState == null)
            if (followedByCompletedSameTurnAnswer == run.hasCompletedFinalAnswer) {
                item
            } else {
                item.copy(run = run.copy(hasCompletedFinalAnswer = followedByCompletedSameTurnAnswer))
            }
        }
    }

    private fun retainUserItemKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
        val singleUsersByClient = items.filterIsInstance<TimelineDisplayItem.Single>()
            .filter { it.entry.isUser && it.entry.clientMessageId != null }
            .groupBy { requireNotNull(it.entry.clientMessageId).value }
            .filterValues { it.size == 1 }
        // 不跨缺失行或身份冲突保留别名，也不随历史会话无限积累。
        userItemKeys.keys.retainAll(singleUsersByClient.keys)
        val reservedKeys = items.mapTo(hashSetOf()) { it.key }
        return items.map { item ->
            if (item !is TimelineDisplayItem.Single || !item.entry.isUser) return@map item
            val clientId = item.entry.clientMessageId?.value ?: return@map item
            // 同一 client 对应多行时逐条保留真实键，不能把合法消息交给列表误合并。
            if (clientId !in singleUsersByClient) return@map item
            val firstKey = userItemKeys.getOrPut(clientId) { item.key }
            val key = if (firstKey == item.key || reservedKeys.add(firstKey)) firstKey else item.key
            // 旧别名若与另一条消息或执行段撞键，退回本行真实键并保持后续帧稳定。
            userItemKeys[clientId] = key
            item.copy(key = key)
        }
    }

    private fun buildTurnSegment(
        segment: List<TurnSegmentItem>,
        generation: GenerationState?,
    ): List<TimelineDisplayItem> {
        val allNativeOnly = segment.all { it.nativeOnly }
        val generationState = segment.firstNotNullOfOrNull { it.entry.executionGenerationState } ?: generation
        val terminalGeneration = generationState?.isTerminal() == true

        if (allNativeOnly) {
            return listOf(TimelineDisplayItem.Execution(buildUnifiedRun(segment, generation, allNativeOnly = true)))
        }

        val hasAnyExecution = segment.any(TurnSegmentItem::hasEffectiveProcess)
        if (!hasAnyExecution) {
            return visibleSingles(segment, terminalGeneration)
        }

        val run = buildUnifiedRun(segment, generation, allNativeOnly = false)
        if (run.steps.isEmpty() && !run.hasFinalAnswer) {
            return visibleSingles(segment, terminalGeneration)
        }
        return listOf(TimelineDisplayItem.Execution(run))
    }

    private fun visibleSingles(segment: List<TurnSegmentItem>, terminal: Boolean): List<TimelineDisplayItem> =
        segment.mapNotNull { item ->
            val entry = item.entry
            if (item.analysis?.blocks != null && !item.analysis.finalVisible && entry.attachments.isEmpty()) {
                return@mapNotNull null
            }
            TimelineDisplayItem.Single(if (terminal) entry.copy(isStreaming = false) else entry)
        }

    /** 旧版同条消息已带过程和末尾正文，独立工具事实仍归属这条消息的过程。 */
    private fun findLegacyFinalItem(segment: List<TurnSegmentItem>): TurnSegmentItem? {
        val index = segment.indexOfLast { !it.entry.executionFact && (it.hasEffectiveProcess || it.hasFinalText) }
        val candidate = segment.getOrNull(index) ?: return null
        if (!candidate.hasFinalText || candidate.analysis?.executionCount == 0) return null
        return candidate.takeIf { segment.drop(index + 1).none { it.hasVisibleProgress } }
    }

    private data class SegmentAnswer(val item: TurnSegmentItem, val attachmentOnly: Boolean)

    private fun selectSegmentAnswer(
        resolved: List<TurnSegmentItem>,
        allNativeOnly: Boolean,
        streamActive: Boolean,
    ): SegmentAnswer {
        if (allNativeOnly) return SegmentAnswer(resolved.first(), attachmentOnly = false)
        val explicit = resolved.lastOrNull(TurnSegmentItem::hasExplicitAnswer)
        if (explicit != null) return SegmentAnswer(explicit, isAttachmentOnlyAnswer(explicit, streamActive))
        val lastVisible = resolved.lastOrNull(TurnSegmentItem::hasVisiblePayload) ?: return SegmentAnswer(resolved.last(), false)
        val attachmentOnly = isAttachmentOnlyAnswer(lastVisible, streamActive)
        if (attachmentOnly || lastVisible.hasFinalText || lastVisible.isProcessAttachment) {
            return SegmentAnswer(lastVisible, attachmentOnly)
        }
        return SegmentAnswer(findLegacyFinalItem(resolved) ?: resolved.last(), false)
    }

    private fun isAttachmentOnlyAnswer(item: TurnSegmentItem, streamActive: Boolean): Boolean {
        if (item.nativeOnly || item.isProgress || item.hasFinalText || item.entry.attachments.isEmpty()) return false
        return item.isFinal || item.isLastInTurn && !streamActive
    }

    /**
     * 统一执行段构建器：无论段内是纯原生工具、纯思考、单条异构混合还是跨条交错（思考1 -> 工具A -> 思考2 -> 工具B），
     * 全部通过唯一有序循环展平到 [AssistantExecutionRun.steps]，绝不按类型拆分归堆。
     */
    private fun buildUnifiedRun(
        segment: List<TurnSegmentItem>,
        generation: GenerationState?,
        allNativeOnly: Boolean,
    ): AssistantExecutionRun {
        val generationId = segment.firstNotNullOfOrNull { it.entry.generationId?.takeIf { id -> id.isNotBlank() } }
        val explicitGenerationState = segment.firstNotNullOfOrNull { it.entry.executionGenerationState }
        val effectiveGenerationState = explicitGenerationState ?: generation.takeUnless { allNativeOnly }
        val terminalGeneration = effectiveGenerationState?.isTerminal() == true
        val allNativeSteps = segment.flatMap { it.sourceSteps }
        val streamActive = isProcessStreaming(segment, allNativeSteps, effectiveGenerationState)
        val resolved = segment.map { item -> resolveProcessItem(item, terminalGeneration, streamActive) }

        val (finalItem, attachmentOnlyAnswer) = selectSegmentAnswer(resolved, allNativeOnly, streamActive)
        val finalEntry = finalItem.entry
        val hasFinalAnswer = attachmentOnlyAnswer || finalItem.hasFinalText
        val finalBlocks = if (hasFinalAnswer && !attachmentOnlyAnswer) finalItem.analysis?.finalBlocks.orEmpty() else emptyList()
        val steps = TimelineExecutionSteps(generationId, terminalGeneration, streamActive)
        resolved.forEach { item -> steps.append(item, item === finalItem && hasFinalAnswer) }
        val result = steps.finish(allNativeOnly, allNativeSteps)
        val stableFinal = finalEntry.withFinalStreamingState(streamActive, allNativeOnly)

        return AssistantExecutionRun(
            segmentKey = segment.first().processKey(generationId),
            finalEntry = stableFinal,
            finalBlocks = finalBlocks,
            steps = result.steps,
            stepCount = result.stepCount,
            failedStepCount = result.failedCount,
            interrupted = result.interrupted,
            isStreaming = streamActive,
            finalEntryIsStreaming = !allNativeOnly && finalEntry.isStreaming && streamActive,
            hasFinalAnswer = hasFinalAnswer,
            generationId = generationId,
            processOrigin = result.origin,
        )
    }

    private fun resolveProcessItem(item: TurnSegmentItem, terminal: Boolean, streaming: Boolean): TurnSegmentItem {
        if (item.nativeOnly || item.analysis?.blocks != null) return item
        return item.copy(analysis = analyseParsed(item.entry, item.sourceSteps, terminal, streaming))
    }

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
        if (entry.timelineSteps.isEmpty() &&
            entry.reasoning.isEmpty() &&
            sourceSteps.isEmpty() &&
            !mayContainExecutionMarkup(entry.text)
        ) {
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

    private fun analyseParsed(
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

private fun TimelineEntry.withFinalStreamingState(streamActive: Boolean, nativeOnly: Boolean): TimelineEntry =
    if (!streamActive && isStreaming && !nativeOnly) copy(isStreaming = false) else this

internal fun normalizeNativeStepId(stepId: String): String =
    ToolCallPairing.normalizeCallId(stepId) ?: stepId

/** 原生调用用稳定执行段限定作用域，旧格式沿用消息与块位置。 */
private fun toolCallPresentationKey(
    segmentKey: String,
    entryKey: String,
    blockIndex: Int,
    nativeStepId: String?,
): String = ToolCallPairing.normalizeCallId(nativeStepId)?.let { "tool:call:${segmentKey.length}:$segmentKey:$it" }
    ?: "tool:block:${entryKey.length}:$entryKey:$blockIndex"

/** 长度前缀固定轮次与调用 ID 的字符边界，旧格式继续使用消息与块位置。 */
internal fun toolTimingKey(entryKey: String, blockIndex: Int, nativeStepId: String?, turn: String? = null): String =
    ToolCallPairing.normalizeCallId(nativeStepId)?.let { callId ->
        val scope = if (turn == null) "entry:$entryKey" else "turn:$turn"
        "tool:timing:${scope.length}:$scope:$callId"
    } ?: "$entryKey#$blockIndex"

internal fun TimelineEntry.toolOrigin(nativeStepId: String?): StreamPresentationOrigin? {
    val metadata = presentation ?: return null
    if (nativeStepId == null) return metadata.origin
    // 正文是实时的，也不能据此推断同一行的原生工具来自实时流。
    return ToolCallPairing.normalizeCallId(nativeStepId)?.let(metadata.toolOrigins::get)
        ?: metadata.origin.takeIf { it == StreamPresentationOrigin.SNAPSHOT }
}

internal fun TimelineEntry.executionOrigin(block: OrderedTimelineBlock): StreamPresentationOrigin? = when (block) {
    is OrderedTimelineBlock.Thought -> presentation?.origin
    is OrderedTimelineBlock.ToolCall -> if (block.fromSnapshotText) StreamPresentationOrigin.SNAPSHOT else toolOrigin(block.nativeStepId)
    is OrderedTimelineBlock.Other -> null
}

internal fun TimelineEntry.hasPotentialExecutionBlocks(): Boolean =
    hasExecutionSteps || hasReasoningSteps || mayContainExecutionMarkup(text)

internal fun TimelineEntry.orderedAssistantBlocks(): List<OrderedTimelineBlock> = runCatching {
    buildOrderedEntryBlocks(entry = this, nativeSteps = allNativeSteps())
}.getOrElse {
    if (text.isBlank()) emptyList() else listOf(OrderedTimelineBlock.Other(TimelineBlock.Paragraph(text)))
}

/** 保留等待补名的空名称，避免领域快照合并为两份空名称补出通用标签。 */
internal fun NativeExecutionStep.mergeDisplaySnapshot(incoming: NativeExecutionStep): NativeExecutionStep {
    val merged = applyNewerSnapshot(incoming)
    return if (toolName.isBlank() && incoming.toolName.isBlank()) merged.copy(toolName = "") else merged
}

internal fun TimelineEntry.allNativeSteps(): List<NativeExecutionStep> {
    val combined = linkedMapOf<String, NativeExecutionStep>()
    fun addNativeStep(rawStep: NativeExecutionStep) {
        val cleanId = normalizeNativeStepId(rawStep.stepId)
        if (cleanId.isBlank() && rawStep.toolName.isBlank()) return
        val step = if (rawStep.stepId == cleanId) rawStep else rawStep.copy(stepId = cleanId)
        combined[cleanId] = combined[cleanId]?.mergeDisplaySnapshot(step) ?: step
    }
    timelineSteps.forEach { step ->
        if (step is ExecutionTimelineStep.ToolCallStep) addNativeStep(step.step)
    }
    executionSteps.forEach(::addNativeStep)
    return combined.values.toList()
}

internal fun nativeStepToToolCallBlock(
    step: NativeExecutionStep,
    effectiveStatus: NativeExecutionStatus = step.status,
): TimelineBlock.ToolCallBlock = TimelineBlock.ToolCallBlock(
    toolName = step.toolName,
    command = step.arguments,
    output = step.output,
    isSuccess = effectiveStatus != NativeExecutionStatus.FAILED,
    isRunning = effectiveStatus == NativeExecutionStatus.RUNNING,
    executionStatus = effectiveStatus,
)

/** 统一有序块投影：供流式思考驱动与测试共用同一块序，不再拆分思考与工具。 */
internal fun structuredTimelineBlocks(
    entry: TimelineEntry,
    parse: (String) -> List<TimelineBlock> = MarkdownParser::parse,
): List<TimelineBlock> = buildOrderedEntryBlocks(
    entry = entry,
    nativeSteps = if (entry.timelineSteps.isNotEmpty()) entry.executionSteps else emptyList(),
    terminalGeneration = entry.executionGenerationState?.isTerminal() == true,
    streamActive = entry.isStreaming,
    parse = parse,
).map { it.block }

/**
 * 时间线展示项缓存：同一批 entries 只重算一次，会话切换 / 流式增量时重建。
 */
@Composable
fun rememberTimelineDisplayItems(
    entries: List<TimelineEntry>,
    threadId: String? = null,
    generation: GenerationState? = null,
    generationId: String? = null,
    agentQuestions: List<AgentQuestionCard> = emptyList(),
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
): List<TimelineDisplayItem> {
    // 解析缓存与用户展示身份属于当前会话，换会话时重建。
    val model = remember(threadId) { TimelineDisplayModel() }
    return remember(model, entries, generation, generationId, turnFileChangesByGeneration, agentQuestions) {
        model.build(entries, generation, generationId, turnFileChangesByGeneration, threadId, agentQuestions)
    }
}

/** 只有明确终态才强制结束流式判定；OUTCOME_UNKNOWN/UNSUPPORTED 仍可能继续输出。 */
internal fun GenerationState.isTerminal(): Boolean =
    this == GenerationState.COMPLETED ||
        this == GenerationState.FAILED ||
        this == GenerationState.CANCELLED

/** 是否仍处于运行、排队或取消确认中的活跃生成态。 */
internal fun GenerationState?.isActiveExecution(): Boolean =
    this == GenerationState.RUNNING ||
        this == GenerationState.QUEUED ||
        this == GenerationState.CANCEL_REQUESTED

/** 只有助手消息或明确的执行事实能进入执行段，审批与系统导航行始终独立。 */
internal fun isExecutionEligible(entry: TimelineEntry): Boolean =
    !entry.failureDiagnostic && !entry.isUser && (entry.sender == "assistant" || entry.executionFact) &&
        entry.approval == null && entry.systemThreadId == null

/**
 * 廉价预扫描：只有可能包含执行块的消息才需要完整 Markdown 解析。
 *
 * `$ adb` 是普通 bash 围栏升格工具卡的兼容路径；保守地包含它，避免漏掉工具卡。
 */
internal fun mayContainExecutionMarkup(text: String): Boolean =
    text.contains("<think", ignoreCase = true) ||
        text.contains("<tool_call", ignoreCase = true) ||
        text.contains("```tool_call", ignoreCase = true) ||
        text.contains("```tool:", ignoreCase = true) ||
        text.contains("\$ adb", ignoreCase = true)

/** 执行块：思考与工具调用。步骤计数与执行段判定都以它为准。 */
internal fun isExecutionBlock(block: TimelineBlock): Boolean =
    block is TimelineBlock.ThoughtBlock || block is TimelineBlock.ToolCallBlock

/** 块列表里是否存在「真正看得见的内容」（空段落、纯分割线、空列表都不算最终回答）。 */
internal fun hasVisibleMarkdownContent(blocks: List<TimelineBlock>): Boolean =
    blocks.any(TimelineBlock::hasVisibleContent)
