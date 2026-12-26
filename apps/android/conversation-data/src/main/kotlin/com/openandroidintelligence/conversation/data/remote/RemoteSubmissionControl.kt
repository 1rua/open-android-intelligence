package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun RemoteConversationRepository.queueBlocked(id: String): Boolean = projection(id).let { synchronized(it) { it.generationState.holdsRemoteQueue } }

internal fun RemoteConversationRepository.scheduleDeliveryRetry(id: String) {
    if (held[id]?.canReserve() != true || queueBlocked(id)) return
    // 等待订阅或附件时，跟随流仍需接收 ready 和其他轮次的帧。
    scope.launch { retryRecoveredDeliveries { retryPendingDeliveries(id) } }
}

internal suspend fun RemoteConversationRepository.awaitNativeCancellationIdentity(id: String, generationId: String, target: RemoteTimelineProjection) {
    // Codex 的 start 通知不携带本地请求 ID，临时身份只等待本次 prompt 回执。
    synchronized(target) {
        if (!target.isUnconfirmedGeneration(generationId)) return
        if (target.generationState !in setOf(GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.OUTCOME_UNKNOWN)) {
            throw RemoteSessionException("STALE_GENERATION")
        }
    }
    val turns = pending[id] ?: throw RemoteSessionException("STALE_GENERATION")
    val request = synchronized(turns) { turns.values.firstOrNull { it.requestGeneration == generationId } }
        ?: throw RemoteSessionException("STALE_GENERATION")
    if (request.identityReady.await() == IdentityResolution.TURN_ENDED) throw RemoteSessionException("STALE_GENERATION")
    current()
}

/** 仅已越过正文派发边界的轮次需要宿主中断。准备中的轮次在会话锁内撤销。 */
internal suspend fun RemoteConversationRepository.stopGeneration(
    conversationId: String, generationId: String, stopRequests: RemoteStopRequests,
): CancelGenerationResult {
    current()
    if (SessionCapability.CANCEL !in carrier.capabilities) return CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    val target = projection(conversationId)
    if (cancelUndispatchedTurn(conversationId, generationId, target)) {
        // 队尾重开订阅也可能被拒绝，复用保留队首和重试提示的异常处理。
        scheduleDeliveryRetry(conversationId)
        return CancelGenerationResult(CancelGenerationOutcome.CANCELLED)
    }
    if (carrier.backend == "codex") awaitNativeCancellationIdentity(conversationId, generationId, target)
    return stopRequests.interrupt(conversationId, generationId, target)
}

internal suspend fun RemoteConversationRepository.cancelUndispatchedTurn(id: String, generationId: String, target: RemoteTimelineProjection): Boolean =
    withSessionLock(id) {
        current()
        val active = synchronized(target) { target.cancellationGeneration(generationId) } ?: return@withSessionLock false
        val turns = pending[id] ?: return@withSessionLock false
        val preparing = synchronized(turns) {
            turns.values.firstOrNull { it.awaitingDispatch && it.generation == active }
        } ?: return@withSessionLock false
        synchronized(target) { preparing.cancelledBeforeDispatch = true }
        // 先消费队首，再取消准备，避免取消回调先释放队首导致后续重发。
        preparing.consumeQueueHead()
        preparing.preparation?.cancel()
        preparing.identityReady.complete(IdentityResolution.TURN_ENDED)
        synchronized(target) { target.finishSubmission(active, GenerationState.CANCELLED, null, clock()) }
            .forEach { publish(id, it) }
        settlePending(id, target)
        activeConversationChanged()
        true
    }

internal suspend fun RemoteConversationRepository.submitQuestionAction(
    conversationId: String, questionId: AgentQuestionId, action: AgentQuestionAction, activeThread: () -> String?,
): Boolean = questions.submit(conversationId, questionId, action) {
    isCurrent() && activeThread() == conversationId
}

internal suspend fun RemoteConversationRepository.submitApprovalDecision(
    approvalId: ApprovalId,
    choice: ApprovalChoice,
    activeThread: () -> String?,
): ApprovalSubmissionResult {
    if (SessionCapability.APPROVAL !in carrier.capabilities || choice !in setOf(ApprovalChoice.ONCE, ApprovalChoice.DENY)) {
        return ApprovalSubmissionResult(ApprovalSubmissionOutcome.UNSUPPORTED)
    }
    return approvals.submit(approvalId, choice) { id ->
        lifetime.isActive && carrier.channel.scope == connectionScope && activeThread() == id
    }
}
