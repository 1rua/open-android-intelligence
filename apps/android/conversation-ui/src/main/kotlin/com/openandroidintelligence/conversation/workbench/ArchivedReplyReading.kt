package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 同轮聚合回复拆成多条正式消息时，先核实整段已读前缀，再换算各条正文的位置。 */
internal fun TimelineReplyIdentity.archivedReplyOffset(
    entry: TimelineEntry, entries: List<TimelineEntry>, offset: Int, knownKeys: Set<String> = emptySet(),
    matchesPrefix: (String) -> Boolean,
): Int? {
    if (offset <= 0 || !isUpgrade(entry) || entries.any { it.key == key }) return null
    val turn = entry.generationId?.takeIf(String::isNotBlank) ?: return null
    val parts = archivedParts(turn, entries, knownKeys) ?: return null
    return parts.readOffset(entry, offset, matchesPrefix)
}

private fun TimelineEntry.hasReplyBody(turn: String) =
    generationId == turn && isExecutionEligible(this) && !executionFact && text.isNotEmpty()

private fun TimelineReplyIdentity.archivedParts(
    turn: String, entries: List<TimelineEntry>, knownKeys: Set<String>,
): List<TimelineEntry>? {
    fun isNew(row: TimelineEntry) = row.key !in knownKeys && row.hasReplyBody(turn)
    val first = entries.indexOfFirst(::isNew)
    val last = entries.indexOfLast(::isNew)
    if (first < 0 || first == last) return null
    val rows = entries.subList(first, last + 1)
    // 空工具行不占正文。用户、审批、其他轮次和独立终答均不可跨越。
    if (rows.any { !isExecutionEligible(it) || it.generationId != turn || !isUpgrade(it) }) return null
    if (rows.dropLast(1).any { it.endsExecutionSegment || it.replyPhase == ReplyPhase.FINAL }) return null
    return rows.filter { it.hasReplyBody(turn) }.takeUnless { parts -> parts.any { it.key in knownKeys } }
}

private fun List<TimelineEntry>.readOffset(entry: TimelineEntry, offset: Int, matchesPrefix: (String) -> Boolean): Int? {
    val index = indexOfFirst { it.key == entry.key && it.text == entry.text }
    if (index < 0 || offset < first().text.length) return null
    val before = subList(0, index).sumOf { it.text.length }
    // 恰好读到分界时，下一条尚未展示，局部位置从零开始。
    if (offset < before) return null
    val prefix = buildString {
        for (part in this@readOffset) {
            append(part.text, 0, minOf(part.text.length, offset - length))
            if (length == offset) break
        }
    }
    if (prefix.length != offset || !matchesPrefix(prefix)) return null
    return minOf(offset - before, entry.text.length)
}
