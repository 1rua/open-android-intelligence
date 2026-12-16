package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.TimelineEntry

internal fun parseTimelineBody(
    entry: TimelineEntry,
    start: Int,
    end: Int,
    parse: (String) -> List<TimelineBlock>,
): List<OrderedTimelineBlock> {
    val blocks = parse(entry.text.substring(start, end))
    val restoredTools = restoredToolBlocks(entry, start, end, blocks, parse)
    var toolIndex = 0
    return blocks.mapNotNull { block ->
        when (block) {
            is TimelineBlock.Paragraph -> if (block.text.isBlank()) null else OrderedTimelineBlock.Other(block)
            is TimelineBlock.ThoughtBlock -> block.visibleThought()?.let { OrderedTimelineBlock.Thought(it) }
            is TimelineBlock.ToolCallBlock -> OrderedTimelineBlock.ToolCall(block, fromSnapshotText = toolIndex++ < restoredTools)
            else -> OrderedTimelineBlock.Other(block)
        }
    }
}

private fun restoredToolBlocks(
    entry: TimelineEntry,
    start: Int,
    end: Int,
    blocks: List<TimelineBlock>,
    parse: (String) -> List<TimelineBlock>,
): Int {
    val snapshotEnd = entry.presentation?.snapshotTextLength ?: 0
    // 追加正文时复用同一解析规则，匹配在恢复前缀里已经出现的工具块。
    return when {
        snapshotEnd <= start -> 0
        snapshotEnd >= end -> blocks.size
        blocks.none { it is TimelineBlock.ToolCallBlock } -> 0
        else -> parse(entry.text.substring(start, snapshotEnd)).count { it is TimelineBlock.ToolCallBlock }
    }
}

/** 流式空开始保留在事实层，只有出现可读文本后才进入展示块。 */
internal fun TimelineBlock.ThoughtBlock.visibleThought(): TimelineBlock.ThoughtBlock? {
    val cleaned = ContextInjectionFilter.sanitizeText(thought, streaming = !isComplete)
    if (cleaned.isBlank() || !hasVisibleMarkdownContent(MarkdownParser.parseNarrative(cleaned))) return null
    return if (cleaned == thought.trim()) this else copy(thought = cleaned)
}

internal fun TimelineEntry.explicitWholeBodyAnswer(): Boolean =
    replyPhase == ReplyPhase.FINAL && !mayContainExecutionMarkup(text)

internal fun processAnchors(item: TimelineDisplayItem.Execution): Set<String> = buildSet {
    add("row:${item.key}")
    item.run.steps.forEach { step ->
        when (step) {
            is ExecutionStep.Thought -> step.stepId?.takeIf { it.isNotBlank() }?.let { add("thought:$it") }
            is ExecutionStep.ToolCall -> ToolCallPairing.normalizeCallId(step.nativeStepId)?.let { add("tool:$it") }
            else -> Unit
        }
    }
}

/** 按正文偏移和原始块索引交错投影文本、思考与工具。 */
internal fun buildOrderedEntryBlocks(
    entry: TimelineEntry,
    nativeSteps: List<NativeExecutionStep> = entry.executionSteps,
    terminalGeneration: Boolean = entry.executionGenerationState?.isTerminal() == true,
    streamActive: Boolean = entry.isStreaming && !terminalGeneration,
    parse: (String) -> List<TimelineBlock> = MarkdownParser::parse,
): List<OrderedTimelineBlock> {
    val nativeById = nativeSteps.associateBy { normalizeNativeStepId(it.stepId) }
    val steps = entry.unifiedTimelineSteps(nativeSteps)
    if (steps.isEmpty()) return parseTimelineBody(entry, 0, entry.text.length, parse)
    val emittedToolIds = hashSetOf<String>()
    var offset = 0
    return buildList {
        for (step in steps) {
            val block = renderOrderedStep(step, emittedToolIds, nativeById, terminalGeneration, streamActive) ?: continue
            val next = step.bodyOffset.coerceIn(offset, entry.text.length)
            if (entry.text.hasNonWhitespace(offset, next)) addAll(parseTimelineBody(entry, offset, next, parse))
            add(block)
            offset = next
        }
        if (entry.text.hasNonWhitespace(offset, entry.text.length)) {
            addAll(parseTimelineBody(entry, offset, entry.text.length, parse))
        }
    }
}

private fun String.hasNonWhitespace(start: Int, end: Int): Boolean = (start until end).any { !this[it].isWhitespace() }

private fun renderOrderedStep(
    step: ExecutionTimelineStep,
    emittedToolIds: MutableSet<String>,
    nativeById: Map<String, NativeExecutionStep>,
    terminalGeneration: Boolean,
    streamActive: Boolean,
): OrderedTimelineBlock? = when (step) {
    is ExecutionTimelineStep.ThinkingStep -> TimelineBlock.ThoughtBlock(step.text, step.complete)
        .visibleThought()?.let { OrderedTimelineBlock.Thought(it, step.stepId) }
    is ExecutionTimelineStep.ToolCallStep -> renderOrderedTool(step, emittedToolIds, nativeById, terminalGeneration, streamActive)
}

private fun renderOrderedTool(
    step: ExecutionTimelineStep.ToolCallStep,
    emittedToolIds: MutableSet<String>,
    nativeById: Map<String, NativeExecutionStep>,
    terminalGeneration: Boolean,
    streamActive: Boolean,
): OrderedTimelineBlock.ToolCall? {
    val id = ToolCallPairing.normalizeCallId(step.stepId)
    if (id == null && step.step.toolName.isBlank()) return null
    if (id != null && !emittedToolIds.add(id)) return null
    val resolved = nativeById[normalizeNativeStepId(step.stepId)]?.let(step.step::mergeDisplaySnapshot) ?: step.step
    val status = if (terminalGeneration && resolved.status == NativeExecutionStatus.RUNNING) {
        NativeExecutionStatus.UNKNOWN
    } else resolved.status
    return OrderedTimelineBlock.ToolCall(
        block = nativeStepToToolCallBlock(resolved, status),
        nativeStepId = resolved.stepId,
        entryStreamingOverride = streamActive && status == NativeExecutionStatus.RUNNING,
    )
}

private fun TimelineEntry.unifiedTimelineSteps(nativeSteps: List<NativeExecutionStep>): List<ExecutionTimelineStep> {
    val base = timelineStepsWithLegacyReasoning()
    val existingTools = base.filterIsInstance<ExecutionTimelineStep.ToolCallStep>()
        .mapTo(hashSetOf()) { normalizeNativeStepId(it.stepId) }
    val extraNative = nativeSteps.filterNot { normalizeNativeStepId(it.stepId) in existingTools }
    if (extraNative.isEmpty()) return base.sortedWith(stepOrder)
    val orderIndex = (base.maxOfOrNull { it.orderIndex } ?: -1) + 1
    val offset = base.maxOfOrNull { it.bodyOffset } ?: 0
    val extras = extraNative.mapIndexed { index, step -> ExecutionTimelineStep.ToolCallStep(step, offset, orderIndex + index) }
    return (base + extras).sortedWith(stepOrder)
}

private fun TimelineEntry.timelineStepsWithLegacyReasoning(): List<ExecutionTimelineStep> {
    if (timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep } || reasoning.isEmpty()) return timelineSteps
    val thoughts = reasoning.mapIndexed { index, r ->
        ExecutionTimelineStep.ThinkingStep(r.id, r.text, r.bodyOffset, r.complete, index)
    }
    return thoughts + timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map {
        it.copy(orderIndex = it.orderIndex + thoughts.size)
    }
}

private val stepOrder = compareBy<ExecutionTimelineStep>({ it.bodyOffset }, { it.orderIndex })
