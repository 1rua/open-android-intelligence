package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 插槽指向提问之后的消息索引，末尾提问使用 entries.size。 */
internal fun timelineQuestionPositions(
    entries: List<TimelineEntry>,
    threadId: String?,
    cards: List<AgentQuestionCard>,
): Map<Int, List<AgentQuestionCard>> {
    if (threadId == null || cards.isEmpty()) return emptyMap()
    val entryIndices = entries.withIndex().associate { (index, entry) -> entry.key to index }
    return cards.asSequence()
        .filter { it.conversationId == threadId }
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
