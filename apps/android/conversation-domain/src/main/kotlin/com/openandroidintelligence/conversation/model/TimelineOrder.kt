package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 单次排序只读取一份会话快照。归档序号跨页可比，实时到达序只用来消解同时到达的消息。 */
fun List<TimelineMessage>.inTimelineOrder(): List<TimelineMessage> {
    val snapshot = toMutableList()
    if (snapshot.size < 2) return snapshot
    val (archived, pending) = snapshot.partition { it.historySequence != null }
    val history = archived.sortedBy { it.historySequence }
    if (pending.isEmpty()) return history
    val live = pending.sortedWith(compareBy<TimelineMessage>(
        { it.timestamp <= 0 }, { it.timestamp.coerceAtLeast(0) }, { it.orderSequence },
    ))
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
