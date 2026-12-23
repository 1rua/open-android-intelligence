package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.question.RemoteQuestionUpdate
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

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
        val frames = sessionFollows.open(sessionId)
        val source = if (carrier.canReadHistoryAfterOwnershipDenied) frames.withOpeningOwnershipFailure(follow.ready) else frames
        source.collect { acceptFollowFrame(id, sessionId, follow, it) }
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

private suspend fun RemoteConversationRepository.acceptFollowFrame(id: String, sessionId: String, follow: RemoteFollowBindings.Binding, frame: RemoteFollowFrame) {
    current()
    if (acceptFollowControl(id, frame)) return
    if (frame.value.text("type") == "remote-stream-ready") {
        streamFailures.remove(id)
        activeConversationChanged()
        sharedStreamHealth.value = StreamHealth.LIVE
        if (follow.ready.complete(Unit)) scheduleDeliveryRetry(id)
        return
    }
    val notice = frame.value.sessionErrorArgs(sessionId)
    if (notice != null) return acceptSessionNotice(id, notice)
    withSessionLock(id) { acceptTurnFrame(id, sessionId, frame) }
    if (follow.ready.isCompleted) scheduleDeliveryRetry(id)
}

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

private suspend fun RemoteConversationRepository.acceptTurnFrame(id: String, sessionId: String, frame: RemoteFollowFrame) {
    val target = projection(id)
    if (isStalePreloadFrame(id, target, frame.value)) return
    val approvalEvents = if (SessionCapability.APPROVAL in carrier.capabilities) {
        approvals.accept(id, sessionId, frame)
    } else emptyList()
    val (decoded, ended) = synchronized(target) {
        target.projectFollowFrame(id, frame.value, approvalEvents, questions.takeIf { carrier.supportsAgentQuestions })
    }
    if (ended != null) recordTurnEnd(id, target, ended)
    updatePendingGeneration(id, target)
    decoded.forEach { publish(id, it) }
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
        commitEvent?.invoke(event, checkpoint)
        onEvent(workspace.endpoint.key, event)
    }
}
