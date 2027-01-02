package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal suspend fun RemoteConversationRepository.submitMessageInternal(
    conversationId: String, submission: RemoteSubmission,
): MessageAcceptance {
    current()
    val message = submission.message
    val recovery = currentCoroutineContext()[RecoveryDispatch]?.let(::RemoteRecoveryDispatch)
    recovery.beforeDeadline {
        validateSubmission(conversationId, message)
        message.ensureSubmissionFollow { ensureFollow(conversationId) }
    }
    if (message.delivery == MessageDeliveryMode.STEER) return steerMessageInternal(conversationId, submission)
    val head = currentCoroutineContext()[QueuedSubmission]
    if (head != null) {
        head.requireIdle(queueBlocked(conversationId))
        head.beginPreparation()
        return prepareAndSubmit(conversationId, head.submission, recovery, head)
    }
    return admitSubmission(conversationId, submission, recovery, mustQueue = false)
}

/** 在会话锁内只登记发送位置。重入方在锁外等待原请求，允许附件读取方继续进入派发边界。 */
private suspend fun RemoteConversationRepository.admitSubmission(
    id: String, submission: RemoteSubmission, recovery: RemoteRecoveryDispatch?, mustQueue: Boolean,
): MessageAcceptance {
    val queue = held.computeIfAbsent(id) { RemoteDeliveryQueue() }
    val direct = CompletableDeferred<MessageAcceptance>()
    val receipt = withSessionLock(id) {
        current()
        queue.existingReceipt(submission.key)?.let { return@withSessionLock it }
        val active = pending[id]?.let { turns -> synchronized(turns) { turns[submission.key] } }
        if (active != null) return@withSessionLock CompletableDeferred(active.provisionalAcceptance())
        if (!queueBlocked(id)) {
            if (mustQueue) throw unsentPromptError("STEERING_UNSUPPORTED")
            if (queue.beginDirect(submission.key, direct)) return@withSessionLock null
        }
        // 普通队列不携带恢复期限和当前会话校验，忙碌时保留本机恢复稿。
        if (recovery != null) throw unsentPromptError("REMOTE_SUBMISSION_NOT_SENT")
        CompletableDeferred(enqueueMessage(id, submission))
    }
    if (receipt != null) {
        scheduleDeliveryRetry(id)
        return receipt.await()
    }
    try {
        // 只转交原结果，取消和异常仍由首个调用方接收。
        return runCatching { prepareAndSubmit(id, submission, recovery, null) }
            .onSuccess { direct.complete(it) }
            .onFailure { direct.completeExceptionally(it) }
            .getOrThrow()
    } finally {
        queue.endDirect()
        scheduleDeliveryRetry(id)
    }
}

private suspend fun RemoteConversationRepository.prepareContent(
    id: String, message: OutgoingMessage, images: RemotePromptImages,
): List<JsonValue> {
    val prepared = withContext(images) { message.prepareRemoteContent { attachmentContent(id, it) } }
    val content = withDeviceContext(message, prepared)
    if (carrier is AcpSessionCarrier) validateAcpPrompt(content)
    if (carrier is CodexSessionCarrier) validatePromptBlocks(content)
    carrier.validateImagePayloads(content, images)
    return content
}

private fun RemoteConversationRepository.needsPreparation(recovery: RemoteRecoveryDispatch?) =
    carrier.promptPreparation != null || recovery != null || carrier is HarnessSessionCarrier || carrier is CodexSessionCarrier

/** 已开始的 ACP 加载由会话持有，下一条消息可复用它。取消首发只停止本轮等待与设置写入。 */
private suspend fun RemoteConversationRepository.prepareSession(nativeId: String) {
    if (carrier is AcpSessionCarrier) scope.async(start = CoroutineStart.UNDISPATCHED) {
        carrier.prepareSubmission(nativeId)
    }.await() else carrier.prepareSubmission(nativeId)
}

private suspend fun RemoteConversationRepository.prepareAndSubmit(
    conversationId: String, submission: RemoteSubmission, recovery: RemoteRecoveryDispatch?, head: QueuedSubmission?,
): MessageAcceptance {
    val message = submission.message
    val images = RemotePromptImages()
    val content = recovery.beforeDeadline { prepareContent(conversationId, message, images) }
    val nativeSessionId = RemoteLocalIds.decode(conversationId)
    val preparing = needsPreparation(recovery)
    val turns = pending.computeIfAbsent(conversationId) { linkedMapOf() }
    val target = projection(conversationId)
    val turn = stageSubmission(conversationId, submission, target, turns, preparing, head)
        ?: return withSessionLock(conversationId) {
            // 读取附件期间也可能出现其他设备启动的轮次。
            if (recovery != null) throw unsentPromptError("REMOTE_SUBMISSION_NOT_SENT")
            enqueueMessage(conversationId, submission, first = true)
        }
    val preparation = scope.launch((recovery ?: kotlin.coroutines.EmptyCoroutineContext) + images, start = CoroutineStart.LAZY) {
        turn.runPrompt(recovery, { settlePromptFailure(conversationId, turn, it) }) {
            if (preparing && !isCurrentTurn(conversationId, turn)) return@runPrompt
            prepareSession(nativeSessionId)
            // 预选与正文共用单飞、队首和失败结算，拒绝时保留未发送许可与宿主错误详情。
            draftSettings.applyBeforePrompt(this@prepareAndSubmit, conversationId, turn)
            val model = models[conversationId]
            // 已向界面返回准备回执。等本会话在途的首屏快照取完再派发，避免旧请求只截到新提问。
            if (carrier is AcpSessionCarrier) {
                target.acpHistoryReads.awaitStartedReads()
                current()
            }
            val result = carrier.dispatchSubmission(nativeSessionId, turn, content, model, preparing) {
                beginPromptDispatch(conversationId, turn, recovery, images.forEcho(content))
            }
            settlePromptResult(conversationId, turn, result, model)
        }
    }
    // 先建立取消关联，再允许准备协程执行第一笔写入。
    synchronized(turns) {
        if (turns[submission.key] === turn) turn.preparation = preparation else preparation.cancel()
    }
    preparation.start()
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

internal suspend fun RemoteConversationRepository.steerMessageInternal(
    conversationId: String, submission: RemoteSubmission,
): MessageAcceptance {
    current()
    val message = submission.message
    if (SessionCapability.STEER !in carrier.capabilities || message.attachmentIds.isNotEmpty()) {
        validateSubmission(conversationId, message)
        val recovery = currentCoroutineContext()[RecoveryDispatch]?.let(::RemoteRecoveryDispatch)
        return admitSubmission(conversationId, submission, recovery, mustQueue = true)
    }
    val target = projection(conversationId)
    // 缺少目标轮次时尚未调用载体，明确告知上层可以退回原稿。
    val generation = target.steerGeneration() ?: throw RemoteSessionException(
        "NO_RUNNING_GENERATION", deliveryOutcome = com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome.NOT_SENT,
    )
    if (carrier is CodexSessionCarrier) validateSubmission(conversationId, message)
    val text = deviceContextFor(message)?.let { "$it\n\n${message.text}" }
        ?.takeUnless { carrier is CodexSessionCarrier && it.length > PROMPT_TEXT_LIMIT } ?: message.text
    current()
    // 读取设备名、等待切换模型和上传分块都不持锁。直到实际发送时仍要核对原轮次。
    val dispatch = RemoteSteerDispatch(target) { isCurrent() && target.steerGeneration() == generation }
    dispatch.requireCurrent()
    withContext(dispatch) {
        carrier.steer(RemoteLocalIds.decode(conversationId), generation, message.clientMessageId.value, text)
    }
    current()
    return MessageAcceptance(message.clientMessageId.value, message.clientMessageId.value, generation, MessageDeliveryMode.STEER, false)
}

private fun RemoteTimelineProjection.steerGeneration(): String? = synchronized(this) {
    generationId?.takeIf { terminal(it) == null && generationState.holdsRemoteQueue }
}

private suspend fun RemoteConversationRepository.enqueueMessage(
    id: String, submission: RemoteSubmission, first: Boolean = false,
): MessageAcceptance {
    // 会话锁内先提交排队回执，全部成功后才向派发协程开放本批消息。
    publishQueueAdmissions(submission.drafts.map { it.queueAdmission(id, clock()) })
    currentCoroutineContext().ensureActive()
    return held.computeIfAbsent(id) { RemoteDeliveryQueue() }.enqueue(submission, first)
}

private suspend fun RemoteConversationRepository.stageSubmission(
    id: String, submission: RemoteSubmission, target: RemoteTimelineProjection, turns: MutableMap<String, PendingTurn>,
    preparing: Boolean, head: QueuedSubmission?,
): PendingTurn? = withSessionLock(id) {
    current()
    val busy = synchronized(target) { target.generationState.holdsRemoteQueue }
    head?.requireIdle(busy)
    if (busy) return@withSessionLock null
    val client = submission.key
    val turn = synchronized(target) { target.stageRemoteTurn(submission, lifetime, preparing, head) }
    synchronized(turns) { check(turns.putIfAbsent(client, turn) == null) { "REMOTE_SUBMISSION_ALREADY_PENDING" } }
    freshlyCreatedSessions.remove(id)
    synchronized(target) { target.beginTurn(turn.requestGeneration) }
    activeConversationChanged()
    turn
}

private suspend fun RemoteConversationRepository.settlePromptResult(
    id: String, turn: PendingTurn, result: JsonValue, model: RemoteModelSelection?,
) {
    current()
    val receipt = RemotePromptReceipt(result)
    if (receipt.accepted && carrier is CodexSessionCarrier) draftSettings.confirmCodexTurn(id, model)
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
        if (!isCurrent() || !isCurrentTurn(id, turn)) return@withSessionLock false
        if (turn.shouldDefer(target, cause)) {
            deferUntilIdle(id, turn)
            return@withSessionLock true
        }
        turn.consumeQueueHead()
        val failure = cause.promptFailure()
        if (shouldParkBusyPrompt(failure)) {
            parkBusyPrompt(id, target, turn)
            return@withSessionLock false
        }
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

/** 派发前有其他轮次开始，队首原地保留，普通消息恢复到后来提交的消息之前。 */
private suspend fun RemoteConversationRepository.deferUntilIdle(id: String, turn: PendingTurn) {
    pending[id]?.let { turns -> synchronized(turns) { turns.remove(turn.message.clientMessageId.value, turn) } }
    if (turn.queuedHead == null) enqueueMessage(id, turn.submission, first = true)
    else turn.queuedHead.release()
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

/** 只有宿主明确拒绝的正忙响应可排队；丢失回执不能授权重发。 */
private suspend fun RemoteConversationRepository.shouldParkBusyPrompt(failure: RemotePromptFailure) =
    carrier is AcpSessionCarrier && failure.isBusyRejection() && currentCoroutineContext()[RemoteRecoveryDispatch] == null

private fun RemotePromptFailure.isBusyRejection(): Boolean {
    if (!rejected || detail.origin != ConversationFailureOrigin.REMOTE) return false
    if (detail.code == "ACP_SESSION_BUSY") return true
    return listOf(detail.message, detail.reason, detail.rawText).any {
        it?.trim()?.trimEnd('.')?.equals("An ACP reply is already in progress", ignoreCase = true) == true
    }
}

private suspend fun RemoteConversationRepository.parkBusyPrompt(id: String, target: RemoteTimelineProjection, turn: PendingTurn) {
    pending[id]?.let { turns -> synchronized(turns) { turns.remove(turn.message.clientMessageId.value, turn) } }
    synchronized(target) {
        target.userEchoes.discard(turn.requestGeneration)
        // 明确未受理时只撤销本机占位，不创建错误行或终结另一台设备的真实轮次。
        if (turn.ownsQueuedDispatch(target)) {
            target.generationId = null
            target.submittedGenerationId = null
            target.generationState = GenerationState.IDLE
        }
    }
    val queue = held.getValue(id)
    val (token, retryAfter) = queue.pauseBusy()
    scope.launch {
        delay(retryAfter)
        if (queue.resumeBusy(token)) scheduleDeliveryRetry(id)
    }
    enqueueMessage(id, turn.submission, first = true)
    activeConversationChanged()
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
    if (turn.awaitingDispatch && !synchronized(target) { turn.ownsQueuedDispatch(target) }) {
        throw unsentPromptError(QUEUE_DISPATCH_DEFERRED)
    }
    recovery?.begin(carrier.channel.guardsTransportSend) { isCurrent() && isCurrentTurn(id, turn) }
    turn.consumeQueueHead()
    synchronized(target) {
        // 准备发送期间可能读完上一轮，用户回显与回复都使用实际派发时的边界。
        target.recordAcpBoundary()
        target.userEchoes.dispatch(turn, content)
    }
    turn.preparation = null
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
