package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 思考的空开始帧留给协议解析器，在后续补齐文本前不计入可见步骤。 */
internal fun ExecutionTimelineStep.readable(): Boolean =
    this !is ExecutionTimelineStep.ThinkingStep || text.isNotBlank()

internal fun TimelineMessage.withReadableReasoning(): TimelineMessage {
    if (reasoning.none { it.text.isBlank() } && timelineSteps.all { it.readable() }) return this
    return copy(
        reasoning = reasoning.filter { it.text.isNotBlank() },
        timelineSteps = timelineSteps.filter { it.readable() },
    )
}

internal fun List<MessageReasoning>.rebaseReadableReasoning(rebase: (Int) -> Int): List<MessageReasoning> =
    filter { it.text.isNotBlank() }.map { item ->
        val offset = rebase(item.bodyOffset)
        if (offset == item.bodyOffset) item else item.copy(bodyOffset = offset)
    }

internal fun List<ExecutionTimelineStep>.rebaseReadableSteps(rebase: (Int) -> Int): List<ExecutionTimelineStep> =
    filter { it.readable() }.map { it.withBodyOffset(rebase(it.bodyOffset)) }
