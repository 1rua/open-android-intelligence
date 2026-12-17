package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 每次只处理一个会话。比较完整顺序向量，避免在不同的行对之间切换比较依据。 */
fun List<TimelineMessage>.inTimelineOrder(): List<TimelineMessage> {
    if (size < 2) return this
    val timed = sortedBy { it.timestamp.takeIf { time -> time > 0 } ?: Long.MAX_VALUE }
    // 旧数据没有全局序号。同一轮拥有独立的本地到达序，不能拿它去比较另一轮。
    val ordered = timed.toMutableList()
    val turns = indices.filter { timed[it].generationId != null }.groupBy { timed[it].generationId }
    val anchors = mutableMapOf<String, Long>()
    for (positions in turns.values) {
        ordered.sortPositions(positions) { it.orderSequence }
        ordered.sortPositions(positions) { it.historySequence }
        ordered.anchorLiveRows(positions, anchors)
    }
    // 跨页重排时带上相邻的实时增量，不能只交换已归档的行而颠倒同轮先后。
    ordered.sortPositions(indices.asIterable()) { it.historySequence ?: anchors[it.id] }
    return ordered
}

/** 临时比较位置只用于这次排序，不写回消息或作为后续发送的历史证据。 */
private fun List<TimelineMessage>.anchorLiveRows(positions: List<Int>, anchors: MutableMap<String, Long>) {
    var anchor = positions.firstNotNullOfOrNull { this[it].historySequence } ?: return
    for (pos in positions) {
        val row = this[pos]
        anchor = row.historySequence ?: anchor
        if (row.historySequence == null) anchors[row.id] = anchor
    }
}

/** 仅重排可比较的槽位。未携带序号的插话和旧格式消息保留原来的相对边界。 */
private fun MutableList<TimelineMessage>.sortPositions(
    positions: Iterable<Int>,
    sequence: (TimelineMessage) -> Long?,
) {
    val numbered = positions.filter { sequence(this[it]) != null }
    if (numbered.size < 2) return
    val sorted = numbered.map(::get).sortedBy(sequence)
    numbered.forEachIndexed { offset, index -> this[index] = sorted[offset] }
}
