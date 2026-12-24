package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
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
        val previousByMessage = previous.associateBy { it.boundary to it.identity.key }
        // 同轮已显示的独立正文沿用自己的键，只有新出现的消息参与占位接替。
        val upgrades = answers.filterNot { (it.boundary to it.identity.key) in previousByMessage }.groupBy { it.boundary }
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
                    !item.isProcessReply && item.entry.replyPhase != ReplyPhase.PROGRESS ->
                        add(Answer(boundary, TimelineReplyIdentity(item.entry), item.key))
                }
                is TimelineDisplayItem.Execution -> if (item.run.hasFinalAnswer) {
                    val reply = item.run.finalEntry
                    add(Answer(boundary, TimelineReplyIdentity(reply), reply.key))
                }
            }
        }
    }

    private fun TimelineDisplayItem.withAnswerKey(keys: Map<String, String>): TimelineDisplayItem = when (this) {
        is TimelineDisplayItem.Single -> keys[entry.key]?.takeUnless { isProcessReply }?.let { copy(key = it) } ?: this
        is TimelineDisplayItem.Execution -> keys[run.finalEntry.key]?.takeIf { run.hasFinalAnswer }
            ?.let { copy(run = run.copy(finalAnswerKey = it)) } ?: this
        is TimelineDisplayItem.Question -> this
    }
}

/** 过程卡与终答分别占一行，已展示的过程卡尽量沿用列表键。 */
internal class TimelineRowPresentation {
    private var previousProcessKeys = emptyMap<String, String>()

    fun separateAnswers(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
        // 先保留宿主、终答和原过程段的键，再为聚合消息拆出来的各行分配空闲键。
        val used = items.mapTo(hashSetOf()) { it.key }
        items.forEach { if (it is TimelineDisplayItem.Execution && it.run.hasFinalAnswer) used.add(it.run.finalAnswerKey) }
        val rows = items.flatMap { item ->
            if (item is TimelineDisplayItem.Execution) item.separateInlineReplies(used) else listOf(item)
        }
        val processes = rows.filterIsInstance<TimelineDisplayItem.Execution>()
        if (processes.isEmpty()) {
            previousProcessKeys = emptyMap()
            return rows
        }
        val processKeys = assignProcessRowKeys(rows, processes)
        return rows.flatMap { item ->
            if (item is TimelineDisplayItem.Execution) {
                separateProcessAndAnswer(item, processKeys.getValue(item.key))
            } else listOf(item)
        }
    }

    private fun assignProcessRowKeys(
        items: List<TimelineDisplayItem>,
        processes: List<TimelineDisplayItem.Execution>,
    ): Map<String, String> {
        // 外置终答可能沿用流式占位键，与其宿主消息编号不同。
        val usedKeys = items.mapNotNullTo(hashSetOf()) { item ->
            when (item) {
                is TimelineDisplayItem.Execution -> item.run.finalAnswerKey.takeIf { item.run.hasFinalAnswer }
                else -> item.key
            }
        }
        val keysBySegment = mutableMapOf<String, String>()
        processes.forEach { item ->
            val previousKey = previousProcessKeys[item.key]
            if (previousKey != null && usedKeys.add(previousKey)) keysBySegment[item.key] = previousKey
        }
        // 先认领各段的默认键，避免一个段的后缀占用另一段的默认键。
        processes.forEach { item ->
            val preferredKey = item.preferredProcessKey
            if (item.key !in keysBySegment && usedKeys.add(preferredKey)) keysBySegment[item.key] = preferredKey
        }
        processes.forEach { item ->
            keysBySegment.getOrPut(item.key) { reserveProcessKey(item.preferredProcessKey, item.run, usedKeys) }
        }
        previousProcessKeys = keysBySegment
        return keysBySegment
    }

    private val TimelineDisplayItem.Execution.preferredProcessKey: String get() = "turn-process-row:$key"

    private fun separateProcessAndAnswer(
        item: TimelineDisplayItem.Execution,
        processKey: String,
    ): List<TimelineDisplayItem> {
        val process = item.copy(listKey = processKey)
        val run = item.run
        if (!run.hasFinalAnswer) return listOf(process)
        val answer = TimelineDisplayItem.Single(
            entry = run.finalEntry,
            key = run.finalAnswerKey,
            turnFileChanges = run.turnFileChanges,
            finalOnly = true,
        )
        return listOf(process.copy(run = run.copy(answerShownSeparately = true, turnFileChanges = null)), answer)
    }
}

@Composable
fun rememberTimelineRows(
    groupedItems: List<TimelineDisplayItem>,
    threadId: String? = null,
): List<TimelineDisplayItem> {
    val presentation = remember(threadId) { TimelineRowPresentation() }
    return remember(presentation, groupedItems) { presentation.separateAnswers(groupedItems) }
}

internal fun TimelineEntry.isAnswerEligible(): Boolean = isExecutionEligible(this) && replyPhase != ReplyPhase.PROGRESS

internal fun TimelineDisplayItem.segmentBoundaryKey(): String? = when (this) {
    is TimelineDisplayItem.Question -> key
    is TimelineDisplayItem.Single -> key.takeUnless { isExecutionEligible(entry) }
    is TimelineDisplayItem.Execution -> null
}
