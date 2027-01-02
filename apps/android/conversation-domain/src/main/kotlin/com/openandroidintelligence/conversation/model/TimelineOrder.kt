package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 单次排序只读取一份会话快照。归档序号跨页可比，实时到达序只能在同一轮内比较。 */
fun List<TimelineMessage>.inTimelineOrder(): List<TimelineMessage> {
    val snapshot = toMutableList()
    if (snapshot.size < 2) return snapshot
    // 新建会话时首问已在本地显示。开场公告没有归档号，按空值排在归档和实时消息之前。
    val (positioned, pending) = snapshot.partition(TimelineMessage::hasFixedPosition)
    val history = positioned.sortedBy { it.historySequence }
    if (pending.isEmpty()) return history
    val turns = history.indices.filter { history[it].historySequence != null && !history[it].generationId.isNullOrBlank() }
        .groupBy { history[it].generationId }
    val live = pending.inLiveTurnOrder(turns.keys)
    if (history.isEmpty()) return live

    val (anchored, fresh) = live.partition { it.generationId in turns }
    val updates = anchored.groupBy { it.generationId }
    val positions = mutableMapOf<Int, MutableList<TimelineMessage>>()
    // 相邻两轮可能共用一个插入位置，先接上轮尾行，再放本轮提问和实时进展。
    for ((id, turn) in turns) {
        val rows = updates[id] ?: continue
        val prompt = history.openingPrompt(turn, rows)
        if (prompt != null) positions.getOrPut(turn.first()) { mutableListOf() }.add(rows[prompt])
        rows.forEachIndexed { index, row ->
            if (index == prompt) return@forEachIndexed
            val position = history.insertionIndex(turn, row)
            positions.getOrPut(position) { mutableListOf() }.add(row)
        }
    }
    return buildList(snapshot.size) {
        history.forEachIndexed { index, row ->
            addAll(positions[index].orEmpty())
            add(row)
        }
        addAll(positions[history.size].orEmpty())
        addAll(fresh)
    }
}

private fun TimelineMessage.hasFixedPosition(): Boolean {
    if (historySequence != null) return true
    // 仅认本地投影分配的独立开场轮次，同文回复和外部消息保留原位置。
    if (!id.startsWith("remote-acp-startup:") || localOrderSource.isNullOrBlank() || sender != "assistant") return false
    val sequence = id.substringAfterLast(':').toLongOrNull() ?: return false
    return sequence > 0 && id == "remote-acp-startup:$localOrderSource:$sequence" && generationId == "remote-turn:$id"
}

private fun TimelineMessage.isUserMessage() =
    ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.USER

/** 归档可能只回放了回复。每轮只补一次发起提问，已有进展佐证的中途引导仍按序插入。 */
private fun List<TimelineMessage>.openingPrompt(turn: List<Int>, rows: List<TimelineMessage>): Int? {
    val first = rows.indexOfFirst { it.isUserMessage() }
    if (first < 0 || turn.any { this[it].isUserMessage() }) return null
    val order = rows[first].orderSequence ?: return first
    return first.takeUnless { turn.any { index -> this[index].savedOrder(rows[first])?.let { it <= order } == true } }
}

// 临时占位行的本地计数不能用来判断归档消息的先后。
private fun TimelineMessage.savedOrder(row: TimelineMessage) =
    orderSequence.takeIf { !localPlaceholder && localOrderSource == row.localOrderSource }

private fun List<TimelineMessage>.insertionIndex(turn: List<Int>, row: TimelineMessage): Int {
    val order = row.orderSequence ?: return turn.last() + 1
    // 冷开先到的终答只有本地计数，无法与后来补齐的宿主序号比较，接在这一轮归档末尾。
    return turn.firstOrNull { (this[it].savedOrder(row) ?: Long.MIN_VALUE) > order } ?: (turn.last() + 1)
}

private fun TimelineMessage.hasTurnOrder() = !generationId.isNullOrBlank() && orderSequence != null

/** 仅跨时间或归档位置交换的行需要稳定的同时间顺序，其他轮次保留原始到达顺序。 */
private fun List<TimelineMessage>.movableTurns(archived: Set<String?>) =
    filter { it.hasTurnOrder() }.groupBy { it.generationId }.filter { (turn, rows) ->
        rows.size > 1 && (turn in archived ||
            rows.any { !it.localPlaceholder } && rows.any { it.timestamp != rows.first().timestamp })
    }.keys

/** 先按时间确定每轮和无序号消息的位置，再只交换同一轮带序号的行。 */
private fun List<TimelineMessage>.inLiveTurnOrder(archived: Set<String?>): List<TimelineMessage> {
    val movable = movableTurns(archived)
    fun TimelineMessage.slotTurn() = generationId?.takeIf { orderSequence != null && it in movable }
    // 同时同序的提问和进展要先固定提问的位置，否则移至归档前会挤动其他行。
    val rows = sortedWith(compareBy<TimelineMessage>(
        { it.timestamp <= 0 }, { it.timestamp.coerceAtLeast(0) }, { it.slotTurn() },
        { if (it.slotTurn() != null) it.timestamp else 0L }, { it.slotTurn() != null && !it.isUserMessage() },
    )).toMutableList()
    val slots = rows.indices.filter { rows[it].hasTurnOrder() }
    for (turn in slots.groupBy { rows[it].generationId to rows[it].localOrderSource }.values) {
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
