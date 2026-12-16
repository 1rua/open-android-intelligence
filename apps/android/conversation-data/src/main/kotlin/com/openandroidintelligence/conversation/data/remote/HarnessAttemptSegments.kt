package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

/** 同一次 Harness 尝试的块按首次出现所属的执行段投影。 */
internal class HarnessAttemptSegments {
    private val frozen = linkedMapOf<String, LinkedHashMap<String, String>>()
    private val byArchive = linkedMapOf<String, HarnessArchivePrefix>()

    fun tail(attempt: String): String {
        val count = frozen[attempt]?.values?.distinct()?.size ?: 0
        return if (count == 0) "remote-stream:$attempt" else "remote-stream-segment:${attempt.length}:$attempt:$count"
    }

    fun freeze(attempt: String, content: AssistantContent): String? {
        val keys = frozen.getOrPut(attempt, ::linkedMapOf)
        val rowId = tail(attempt)
        val newKeys = content.blockKeys() - keys.keys
        if (newKeys.isEmpty()) return null
        newKeys.forEach { keys[it] = rowId }
        return rowId
    }

    fun freezeVisible(
        attempts: Map<String, AssistantContent>, rows: Map<String, TimelineMessage>,
        isInTurn: (TimelineMessage) -> Boolean,
    ): List<String> = attempts.mapNotNull { (attempt, content) ->
        rows[tail(attempt)]?.takeIf(isInTurn)?.let { freeze(attempt, content) }
    }

    fun sections(attempt: String, content: AssistantContent): Map<String, AssistantContent> {
        val tailId = tail(attempt)
        val owners = frozen[attempt] ?: return mapOf(tailId to content)
        val grouped = content.bySection { owners[it] ?: tailId }
        // 显式隐藏的块可能让旧段变空，仍要投影以撤下旧行。
        return (owners.values + tailId).distinct().associateWith { grouped[it] ?: AssistantContent() }
    }

    fun frozenRows(attempt: String): List<String> = frozen[attempt]?.values?.distinct().orEmpty()

    fun rowIds(attempt: String): List<String> = frozenRows(attempt) + tail(attempt)

    fun clear(attempt: String) {
        frozen.remove(attempt)
    }

    fun rememberArchive(messageId: String, preceding: List<TimelineMessage>) {
        if (preceding.isEmpty()) return
        byArchive[messageId] = HarnessArchivePrefix(
            preceding.flatMap { it.parts }.visibleText(),
            preceding.flatMap { it.timelineSteps }.filterIsInstance<ExecutionTimelineStep.ThinkingStep>(),
            preceding.flatMap { it.executionSteps }.mapTo(hashSetOf()) { it.stepId },
        )
        if (byArchive.size > 4096) byArchive.remove(byArchive.keys.first())
    }

    fun omitArchivedPrefix(message: TimelineMessage): TimelineMessage {
        val preceding = byArchive[message.id] ?: return message
        return message.withoutHarnessSegmentPrefix(preceding)
    }
}

private data class HarnessArchivePrefix(
    val text: String,
    val thoughts: List<ExecutionTimelineStep.ThinkingStep>,
    val toolCallIds: Set<String>,
)

/** 同一次尝试的提交回执证明已显示的前缀与归档所指的回复相同。 */
private fun TimelineMessage.withoutHarnessSegmentPrefix(prefix: HarnessArchivePrefix): TimelineMessage {
    val offset = prefix.text.length.takeIf { parts.visibleText().startsWith(prefix.text) } ?: 0
    val timeline = timelineSteps.filterNot { it is ExecutionTimelineStep.ToolCallStep && it.stepId in prefix.toolCallIds }
        .omitHarnessPrefix(offset, prefix.thoughts)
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

private fun List<ExecutionTimelineStep>.omitHarnessPrefix(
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

internal fun String.belongsToHarnessAttempt(attempt: String): Boolean =
    this == "remote-stream:$attempt" || startsWith("remote-stream-segment:${attempt.length}:$attempt:")

internal fun List<VerifiedConversationEvent>.withoutUnchangedHarnessSegment(
    previous: TimelineMessage?,
): List<VerifiedConversationEvent> = filterNot { event ->
    event is VerifiedConversationEvent.TimelineUpsert && event.message.copy(contentRevision = previous?.contentRevision) == previous
}
