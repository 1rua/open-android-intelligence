package com.openandroidintelligence.conversation.model

import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.sanitizer.OaiDeviceContext

/** 只在核对回显时兼容两种设备头。沿用发送方的三字段校验，不能吞掉用户讨论标签的原文。 */
fun String.userEchoText(): String {
    val text = trim()
    val open = "<oai-device-context>"
    val close = "</oai-device-context>"
    val normalized = if (text.startsWith(open) && close in text) {
        text.replaceFirst(open, OaiDeviceContext.OPEN).replaceFirst(close, OaiDeviceContext.CLOSE)
    } else text
    if (!ContextInjectionFilter.hasLeadingOaiDeviceContext(normalized)) return text
    return ContextInjectionFilter.sanitizeText(normalized, ContextInjectionFilter.SenderRole.USER)
}

/** 文本分片数量由载体决定，非文本分段仍需逐项一致。 */
fun List<MessagePart>.matchesUserEcho(other: List<MessagePart>): Boolean {
    if (isEmpty() || other.isEmpty()) return false
    if (this == other) return true
    val left = takeWhile { it is MessagePart.Text }
    val right = other.takeWhile { it is MessagePart.Text }
    if (drop(left.size) != other.drop(right.size)) return false
    val text = left.echoPrefix()
    return text.isNotEmpty() && text == right.echoPrefix()
}

private fun List<MessagePart>.echoPrefix() = joinToString("") { (it as MessagePart.Text).value }.userEchoText()

internal fun TimelineMessage.isAcpUserEcho() =
    sender == "user" && historySequence == null && id.startsWith("remote-acp-user:")

private fun TimelineMessage.isAcpArchive() =
    historySequence != null && id.substringBefore(':').endsWith("-history") && id.substringAfterLast(':').toLongOrNull() != null

/** 只有唯一已派发的输入能使用同轮证据。明确身份匹配优先于内容核对。 */
fun List<TimelineMessage>.claimUserEchoes(atoms: List<LocalSendAtom>, completeHistory: Boolean): List<TimelineMessage> {
    if (isEmpty() || atoms.isEmpty()) return this
    val users = filter { it.sender == "user" && !it.localPlaceholder && !it.isAcpUserEcho() }
    val live = filter { it.localPlaceholder && it.sender == "assistant" }.mapTo(hashSetOf()) { it.generationId }
    val claims = users.echoClaims(atoms, live, completeHistory)
    val claimed = if (claims.isEmpty()) this else map { row -> claims[row.id]?.let { row.copy(clientMessageId = it) } ?: row }
    return claimed.withoutArchivedEchoes(atoms).withoutClaimedPlaceholders(atoms)
}

/** 重连可以同时带回旧连接的本机占位和已核对的归档。只撤下同次提交的占位。 */
private fun List<TimelineMessage>.withoutClaimedPlaceholders(atoms: List<LocalSendAtom>): List<TimelineMessage> {
    val claimed = filter { it.sender == "user" && it.isAcpArchive() && !it.localPlaceholder && it.clientMessageId != null }
        .groupBy { it.clientMessageId }
    if (claimed.isEmpty()) return this
    val byClient = atoms.associateBy { it.clientMessageId }
    return filterNot { row ->
        if (!row.localPlaceholder || row.sender != "user" || row.historySequence != null) return@filterNot false
        val atom = byClient[row.clientMessageId] ?: return@filterNot false
        val archive = claimed[row.clientMessageId]?.singleOrNull() ?: return@filterNot false
        archive.replacesLocalSubmission(row, atom)
    }
}

private fun TimelineMessage.replacesLocalSubmission(row: TimelineMessage, atom: LocalSendAtom) =
    row.conversationId == atom.conversationId && atom.matchesTimelineIdentity(this) &&
        (row.id == atom.clientMessageId.value || row.id == "local_${atom.clientMessageId.value}") &&
        !isDeleted && !hasUnverifiedBody && !hasHiddenBodyBlocks && parts.matchesUserEcho(row.parts)

private fun List<TimelineMessage>.echoClaims(
    atoms: List<LocalSendAtom>, live: Set<String?>, completeHistory: Boolean,
): Map<String, ClientMessageId?> {
    val candidates = atoms.filter { it.mayClaim() }.groupBy { it.generationId }
    val known = mapNotNullTo(hashSetOf()) { it.clientMessageId }
    val byTurn = groupBy { it.generationId }
    return candidates.mapNotNull { (turn, group) ->
        val atom = group.singleOrNull()?.takeUnless { it.clientMessageId in known } ?: return@mapNotNull null
        val user = when {
            turn in byTurn -> byTurn[turn]?.singleOrNull()?.takeIf { it.canRepresent(atom) }
            turn in live -> null
            else -> uniqueArchivedEcho(atom, completeHistory)
        }
        user?.id?.let { it to atom.clientMessageId }
    }.groupBy({ it.first }, { it.second }).mapValues { it.value.singleOrNull() }
}

private fun List<TimelineMessage>.uniqueArchivedEcho(atom: LocalSendAtom, completeHistory: Boolean): TimelineMessage? {
    val start = atom.sentAfterSequence?.takeIf { it.isUsableHistoryBoundary(completeHistory) } ?: return null
    if (!atom.hasAcpEcho && atom.generationId?.startsWith("request:") != true) return null
    return singleOrNull { it.isAcpArchive() && requireNotNull(it.historySequence) > start && it.canRepresent(atom) }
}

private fun List<TimelineMessage>.withoutArchivedEchoes(atoms: List<LocalSendAtom>): List<TimelineMessage> {
    if (none { it.isAcpUserEcho() }) return this
    val known = filter { it.sender == "user" && it.historySequence != null && it.clientMessageId != null }
        .groupBy { it.clientMessageId }
    if (known.isEmpty()) return this
    val echoes = filter { it.isAcpUserEcho() }.groupBy { it.generationId }
    val dispatched = atoms.filter { it.mayClaim() }
    val requests = dispatched.groupBy { it.generationId }
    val byEcho = dispatched.filter { it.hasAcpEcho }.associateBy { it.messageId }
    return filterNot { row ->
        if (!row.isAcpUserEcho()) return@filterNot false
        val atom = byEcho[row.id] ?: requests[row.generationId]?.singleOrNull()
        val client = row.clientMessageId ?: atom?.takeIf {
            echoes[row.generationId]?.size == 1 && row.canRepresent(it)
        }?.clientMessageId
        known[client]?.singleOrNull()?.replacesEcho(row) == true
    }
}

private fun TimelineMessage.replacesEcho(row: TimelineMessage) =
    !isDeleted && !hasUnverifiedBody && !hasHiddenBodyBlocks && !row.isDeleted &&
        conversationId == row.conversationId && parts.matchesUserEcho(row.parts)

private fun LocalSendAtom.mayClaim(): Boolean =
    !isDeleted && !generationId.isNullOrBlank() && delivery != MessageDeliveryMode.STEER &&
        (messageId == null || messageId == clientMessageId.value || hasAcpEcho) && batchId == null &&
        (status == AgentMessageStatus.DELIVERED || status == AgentMessageStatus.COMPLETED)

private fun TimelineMessage.allowsClaim(client: ClientMessageId) =
    !conflictsWithRequest(client) && (!olderHistoryOnly || clientMessageId == client || client.value in archiveRequestIds)

private fun TimelineMessage.canRepresent(atom: LocalSendAtom): Boolean =
    conversationId == atom.conversationId && clientMessageId == null && !isDeleted &&
        allowsClaim(atom.clientMessageId) &&
        bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !hasUnverifiedBody && !hasHiddenBodyBlocks &&
        ContextInjectionFilter.projectMessage(this)?.parts?.matchesUserEcho(atom.parts) == true

/** 归档重新编号时，用本次请求、调用序列和整轮正文核验投影等价性。 */
fun List<TimelineMessage>.reconcileArchivedTurns(atoms: List<LocalSendAtom>, completeHistory: Boolean = false): List<TimelineMessage> {
    if (none { it.historySequence != null } || none { it.localPlaceholder && it.sender == "assistant" }) return this
    // 已对账的实时段也会携带归档序号，重叠页再到时仍以其原始身份接收补证。
    val projectedTurns = filter { it.localPlaceholder && it.sender == "assistant" }.mapNotNullTo(hashSetOf()) { it.generationId }
    // 已认领的提问同时标识实时回复和归档轮次，迟到的归档回复还须与它组成整轮。
    val liveRows = filter { it.isProjectionOf(projectedTurns) }
    val records = filter { it.historySequence != null && !it.localPlaceholder }
    val archived = records.groupBy { it.generationId }
        .values.map { it.sortedBy(TimelineMessage::historySequence) }
    val byClient = atoms.associateBy { it.clientMessageId }
    // 镜像可能已经认领了归档提问，原始回复仍按发送时的临时轮次保存。
    val linked = records.filter { it.sender == "user" && it.isAcpArchive() && it.clientMessageId != null }
        .groupBy { byClient[it.clientMessageId]?.generationId }
    val turns = liveRows.groupBy { it.generationId }.mapNotNull { (id, rows) ->
        rows.completedTurn(byClient, linked[id]?.singleOrNull())
    }.associateBy { it.atom.clientMessageId }
    val ordered = atoms.mapNotNull { turns[it.clientMessageId] }
    // 已对账的实时回复也有可信归档位置，下一轮续发可以它为界。
    val window = SubmissionWindow(archived, mapNotNullTo(hashSetOf()) { it.historySequence })
    val matches = ordered.groupBy { it.dispatchBoundary(completeHistory) }.flatMap { (start, group) -> window.match(start, group) }
    return mergeReplays(matches.groupBy { it.second.first().id }.values.mapNotNull { it.singleOrNull() })
}

private fun TimelineMessage.isProjectionOf(turns: Set<String>): Boolean =
    generationId in turns && (historySequence == null || localPlaceholder || sender == "user" && clientMessageId != null)

/** 归档允许夹杂其他终端的消息。只有从发送窗口两端核对得到同一位置时才认领。 */
private class SubmissionWindow(archives: List<List<TimelineMessage>>, private val visible: Set<Long>) {
    private val prompts = archives.filter { it.first().sender == "user" }.sortedBy { it.first().historySequence }

    fun match(start: Long?, turns: List<CompletedTurn>): List<Pair<CompletedTurn, List<TimelineMessage>>> {
        val boundary = start?.takeIf { it < 0 || it in visible }
        val candidates = turns.map { turn -> turn.candidates(prompts, boundary) }
        val positions = uniqueArchivePositions(candidates, prompts.indices)
        return turns.mapIndexedNotNull { index, turn ->
            positions[index]?.let { turn to prompts[it] }
        }
    }
}

/** 按派发顺序逐个匹配升序的归档候选。正反两次核对位置相同，才足以区分连续同文输入。 */
fun uniqueArchivePositions(candidates: List<Set<Int>>, positions: IntRange): List<Int?> {
    val earliest = align(candidates, positions)
    val latest = align(candidates.asReversed(), positions.reversed()).asReversed()
    return earliest.mapIndexed { index, position -> position?.takeIf { it == latest[index] } }
}

private fun align(options: List<Set<Int>>, order: IntProgression): List<Int?> {
    var next = order.first
    return options.map { indices ->
        val available = if (order.step > 0) indices.firstOrNull { it >= next } else indices.lastOrNull { it <= next }
        if (available != null) next = available + order.step
        available
    }
}

private fun List<TimelineMessage>.mergeReplays(
    matches: List<Pair<CompletedTurn, List<TimelineMessage>>>,
): List<TimelineMessage> {
    val merged = mutableMapOf<String, TimelineMessage>()
    val consumed = mutableSetOf<String>()
    for ((turn, archive) in matches) {
        turn.merge(archive).forEach { merged[it.id] = it }
        consumed += turn.user.id
        archive.mapTo(consumed) { it.id }
    }
    return if (merged.isEmpty()) this else mapNotNull { merged[it.id] ?: it.takeUnless { row -> row.id in consumed } }
}

private class CompletedTurn(
    val user: TimelineMessage,
    private val replies: List<TimelineMessage>,
    val atom: LocalSendAtom,
) {
    // 首发可能先于镜像保存空首屏。此时只从已完成的同轮 ACP 回复读取派发边界。
    fun dispatchBoundary(completeHistory: Boolean): Long? {
        val beforeDispatch = replies.map { it.acpDispatchBoundary() }.distinct().singleOrNull()
        // 创建发送记录与实际派发间可能读完上一轮。优先使用已证实的较新边界。
        return listOfNotNull(atom.sentAfterSequence, beforeDispatch).maxOrNull()
            ?.takeIf { it.isUsableHistoryBoundary(completeHistory) }
    }

    fun candidates(archives: List<List<TimelineMessage>>, boundary: Long?): Set<Int> {
        val same = archives.indices.filter { samePrompt(archives[it].first()) }
        val identified = same.filter { hasIdentity(archives[it].first()) }
        val positions = when {
            identified.isNotEmpty() -> identified
            user.historySequence != null -> same.filter { archives[it].first().historySequence == user.historySequence }
            boundary != null -> same.filter { requireNotNull(archives[it].first().historySequence) > boundary }
            // 旧镜像缺少发送边界时还要核验临时回执、完整回复及归档唯一位置。
            atom.sentAfterSequence == null && atom.hasAcpEcho -> same.filter { archives[it].first().isAcpArchive() }
            else -> emptyList()
        }
        return comparablePositions(archives, positions, boundary)
    }

    private fun comparablePositions(
        archives: List<List<TimelineMessage>>, positions: List<Int>, boundary: Long?,
    ): Set<Int> = positions.filterTo(linkedSetOf()) { index ->
        val archive = archives[index]
        val prompt = archive.first()
        val linked = prompt.clientMessageId == atom.clientMessageId || prompt.archiveRequestIds == setOf(atom.clientMessageId.value)
        // 补齐回答不会消除明确的原生轮次冲突。归档仅有提问和完整问答沿用同一规则。
        if (prompt.isAcpArchive() && !linked && !compatibleArchiveTurn(prompt)) return@filterTo false
        if (archive.size == 1) {
            // 历史读取与发送交错时，末轮可能只有用户消息。只合并已核验的提问，实时回复保留原身份。
            val atTail = boundary != null && index == archives.lastIndex
            positions.size == 1 && (linked || atTail) && canAdoptOpenPrompt(prompt, linked)
        } else covers(archive)
    }

    // 数字归档允许重编 Host 轮次。两边已有不同原生轮次时，不能仅凭末尾同文认领。
    private fun compatibleArchiveTurn(prompt: TimelineMessage): Boolean {
        val live = user.generationId ?: return false
        if (live == prompt.generationId || live.startsWith("request:") || live.startsWith("acp-turn:")) return true
        return prompt.generationId?.toLongOrNull() != null && live.toLongOrNull() == null
    }

    private fun canAdoptOpenPrompt(first: TimelineMessage, linked: Boolean): Boolean =
        first.isAcpArchive() && first.verifiedPromptOrigin(linked) && atom.mayClaim() &&
            atom.submissionState == LocalSubmissionState.ACCEPTED && (user.localPlaceholder || linked && user.id == first.id) &&
            replies.all { it.id.startsWith("remote-acp-stream:") && it.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE }

    // 归档已明确绑定原请求时，镜像会展示用户提交的原文。只允许该绑定保留排序位置。
    private fun TimelineMessage.verifiedPromptOrigin(linked: Boolean) =
        bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE || linked && bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION &&
            clientMessageId == atom.clientMessageId && atom.matchesTimelineIdentity(this)

    private fun samePrompt(first: TimelineMessage) = first.sender == "user" && first.parts.matchesUserEcho(user.parts) &&
        first.conversationId == user.conversationId && !first.isDeleted && !first.hasUnverifiedBody && !first.hasHiddenBodyBlocks &&
        first.allowsClaim(atom.clientMessageId) && (first.clientMessageId == null || first.clientMessageId == user.clientMessageId)

    private fun hasIdentity(first: TimelineMessage) =
        first.clientMessageId == user.clientMessageId || first.generationId == user.generationId ||
            first.archiveRequestIds == setOf(atom.clientMessageId.value)

    private fun covers(archive: List<TimelineMessage>): Boolean {
        val body = archive.drop(1)
        if (body.isEmpty() || body.any { !it.isReplayBody() }) return false
        if (!replies.coversCalls(body) || !canMergeAttachments(body)) return false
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
            replies.last().hasFinalTail(last)
    }

    /** 同轮已核对整段顺序。按正文与工具首次出现的位置对齐，保留决策前后的消息边界。 */
    fun merge(archive: List<TimelineMessage>): List<TimelineMessage> {
        val results = archive.flatMap { it.executionSteps }.associateBy { it.stepId }
        val prompt = mergedPrompt(archive.first())
        val body = archive.drop(1)
        // 已核实同一次提问时实时答复跟随归档轮次，保留原回复标识，不伪造尚未到达的归档序号。
        if (body.isEmpty()) return listOf(prompt) + replies.map { it.copy(generationId = prompt.generationId) }
        val positions = ReplayPositions(body)
        return listOf(prompt) + replies.map { reply ->
            val updated = reply.mergeResults(results).copy(historySequence = positions.next(reply), generationId = prompt.generationId)
            if (reply === replies.last()) updated.withFinalEvidence(body.last()) else updated
        }
    }

    private fun mergedPrompt(first: TimelineMessage): TimelineMessage {
        // 没有实时用户回显时，用已经核对过的 Agent 原始归档接管本机受理占位。
        val adopt = first.isAcpArchive() && (atom.hasAcpEcho || user.localPlaceholder)
        return (if (adopt && !atom.hasAcpEcho) first else user).copy(
            id = if (adopt) first.id else user.id, localPlaceholder = !adopt && user.localPlaceholder,
            generationId = if (adopt) first.generationId else user.generationId,
            archiveRequestIds = first.archiveRequestIds, olderHistoryOnly = first.olderHistoryOnly,
            historySequence = first.historySequence, timestamp = first.timestamp.takeIf { it > 0 } ?: user.timestamp,
            clientMessageId = user.clientMessageId, state = user.state,
        )
    }
}

private fun TimelineMessage.acpDispatchBoundary(): Long? =
    sentAfterSequence.takeIf { id.startsWith("remote-acp-stream:") && bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE }

// 已核实为空的派发边界只适用于当前已读到历史起点的窗口。
private fun Long.isUsableHistoryBoundary(completeHistory: Boolean) = this >= 0 || completeHistory

private fun TimelineMessage.withFinalEvidence(last: TimelineMessage): TimelineMessage {
    if (last.replyPhase != ReplyPhase.FINAL || !hasFinalTail(last)) return this
    val additions = last.attachments().filterNot { it in parts }
    // 只有末段包含终答时，前面的播报仍按工具偏移归入过程卡。
    val phase = if (last.bodyText() == bodyText()) ReplyPhase.FINAL else replyPhase
    return copy(replyPhase = phase, parts = parts + additions)
}

private fun TimelineMessage.hasFinalTail(last: TimelineMessage): Boolean {
    val text = bodyText()
    if (last.bodyText() == text) return true
    val offset = timelineSteps.maxOfOrNull { it.bodyOffset } ?: return false
    return offset in 1..text.length && text.substring(offset) == last.bodyText()
}

/** 部分归档可补已知调用的结果，不能引入未知调用或改变顺序。 */
private fun List<TimelineMessage>.coversCalls(body: List<TimelineMessage>): Boolean {
    val live = callIds()
    val saved = body.callIds()
    if (saved == live) return true
    if (saved.isEmpty() || saved.size >= live.size) return false
    val included = saved.toSet()
    return saved.size == included.size && live.filter { it in included } == saved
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

internal fun TimelineMessage.mergeResults(results: Map<String, NativeExecutionStep>): TimelineMessage {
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
    sender == "assistant" && !isDeleted && failure == null && (!hasUnverifiedBody || parts.isEmpty()) &&
        parts.all { it is MessagePart.Text || it is MessagePart.Attachment }

private fun TimelineMessage.bodyText(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

private fun List<TimelineMessage>.completedTurn(
    atoms: Map<ClientMessageId, LocalSendAtom>, linked: TimelineMessage?,
): CompletedTurn? {
    val user = singleOrNull { it.sender == "user" && it.clientMessageId != null } ?: linked ?: return null
    val replies = filterNot { it === user }.sortedBy { it.orderSequence }
    if (replies.isEmpty() || replies.any { !it.isCompleteProjection() }) return null
    val atom = atoms[user.clientMessageId]?.takeIf { it.confirms(user) } ?: return null
    return CompletedTurn(user, replies, atom)
}

private fun TimelineMessage.isCompleteProjection() =
    localPlaceholder && state == "CONFIRMED" && isReplayBody()

private fun LocalSendAtom.confirms(user: TimelineMessage) =
    !isDeleted && status == AgentMessageStatus.COMPLETED &&
        (messageId == user.id || user.isAcpArchive() && matchesTimelineIdentity(user))
