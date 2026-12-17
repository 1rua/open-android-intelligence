package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionSegmentPrefix
import com.openandroidintelligence.conversation.model.withoutExecutionPrefix
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

/** 同一次 Harness 尝试的块按首次出现所属的执行段投影。 */
internal class HarnessAttemptSegments {
    private val frozen = linkedMapOf<String, LinkedHashMap<String, String>>()
    private val byArchive = linkedMapOf<String, ExecutionSegmentPrefix>()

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
        byArchive[messageId] = ExecutionSegmentPrefix.from(preceding)
        if (byArchive.size > 4096) byArchive.remove(byArchive.keys.first())
    }

    fun omitArchivedPrefix(message: TimelineMessage): TimelineMessage {
        val preceding = byArchive[message.id] ?: return message
        return message.withoutExecutionPrefix(preceding)
    }
}

internal fun String.belongsToHarnessAttempt(attempt: String): Boolean =
    this == "remote-stream:$attempt" || startsWith("remote-stream-segment:${attempt.length}:$attempt:")

internal fun List<VerifiedConversationEvent>.withoutUnchangedHarnessSegment(
    previous: TimelineMessage?,
): List<VerifiedConversationEvent> = filterNot { event ->
    event is VerifiedConversationEvent.TimelineUpsert && event.message.copy(contentRevision = previous?.contentRevision) == previous
}
