package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionId
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionOutcome
import com.openandroidintelligence.conversation.model.ApprovalSubmissionResult
import com.openandroidintelligence.conversation.model.toOutcome
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 记录网关发出的审批请求。 */
internal fun WorkbenchSession.rememberApprovalRequest(
    event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalRequested,
): Unit = synchronized(approvalLock) {
    // 网关不支持提交决策时保留纯文本入口。
    if (closed || !supportsApprovalCards) return
    val existing = approvalCards[event.request.approvalId.value]
    if (existing != null) return
    approvalCards[event.request.approvalId.value] = ApprovalCardState.Waiting(event.request)
    while (approvalCards.size > MAX_APPROVAL_CARDS) {
        val eldest = approvalCards.keys.firstOrNull() ?: break
        approvalCards.remove(eldest)
    }
    reRenderApprovalRows()
}

internal fun WorkbenchSession.rememberApprovalFallback(
    event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalTextFallback,
): Unit = synchronized(approvalLock) {
    if (closed) return
    val rawId = event.approvalId?.value ?: event.eventId
    val safeId = rawId.replace(Regex("[^A-Za-z0-9._~-]"), "_").take(120)
        .ifBlank { "approval_fallback" }
    val request = com.openandroidintelligence.conversation.model.ApprovalRequest(
        approvalId = com.openandroidintelligence.conversation.model.ApprovalId(safeId),
        conversationId = event.conversationId,
        command = event.command,
        reason = event.reason,
        options = emptyList(),
        timeoutSeconds = 0L,
        requestedAt = event.occurredAt,
        anchorMessageId = event.anchorMessageId,
        expiresAt = Long.MAX_VALUE,
    )
    approvalFallbacks[safeId] = ApprovalCardState.TextOnly(
        request = request,
        commands = event.commands,
        diagnosticCode = event.diagnosticCode,
    )
    while (approvalFallbacks.size > MAX_APPROVAL_CARDS) {
        approvalFallbacks.remove(approvalFallbacks.keys.first())
    }
    reRenderApprovalRows()
}

/** 用网关的最终结果结算审批。 */
internal fun WorkbenchSession.applyApprovalResolution(
    event: com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ApprovalResolved,
): Unit = synchronized(approvalLock) {
    if (closed) return
    val key = event.approvalId.value
    val fallback = approvalFallbacks[key]
    if (fallback != null) {
        if (event.conversationId != null && event.conversationId != fallback.request.conversationId) return
        approvalFallbacks.remove(key)
        approvalCards[key] = ApprovalCardState.Resolved(
            request = fallback.request,
            outcome = event.outcome,
            decidedAt = event.decidedAt,
        )
        reRenderApprovalRows()
        return
    }
    val card = approvalCards[key] ?: return
    if (event.conversationId != null && event.conversationId != card.request.conversationId) return
    if (card is ApprovalCardState.Resolved && card.outcome != ApprovalOutcome.UNKNOWN) {
        return
    }
    approvalCards[key] = ApprovalCardState.Resolved(
        request = card.request,
        outcome = event.outcome,
        decidedAt = event.decidedAt,
    )
    reRenderApprovalRows()
}

private data class QuestionTarget(val conversationId: String, val epoch: Long, val scope: ConversationScope)

private fun WorkbenchSession.questionTarget(state: WorkbenchUiState): QuestionTarget? = state.activeThreadId?.let {
    QuestionTarget(it, state.timelineRequestEpoch, scopeFactory())
}

private fun WorkbenchSession.ownsQuestionTarget(target: QuestionTarget, state: WorkbenchUiState): Boolean =
    !closed && !retiring && activeThreadId == target.conversationId && threadEpoch == target.epoch &&
        questionTarget(state) == target

internal fun WorkbenchSession.observeAgentQuestions() {
    workScope.launch {
        mutableState.map(::questionTarget).distinctUntilChanged().collectLatest { target ->
            if (target == null || !ownsQuestionTarget(target, mutableState.value)) return@collectLatest
            flow { emitAll(repository.observeAgentQuestions(target.conversationId)) }
                .catch { emit(emptyList()) }
                .collect { cards ->
                    val currentCards = cards.filter { it.conversationId == target.conversationId }.distinctBy { it.id }
                    mutableState.update { state ->
                        if (ownsQuestionTarget(target, state)) state.withQuestionAnchors(currentCards) else state
                    }
                }
        }
    }
}

internal fun WorkbenchSession.submitQuestionAction(
    conversationId: String,
    navigationEpoch: Long,
    questionId: AgentQuestionId,
    action: AgentQuestionAction,
) {
    val target = QuestionTarget(conversationId, navigationEpoch, scopeFactory())
    // 进入仓储认领时仍在本次点击的调用栈上，避免助理会话释放后才开始写入。
    workScope.launch(start = CoroutineStart.UNDISPATCHED) {
        if (!isActive) return@launch
        val state = mutableState.value
        if (!ownsQuestionTarget(target, state) || !state.isOnline) return@launch
        val card = state.agentQuestions.firstOrNull { it.conversationId == conversationId && it.id == questionId }
        if (card == null) {
            onState {
                if (ownsQuestionTarget(target, mutableState.value)) submitReplyQuestion(conversationId, questionId, action)
            }
            return@launch
        }
        if (canSubmitAnswer(card, action)) repository.submitQuestionAction(conversationId, questionId, action)
    }
}

private fun WorkbenchSession.canSubmitAnswer(card: AgentQuestionCard, action: AgentQuestionAction): Boolean {
    if (card.deadlineAtMillis?.let { clock() >= it } == true) return false
    return when (action) {
        is AgentQuestionAction.Answer -> card.canEditAnswers && !card.replyUnsupported && card.form.accepts(action.answers)
        AgentQuestionAction.Cancel -> card.state == AgentQuestionState.PENDING && card.canCancel
    }
}

internal fun WorkbenchSession.decideApproval(approvalId: String, choice: ApprovalChoice) {
    val requestedScope = scopeFactory()
    val submitting = synchronized(approvalLock) {
        if (closed || retiring) return
        if (!supportsApprovalCards) {
            update { it.copy(notice = ApprovalNotices.UNSUPPORTED) }
            return
        }
        val card = approvalCards[approvalId]
        if (card !is ApprovalCardState.Waiting || card.request.conversationId?.value != activeThreadId) return
        if (choice == ApprovalChoice.UNKNOWN || card.request.options.none { it.choice == choice }) return
        if (card.request.countdownAt(clock()).expired) {
            update { it.copy(notice = ApprovalNotices.EXPIRED) }
            return
        }
        ApprovalCardState.Submitting(card.request, choice).also {
            approvalCards[approvalId] = it
            reRenderApprovalRows()
        }
    }
    workScope.launch {
        val result = submitApprovalDecision(submitting.request.approvalId, choice)
        GatewayLog.protocolEvidence("approval.submission", mapOf(
            "outcome" to result.outcome.name,
            "code" to result.errorCode?.takeIf { APPROVAL_ERROR_CODE.matches(it) },
        ))
        applyApprovalSubmission(approvalId, requestedScope, submitting, result)
    }
}

private suspend fun WorkbenchSession.submitApprovalDecision(approvalId: ApprovalId, choice: ApprovalChoice): ApprovalSubmissionResult =
    timelineLoadResult { repository.submitApprovalDecision(approvalId, choice) }.getOrElse { cause ->
        if (cause is RemoteRpcException) {
            val outcome = if (cause.deliveryOutcome == RemoteDeliveryOutcome.NOT_SENT)
                ApprovalSubmissionOutcome.FAILED else ApprovalSubmissionOutcome.OUTCOME_UNKNOWN
            ApprovalSubmissionResult(outcome, errorCode = cause.code)
        } else {
            ApprovalSubmissionResult(ApprovalSubmissionOutcome.OUTCOME_UNKNOWN, errorCode = "APPROVAL_SUBMISSION_EXCEPTION")
        }
    }

private fun WorkbenchSession.applyApprovalSubmission(
    approvalId: String,
    requestedScope: ConversationScope,
    card: ApprovalCardState.Submitting,
    result: ApprovalSubmissionResult,
): Unit = synchronized(approvalLock) {
    if (closed || scopeFactory() != requestedScope || approvalCards[approvalId] !== card) return
    val latest = resolveApprovalOutcome(approvalId, card, result) ?: return
    approvalCards[approvalId] = ApprovalCardState.Resolved(card.request, latest, result.decidedAt)
    reRenderApprovalRows()
}

private fun WorkbenchSession.resolveApprovalOutcome(
    approvalId: String, card: ApprovalCardState.Submitting, result: ApprovalSubmissionResult,
): ApprovalOutcome? = when (result.outcome) {
    // 仅有收件回执时继续等事件。带权威结果的回执可直接落定卡片。
    ApprovalSubmissionOutcome.SUBMITTED -> result.settledOutcome
    ApprovalSubmissionOutcome.ALREADY_RESOLVED -> result.settledOutcome
        ?: result.choice?.toOutcome() ?: ApprovalOutcome.UNKNOWN
    ApprovalSubmissionOutcome.EXPIRED -> result.settledOutcome ?: ApprovalOutcome.TIMED_OUT
    ApprovalSubmissionOutcome.NOT_FOUND, ApprovalSubmissionOutcome.OUTCOME_UNKNOWN -> ApprovalOutcome.UNKNOWN
    ApprovalSubmissionOutcome.UNSUPPORTED, ApprovalSubmissionOutcome.FAILED -> {
        restoreApproval(approvalId, card, result)
        null
    }
}

private fun WorkbenchSession.restoreApproval(approvalId: String, card: ApprovalCardState.Submitting, result: ApprovalSubmissionResult) {
    approvalCards[approvalId] = ApprovalCardState.Waiting(card.request)
    reRenderApprovalRows()
    if (activeThreadId == card.request.conversationId?.value) update {
        it.copy(notice = if (result.outcome == ApprovalSubmissionOutcome.UNSUPPORTED)
            ApprovalNotices.UNSUPPORTED else ApprovalNotices.FAILED)
    }
}

/** 当前会话的审批卡按时间从早到晚展示。 */
internal fun WorkbenchSession.approvalRowsForActiveThread(): List<TimelineEntry> = synchronized(approvalLock) {
    val threadId = activeThreadId ?: return emptyList()
    (approvalCards.values + approvalFallbacks.values)
        .filter { card -> card.request.conversationId?.value == threadId }
        .map { card ->
            TimelineEntry(
                key = approvalTimelineKey(card.request.approvalId.value),
                sender = "system",
                text = card.request.command,
                isUser = false,
                timestamp = card.request.requestedAt,
                pendingAcceptance = false,
                batchGroupId = null,
                approval = card,
            )
        }
        .sortedBy { it.timestamp }
}

private fun WorkbenchSession.reRenderApprovalRows() {
    update { state ->
        if (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty) {
            state.copy(timeline = Loadable.Ready(renderTimeline(state.pendingBatch)))
        } else {
            state
        }
    }
}
