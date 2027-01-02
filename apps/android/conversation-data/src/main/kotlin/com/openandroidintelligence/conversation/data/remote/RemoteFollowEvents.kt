package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.ReceiveChannel

/** 首屏已经确定为空，开流失败仍由原有的订阅状态与手动重试入口呈现。 */
internal fun RemoteConversationRepository.followFreshSession(id: String) {
    scope.launch {
        try {
            ensureFollow(id)
        } catch (failure: ConversationFailureException) {
            GatewayLog.w("RemoteSessionHistory", "stage=stream.open kind=" + failure.javaClass.simpleName)
        } catch (failure: RemoteSessionException) {
            GatewayLog.w("RemoteSessionHistory", "stage=stream.open kind=" + failure.javaClass.simpleName)
        }
    }
}

internal suspend fun RemoteConversationRepository.ensureHistoryFollow(id: String, cursor: String?, legacyRead: Boolean) {
    if (cursor == null || legacyRead) ensureFollow(id, carrier.canReadHistoryAfterOwnershipDenied)
}

internal suspend fun RemoteConversationRepository.ensureFollow(id: String, allowHistoryWithoutFollow: Boolean = false) {
    sessionFollows.restoreSharedSubscriptions?.invoke()
    follows.awaitOpen(id, allowHistoryWithoutFollow) { followConversation(id, it) }
}

private suspend fun RemoteConversationRepository.followConversation(id: String, follow: RemoteFollowBindings.Binding) {
    var failure: Exception? = null
    try {
        // 新会话首次建流没有断线缺口。不要让界面把初次连接误判为掉线而补读空历史。
        // 本地队列缺口不改变连接状态，避免引发全工作台刷新与重复补读。
        if (id !in freshlyCreatedSessions && streamFailures[id]?.isLocalDeliveryGap() != true) {
            sessionFollowHealth.update { it + (id to StreamHealth.CONNECTING) }
        }
        activeConversationChanged()
        failure = receiveFollow(id, follow)
    } finally {
        try {
            finishFollow(id, failure)
        } finally {
            // 清理也可能失败。释放后才唤醒等待方，避免重入时复用已结束的订阅。
            follows.release(id, follow, failed = failure != null)
        }
        activeConversationChanged()
    }
    if (follow.ready.isCompleted) return
    val outcome = if (failure == null) RemoteSessionException("REMOTE_STREAM_CLOSED")
    else ConversationFailureException(failure.followFailure()).apply { initCause(failure) }
    follow.ready.completeExceptionally(outcome)
}

private suspend fun RemoteConversationRepository.receiveFollow(id: String, follow: RemoteFollowBindings.Binding): Exception? = try {
    follow.awaitRetry()
    // 先接上连接的移除通知，再让 Host 重发待答请求。
    questionRemovalsReady.await()
    val sessionId = RemoteLocalIds.decode(id)
    restorePriorStreams(id)
    val frames = sessionFollows.open(sessionId)
    val source = if (carrier.canReadHistoryAfterOwnershipDenied) frames.withOpeningOwnershipFailure(follow.ready) else frames
    val interrupted = collectFollowFrames(id, sessionId, follow, source)
    if (interrupted || carrier.requiresRetryOnClose()) RemoteSessionException("REMOTE_STREAM_CLOSED") else null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    failure
} catch (failure: IllegalArgumentException) {
    failure
} catch (failure: IOException) {
    failure
} catch (failure: ArithmeticException) {
    failure
}

/** Cursor 接管和 DSH 订阅仍需显式重试，其余正常关闭仅在打断问答时提示。 */
private fun RemoteSessionCarrier.requiresRetryOnClose() =
    supportsAgentQuestions && (backend == "cursor" || backend == "harness")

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

internal fun ConversationStreamFailure.isLocalDeliveryGap() =
    failure.origin == ConversationFailureOrigin.LOCAL && failure.code == "EVENT_DELIVERY_FAILED"

private val deliveryGapIds = AtomicLong()

private fun ConversationStreamFailure.withGapSequence() =
    if (isLocalDeliveryGap()) copy(gapSequence = deliveryGapIds.incrementAndGet()) else this

private fun RemoteConversationRepository.finishFollow(id: String, failure: Exception?) {
    val detail = failure?.followFailure()
    val transportFailed = failure?.isFollowTransportFailure() == true
    // 宿主的明确应答也能证明通道在线，首次开流被拒时还没有收到就绪帧。
    if (detail?.origin == ConversationFailureOrigin.REMOTE) {
        sharedStreamHealth.compareAndSet(StreamHealth.IDLE, StreamHealth.LIVE)
    }
    if (detail == null) streamFailures.remove(id)
    else streamFailures[id] = ConversationStreamFailure(id, detail, sessionNotice = !transportFailed, canRetry = true)
        .withGapSequence()
    sessionFollowHealth.update { if (transportFailed) it + (id to StreamHealth.FAILED) else it - id }
    if (carrier.backend == "harness") projections[id]?.disconnectQuestionTurn()
    questions.disconnect(id)
}

/** 写盘期间只预取有限帧，按原顺序消化已经排队的内容，不为凑批等待下一个字。 */
private suspend fun RemoteConversationRepository.collectFollowFrames(
    id: String, sessionId: String, follow: RemoteFollowBindings.Binding, source: Flow<RemoteFollowFrame>,
): Boolean = supervisorScope {
    val incoming = source.buffer(MAX_FOLLOW_BATCH).produceIn(this)
    var interrupted: Boolean? = null
    try {
        for (first in incoming) {
            var next: RemoteFollowFrame? = first
            while (next != null) {
                if (next.value.text("type") == "remote-stream-closed" && next.sharedEventsStatus == null) {
                    interrupted = questions.disconnect(id)
                }
                next = acceptFollowFrame(id, sessionId, follow, next, incoming)
            }
        }
        // 少数载体直接结束流，没有单独的关闭帧。
        interrupted ?: questions.disconnect(id)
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
        // 重新订阅只能恢复之后的事件，先前缺口要等本次历史补读成功才能确认。
        streamFailures.computeIfPresent(id) { _, detail -> detail.takeIf { it.isLocalDeliveryGap() } }
        sessionNotices.remove(id)
        follow.opened()
        sessionFollowHealth.update { it + (id to StreamHealth.LIVE) }
        activeConversationChanged()
        sharedStreamHealth.value = StreamHealth.LIVE
        if (follow.ready.complete(Unit)) scheduleDeliveryRetry(id)
        return null
    }
    frame.value.sessionErrorArgs(sessionId)?.let {
        acceptSessionNotice(id, it)
        return null
    }
    if (frame.value.text("type") != "remote-stream-closed") follow.receivedData = true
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
        else -> return false
    }
    return true
}

private suspend fun RemoteConversationRepository.acceptFollowQuestion(id: String, update: RemoteQuestionUpdate): Boolean {
    val target = projection(id)
    val result = synchronized(target) { target.projectFollowQuestion(id, update, questions, clock, carrier is AcpSessionCarrier) }
    result.events.forEach { publish(id, it) }
    return result.started
}

private fun RemoteConversationRepository.acceptSessionNotice(id: String, args: List<JsonValue>) {
    val detail = args.getOrNull(1)?.let { remoteConversationFailure(it) } ?: return
    val target = projection(id)
    val terminal = synchronized(target) { target.generationId?.let(target::terminal) }
    if (terminal?.failure?.containsNotice(detail) == true) return
    sessionNotices[id] = ConversationStreamFailure(id, detail, sessionNotice = true, canRetry = true)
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
    // 启动清单与外部客户端的同文开场可能完全同形。原文照常交付，不建立本机在途轮次。
    val text = frame.startupText ?: return acceptActiveTurnFrame(id, sessionId, frame, buffered)
    flushReplies(buffered)
    val target = projection(id)
    val events = synchronized(target) { target.projectStartupText(text, clock()) }
    events.forEach { publish(id, it) }
}

private suspend fun RemoteConversationRepository.acceptActiveTurnFrame(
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
    if (decoded.isNotEmpty()) freshlyCreatedSessions.remove(id)
    val reply = batchableReply(decoded, ended)
    if (reply == null || buffered.lastOrNull()?.message?.isCumulativeTextPrefixOf(reply.message) == false) {
        flushReplies(buffered)
    }
    if (ended != null) recordTurnEnd(id, target, ended)
    updatePendingGeneration(id, target)
    if (reply != null) buffered.add(reply) else decoded.forEach { publish(id, it) }
    settleFollowTurnEnd(id, target, ended)
    activeConversationChanged()
}

private fun RemoteConversationRepository.batchableReply(
    decoded: List<VerifiedConversationEvent>, ended: RemoteFollowTurnEnd?,
) = (decoded.singleOrNull() as? VerifiedConversationEvent.TimelineUpsert)?.takeIf {
    commitEvent != null && ended == null && it.canBatchReply()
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
        // 电脑发起的轮次没有本机发送回执。让每个窗口按正文之后的顺序收到终态，避免等待其他窗口消费。
        current()
        eventSubscribers.publish(event)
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
    if (ended.newTerminal) held[id]?.resumeBusy()
    val notice = sessionNotices[id]
    val terminal = synchronized(target) { target.terminal(ended.generationId) }
    if (carrier.supportsAgentQuestions && ended.newTerminal) {
        questions.settleTurn(id, target, terminal, ended.submittedGenerationId, recovered)
    }
    val succeeded = ended.newTerminal && terminal?.state == GenerationState.COMPLETED
    if (notice != null && (succeeded || terminal?.failure?.containsNotice(notice.failure) == true)) {
        sessionNotices.remove(id, notice)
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
        val turn = turns[request]?.takeUnless { it.awaitingTerminalEvidence || it.awaitingDispatch } ?: return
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

/** 合并批次的排队回执全部提交后再通知窗口，避免后续提交失败时出现半批排队消息。 */
internal suspend fun RemoteConversationRepository.publishQueueAdmissions(events: List<VerifiedConversationEvent.PendingDeliveryUpdated>) {
    eventSubscribers.observeOnEvent {
        events.forEach { commitWithRetry(it, checkpoint = true) }
        current()
        currentCoroutineContext().ensureActive()
        events.forEach { onEvent(workspace.endpoint.key, it) }
    }
    events.forEach { eventSubscribers.publish(it) }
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
