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
    splitReplies: Boolean,
): List<OrderedTimelineBlock> {
    val text = entry.text.substring(start, end)
    // 仅在拆分混合正文时记录原文位置。流式观察思考、计时等调用方无需收集或重新解析。
    val trace = if (splitReplies && mayContainExecutionMarkup(text)) MarkdownParseTrace() else null
    val blocks = if (trace == null) parse(text) else MarkdownParser.parseTraced(text, trace, offset = start)
    val restoredTools = restoredToolBlocks(entry, start, end, blocks, parse)
    val bodyRanges = trace?.let { narrativeBodyRanges(it, start, end, blocks) }
    val whole = (start until end).takeIf { splitReplies && trace == null && blocks.none(::isExecutionBlock) }
    return blocks.inTimelineOrder(restoredTools) { index -> bodyRanges?.get(index) ?: whole }
}

private inline fun List<TimelineBlock>.inTimelineOrder(
    restoredTools: Int, range: (Int) -> IntRange?,
): List<OrderedTimelineBlock> {
    var toolIndex = 0
    return mapIndexedNotNull { index, block ->
        when (block) {
            is TimelineBlock.Paragraph -> if (block.text.isBlank()) null else OrderedTimelineBlock.Other(block, range(index))
            is TimelineBlock.ThoughtBlock -> block.visibleThought()?.let { OrderedTimelineBlock.Thought(it) }
            is TimelineBlock.ToolCallBlock -> OrderedTimelineBlock.ToolCall(block, fromSnapshotText = toolIndex++ < restoredTools)
            else -> OrderedTimelineBlock.Other(block, range(index))
        }
    }
}

private fun narrativeBodyRanges(
    trace: MarkdownParseTrace, start: Int, end: Int, blocks: List<TimelineBlock>,
): Map<Int, IntRange> {
    // 分隔线等块可能共用实例。只按执行块的原文位置划分相邻正文，过滤后的思考也要隔开两段。
    val ranges = mutableMapOf<Int, IntRange>()
    var first = 0
    var offset = start
    blocks.forEachIndexed { index, block ->
        if (isExecutionBlock(block)) {
            val source = trace.blocks[block]?.source ?: return emptyMap()
            for (part in first until index) ranges[part] = offset until source.start
            first = index + 1
            offset = source.end
        }
    }
    for (part in first until blocks.size) ranges[part] = offset until end
    return ranges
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

/** 终答标记不能抹掉已确认的正文内步骤。只有首尾附带步骤时才把整段作为终答。 */
internal fun TimelineEntry.explicitWholeBodyAnswer(): Boolean =
    replyPhase == ReplyPhase.FINAL && !mayContainExecutionMarkup(text) &&
        timelineSteps.none { it.bodyOffset in 1 until text.length } &&
        reasoning.none { it.bodyOffset in 1 until text.length }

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
    splitReplies: Boolean = false,
    parse: (String) -> List<TimelineBlock> = MarkdownParser::parse,
): List<OrderedTimelineBlock> {
    val nativeById = nativeSteps.associateBy { normalizeNativeStepId(it.stepId) }
    val steps = entry.unifiedTimelineSteps(nativeSteps)
    if (steps.isEmpty()) return parseTimelineBody(entry, 0, entry.text.length, parse, splitReplies)
    val emittedToolIds = hashSetOf<String>()
    var offset = 0
    return buildList {
        for (step in steps) {
            val block = renderOrderedStep(step, emittedToolIds, nativeById, terminalGeneration, streamActive) ?: continue
            val next = step.bodyOffset.coerceIn(offset, entry.text.length)
            if (entry.text.hasNonWhitespace(offset, next)) addAll(parseTimelineBody(entry, offset, next, parse, splitReplies))
            add(block)
            offset = next
        }
        if (entry.text.hasNonWhitespace(offset, entry.text.length)) {
            addAll(parseTimelineBody(entry, offset, entry.text.length, parse, splitReplies))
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
