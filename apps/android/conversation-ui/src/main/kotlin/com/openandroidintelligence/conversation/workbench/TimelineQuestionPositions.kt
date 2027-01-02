package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.gateway.remote.question.readConfirmedQuestionRecord

/** 插槽指向提问之后的消息索引，末尾提问使用 entries.size。 */
internal fun timelineQuestionPositions(
    entries: List<TimelineEntry>,
    threadId: String?,
    cards: List<AgentQuestionCard>,
    steps: TimelineNativeStepIndex? = null,
): Map<Int, List<AgentQuestionCard>> {
    if (threadId == null) return emptyMap()
    val records = steps?.recordedQuestions(entries, threadId).orEmpty()
    if (cards.isEmpty() && records.isEmpty()) return emptyMap()
    val entryIndices = entries.withIndex().associate { (index, entry) -> entry.key to index }
    val current = cards.filter { it.conversationId == threadId }
    return current.withRecordedQuestions(records).asSequence()
        .distinctBy { it.id }
        .sortedBy { it.requestedAt }
        .groupBy { card -> questionPosition(entries, entryIndices, card) }
}

private fun questionPosition(
    entries: List<TimelineEntry>,
    entryIndices: Map<String, Int>,
    card: AgentQuestionCard,
): Int {
    val anchorIndex = card.anchorMessageId?.let(entryIndices::get)
    if (anchorIndex != null) return anchorIndex + 1
    if (card.requestedAt <= 0L) return entries.size
    return entries.indexOfFirst { it.timestamp > card.requestedAt }.takeIf { it >= 0 } ?: entries.size
}

/** 工具步骤已按会话、轮次、原生调用编号配对，历史重开沿用同一份确认事实。 */
private fun TimelineNativeStepIndex.recordedQuestions(entries: List<TimelineEntry>, threadId: String): List<AgentQuestionCard> =
    latestNativeSteps.mapNotNull { (identity, step) ->
        if (step.toolName != "ask_user_question" || step.status != NativeExecutionStatus.COMPLETED) return@mapNotNull null
        val output = step.output ?: return@mapNotNull null
        val row = entries[nativeStepSources.getValue(identity)]
        val (form, answers) = readConfirmedQuestionRecord(step.arguments, output) ?: return@mapNotNull null
        val id = "recorded-question:${identity.first.length}:${identity.first}:${step.stepId}"
        AgentQuestionCard(AgentQuestionId(id), threadId, form, row.timestamp, state = AgentQuestionState.ANSWERED,
            answers = answers, anchorMessageId = row.key, nativeCallId = step.stepId)
    }

/** 计时提问按原生调用编号匹配，普通邀请只允许同一工具位置上唯一的一对问卷补全。 */
private fun List<AgentQuestionCard>.withRecordedQuestions(records: List<AgentQuestionCard>): List<AgentQuestionCard> {
    if (records.isEmpty()) return this
    val byCall = filter { it.nativeCallId != null }.groupBy { it.nativeCallId }
    val byPosition = filter { it.nativeCallId == null }.groupBy { it.anchorMessageId }
    val calls = records.groupBy { it.nativeCallId }
    val positions = records.groupBy { it.anchorMessageId }
    val replacements = mutableMapOf<AgentQuestionId, AgentQuestionCard>()
    val additional = records.filter { record ->
        val position = record.anchorMessageId
        val original = when {
            record.nativeCallId in byCall -> byCall[record.nativeCallId]?.singleOrNull()
                ?.takeIf { calls[record.nativeCallId]?.size == 1 }
            positions[position]?.size == 1 -> byPosition[position]?.singleOrNull()
            else -> null
        }
        if (original == null || original.form != record.form) return@filter true
        if (original.state != AgentQuestionState.ANSWERED) {
            replacements[original.id] = original.copy(state = AgentQuestionState.ANSWERED, answers = record.answers,
                canSubmit = false, canCancel = false, anchorMessageId = position)
        }
        false
    }
    return map { replacements[it.id] ?: it } + additional
}
