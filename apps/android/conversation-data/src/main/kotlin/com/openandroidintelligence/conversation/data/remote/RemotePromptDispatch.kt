package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal suspend fun RemoteConversationRepository.submitMessageInternal(conversationId: String, message: OutgoingMessage): MessageAcceptance {
    current()
    val recovery = currentCoroutineContext()[RecoveryDispatch]?.let(::RemoteRecoveryDispatch)
    recovery.beforeDeadline { message.ensureSubmissionFollow { ensureFollow(conversationId) } }
    if (message.delivery == MessageDeliveryMode.STEER) return steerMessage(conversationId, message)
    val head = currentCoroutineContext()[QueuedSubmission]
    head?.requireIdle(queueBlocked(conversationId))
    queueIfBusy(conversationId, message)?.let { return it }
    head?.beginPreparation()
    val content = recovery.beforeDeadline {
        val prepared = message.prepareRemoteContent { attachmentContent(conversationId, it) }
        withDeviceContext(message, prepared)
    }
    val nativeSessionId = RemoteLocalIds.decode(conversationId)
    val preparing = carrier.promptPreparation != null || recovery != null
    val turns = pending.computeIfAbsent(conversationId) { linkedMapOf() }
    val target = projection(conversationId)
    val turn = stageSubmission(conversationId, message, target, turns, preparing, head)
    val preparation = scope.launch(recovery ?: kotlin.coroutines.EmptyCoroutineContext) {
        turn.runPrompt(recovery, { settlePromptFailure(conversationId, turn, it) }) {
            if (preparing && !isCurrentTurn(conversationId, turn)) return@runPrompt
            carrier.prepareSubmission(nativeSessionId)
            val result = carrier.dispatchSubmission(nativeSessionId, turn, content, models[conversationId], preparing) {
                beginPromptDispatch(conversationId, turn, recovery, content)
            }
            settlePromptResult(conversationId, turn, result)
        }
    }
    recovery?.await(preparation) {
        withSessionLock(conversationId) {
            synchronized(turns) { turns.remove(message.clientMessageId.value, turn) }
            synchronized(target) { turn.abandonPreparation(target, clock()) }
            activeConversationChanged()
        }
        scheduleDeliveryRetry(conversationId)
    }
    return turn.provisionalAcceptance()
}

private suspend fun RemoteConversationRepository.queueIfBusy(id: String, message: OutgoingMessage): MessageAcceptance? {
    if (message.delivery != MessageDeliveryMode.QUEUE) return null
    val queued = withSessionLock(id) {
        val target = projection(id)
        val state = synchronized(target) { target.generationState }
        if (state != GenerationState.RUNNING && state != GenerationState.QUEUED && held[id]?.hasMessages() != true) {
            return@withSessionLock null
        }
        val result = held.computeIfAbsent(id) { RemoteDeliveryQueue() }.enqueue(message)
        publish(id, message.queueAdmission(id, clock()))
        result
    }
    if (queued != null) scheduleDeliveryRetry(id)
    return queued
}

private suspend fun RemoteConversationRepository.stageSubmission(
    id: String, message: OutgoingMessage, target: RemoteTimelineProjection, turns: MutableMap<String, PendingTurn>,
    preparing: Boolean, head: QueuedSubmission?,
): PendingTurn = withSessionLock(id) {
    current()
    val busy = synchronized(target) { target.generationState.holdsRemoteQueue }
    head?.requireIdle(busy)
    val client = message.clientMessageId.value
    val members = batchMembers[client] ?: listOf(message.clientMessageId)
    val turn = synchronized(target) { target.stageRemoteTurn(message, members, lifetime, preparing, head) }
    synchronized(turns) { check(turns.putIfAbsent(client, turn) == null) { "REMOTE_SUBMISSION_ALREADY_PENDING" } }
    if (head == null) batchMembers.remove(client)
    if (!busy) synchronized(target) { target.beginTurn(turn.requestGeneration) }
    activeConversationChanged()
    turn
}

private suspend fun RemoteConversationRepository.settlePromptResult(id: String, turn: PendingTurn, result: JsonValue) {
    current()
    val receipt = RemotePromptReceipt(result)
    val target = projection(id)
    val settled = withSessionLock(id) {
        turn.generation = receipt.generation ?: synchronized(target) { target.resolveGeneration(turn.generation) }
        identifyPrompt(id, target, turn, receipt).forEach { publish(id, it) }
        turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
        val stillCurrent = isCurrentTurn(id, turn)
        if (stillCurrent) {
            publishPromptResult(id, target, turn, receipt)
            // 流可能在 RPC 回执前完成，使用已记录的终态结算本次提交。
            settlePending(id, target)
        }
        activeConversationChanged()
        stillCurrent
    }
    if (settled) scheduleDeliveryRetry(id)
}

private fun RemoteConversationRepository.identifyPrompt(id: String, target: RemoteTimelineProjection, turn: PendingTurn, receipt: RemotePromptReceipt) = synchronized(target) {
    val (events, terminal) = target.acceptPromptGeneration(turn.requestGeneration, turn.generation)
    if (carrier.supportsAgentQuestions) questions.settleTurn(id, target, terminal, turn.requestGeneration)
    if (!receipt.accepted) target.userEchoes.discard(turn.requestGeneration)
    events + target.acceptUserEcho(turn, receipt.codexUserItem)
}

private suspend fun RemoteConversationRepository.publishPromptResult(id: String, target: RemoteTimelineProjection, turn: PendingTurn, receipt: RemotePromptReceipt) {
    val state = receipt.terminalState
    if (state != null) {
        synchronized(target) { target.finishSubmission(turn.generation, state, receipt.failure, clock()) }.forEach { publish(id, it) }
        return
    }
    val revision = nextStatusRevision()
    turn.members.forEach { member -> publish(id, VerifiedConversationEvent.MessageStatus(turn.eventId("accepted", member), clock(),
        ConversationId(id), acceptedUserMessages[id to member.value] ?: member.value,
        member, AgentMessageStatus.DELIVERED, revision, null, turn.generation)) }
}

private suspend fun RemoteConversationRepository.settlePromptFailure(id: String, turn: PendingTurn, cause: Exception) {
    val target = projection(id)
    val settled = withSessionLock(id) {
        if (!isCurrentTurn(id, turn)) return@withSessionLock false
        if (turn.shouldDefer(target, cause)) {
            pending[id]?.let { turns -> synchronized(turns) { turns.remove(turn.message.clientMessageId.value) } }
            turn.queuedHead?.release()
            return@withSessionLock true
        }
        turn.consumeQueueHead(batchMembers)
        val failure = cause.promptFailure()
        if (failure.rejected) publishPromptRejection(id, target, turn, failure)
        else {
            synchronized(target) { if (target.generationId == turn.requestGeneration) target.markUnknown() }
            turn.deliveryFailures(id, failure, turn.requestGeneration, clock()).forEach { publish(id, it) }
        }
        turn.identityReady.complete(IdentityResolution.PROMPT_FINISHED)
        activeConversationChanged()
        failure.rejected
    }
    if (settled) scheduleDeliveryRetry(id)
}

private suspend fun RemoteConversationRepository.publishPromptRejection(id: String, target: RemoteTimelineProjection, turn: PendingTurn, failure: RemotePromptFailure) {
    val generationId = synchronized(target) { target.resolveGeneration(turn.generation) }
    val events = synchronized(target) {
        target.userEchoes.discard(turn.requestGeneration)
        target.finishSubmission(generationId, GenerationState.FAILED, failure.detail, clock())
    }
    // 未受理的消息只发布投递失败；普通消息状态会被镜像当成受理凭据。
    settlePending(id, target, unacceptedTurn = turn)
    turn.deliveryFailures(id, failure, generationId, clock()).forEach { publish(id, it) }
    events.forEach { publish(id, it) }
}

private fun RemoteConversationRepository.isCurrentTurn(id: String, turn: PendingTurn): Boolean = pending[id]?.let { turns ->
    synchronized(turns) { turns[turn.message.clientMessageId.value] === turn }
} == true

private suspend fun RemoteConversationRepository.beginPromptDispatch(
    id: String, turn: PendingTurn, recovery: RemoteRecoveryDispatch?, content: List<JsonValue>,
) = withSessionLock(id) {
    current()
    if (!isCurrentTurn(id, turn)) throw CancellationException("REMOTE_SUBMISSION_CANCELLED")
    val target = projection(id)
    turn.queuedHead?.requireIdle(!synchronized(target) { turn.ownsQueuedDispatch(target) })
    recovery?.begin(carrier.channel.guardsTransportSend) { isCurrent() && isCurrentTurn(id, turn) }
    turn.consumeQueueHead(batchMembers)
    synchronized(target) { target.userEchoes.dispatch(turn, content) }
    turn.awaitingDispatch = false
}

internal suspend fun RemoteConversationRepository.settlePending(id: String, target: RemoteTimelineProjection, unacceptedTurn: PendingTurn? = null): Int {
    val turns = pending[id] ?: return 0
    val entries = synchronized(turns) { turns.values.toList() }.mapNotNull { turn ->
        synchronized(target) { turn.settleReceipt(target, unacceptedTurn) }?.let { turn to it }
    }
    if (entries.isEmpty()) return 0
    var settled = 0
    entries.forEach { (entry, terminal) ->
        if (synchronized(turns) { turns.remove(entry.message.clientMessageId.value) } !== entry) return@forEach
        settled++
        if (terminal.state in setOf(GenerationState.CANCELLED, GenerationState.FAILED, GenerationState.COMPLETED)) {
            publishedTurnTerminals += id to terminal.generationId
        }
        if (entry !== unacceptedTurn) entry.terminalEvents(id, terminal, ::nextStatusRevision) { member ->
            acceptedUserMessages[id to member] ?: member
        }.forEach { publish(id, it) }
    }
    return settled
}
