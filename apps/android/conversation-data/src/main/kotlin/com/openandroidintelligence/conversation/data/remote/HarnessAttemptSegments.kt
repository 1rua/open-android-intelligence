package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionSegmentPrefix
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.withoutExecutionPrefix
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

/** 同一次 Harness 尝试的块按首次出现所属的执行段投影。 */
internal class HarnessAttemptSegments {
    private val frozen = linkedMapOf<String, LinkedHashMap<String, String>>()
    private val restored = linkedMapOf<String, LinkedHashMap<String, TimelineMessage>>()
    private data class FrozenPrefix(val ids: List<String>, val content: ExecutionSegmentPrefix)
    private val byArchive = linkedMapOf<String, FrozenPrefix>()

    fun tail(attempt: String): String {
        val frozenCount = frozenRows(attempt).maxOfOrNull { requireNotNull(it.harnessSegmentIndex(attempt)) + 1 } ?: 0
        val knownCount = restored[attempt]?.keys?.maxOfOrNull { requireNotNull(it.harnessSegmentIndex(attempt)) } ?: 0
        val count = maxOf(frozenCount, knownCount)
        return if (count == 0) "remote-stream:$attempt" else "remote-stream-segment:${attempt.length}:$attempt:$count"
    }

    /** 镜像只恢复真实块的分段归属，不把上一连接的正文放进当前消息表。 */
    fun restore(attempt: String, row: TimelineMessage) {
        if (!row.id.belongsToHarnessAttempt(attempt)) return
        val saved = restored.getOrPut(attempt, ::linkedMapOf)
        saved[row.id] = row
        if (row.endsExecutionSegment) {
            row.streamAttemptPosition?.blockKeys.orEmpty().forEach { frozen.getOrPut(attempt, ::linkedMapOf)[it] = row.id }
        }
    }

    fun restoredRow(attempt: String, id: String): TimelineMessage? = restored[attempt]?.get(id)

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
        val owners = frozen[attempt].orEmpty()
        if (owners.isEmpty() && frozenRows(attempt).isEmpty()) return mapOf(tailId to content)
        val grouped = content.bySection { owners[it] ?: tailId }
        // 显式隐藏的块可能让旧段变空，仍要投影以撤下旧行。
        return rowIds(attempt).associateWith { grouped[it] ?: AssistantContent() }
    }

    fun frozenRows(attempt: String): List<String> = (frozen[attempt]?.values.orEmpty() +
        restored[attempt].orEmpty().values.filter { it.endsExecutionSegment }.map { it.id })
        .distinct().sortedBy { it.harnessSegmentIndex(attempt) }

    fun preceding(attempt: String, rows: Map<String, TimelineMessage>): List<TimelineMessage> =
        frozenRows(attempt).mapNotNull { rows[it] ?: restoredRow(attempt, it) }

    fun rowIds(attempt: String): List<String> = frozenRows(attempt) + tail(attempt)

    fun clear(attempt: String) {
        frozen.remove(attempt)
        restored.remove(attempt)
    }

    fun rememberArchive(messageId: String, preceding: List<TimelineMessage>) {
        if (preceding.isEmpty()) return
        byArchive[messageId] = FrozenPrefix(preceding.map { it.id }, ExecutionSegmentPrefix.from(preceding))
        if (byArchive.size > 4096) byArchive.remove(byArchive.keys.first())
    }

    /** 即使归档已经替换过临时行，再次重开也要保留决策前的分段。 */
    fun restoreArchives(saved: List<TimelineMessage>) {
        val boundaries = saved.filter { it.localPlaceholder && it.endsExecutionSegment }.associateBy { it.id }
        for (archive in saved) {
            if (archive.localPlaceholder || archive.executionPrefixIds.isEmpty()) continue
            val preceding = archive.executionPrefixIds.mapNotNull(boundaries::get)
            if (preceding.size == archive.executionPrefixIds.size) rememberArchive(archive.id, preceding)
        }
    }

    fun omitArchivedPrefix(message: TimelineMessage): TimelineMessage {
        val preceding = byArchive[message.id] ?: return message
        if (message.hasUnverifiedBody) return message
        return message.withoutExecutionPrefix(preceding.content).copy(executionPrefixIds = preceding.ids)
    }

    /** 没收到结束回执时，完整基线与唯一归档候选还须共同确认已冻结的前缀。 */
    fun matchesArchivedPrefix(attempt: String, archive: TimelineMessage, rows: Map<String, TimelineMessage>): Boolean {
        val preceding = preceding(attempt, rows)
        if (preceding.isEmpty() || archive.hasUnverifiedBody || archive.hasHiddenBodyBlocks) return false
        val expected = tail(attempt).harnessSegmentIndex(attempt)
        if (preceding.size != expected || preceding.map { it.id.harnessSegmentIndex(attempt) } != preceding.indices.toList()) return false
        return archive.containsFrozenPrefix(preceding)
    }
}

private fun TimelineMessage.containsFrozenPrefix(preceding: List<TimelineMessage>): Boolean {
    val text = preceding.flatMap { it.parts }.visibleText()
    val steps = preceding.flatMap { it.executionSteps }.map { it.stepId }
    val thoughts = preceding.flatMap { it.timelineSteps }.filterIsInstance<ExecutionTimelineStep.ThinkingStep>().map { it.text }
    return (text.isNotEmpty() || steps.isNotEmpty() || thoughts.isNotEmpty()) && parts.visibleText().startsWith(text) &&
        executionSteps.take(steps.size).map { it.stepId } == steps &&
        timelineSteps.filterIsInstance<ExecutionTimelineStep.ThinkingStep>().take(thoughts.size).map { it.text } == thoughts
}

private fun List<MessagePart>.visibleText(): String = filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

internal fun String.belongsToHarnessAttempt(attempt: String): Boolean = harnessSegmentIndex(attempt) != null

private fun String.harnessSegmentIndex(attempt: String): Int? {
    if (this == "remote-stream:$attempt") return 0
    val prefix = "remote-stream-segment:${attempt.length}:$attempt:"
    return takeIf { startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()?.takeIf { it > 0 && it < Int.MAX_VALUE }
}

internal fun List<VerifiedConversationEvent>.withoutUnchangedHarnessSegment(
    previous: TimelineMessage?,
): List<VerifiedConversationEvent> = filterNot { event ->
    event is VerifiedConversationEvent.TimelineUpsert && event.message.copy(contentRevision = previous?.contentRevision) == previous
}
