package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.TurnSegmentItem

internal fun isProcessStreaming(
    segment: List<TurnSegmentItem>,
    nativeSteps: List<NativeExecutionStep>,
    generation: GenerationState?,
): Boolean {
    if (generation?.isTerminal() == true) return false
    return generation.isActiveExecution() || segment.any { it.entry.isStreaming } ||
        nativeSteps.any { it.status == NativeExecutionStatus.RUNNING }
}

internal fun TurnSegmentItem.processKey(generation: String?): String {
    val source = sourceSteps.firstOrNull()?.sourceMessageId?.takeIf(String::isNotBlank)
    return if (generation != null && source != null) "execution:$generation:$source" else entry.key
}

internal fun String?.canShareProcessWith(other: String?): Boolean =
    this == null || other == null || ToolCallPairing.isProvisionalGenerationId(this) ||
        ToolCallPairing.isProvisionalGenerationId(other)

internal fun reserveProcessKey(candidate: String, run: AssistantExecutionRun, used: MutableSet<String>): String {
    if (used.add(candidate)) return candidate
    val base = "$candidate:${run.steps.firstNotNullOfOrNull { it.stepKey } ?: run.finalEntry.key}"
    var key = base
    var suffix = 1
    while (!used.add(key)) key = "$base:${suffix++}"
    return key
}

/** 同一段只按块的顺序追加步骤，工具更新和叙述均保留原位置。 */
internal class TimelineExecutionSteps(
    private val generation: String?,
    private val terminal: Boolean,
    private val streaming: Boolean,
) {
    data class Result(
        val steps: List<ExecutionStep>,
        val stepCount: Int,
        val failedCount: Int,
        val interrupted: Boolean,
        val origin: StreamPresentationOrigin?,
    )

    private val taskKey = generation?.let { "execution:$it" }
    private val steps = mutableListOf<ExecutionStep>()
    private var nativeToolOrdinal = 0
    private var stepCount = 0
    private var origin: StreamPresentationOrigin? = null

    fun append(item: TurnSegmentItem, finalAnswer: Boolean) {
        val entry = item.entry
        if (item.nativeOnly) {
            item.sourceSteps.forEach { appendNativeStep(entry, it) }
            return
        }
        if (!finalAnswer && entry.attachments.isNotEmpty()) steps += ExecutionStep.Attachments(entry)
        val suppressNarrative = finalAnswer && entry.explicitWholeBodyAnswer()
        val analysis = requireNotNull(item.analysis)
        val blocks = requireNotNull(analysis.blocks)
        val processBlocks = if (finalAnswer && !suppressNarrative) blocks.take(analysis.tailStartIndex) else blocks
        appendOrderedBlocks(entry, processBlocks, suppressNarrative)
    }

    private fun appendOrderedBlocks(
        entry: TimelineEntry, blocks: List<OrderedTimelineBlock>, suppressNarrative: Boolean,
    ) {
        var thoughtOrdinal = 0
        blocks.forEachIndexed { index, block ->
            when (block) {
                is OrderedTimelineBlock.Thought -> appendThought(entry, block, index, thoughtOrdinal++)
                is OrderedTimelineBlock.ToolCall -> appendTool(entry, block.block, block.nativeStepId, index, entry.executionOrigin(block))
                is OrderedTimelineBlock.Other -> if (!suppressNarrative && !block.isBlankParagraph()) {
                    val range = block.bodyRange
                    steps += ExecutionStep.Narrative(block.block, entry.key, entry.takeIf { range != null }, range)
                }
            }
        }
    }

    fun finish(nativeOnly: Boolean, nativeSteps: List<NativeExecutionStep>): Result {
        val failedCount = if (nativeOnly) nativeSteps.count { it.status == NativeExecutionStatus.FAILED }
        else steps.count(ExecutionStep::hasFailure)
        val interrupted = !nativeOnly && steps.any(ExecutionStep::isInterruptedStep)
        return Result(steps, stepCount, failedCount, interrupted, origin)
    }

    private fun appendThought(entry: TimelineEntry, block: OrderedTimelineBlock.Thought, index: Int, ordinal: Int) {
        val thought = ExecutionStep.Thought(
            block = block.block,
            entryKey = entry.key,
            blockIndex = index,
            entryIsStreaming = entry.isStreaming && streaming,
            thoughtKey = "${entry.key}:thought:$ordinal",
            stepId = block.stepId,
            presentationOrigin = entry.executionOrigin(block),
        )
        appendCountedStep(thought, thought.presentationOrigin)
    }

    private fun appendNativeStep(entry: TimelineEntry, step: NativeExecutionStep) {
        val status = if (terminal && step.status == NativeExecutionStatus.RUNNING) NativeExecutionStatus.UNKNOWN else step.status
        appendTool(entry, nativeStepToToolCallBlock(step, status), step.stepId, 0, entry.toolOrigin(step.stepId))
    }

    private fun appendTool(
        entry: TimelineEntry,
        block: TimelineBlock.ToolCallBlock,
        nativeStepId: String?,
        index: Int,
        origin: StreamPresentationOrigin?,
    ) {
        val blockIndex = if (nativeStepId != null) nativeToolOrdinal++ else index
        val entryKey = if (nativeStepId != null) taskKey ?: entry.key else entry.key
        val running = if (nativeStepId != null) block.isRunning else entry.isStreaming
        val tool = ExecutionStep.ToolCall(
            block = block,
            entryKey = entryKey,
            blockIndex = blockIndex,
            entryIsStreaming = streaming && running,
            nativeStepId = nativeStepId,
            presentationOrigin = origin,
            timingKey = toolTimingKey(entry.key, blockIndex, nativeStepId, generation),
        )
        appendCountedStep(tool, origin)
    }

    private fun appendCountedStep(step: ExecutionStep, stepOrigin: StreamPresentationOrigin?) {
        if (stepCount == 0) origin = stepOrigin
        stepCount++
        steps += step
    }
}

private fun OrderedTimelineBlock.Other.isBlankParagraph(): Boolean =
    (block as? TimelineBlock.Paragraph)?.text?.isBlank() == true

internal fun ExecutionStep.hasFailure(): Boolean = when (this) {
    is ExecutionStep.ToolCall -> !block.isSuccess || isInterruptedStep()
    is ExecutionStep.Thought -> isInterruptedStep()
    else -> false
}
