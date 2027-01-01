package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.matchesUserEcho
import com.openandroidintelligence.conversation.model.uniqueArchivePositions
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage

internal fun TimelineMessage.hasTemporaryTurn() =
    generationId?.startsWith("request:") == true || generationId?.startsWith("acp-turn:") == true

private fun TimelineMessage.isAcpAttempt() =
    localPlaceholder && id.startsWith("remote-acp-stream:") && generationId != null && sender == "assistant"

private fun TimelineMessage.isAcpEcho() =
    sender == "user" && id.startsWith("remote-acp-user:") && historySequence == null

/** 临时回复已显示的每项内容都必须有对应证据。纯工具行允许归档补上结果和终答。 */
private fun List<TimelineMessage>.matchesAcpStream(live: TimelineMessage): Boolean {
    if (isEmpty() || !live.canCompareReply()) return false
    val text = live.visibleBody()
    if (text.isBlank() && !live.hasExecutionSteps) return false
    if (text.isNotBlank() && joinToString("") { it.visibleBody() } != text) return false
    if (flatMap { it.parts.filterIsInstance<MessagePart.Attachment>() } != live.parts.filterIsInstance<MessagePart.Attachment>()) {
        return false
    }
    val thoughts = flatMap { row -> row.reasoning.map { it.text.trim() } }
    if (live.hasReasoningSteps && thoughts != live.reasoning.map { it.text.trim() }) return false
    return flatMap { it.executionSteps }.coversCalls(live.executionSteps)
}

private fun List<NativeExecutionStep>.coversCalls(live: List<NativeExecutionStep>): Boolean {
    val calls = live.map { it.stepId }
    val included = calls.toSet()
    val matched = filter { it.stepId in included }
    return matched.map { it.stepId } == calls && matched.zip(live).all { (saved, step) -> saved.covers(step) }
}

private fun NativeExecutionStep.covers(step: NativeExecutionStep): Boolean =
    (!ToolCallPairing.isTerminalStatus(step.status) || status == step.status) &&
        (step.output.isNullOrEmpty() || output == step.output) &&
        (ToolCallPairing.isPlaceholderToolName(step.toolName) || toolName == step.toolName)

private fun TimelineMessage.visibleBody() = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

/** 只在当前页同一个提问与其后回复之间对账，保留独立插话和决策分段。 */
private data class ArchiveTurn(val user: TimelineMessage, val body: List<TimelineMessage>) {
    fun identifies(echo: TimelineMessage): Boolean {
        val client = echo.clientMessageId
        if (conflictsWith(client)) return false
        return samePrompt(echo) && (user.generationId == echo.generationId || client != null && hasClient(client))
    }

    fun covers(echo: TimelineMessage, stream: TimelineMessage): Boolean {
        if (!echo.hasTemporaryTurn() || !samePrompt(echo)) return false
        if (conflictsWith(echo.clientMessageId) || !after(echo)) return false
        return body.matchesAcpStream(stream)
    }

    // 没有用户回显时也要核对回复所属的轮次。数字归档可以重编 Host 原生轮次。
    private fun matchesTurn(client: ClientMessageId, stream: TimelineMessage) =
        hasClient(client) || user.generationId == stream.generationId || stream.hasTemporaryTurn() ||
            isNumericTurnId(user.generationId) && !isNumericTurnId(stream.generationId)

    // 原生归档可能重编消息和轮次号。整轮、派发边界、原稿和附件须同时吻合。
    fun coversSubmission(target: RemoteTimelineProjection, client: ClientMessageId, stream: TimelineMessage, echo: TimelineMessage?) =
        stream.sentAfterSequence != null && !conflictsWith(client) && matchesTurn(client, stream) && (echo == null || samePrompt(echo)) &&
            after(stream) && target.userEchoes.matchesArchive(user, client) && body.matchesAcpStream(stream)

    private fun samePrompt(echo: TimelineMessage) =
        user.conversationId == echo.conversationId && user.parts.matchesUserEcho(echo.parts)

    fun after(live: TimelineMessage) =
        !user.olderHistoryOnly && requireNotNull(user.historySequence) > (live.sentAfterSequence ?: -1L)

    private fun conflictsWith(client: ClientMessageId?) =
        user.conflictsWithRequest(client) || user.clientMessageId != null && user.clientMessageId != client

    private fun hasClient(client: ClientMessageId) = client.value in user.archiveRequestIds || user.clientMessageId == client
}

private fun List<TimelineMessage>.archiveTurn(target: RemoteTimelineProjection): ArchiveTurn? {
    val user = singleOrNull { it.sender == "user" } ?: return null
    if (!user.isPriorEvidence(target.sessionId) || user.parts.isEmpty()) return null
    val body = filterNot { it === user }.sortedBy { it.historySequence }
    if (body.any { !it.canCompareReply() }) return null
    if (body.firstOrNull()?.historySequence?.let { it < requireNotNull(user.historySequence) } == true) return null
    target.userEchoes.archivedClient(user)?.let { target.confirmArchivedUser(user, it) }
    return ArchiveTurn(target.rows.getValue(user.id), body)
}

private fun TimelineMessage.canCompareReply() =
    sender == "assistant" && failure == null && !isDeleted && !endsExecutionSegment && !hasHiddenBodyBlocks

private fun TimelineMessage.isPriorEvidence(id: String) =
    conversationId?.value == id && !isDeleted && !hasUnverifiedBody && !hasHiddenBodyBlocks &&
        bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && generationId != null

private fun RemoteTimelineProjection.confirmArchivedUser(user: TimelineMessage, client: ClientMessageId) {
    if (rows[user.id]?.clientMessageId != null) return
    rows[user.id] = user.copy(clientMessageId = client, contentRevision = nextRevision())
    userRequestsByItem[user.id] = client
}

/** 上条连接只提供核对依据。修订、消息和轮次均在本次会话中重新确认。 */
internal class PriorStreamEvidence {
    var archiveTail = -1L
        private set

    private fun observeTail(rows: Collection<TimelineMessage>) {
        val tail = rows.maxOfOrNull { it.historySequence ?: -1L } ?: return
        archiveTail = maxOf(archiveTail, tail)
    }

    private val users = mutableMapOf<String, TimelineMessage>()
    private val streams = mutableMapOf<String, TimelineMessage>()

    fun remember(target: RemoteTimelineProjection, saved: List<TimelineMessage>) {
        users.clear()
        streams.clear()
        val verified = saved.filter { it.isPriorEvidence(target.sessionId) }
        observeTail(verified)
        if (target.backend == "harness") target.harnessAttemptSegments.restoreArchives(verified)
        verified.forEach { row ->
            if (row.isAcpEcho() || row.sender == "user" && row.clientMessageId != null) users[row.id] = row
            else if (row.localPlaceholder && row.sender == "assistant" && row.id !in target.rows) rememberAttempt(target, row)
        }
    }

    private fun rememberAttempt(target: RemoteTimelineProjection, row: TimelineMessage) {
        if (target.backend == "harness") {
            target.harnessReplyAttempts.restore(row)?.let { target.harnessAttemptSegments.restore(it, row) }
        } else if (row.id.startsWith("remote-acp-stream:")) streams[row.id] = row
    }

    fun coveredBy(target: RemoteTimelineProjection, pageIds: Set<String>, idle: Boolean, recent: Boolean, complete: Boolean): List<TimelineMessage> {
        val current = target.rows
        val page = pageIds.mapNotNull(current::get).filter { it.historySequence != null }
        observeTail(page)
        val archives = page.groupBy { it.generationId }.values.mapNotNull { it.archiveTurn(target) }.sortedBy { it.user.historySequence }
        if (archives.isEmpty()) return emptyList()
        val candidates = streams.filterKeys { it !in current }.values + current.values.filter { it.isAcpAttempt() }
        val replies = candidates.filter { it.historySequence == null }.groupBy { it.generationId }
        val echoes = users + current.values.filter { row ->
            row.isAcpEvidence(target.sessionId) && (row.historySequence == null || row.id !in users)
        }.associateBy { it.id }
        val prompts = echoes.values.groupBy { it.generationId }
        val attempts = (prompts.keys + replies.keys).mapNotNull { turn ->
            val stream = replies[turn]?.singleOrNull()?.takeIf { it.isSettled(idle, current) }
            val echo = prompts[turn]?.singleOrNull()
            if (echo == null && turn in prompts) return@mapNotNull null
            val client = target.completedAcpClient(turn)?.takeIf { echo == null || echo.clientMessageId == it }
            Attempt(echo, stream, client)
        }.sortedBy { it.echo?.orderSequence ?: it.stream?.orderSequence }
        val window = AcpArchiveWindow(archives, recent, complete, page.mapNotNullTo(hashSetOf()) { it.historySequence })
        val positions = uniqueArchivePositions(attempts.map { it.candidates(target, window) }, archives.indices)
        return attempts.flatMapIndexed { index, attempt ->
            val position = positions[index] ?: return@flatMapIndexed emptyList()
            attempt.replacedRows(target, archives[position])
        }
    }

    private fun TimelineMessage.isAcpEvidence(id: String) =
        this.id.startsWith("remote-acp-user:") && sender == "user" && isPriorEvidence(id)

    private fun RemoteTimelineProjection.completedAcpClient(turn: String?): ClientMessageId? =
        turn?.takeIf { terminal(it)?.state == GenerationState.COMPLETED }?.let(userEchoes::acceptedClient)

    // 仅旧连接的在途行允许由 Host 明确的空闲回执收口，不信任历史合成的结束事件。
    private fun TimelineMessage.isSettled(idle: Boolean, current: Map<String, TimelineMessage>) =
        state == "CONFIRMED" || state == "STREAMING" && idle && id !in current

    private class Attempt(val echo: TimelineMessage?, val stream: TimelineMessage?, val client: ClientMessageId?) {
        fun candidates(target: RemoteTimelineProjection, window: AcpArchiveWindow): Set<Int> {
            if (echo != null) {
                val positions = echoPositions(window.turns, window.recent)
                if (positions.isNotEmpty() || echo.hasTemporaryTurn() || client == null || stream == null) return positions
            }
            if (!window.recent) return emptySet()
            if (client == null || stream == null) return toolPositions(window.turns)
            return submissionPositions(target, window, client, stream)
        }

        private fun submissionPositions(
            target: RemoteTimelineProjection, window: AcpArchiveWindow, client: ClientMessageId, stream: TimelineMessage,
        ): Set<Int> {
            if (!window.includesDispatch(stream)) return emptySet()
            return window.turns.indices.filterTo(linkedSetOf()) {
                window.turns[it].coversSubmission(target, client, stream, echo)
            }
        }

        private fun echoPositions(archives: List<ArchiveTurn>, recent: Boolean): Set<Int> {
            val echo = requireNotNull(echo)
            val identified = archives.indices.filterTo(linkedSetOf()) { archives[it].identifies(echo) }
            if (!recent || identified.isNotEmpty() || stream == null) return identified
            val matches = archives.indices.filterTo(linkedSetOf()) { archives[it].covers(echo, stream) }
            // 只有已受理且具有本地顺序的多轮发送能按次序区分同文同答。
            if (matches.size > 1 && (echo.clientMessageId == null || echo.orderSequence == null)) return emptySet()
            return matches
        }

        private fun toolPositions(archives: List<ArchiveTurn>): Set<Int> {
            if (stream == null) return emptySet()
            val same = archives.indexOfFirst { it.user.generationId == stream.generationId }
            if (same >= 0 && archives[same].body.any { it.isAcpToolOwner() }) return setOf(same)
            if (!stream.hasExecutionSteps || !stream.hasTemporaryTurn()) return emptySet()
            val match = archives.indices.singleOrNull {
                archives[it].after(stream) && archives[it].user.archiveRequestIds.isEmpty() && archives[it].body.matchesAcpStream(stream)
            }
            return setOfNotNull(match)
        }

        fun replacedRows(target: RemoteTimelineProjection, archive: ArchiveTurn): List<TimelineMessage> = buildList {
            (echo?.clientMessageId ?: client)?.let { target.confirmArchivedUser(archive.user, it) }
            if (echo != null && echo.isAcpEcho() && echo.id != archive.user.id) add(echo)
            // 当前连接已原位接收调用结果的行就是归档中的工具归属行。
            if (stream != null && archive.body.matchesAcpStream(stream)) {
                target.retainReplyIdentity(stream, archive.body)
                add(stream)
            }
        }
    }
}

private data class AcpArchiveWindow(
    val turns: List<ArchiveTurn>, val recent: Boolean, val complete: Boolean, val sequences: Set<Long>,
) {
    // 窗口若缺少发送前后的交界，页内只有一个同文也不能证明是手机发出的消息。
    fun includesDispatch(stream: TimelineMessage): Boolean =
        stream.sentAfterSequence?.let { if (it < 0) complete else it in sequences } == true
}

/** 整轮核对成功后，按归档顺序移交阅读身份。任一正文行已有独立身份时整组保留。 */
private fun RemoteTimelineProjection.retainReplyIdentity(live: TimelineMessage, body: List<TimelineMessage>) {
    val client = live.clientMessageId ?: return
    val text = live.visibleBody().takeIf { it.isNotBlank() } ?: return
    val segments = body.filter { it.visibleBody().isNotEmpty() }
    if (segments.any { it.clientMessageId != null || it.localPlaceholder }) return
    if (segments.joinToString("") { it.visibleBody() } != text) return
    for (saved in segments) {
        rows[saved.id] = saved.copy(clientMessageId = client, contentRevision = nextRevision())
    }
}
