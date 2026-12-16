package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 只有唯一已派发的输入能使用同轮证据。明确身份匹配优先于内容核对。 */
fun List<TimelineMessage>.claimUserEchoes(atoms: List<LocalSendAtom>): List<TimelineMessage> {
    if (isEmpty() || atoms.isEmpty()) return this
    val users = filter { it.sender == "user" && !it.localPlaceholder }
    val candidates = atoms.filter { it.mayClaim() }.groupBy { it.generationId }
    if (candidates.isEmpty()) return this
    val known = users.mapNotNullTo(hashSetOf()) { it.clientMessageId }
    val byTurn = users.groupBy { it.generationId }
    val claims = candidates.mapNotNull { (turn, group) ->
        val atom = group.singleOrNull()?.takeUnless { it.clientMessageId in known } ?: return@mapNotNull null
        val user = byTurn[turn]?.singleOrNull()?.takeIf { it.canRepresent(atom) } ?: return@mapNotNull null
        user.id to atom.clientMessageId
    }.toMap()
    return if (claims.isEmpty()) this else map { row -> claims[row.id]?.let { row.copy(clientMessageId = it) } ?: row }
}

private fun LocalSendAtom.mayClaim(): Boolean =
    !isDeleted && !generationId.isNullOrBlank() && delivery != MessageDeliveryMode.STEER &&
        (messageId == null || messageId == clientMessageId.value) && batchId == null &&
        (status == AgentMessageStatus.DELIVERED || status == AgentMessageStatus.COMPLETED)

private fun TimelineMessage.canRepresent(atom: LocalSendAtom): Boolean =
    conversationId == atom.conversationId && clientMessageId == null && !isDeleted &&
        bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !hasUnverifiedBody && parts.isNotEmpty() &&
        ContextInjectionFilter.projectMessage(this)?.parts == atom.parts

/** 归档重新编号时，用本次请求、调用序列和整轮正文核验投影等价性。 */
fun List<TimelineMessage>.reconcileArchivedTurns(atoms: List<LocalSendAtom>): List<TimelineMessage> {
    if (none { it.historySequence != null } || none { it.localPlaceholder && it.sender == "assistant" }) return this
    val archived = filter { it.historySequence != null }.groupBy { it.generationId }
    val live = filter { it.historySequence == null && it.generationId != null }.groupBy { it.generationId }
    val positions = archived.values.mapNotNull { it.firstOrNull { row -> row.sender == "user" }?.historySequence }
    val visiblePositions = mapNotNullTo(hashSetOf()) { it.historySequence }
    val turns = live.values.mapNotNull { it.completedTurn(atoms, positions, visiblePositions) }
    if (turns.isEmpty()) return this
    val matches = archived.values.mapNotNull { group ->
        val ordered = group.sortedBy { it.historySequence }
        val turn = turns.singleOrNull { it.covers(ordered) } ?: return@mapNotNull null
        turn to ordered
    }.groupBy({ it.first }, { it.second })
    return mergeReplays(matches)
}

private fun List<TimelineMessage>.mergeReplays(
    matches: Map<CompletedTurn, List<List<TimelineMessage>>>,
): List<TimelineMessage> {
    val merged = mutableMapOf<String, TimelineMessage>()
    val consumed = mutableSetOf<String>()
    for ((turn, candidates) in matches) {
        val archive = candidates.singleOrNull() ?: continue
        turn.merge(archive).forEach { merged[it.id] = it }
        archive.mapTo(consumed) { it.id }
    }
    return if (merged.isEmpty()) this else mapNotNull { merged[it.id] ?: it.takeUnless { row -> row.id in consumed } }
}

private class CompletedTurn(
    private val user: TimelineMessage,
    private val replies: List<TimelineMessage>,
    private val firstAfterSend: Long?,
) {
    private fun samePrompt(first: TimelineMessage) = first.sender == "user" && first.parts == user.parts &&
        first.conversationId == user.conversationId && !first.isDeleted &&
        (first.clientMessageId == null || first.clientMessageId == user.clientMessageId)

    fun covers(archive: List<TimelineMessage>): Boolean {
        val first = archive.first()
        if (!samePrompt(first) || !hasPosition(first)) return false
        val body = archive.drop(1)
        if (body.any { !it.isReplayBody() }) return false
        if (replies.callIds() != body.callIds()) return false
        val thoughts = body.thoughts()
        if (thoughts.isNotEmpty() && thoughts != replies.thoughts()) return false
        return body.joinToString("") { it.bodyText() } == replies.joinToString("") { it.bodyText() }
    }

    private fun hasPosition(first: TimelineMessage): Boolean {
        if (first.clientMessageId == user.clientMessageId || first.generationId == user.generationId) return true
        return firstAfterSend != null && first.historySequence == firstAfterSend
    }

    /** 按各实时段补入归档结果。阶段只作用于相同正文，不能把前面的播报一起升级为终答。 */
    fun merge(archive: List<TimelineMessage>): List<TimelineMessage> {
        val results = archive.flatMap { it.executionSteps }.associateBy { it.stepId }
        val prompt = user.copy(historySequence = archive.first().historySequence)
        return listOf(prompt) + replies.map { reply ->
            val anchored = reply.executionSteps.firstOrNull()?.stepId?.let { id ->
                archive.firstOrNull { row -> row.executionSteps.any { it.stepId == id } }
            }
            val position = anchored?.historySequence ?: archive.last().historySequence
            val last = archive.last()
            val phase = if (reply == replies.last() && last.replyPhase == ReplyPhase.FINAL &&
                last.bodyText() == reply.bodyText()) ReplyPhase.FINAL else reply.replyPhase
            reply.mergeResults(results).copy(historySequence = position, replyPhase = phase)
        }
    }
}

private fun TimelineMessage.mergeResults(results: Map<String, NativeExecutionStep>): TimelineMessage {
    val updated = executionSteps.map { it.applyNewerSnapshot(results[it.stepId]) }
    val byId = updated.associateBy { it.stepId }
    val steps = timelineSteps.map { step ->
        if (step is ExecutionTimelineStep.ToolCallStep) step.copy(step = byId[step.stepId] ?: step.step) else step
    }
    return copy(executionSteps = updated, timelineSteps = steps)
}

private fun List<TimelineMessage>.thoughts() = flatMap { row -> row.reasoning.map { it.text.trim() } }
private fun List<TimelineMessage>.callIds() = flatMap { row -> row.executionSteps.map { it.stepId } }

private fun TimelineMessage.isReplayBody() =
    sender == "assistant" && !isDeleted && failure == null && parts.all { it is MessagePart.Text }

private fun TimelineMessage.bodyText(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

private fun List<TimelineMessage>.completedTurn(atoms: List<LocalSendAtom>, positions: List<Long>, visible: Set<Long>): CompletedTurn? {
    val user = singleOrNull { it.sender == "user" && it.clientMessageId != null } ?: return null
    val replies = filterNot { it === user }.sortedBy { it.orderSequence }
    if (replies.isEmpty() || replies.any { !it.isCompleteProjection() }) return null
    val atom = atoms.singleOrNull { it.clientMessageId == user.clientMessageId } ?: return null
    if (!atom.confirms(user)) return null
    return CompletedTurn(user, replies, atom.nextUserPosition(positions, visible))
}

private fun LocalSendAtom.nextUserPosition(positions: List<Long>, visible: Set<Long>): Long? {
    val start = sentAfterSequence ?: return null
    if (start >= 0 && start !in visible) return null
    return positions.filter { it > start }.minOrNull()
}

private fun TimelineMessage.isCompleteProjection() =
    localPlaceholder && state == "CONFIRMED" && isReplayBody()

private fun LocalSendAtom.confirms(user: TimelineMessage) =
    !isDeleted && messageId == user.id && status == AgentMessageStatus.COMPLETED
