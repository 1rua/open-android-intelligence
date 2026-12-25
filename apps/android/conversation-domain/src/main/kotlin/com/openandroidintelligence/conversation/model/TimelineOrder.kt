package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 单次排序只读取一份会话快照。归档序号跨页可比，实时到达序只能在同一轮内比较。 */
fun List<TimelineMessage>.inTimelineOrder(): List<TimelineMessage> {
    val snapshot = toMutableList()
    if (snapshot.size < 2) return snapshot
    val (archived, pending) = snapshot.partition { it.historySequence != null }
    val history = archived.sortedBy { it.historySequence }
    if (pending.isEmpty()) return history
    val live = pending.inLiveTurnOrder()
    if (history.isEmpty()) return live

    // 每轮仅在最后一个归档位置接上实时增量，临时锚点不写回消息或发送边界。
    val last = mutableMapOf<String, Int>()
    history.forEachIndexed { index, row -> row.generationId?.let { last[it] = index } }
    val (anchored, fresh) = live.partition { it.generationId in last }
    val tails = anchored.groupBy { it.generationId }
    return buildList(snapshot.size) {
        history.forEachIndexed { index, row ->
            add(row)
            if (last[row.generationId] == index) addAll(tails[row.generationId].orEmpty())
        }
        addAll(fresh)
    }
}

/** 先按时间确定每轮和无序号消息的位置，再只交换同一轮带序号的行。 */
private fun List<TimelineMessage>.inLiveTurnOrder(): List<TimelineMessage> {
    val rows = sortedWith(compareBy<TimelineMessage>({ it.timestamp <= 0 }, { it.timestamp.coerceAtLeast(0) })).toMutableList()
    val slots = rows.indices.filter { !rows[it].generationId.isNullOrBlank() && rows[it].orderSequence != null }
    for (turn in slots.groupBy { rows[it].generationId }.values) {
        if (turn.size < 2) continue
        // 仅有临时流式占位时可能混合多次订阅的本地计数，只消解相同时间的到达顺序。
        if (turn.all { rows[it].localPlaceholder }) {
            turn.groupBy { rows[it].timestamp }.values.forEach { rows.sortTurnSlots(it) }
        } else rows.sortTurnSlots(turn)
    }
    return rows
}

private fun MutableList<TimelineMessage>.sortTurnSlots(slots: List<Int>) {
    if (slots.size < 2) return
    val ordered = slots.map(::get).sortedBy { it.orderSequence }
    slots.forEachIndexed { index, position -> this[position] = ordered[index] }
}
