package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 正文身份与列表展示键分开，允许同一回复在确认时取得宿主 ID。 */
internal data class TimelineReplyIdentity(
    val key: String,
    val generation: String?,
    val client: String?,
    val placeholder: Boolean,
) {
    constructor(entry: TimelineEntry) : this(
        entry.key,
        entry.generationId,
        entry.clientMessageId?.value,
        entry.localPlaceholder || entry.key.startsWith("remote-stream:"),
    )

    fun isUpgrade(entry: TimelineEntry): Boolean = isUpgrade(TimelineReplyIdentity(entry))

    fun isUpgrade(next: TimelineReplyIdentity): Boolean {
        if (!placeholder || next.placeholder || key == next.key) return false
        if (client.conflictsWith(next.client) || hasFirmGenerationConflict(next)) return false
        return generation.matchesKnown(next.generation) || client.matchesKnown(next.client)
    }

    fun matchesMessage(entry: TimelineEntry): Boolean {
        val next = TimelineReplyIdentity(entry)
        return key == next.key && !client.conflictsWith(next.client) && !hasFirmGenerationConflict(next)
    }

    private fun hasFirmGenerationConflict(next: TimelineReplyIdentity): Boolean =
        generation.conflictsWith(next.generation) && !ToolCallPairing.isProvisionalGenerationId(generation)

    private fun String?.matchesKnown(other: String?): Boolean = this != null && this == other
    private fun String?.conflictsWith(other: String?): Boolean = this != null && other != null && this != other
}

internal class TimelineAnswerKeys {
    private data class Answer(val boundary: String?, val identity: TimelineReplyIdentity, val key: String)
    private var previous = emptyList<Answer>()

    fun reset() { previous = emptyList() }

    fun retain(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
        val answers = collectAnswers(items)
        val upgrades = answers.groupBy { it.boundary }
        val previousByMessage = previous.associateBy { it.boundary to it.identity.key }
        val answerByMessage = answers.associateBy { it.identity.key }
        val usedKeys = items.filterIsInstance<TimelineDisplayItem.Single>().mapTo(hashSetOf()) { it.key }
        val retained = answers.map { answer ->
            val earlier = previousByMessage[answer.boundary to answer.identity.key] ?: previous.singleOrNull { old ->
                old.boundary == answer.boundary && old.identity.key !in answerByMessage &&
                    old.identity.isUpgrade(answer.identity) &&
                    upgrades[answer.boundary].orEmpty().count { old.identity.isUpgrade(it.identity) } == 1
            }
            val key = earlier?.key?.takeIf { it == answer.key || usedKeys.add(it) } ?: answer.key
            answer.copy(key = key)
        }
        previous = retained
        val keyByMessage = retained.associate { it.identity.key to it.key }
        return items.map { item -> item.withAnswerKey(keyByMessage) }
    }

    private fun collectAnswers(items: List<TimelineDisplayItem>): List<Answer> = buildList {
        var boundary: String? = null
        items.forEach { item ->
            when (item) {
                is TimelineDisplayItem.Question -> boundary = item.key
                is TimelineDisplayItem.Single -> when {
                    !isExecutionEligible(item.entry) -> boundary = item.key
                    item.entry.replyPhase != ReplyPhase.PROGRESS -> add(Answer(boundary, TimelineReplyIdentity(item.entry), item.key))
                }
                is TimelineDisplayItem.Execution -> if (item.run.hasFinalAnswer) {
                    val reply = item.run.finalEntry
                    add(Answer(boundary, TimelineReplyIdentity(reply), reply.key))
                }
            }
        }
    }

    private fun TimelineDisplayItem.withAnswerKey(keys: Map<String, String>): TimelineDisplayItem = when (this) {
        is TimelineDisplayItem.Single -> keys[entry.key]?.let { copy(key = it) } ?: this
        is TimelineDisplayItem.Execution -> keys[run.finalEntry.key]?.takeIf { run.hasFinalAnswer }
            ?.let { copy(run = run.copy(finalAnswerKey = it)) } ?: this
        is TimelineDisplayItem.Question -> this
    }
}

/** 过程卡与终答分别占一行，终答的组成位置不再随过程状态变化。 */
internal fun List<TimelineDisplayItem>.separateTimelineAnswers(): List<TimelineDisplayItem> = flatMap { item ->
    if (item !is TimelineDisplayItem.Execution) return@flatMap listOf(item)
    val process = item.copy(listKey = "turn-process-row:${item.key}")
    if (!item.run.hasFinalAnswer) return@flatMap listOf(process)
    val run = item.run
    val answer = TimelineDisplayItem.Single(
        entry = run.finalEntry,
        key = run.finalAnswerKey,
        turnFileChanges = run.turnFileChanges,
        finalOnly = true,
    )
    listOf(process.copy(run = run.copy(answerShownSeparately = true, turnFileChanges = null)), answer)
}

internal fun TimelineEntry.isAnswerEligible(): Boolean = isExecutionEligible(this) && replyPhase != ReplyPhase.PROGRESS

internal fun TimelineDisplayItem.segmentBoundaryKey(): String? = when (this) {
    is TimelineDisplayItem.Question -> key
    is TimelineDisplayItem.Single -> key.takeUnless { isExecutionEligible(entry) }
    is TimelineDisplayItem.Execution -> null
}
