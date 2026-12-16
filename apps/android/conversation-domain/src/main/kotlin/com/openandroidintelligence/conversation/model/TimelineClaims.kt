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
    val turns = live.values.mapNotNull { it.completedTurn(atoms) }
    if (turns.isEmpty()) return this
    val matches = archived.values.mapNotNull { group ->
        val ordered = group.sortedBy { it.historySequence }
        val turn = turns.singleOrNull { it.covers(ordered) } ?: return@mapNotNull null
        turn to ordered
    }.groupBy({ it.first }, { it.second })
    val replacements = matches.values.mapNotNull { it.singleOrNull() }.flatten().mapTo(hashSetOf()) { it.id }
    // 原聚合记录包含实时步骤位置、已核验思考及工具细节。仅折叠完整重放，保留独立输入。
    return if (replacements.isEmpty()) this else filterNot { it.id in replacements }
}

private class CompletedTurn(val user: TimelineMessage, val reply: TimelineMessage) {
    private fun samePrompt(first: TimelineMessage) = first.sender == "user" && first.parts == user.parts &&
        first.conversationId == user.conversationId && !first.isDeleted &&
        (first.clientMessageId == null || first.clientMessageId == user.clientMessageId)

    fun covers(archive: List<TimelineMessage>): Boolean {
        val first = archive.first()
        if (!samePrompt(first)) return false
        val body = archive.drop(1)
        if (body.any { it.sender != "assistant" || it.isDeleted || it.failure != null }) return false
        if (body.any { it.parts.any { part -> part !is MessagePart.Text } }) return false
        val calls = reply.executionSteps.map { it.stepId }
        if (calls.isEmpty() || calls != body.flatMap { row -> row.executionSteps.map { it.stepId } }) return false
        val thoughts = body.flatMap { row -> row.reasoning.map { it.text.trim() } }
        if (thoughts.isNotEmpty() && thoughts != reply.reasoning.map { it.text.trim() }) return false
        return body.joinToString("") { it.bodyText() } == reply.bodyText()
    }
}

private fun TimelineMessage.bodyText(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

private fun List<TimelineMessage>.completedTurn(atoms: List<LocalSendAtom>): CompletedTurn? {
    if (size != 2) return null
    val user = singleOrNull { it.sender == "user" && it.clientMessageId != null } ?: return null
    val reply = singleOrNull { it.sender == "assistant" && it.localPlaceholder } ?: return null
    if (!reply.isCompleteProjection()) return null
    val atom = atoms.singleOrNull { it.clientMessageId == user.clientMessageId } ?: return null
    if (!atom.confirms(user)) return null
    return CompletedTurn(user, reply)
}

private fun TimelineMessage.isCompleteProjection() =
    state == "CONFIRMED" && failure == null && bodyText().isNotBlank() && !isDeleted

private fun LocalSendAtom.confirms(user: TimelineMessage) =
    !isDeleted && messageId == user.id && status == AgentMessageStatus.COMPLETED
