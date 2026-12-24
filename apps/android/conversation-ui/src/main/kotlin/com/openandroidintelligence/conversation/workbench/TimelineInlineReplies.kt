package com.openandroidintelligence.conversation.workbench

/** 将同一条宿主消息中穿插步骤的正文放在步骤之间，保留末尾回复的源消息与完整正文。 */
internal fun TimelineDisplayItem.Execution.separateInlineReplies(used: MutableSet<String>): List<TimelineDisplayItem> {
    if (run.steps.none { it is ExecutionStep.Narrative && it.bodyRange != null }) return listOf(this)
    return buildList {
        var index = 0
        var start = 0
        var processCount = 0
        var replyAnchor = "start"
        while (index < run.steps.size) {
            val narrative = run.steps[index] as? ExecutionStep.Narrative
            if (narrative?.sourceEntry == null || narrative.bodyRange == null) {
                index++
                continue
            }
            if (start < index) {
                val steps = run.steps.subList(start, index)
                add(processPart(steps, processCount++, used, keepsAnswer = false))
                replyAnchor = steps.last().inlineAnchor(index - 1)
            }
            val source = narrative.sourceEntry
            val range = narrative.bodyRange
            index = run.endOfReply(index, source.key, range)
            add(TimelineDisplayItem.Single(
                source,
                key = reserveProcessKey("${source.key}:reply:$replyAnchor:${range.first}", run, used),
                turnFileChanges = run.trailingChanges(index),
                isProcessReply = true,
                bodyRange = range,
            ))
            start = index
        }
        if (start < run.steps.size) {
            add(processPart(run.steps.subList(start, run.steps.size), processCount, used, keepsAnswer = true))
        } else if (run.hasFinalAnswer) {
            add(TimelineDisplayItem.Single(
                entry = run.finalEntry, key = run.finalAnswerKey, turnFileChanges = run.turnFileChanges, finalOnly = true,
            ))
        }
    }
}

// 同一段 Markdown 可以有多个块，不能跨过已过滤的思考拼回原文。
private fun AssistantExecutionRun.endOfReply(start: Int, key: String, range: IntRange): Int {
    var index = start
    do {
        index++
        val next = steps.getOrNull(index) as? ExecutionStep.Narrative ?: break
    } while (next.sourceEntry?.key == key && next.bodyRange == range)
    return index
}

private fun AssistantExecutionRun.trailingChanges(index: Int) =
    turnFileChanges.takeIf { index == steps.size && !hasFinalAnswer }

private fun TimelineDisplayItem.Execution.processPart(
    steps: List<ExecutionStep>, number: Int, used: MutableSet<String>, keepsAnswer: Boolean,
): TimelineDisplayItem.Execution {
    val part = run.copy(
        segmentKey = if (number == 0) run.segmentKey else reserveProcessKey(
            "${run.segmentKey}:part:${steps.first().inlineAnchor(number)}", run, used,
        ),
        steps = steps,
        stepCount = steps.count(ExecutionStep::isAction),
        failedStepCount = steps.count(ExecutionStep::hasFailure),
        interrupted = steps.any(ExecutionStep::isInterruptedStep),
        processOrigin = when (val firstAction = steps.firstOrNull(ExecutionStep::isAction)) {
            is ExecutionStep.Thought -> firstAction.presentationOrigin
            is ExecutionStep.ToolCall -> firstAction.presentationOrigin
            else -> null
        },
    )
    // 已拆出正文时，最后一张纯工具卡不能再提供整条原始消息的复制入口。
    if (keepsAnswer && run.hasFinalAnswer) return copy(run = part)
    if (keepsAnswer) return copy(run = part.copy(finalEntry = run.finalEntry.copy(text = "")))
    return copy(run = part.copy(
        finalEntry = run.finalEntry.copy(text = "", attachments = emptyList(), isStreaming = false),
        finalBlocks = emptyList(),
        isStreaming = run.isStreaming && steps.any(ExecutionStep::isActivelyStreaming),
        finalEntryIsStreaming = false,
        hasFinalAnswer = false,
        hasCompletedFinalAnswer = false,
        turnFileChanges = null,
    ))
}

private fun ExecutionStep.isAction(): Boolean = this is ExecutionStep.Thought || this is ExecutionStep.ToolCall

private fun ExecutionStep.inlineAnchor(fallback: Int): String = when (this) {
    is ExecutionStep.ToolCall -> nativeStepId?.let { "tool:$it" } ?: stepKey
    is ExecutionStep.Thought -> stepId?.let { "thought:$it" } ?: stepKey
    else -> stepKey ?: fallback.toString()
}

internal fun ExecutionStep.isActivelyStreaming(): Boolean = when (this) {
    is ExecutionStep.Thought -> entryIsStreaming && !block.isComplete
    is ExecutionStep.ToolCall -> block.isRunningForDisplay(entryIsStreaming)
    else -> false
}
