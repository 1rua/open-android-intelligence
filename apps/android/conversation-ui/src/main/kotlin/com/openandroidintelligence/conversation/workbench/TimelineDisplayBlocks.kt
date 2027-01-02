package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.gateway.remote.question.withoutSecretQuestionOutput

internal fun TimelineEntry.withFinalStreamingState(streamActive: Boolean, nativeOnly: Boolean): TimelineEntry =
    if (!streamActive && isStreaming && !nativeOnly) copy(isStreaming = false) else this

internal fun normalizeNativeStepId(stepId: String): String =
    ToolCallPairing.normalizeCallId(stepId) ?: stepId

/** 原生调用用稳定执行段限定作用域，旧格式沿用消息与块位置。 */
internal fun toolCallPresentationKey(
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
    // 旧版镜像可能仍保留完整的原生工具输出。
    output = step.withoutSecretQuestionOutput().output,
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
        ((text.contains("```") || text.contains("~~~")) && toolFenceMarker.containsMatchIn(text)) ||
        text.contains("\$ adb", ignoreCase = true)

// 围栏可使用反引号或波浪线，语言标记前允许留空格。连续更长的围栏从最后三个字符匹配。
private val toolFenceMarker = Regex("""(?:```|~~~)[\p{Z}\t\f]*tool(?:_call|:)""", RegexOption.IGNORE_CASE)

/** 执行块：思考与工具调用。步骤计数与执行段判定都以它为准。 */
internal fun isExecutionBlock(block: TimelineBlock): Boolean =
    block is TimelineBlock.ThoughtBlock || block is TimelineBlock.ToolCallBlock

/** 块列表里是否存在「真正看得见的内容」（空段落、纯分割线、空列表都不算最终回答）。 */
internal fun hasVisibleMarkdownContent(blocks: List<TimelineBlock>): Boolean =
    blocks.any(TimelineBlock::hasVisibleContent)
