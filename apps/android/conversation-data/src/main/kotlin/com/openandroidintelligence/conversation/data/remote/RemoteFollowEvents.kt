package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.ReceiveChannel

internal suspend fun RemoteConversationRepository.ensureHistoryFollow(id: String, cursor: String?, legacyRead: Boolean) {
    if (cursor == null || legacyRead) ensureFollow(id, carrier.canReadHistoryAfterOwnershipDenied)
}

internal suspend fun RemoteConversationRepository.ensureFollow(id: String, allowHistoryWithoutFollow: Boolean = false) {
    sessionFollows.restoreSharedSubscriptions?.invoke()
    follows.awaitOpen(id, allowHistoryWithoutFollow) { followConversation(id, it) }
}

private suspend fun RemoteConversationRepository.followConversation(id: String, follow: RemoteFollowBindings.Binding) {
    sharedStreamHealth.value = StreamHealth.CONNECTING
    var failure: Exception? = null
    try {
        // 先接上连接的移除通知，再让 Host 重发待答请求。
        questionRemovalsReady.await()
        val sessionId = RemoteLocalIds.decode(id)
        restorePriorStreams(id)
        val frames = sessionFollows.open(sessionId)
        val source = if (carrier.canReadHistoryAfterOwnershipDenied) frames.withOpeningOwnershipFailure(follow.ready) else frames
        collectFollowFrames(id, sessionId, follow, source)
        if (carrier.supportsAgentQuestions) throw RemoteSessionException("REMOTE_STREAM_CLOSED")
    } catch (cancelled: CancellationException) {
        failure = cancelled
        throw cancelled
    } catch (cause: IllegalStateException) {
        failure = cause
    } catch (cause: IllegalArgumentException) {
        failure = cause
    } catch (cause: IOException) {
        failure = cause
    } catch (cause: ArithmeticException) {
        failure = cause
    } finally {
        finishFollow(id, follow, failure)
    }
}

private suspend fun RemoteConversationRepository.restorePriorStreams(id: String) {
    val read = readPriorStreams ?: return
    if (carrier.backend == "codex") return
    val target = projection(id)
    val saved = try {
        read(id)
    } catch (failure: IOException) {
        // 暂时读不到上次的候选行时保留它们，继续订阅，不凭缺失的证据撤回。
        GatewayLog.w("RemoteSessionHistory", "stage=stream.restore kind=${failure.javaClass.simpleName}")
        emptyList()
    }
    current()
    synchronized(target) { target.priorStreams.remember(target, saved) }
}

private fun RemoteConversationRepository.finishFollow(id: String, follow: RemoteFollowBindings.Binding, failure: Exception?) {
    if (carrier.backend == "harness") projections[id]?.disconnectQuestionTurn()
    questions.disconnect(id)
    // 先释放旧绑定，再唤醒等待开流的调用方；重试可接收 Host 重发的待答请求。
    if (carrier.supportsAgentQuestions) follows.release(id, follow)
    val canReopen = failure.canReopenFollow()
    val outcome = when (failure) {
        null -> RemoteSessionException("REMOTE_STREAM_CLOSED")
        is CancellationException -> failure
        else -> {
            val detail = failure.followFailure()
            streamFailures[id] = ConversationStreamFailure(id, detail, canRetry = carrier.supportsAgentQuestions || canReopen)
            if (canReopen) follows.release(id, follow)
            activeConversationChanged()
            ConversationFailureException(detail).apply { initCause(failure) }
        }
    }
    follow.ready.completeExceptionally(outcome)
}

/** 写盘期间只预取有限帧，按原顺序消化已经排队的内容，不为凑批等待下一个字。 */
private suspend fun RemoteConversationRepository.collectFollowFrames(
    id: String, sessionId: String, follow: RemoteFollowBindings.Binding, source: Flow<RemoteFollowFrame>,
) = supervisorScope {
    val incoming = source.buffer(MAX_FOLLOW_BATCH).produceIn(this)
    try {
        for (first in incoming) {
            var next: RemoteFollowFrame? = first
            while (next != null) {
                next = acceptFollowFrame(id, sessionId, follow, next, incoming)
            }
        }
    } finally {
        incoming.cancel()
    }
}

private suspend fun RemoteConversationRepository.acceptFollowFrame(
    id: String, sessionId: String, follow: RemoteFollowBindings.Binding,
    frame: RemoteFollowFrame, incoming: ReceiveChannel<RemoteFollowFrame>,
): RemoteFollowFrame? {
    current()
    if (acceptFollowControl(id, frame)) return null
    if (frame.value.text("type") == "remote-stream-ready") {
        streamFailures.remove(id)
        activeConversationChanged()
        sharedStreamHealth.value = StreamHealth.LIVE
        if (follow.ready.complete(Unit)) scheduleDeliveryRetry(id)
        return null
    }
    frame.value.sessionErrorArgs(sessionId)?.let {
        acceptSessionNotice(id, it)
        return null
    }
    val boundary = withSessionLock(id) { acceptTurnFrames(id, sessionId, frame, incoming) }
    if (follow.ready.isCompleted) scheduleDeliveryRetry(id)
    return boundary
}

private const val MAX_FOLLOW_BATCH = 8

private fun RemoteFollowFrame.isControlBoundary(sessionId: String): Boolean =
    sharedEventsStatus != null || questionControlStatus != null || questionUpdate != null ||
        value.text("type") == "remote-stream-ready" || value.text("type") == "remote-stream-closed" ||
        value.sessionErrorArgs(sessionId) != null

private suspend fun RemoteConversationRepository.acceptFollowControl(id: String, frame: RemoteFollowFrame): Boolean {
    val eventsStatus = frame.sharedEventsStatus
    val controlStatus = frame.questionControlStatus
    val question = frame.questionUpdate
    when {
        eventsStatus != null -> updateSharedFailure(id, eventsStatus, sharedEventFailures)
        controlStatus != null -> updateSharedFailure(id, controlStatus, questionControlFailures)
        question != null -> {
            val started = withSessionLock(id) { acceptFollowQuestion(id, question) }
            if (started) activeConversationChanged()
        }
        else -> {
            if (frame.value.text("type") == "remote-stream-closed") questions.disconnect(id)
            return false
        }
    }
    return true
}

private suspend fun RemoteConversationRepository.acceptFollowQuestion(id: String, update: RemoteQuestionUpdate): Boolean {
    val target = projection(id)
    val result = synchronized(target) { target.projectFollowQuestion(id, update, questions, clock, carrier.backend == "cursor") }
    result.events.forEach { publish(id, it) }
    return result.started
}

private fun RemoteConversationRepository.acceptSessionNotice(id: String, args: List<JsonValue>) {
    val detail = args.getOrNull(1)?.let { remoteConversationFailure(it) } ?: return
    val target = projection(id)
    val terminal = synchronized(target) { target.generationId?.let(target::terminal) }
    if (terminal?.failure?.containsNotice(detail) == true) return
    streamFailures[id] = ConversationStreamFailure(id, detail, sessionNotice = true)
    activeConversationChanged()
}

/** 只合并同一回复的连续可见前缀。控制帧留到释放会话锁后按原顺序处理。 */
private suspend fun RemoteConversationRepository.acceptTurnFrames(
    id: String, sessionId: String, first: RemoteFollowFrame, incoming: ReceiveChannel<RemoteFollowFrame>,
): RemoteFollowFrame? {
    val buffered = mutableListOf<VerifiedConversationEvent.TimelineUpsert>()
    var frame = first
    try {
        repeat(MAX_FOLLOW_BATCH) { index ->
            current()
            acceptTurnFrame(id, sessionId, frame, buffered)
            if (buffered.isEmpty() || index == MAX_FOLLOW_BATCH - 1) return null
            frame = incoming.tryReceive().getOrNull() ?: return null
            if (frame.isControlBoundary(sessionId)) return frame
        }
        return null
    } finally {
        if (currentCoroutineContext().isActive) flushReplies(buffered)
    }
}

private suspend fun RemoteConversationRepository.flushReplies(buffered: MutableList<VerifiedConversationEvent.TimelineUpsert>) {
    if (buffered.isEmpty()) return
    val replies = buffered.toList()
    buffered.clear()
    // 最后一个完整快照已含全部前缀和最新游标。各窗口仍按原顺序接收每一段。
    eventSubscribers.observeOnEvent { commitWithRetry(replies.last(), checkpoint = true) }
    for (reply in replies) {
        current()
        eventSubscribers.observeOnEvent { onEvent(workspace.endpoint.key, reply) }
        eventSubscribers.publish(reply)
    }
}

private suspend fun RemoteConversationRepository.acceptTurnFrame(
    id: String, sessionId: String, frame: RemoteFollowFrame, buffered: MutableList<VerifiedConversationEvent.TimelineUpsert>,
) {
    val target = projection(id)
    if (isStalePreloadFrame(id, target, frame.value)) return flushReplies(buffered)
    val approvalEvents = if (SessionCapability.APPROVAL in carrier.capabilities) {
        approvals.accept(id, sessionId, frame)
    } else emptyList()
    val (decoded, ended) = synchronized(target) {
        target.projectFollowFrame(id, frame.value, approvalEvents, questions.takeIf { carrier.supportsAgentQuestions })
    }
    val reply = (decoded.singleOrNull() as? VerifiedConversationEvent.TimelineUpsert)?.takeIf {
        commitEvent != null && ended == null && it.canBatchReply()
    }
    if (reply == null || buffered.lastOrNull()?.message?.isCumulativeTextPrefixOf(reply.message) == false) {
        flushReplies(buffered)
    }
    if (ended != null) recordTurnEnd(id, target, ended)
    updatePendingGeneration(id, target)
    if (reply != null) buffered.add(reply) else decoded.forEach { publish(id, it) }
    settleFollowTurnEnd(id, target, ended)
    activeConversationChanged()
}

internal suspend fun RemoteConversationRepository.settleFollowTurnEnd(id: String, target: RemoteTimelineProjection, ended: RemoteFollowTurnEnd?) {
    val settled = settlePending(id, target)
    val generation = ended?.generationId ?: return
    val harness = carrier.backend == "harness"
    if (!harness && settled != 0) return
    if (hasPendingTurns(id) { it.blocksTerminal(target, generation, harness) }) return
    val terminal = synchronized(target) { target.terminal(generation) } ?: return
    current()
    val event = terminal.toRemoteTurnEvent(id) ?: return
    if (publishedTurnTerminals.add(id to terminal.generationId)) {
        acceptRepositoryEvent(event, checkpoint = false)
    }
}

// 预加载只接收会话级待办，旧轮的正文和工具仍由历史读取处理。
private fun RemoteConversationRepository.isStalePreloadFrame(id: String, target: RemoteTimelineProjection, frame: JsonValue): Boolean {
    if (frame.isAcpTaskUpdate() || !frame.isAcpTurnUpdate()) return false
    val active = synchronized(target) { target.generationId }
    val turns = pending[id] ?: return false
    return synchronized(turns) { turns.values.any { it.awaitingDispatch && it.requestGeneration == active } }
}

internal fun RemoteConversationRepository.recordTurnEnd(id: String, target: RemoteTimelineProjection, ended: RemoteFollowTurnEnd, recovered: Boolean = false) {
    val notice = streamFailures[id]
    val terminal = synchronized(target) { target.terminal(ended.generationId) }
    if (carrier.supportsAgentQuestions && ended.newTerminal) {
        questions.settleTurn(id, target, terminal, ended.submittedGenerationId, recovered)
    }
    if (notice?.sessionNotice == true && terminal?.failure?.containsNotice(notice.failure) == true) {
        streamFailures.remove(id, notice)
    }
    val turns = pending[id] ?: return
    synchronized(turns) {
        turns.values.filter { it.canOwn(ended) }
            .forEach { it.identityReady.complete(IdentityResolution.TURN_ENDED) }
    }
}

private fun RemoteConversationRepository.updatePendingGeneration(id: String, target: RemoteTimelineProjection) {
    val request = target.clientRequestId ?: return
    val turns = pending[id] ?: return
    synchronized(turns) {
        val turn = turns[request]?.takeUnless { it.awaitingTerminalEvidence || it.waitingForQueueDispatch } ?: return
        target.generationId?.let { turn.generation = it }
    }
}

internal fun RemoteConversationRepository.hasPendingTurns(id: String, blocks: (PendingTurn) -> Boolean = { true }): Boolean = pending[id]?.let { turns ->
    synchronized(turns) { turns.values.any { !it.awaitingTerminalEvidence && blocks(it) } }
} == true

internal suspend fun RemoteConversationRepository.publish(id: String, event: VerifiedConversationEvent) {
    current()
    if (event is VerifiedConversationEvent.MessageAccepted) {
        if (acceptedUserMessages.putIfAbsent(id to event.correlationId, event.messageId) != null) return
    }
    if (event is VerifiedConversationEvent.TimelineUpsert &&
        ContextInjectionFilter.classifySender(event.message.sender) == ContextInjectionFilter.SenderRole.USER
    ) {
        event.message.clientMessageId?.let { clientId ->
            publish(id, VerifiedConversationEvent.MessageAccepted("user-accepted:${clientId.value}", event.occurredAt,
                event.message.id, clientId.value, ConversationId(id)))
        }
    }
    acceptRepositoryEvent(event, checkpoint = true)
    current()
    eventSubscribers.publish(event)
}

private suspend fun RemoteConversationRepository.acceptRepositoryEvent(event: VerifiedConversationEvent, checkpoint: Boolean) {
    eventSubscribers.observeOnEvent {
        commitWithRetry(event, checkpoint)
        onEvent(workspace.endpoint.key, event)
    }
}

/** 仅重试存储。通知和订阅交付在提交成功后各执行一次，不重复发起远端请求。 */
private suspend fun RemoteConversationRepository.commitWithRetry(event: VerifiedConversationEvent, checkpoint: Boolean) {
    val commit = commitEvent ?: return
    var failures = 0
    while (true) {
        current()
        try {
            return commit(event, checkpoint)
        } catch (failure: IOException) {
            if (++failures >= 4) throw LocalCommitExhausted(failure)
            delay(250L shl (failures - 1))
        }
    }
}
