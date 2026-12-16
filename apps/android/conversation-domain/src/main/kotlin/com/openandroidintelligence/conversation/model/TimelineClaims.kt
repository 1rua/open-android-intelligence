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
    // 已对账的实时段也会携带归档序号，重叠页再到时仍以其原始身份接收补证。
    val projectedTurns = filter { it.localPlaceholder && it.sender == "assistant" }.mapNotNullTo(hashSetOf()) { it.generationId }
    val (liveRows, records) = partition { it.isProjectionOf(projectedTurns) }
    val archived = records.filter { it.historySequence != null }.groupBy { it.generationId }
        .values.map { it.sortedBy(TimelineMessage::historySequence) }
    val live = liveRows.groupBy { it.generationId }
    val window = SubmissionWindow(atoms, archived)
    val turns = live.values.mapNotNull { it.completedTurn(window) }
    val matches = turns.mapNotNull { turn -> turn.match(archived)?.let { it.first().id to (turn to it) } }
        .groupBy({ it.first }, { it.second })
    return mergeReplays(matches.values.mapNotNull { it.singleOrNull() })
}

private fun TimelineMessage.isProjectionOf(turns: Set<String>): Boolean =
    generationId in turns && (historySequence == null || localPlaceholder || sender == "user" && clientMessageId != null)

/** 发送记录按首次持久化顺序追加。没有新历史的连续发送各占一个位置。 */
private class SubmissionWindow(atoms: List<LocalSendAtom>, archived: List<List<TimelineMessage>>) {
    private val byClient = atoms.associateBy { it.clientMessageId }
    private val submissions = atoms.filter { !it.isDeleted && it.status == AgentMessageStatus.COMPLETED }
        .groupBy { it.sentAfterSequence }
    private val visible = archived.flatten().mapNotNullTo(hashSetOf()) { it.historySequence }
    private val users = archived.flatten().filter { it.sender == "user" }.mapNotNull { it.historySequence }.sorted()

    fun confirmed(user: TimelineMessage): LocalSendAtom? = byClient[user.clientMessageId]?.takeIf { it.confirms(user) }

    fun expectedPosition(atom: LocalSendAtom): Long? {
        val start = atom.sentAfterSequence ?: return null
        if (start >= 0 && start !in visible) return null
        val index = submissions[start]?.indexOf(atom) ?: return null
        return users.asSequence().filter { it > start }.elementAtOrNull(index)
    }
}

private fun List<TimelineMessage>.mergeReplays(
    matches: List<Pair<CompletedTurn, List<TimelineMessage>>>,
): List<TimelineMessage> {
    val merged = mutableMapOf<String, TimelineMessage>()
    val consumed = mutableSetOf<String>()
    for ((turn, archive) in matches) {
        turn.merge(archive).forEach { merged[it.id] = it }
        archive.mapTo(consumed) { it.id }
    }
    return if (merged.isEmpty()) this else mapNotNull { merged[it.id] ?: it.takeUnless { row -> row.id in consumed } }
}

private class CompletedTurn(
    private val user: TimelineMessage,
    private val replies: List<TimelineMessage>,
    private val sentAfter: Long?,
    private val expected: Long?,
) {
    fun match(archives: List<List<TimelineMessage>>): List<TimelineMessage>? {
        val eligible = archives.filter { samePrompt(it.first()) }
        val identified = eligible.filter { hasIdentity(it.first()) }
        if (identified.isNotEmpty()) return identified.singleOrNull()?.takeIf(::covers)
        if (user.historySequence != null) {
            return eligible.singleOrNull { it.first().historySequence == user.historySequence }?.takeIf(::covers)
        }
        if (sentAfter == null || expected == null) return null
        // 其他设备可能也发出了相同请求。正文和调用相同但位置不唯一时保留各自身份。
        return eligible.singleOrNull { requireNotNull(it.first().historySequence) > sentAfter && covers(it) }
            ?.takeIf { it.first().historySequence == expected }
    }

    private fun samePrompt(first: TimelineMessage) = first.sender == "user" && first.parts == user.parts &&
        first.conversationId == user.conversationId && !first.isDeleted && !first.hasUnverifiedBody &&
        (first.clientMessageId == null || first.clientMessageId == user.clientMessageId)

    private fun hasIdentity(first: TimelineMessage) =
        first.clientMessageId == user.clientMessageId || first.generationId == user.generationId

    private fun covers(archive: List<TimelineMessage>): Boolean {
        val body = archive.drop(1)
        if (body.isEmpty() || body.any { !it.isReplayBody() }) return false
        if (replies.callIds() != body.callIds() || !canMergeAttachments(body)) return false
        val thoughts = body.thoughts()
        if (thoughts.isNotEmpty() && thoughts != replies.thoughts()) return false
        return body.joinToString("") { it.bodyText() } == replies.joinToString("") { it.bodyText() }
    }

    private fun canMergeAttachments(body: List<TimelineMessage>): Boolean {
        val saved = body.flatMap { it.attachments() }
        val original = replies.flatMap { it.attachments() }
        if (saved.isEmpty() || saved == original) return true
        val last = body.last()
        return original.isEmpty() && saved == last.attachments() && last.replyPhase == ReplyPhase.FINAL &&
            last.bodyText() == replies.last().bodyText()
    }

    /** 同轮已核对整段顺序。按正文与工具首次出现的位置对齐，保留决策前后的消息边界。 */
    fun merge(archive: List<TimelineMessage>): List<TimelineMessage> {
        val results = archive.flatMap { it.executionSteps }.associateBy { it.stepId }
        val first = archive.first()
        val prompt = user.copy(historySequence = first.historySequence, timestamp = first.timestamp.takeIf { it > 0 } ?: user.timestamp)
        val body = archive.drop(1)
        val positions = ReplayPositions(body)
        return listOf(prompt) + replies.map { reply ->
            val updated = reply.mergeResults(results).copy(historySequence = positions.next(reply))
            if (reply === replies.last()) updated.withFinalEvidence(body.last()) else updated
        }
    }
}

private fun TimelineMessage.withFinalEvidence(last: TimelineMessage): TimelineMessage {
    if (last.replyPhase != ReplyPhase.FINAL || last.bodyText() != bodyText()) return this
    val additions = last.attachments().filterNot { it in parts }
    return copy(replyPhase = ReplyPhase.FINAL, parts = parts + additions)
}

/** 跨越多条归档记录的实时回复以首个可比位置落位，后一段不能倒退到前一段之前。 */
private class ReplayPositions(private val body: List<TimelineMessage>) {
    private var index = 0
    private var consumed = 0
    private var position = requireNotNull(body.first().historySequence)
    private val tools = body.flatMap { row -> row.executionSteps.map { it.stepId to requireNotNull(row.historySequence) } }.toMap()

    fun next(reply: TimelineMessage): Long {
        val text = reply.bodyText()
        val tool = reply.executionSteps.firstNotNullOfOrNull { tools[it.stepId] }
        val start = if (text.isEmpty()) null else consumeText(text.length)
        val first = listOfNotNull(tool, start).minOrNull() ?: position
        position = maxOf(position, first)
        return position
    }

    private fun consumeText(length: Int): Long? {
        while (index < body.lastIndex && consumed >= body[index].bodyText().length) {
            consumed -= body[index++].bodyText().length
        }
        consumed += length
        return body[index].historySequence
    }
}

private fun TimelineMessage.attachments() = parts.filterIsInstance<MessagePart.Attachment>()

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
    sender == "assistant" && !isDeleted && failure == null && !hasUnverifiedBody &&
        parts.all { it is MessagePart.Text || it is MessagePart.Attachment }

private fun TimelineMessage.bodyText(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

private fun List<TimelineMessage>.completedTurn(window: SubmissionWindow): CompletedTurn? {
    val user = singleOrNull { it.sender == "user" && it.clientMessageId != null } ?: return null
    val replies = filterNot { it === user }.sortedBy { it.orderSequence }
    if (replies.isEmpty() || replies.any { !it.isCompleteProjection() }) return null
    val atom = window.confirmed(user) ?: return null
    return CompletedTurn(user, replies, atom.sentAfterSequence, window.expectedPosition(atom))
}

private fun TimelineMessage.isCompleteProjection() =
    localPlaceholder && state == "CONFIRMED" && isReplayBody()

private fun LocalSendAtom.confirms(user: TimelineMessage) =
    !isDeleted && messageId == user.id && status == AgentMessageStatus.COMPLETED
