package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin

/** 归档只能认领同轮唯一临时行，不跨提问、审批边界合并同文回复。 */
private fun TimelineMessage.isAcpAttempt() =
    localPlaceholder && id.startsWith("remote-acp-stream:") && generationId != null && sender == "assistant"

private fun List<TimelineMessage>.coversAcpStream(live: TimelineMessage): Boolean {
    // 用户行或显式决策行隔开了两段执行，避免跨独立消息拼成候选。
    val boundaries = filter { it.sender != "assistant" || it.failure != null }
    val user = boundaries.singleOrNull() ?: return false
    if (user.sender != "user" || user.clientMessageId == null || live.endsExecutionSegment || live.failure != null) return false
    val assistants = filter { it.historySequence != null && it.sender == "assistant" && !it.localPlaceholder && !it.isDeleted }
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

/** 上条连接只提供核对依据。修订、消息和轮次均在本次会话中重新确认。 */
internal class PriorStreamEvidence {
    private val users = mutableMapOf<String, TimelineMessage>()
    private val streams = mutableMapOf<String, TimelineMessage>()

    fun remember(target: RemoteTimelineProjection, saved: List<TimelineMessage>) {
        users.clear()
        streams.clear()
        val verified = saved.filter { it.isPriorEvidence(target.sessionId) }
        if (target.backend == "harness") target.harnessAttemptSegments.restoreArchives(verified)
        verified.forEach { row ->
            if (row.sender == "user" && row.clientMessageId != null) users[row.id] = row
            else if (row.localPlaceholder && row.sender == "assistant" && row.id !in target.rows) rememberAttempt(target, row)
        }
    }

    private fun rememberAttempt(target: RemoteTimelineProjection, row: TimelineMessage) {
        if (target.backend == "harness") {
            target.harnessReplyAttempts.restore(row)?.let { target.harnessAttemptSegments.restore(it, row) }
        } else if (row.id.startsWith("remote-acp-stream:")) streams[row.id] = row
    }

    private fun TimelineMessage.isPriorEvidence(id: String) =
        conversationId?.value == id && !isDeleted && !hasUnverifiedBody && !hasHiddenBodyBlocks &&
            bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && generationId != null

    fun coveredBy(current: Map<String, TimelineMessage>, pageIds: Set<String>, idle: Boolean): List<TimelineMessage> {
        val candidates = streams.filterKeys { it !in current }.values + current.values.filter { it.isAcpAttempt() }
        if (candidates.isEmpty()) return emptyList()
        val archived = pageIds.mapNotNull(current::get).map { it.withVerifiedRequest(users[it.id]) }.groupBy { it.generationId }
        return candidates.groupBy { it.generationId }.values.mapNotNull { group ->
            val live = group.singleOrNull() ?: return@mapNotNull null
            // 仅旧连接的在途行允许由 Host 明确的空闲回执收口，不信任历史合成的结束事件。
            val interrupted = live.state == "STREAMING" && idle && live.id !in current
            if (live.state != "CONFIRMED" && !interrupted) return@mapNotNull null
            live.takeIf { archived[it.generationId]?.coversAcpStream(it) == true }
        }
    }

    // 仅将明确属于同轮、同原生身份的受理凭据用于核对，不更改宿主历史。
    private fun TimelineMessage.withVerifiedRequest(saved: TimelineMessage?): TimelineMessage {
        if (sender != "user" || saved == null) return this
        if (saved.generationId != generationId || parts != saved.parts ||
            clientMessageId != null && clientMessageId != saved.clientMessageId) return copy(clientMessageId = null)
        return copy(clientMessageId = saved.clientMessageId)
    }
}
