package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 由本次回执或同轮已保存的决策段核验，不能只按文本相似性删减正文。 */
class ExecutionSegmentPrefix private constructor(
    internal val text: String,
    internal val thoughts: List<ExecutionTimelineStep.ThinkingStep>,
    internal val toolCallIds: Set<String>,
) {
    companion object {
        fun from(preceding: List<TimelineMessage>) = ExecutionSegmentPrefix(
            preceding.flatMap { it.parts }.visibleText(),
            preceding.flatMap { it.timelineSteps }.filterIsInstance<ExecutionTimelineStep.ThinkingStep>(),
            preceding.flatMap { it.executionSteps }.mapTo(linkedSetOf()) { it.stepId },
        )
    }
}

/** 由调用方核对同一条回复后，保留决策后正文并按前缀长度修正步骤偏移。 */
fun TimelineMessage.withoutExecutionPrefix(prefix: ExecutionSegmentPrefix): TimelineMessage {
    val offset = prefix.text.length.takeIf { parts.visibleText().startsWith(prefix.text) } ?: 0
    val timeline = timelineSteps.filterNot { it is ExecutionTimelineStep.ToolCallStep && it.stepId in prefix.toolCallIds }
        .omitExecutionPrefix(offset, prefix.thoughts)
    return copy(
        parts = parts.removeTextPrefix(offset),
        rawParts = null,
        executionSteps = executionSteps.filterNot { it.stepId in prefix.toolCallIds },
        reasoning = timeline.filterIsInstance<ExecutionTimelineStep.ThinkingStep>()
            .map { MessageReasoning(it.stepId, it.text, it.bodyOffset, it.complete) },
        timelineSteps = timeline,
    )
}

private fun List<MessagePart>.visibleText(): String = filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

private fun List<MessagePart>.removeTextPrefix(length: Int): List<MessagePart> {
    var remaining = length
    return mapNotNull { part ->
        if (part !is MessagePart.Text || remaining == 0) return@mapNotNull part
        val removed = minOf(remaining, part.value.length)
        remaining -= removed
        part.value.drop(removed).takeIf(String::isNotEmpty)?.let { MessagePart.Text(it) }
    }
}

private fun List<ExecutionTimelineStep>.omitExecutionPrefix(
    offset: Int, preceding: List<ExecutionTimelineStep.ThinkingStep>,
): List<ExecutionTimelineStep> {
    var next = 0
    return mapNotNull { step ->
        val rebased = (step.bodyOffset - offset).coerceAtLeast(0)
        when (step) {
            is ExecutionTimelineStep.ToolCallStep -> step.copy(bodyOffset = rebased)
            is ExecutionTimelineStep.ThinkingStep -> {
                val expected = preceding.getOrNull(next)
                if (expected?.text == step.text && step.bodyOffset <= offset) {
                    next++
                    null
                } else step.copy(bodyOffset = rebased)
            }
        }
    }
}

/** 仅比较已读的同轮消息。旧段的调用编号、正文前缀与归档必须共同吻合。 */
internal fun List<TimelineMessage>.restoreExecutionBoundaries(): List<TimelineMessage> {
    if (none { it.endsExecutionSegment }) return this
    val previous = mutableMapOf<String, MutableList<TimelineMessage>>()
    val replacements = mutableMapOf<String, TimelineMessage>()
    for (row in this) {
        val turn = row.generationId ?: continue
        if (row.sender != "assistant") {
            previous.remove(turn)
            continue
        }
        val segments = previous.getOrPut(turn, ::mutableListOf)
        if (row.historySequence != null) restoreArchivedSegment(segments, row, replacements)
        if (row.endsExecutionSegment) segments += row
    }
    return map { replacements[it.id] ?: it }
}

private fun restoreArchivedSegment(
    segments: List<TimelineMessage>, archive: TimelineMessage, replacements: MutableMap<String, TimelineMessage>,
) {
    if (archive.executionSteps.isEmpty() || archive.hasUnverifiedBody || archive.bodyOrigin == MessageBodyOrigin.UNVERIFIED) return
    val first = archive.executionSteps.first().stepId
    val start = segments.indexOfFirst { it.executionSteps.firstOrNull()?.stepId == first }
    if (start < 0) return
    val preceding = segments.drop(start)
    if (preceding.any { it.conversationId != archive.conversationId || it.hasUnverifiedBody }) return
    val prefix = ExecutionSegmentPrefix.from(preceding)
    val calls = archive.executionSteps.take(prefix.toolCallIds.size)
    if (calls.map { it.stepId } != prefix.toolCallIds.toList()) return
    if (!archive.parts.visibleText().startsWith(prefix.text)) return
    val results = calls.associateBy { it.stepId }
    for (row in preceding) replacements[row.id] = row.mergeResults(results)
    replacements[archive.id] = archive.withoutExecutionPrefix(prefix)
}
