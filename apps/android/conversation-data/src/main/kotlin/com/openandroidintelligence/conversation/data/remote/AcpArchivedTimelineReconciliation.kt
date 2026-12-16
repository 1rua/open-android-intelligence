package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage

/** 只替换已结束的 ACP 临时聚合行，并核验归档完整覆盖它的正文、思考、附件和工具。 */
internal fun Map<String, TimelineMessage>.coveredAcpStreamRows(pageIds: Set<String>): List<TimelineMessage> {
    val archivedTurns = pageIds.mapNotNull(::get).groupBy { it.generationId }
    return values.filter { live ->
        live.localPlaceholder && live.id.startsWith("remote-acp-stream:") &&
            live.state == "CONFIRMED" && live.failure == null &&
            archivedTurns[live.generationId]?.coversAcpStream(live) == true
    }
}

private fun List<TimelineMessage>.coversAcpStream(live: TimelineMessage): Boolean {
    // 用户行或显式决策行隔开了两段执行，避免跨独立消息拼成候选。
    val boundaries = filter { it.sender != "assistant" || it.failure != null }
    val user = boundaries.singleOrNull() ?: return false
    if (user.sender != "user" || user.clientMessageId == null) return false
    val assistants = filter { it.historySequence != null && it.sender == "assistant" && it.id != live.id }
    return assistants.sortedBy { it.historySequence }.matchesAcpStream(live)
}

private fun List<TimelineMessage>.matchesAcpStream(live: TimelineMessage): Boolean {
    if (isEmpty()) return false
    val text = live.visibleBody()
    if (text.isBlank() || joinToString("") { it.visibleBody() } != text) return false
    if (flatMap { it.parts.filterIsInstance<MessagePart.Attachment>() } != live.parts.filterIsInstance<MessagePart.Attachment>()) {
        return false
    }
    if (flatMap { row -> row.reasoning.map { it.text } } != live.reasoning.map { it.text }) return false
    val confirmedTools = flatMap { it.executionSteps }.associateBy { it.stepId }
    return live.executionSteps.all { step ->
        confirmedTools[step.stepId]?.let { it.status == step.status && it.output == step.output } == true
    }
}

private fun TimelineMessage.visibleBody() = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
