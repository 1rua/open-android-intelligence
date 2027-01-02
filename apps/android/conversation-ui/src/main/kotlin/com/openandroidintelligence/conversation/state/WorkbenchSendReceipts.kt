package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

internal suspend fun WorkbenchSession.applySendEvent(event: VerifiedConversationEvent) {
    recordSendEventFacts(event)
    event.sendAtomThreadId()?.let { hydrateSendAtoms(it) }
    applyHistoricalAttachmentEvent(event)
    when (event) {
        is VerifiedConversationEvent.MessageAccepted -> applySendAcceptance(event)
        is VerifiedConversationEvent.MessageStatus -> applySendStatus(event)
        is VerifiedConversationEvent.TimelineUpsert -> applySendBody(event)
        is VerifiedConversationEvent.TimelineTombstoned -> applySendTombstone(event)
        is VerifiedConversationEvent.PendingDeliveryUpdated -> applyPendingSendDelivery(event.delivery)
        is VerifiedConversationEvent.GenerationCancelled -> restoreUndispatchedAttachments(event)
        else -> Unit
    }
}

private fun WorkbenchSession.recordSendEventFacts(event: VerifiedConversationEvent) {
    when (event) {
        is VerifiedConversationEvent.ExecutionStepsUpdated -> recordExecutionFacts(event)
        is VerifiedConversationEvent.TurnFileChangesUpdated -> recordTurnFileChanges(event)
        is VerifiedConversationEvent.MessageStatus -> recordSendStatusFacts(event)
        is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let {
            rememberCancelledGeneration(it, event.generationId)
            activeWork.terminal(it, event.generationId)
        }
        else -> Unit
    }
}

private fun WorkbenchSession.recordSendStatusFacts(event: VerifiedConversationEvent.MessageStatus) {
    val threadId = event.conversationId.value
    val clientId = event.clientMessageId.value
    val steering = atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER
    val generation = event.generationId
    if (generation != null) rememberMessageGeneration(threadId, event.messageId, clientId, generation, event.revision)
    activeWork.accepted(clientId, threadId, generation)
    val terminal = event.status.terminalGenerationState() ?: return
    activeWork.settledClient(threadId, clientId)
    if (!steering && threadId != activeThreadId && generation != null) {
        activeWork.terminal(threadId, generation)
        rememberExecutionTerminal(threadId, generation, terminal)
    }
}

private suspend fun WorkbenchSession.applySendAcceptance(event: VerifiedConversationEvent.MessageAccepted) {
    val target = event.conversationId?.value ?: return
    // 只允许回执结算关联到的本地发送，无效回执不能中断事件处理。
    if (event.correlationId.isBlank() || event.messageId.isBlank()) return
    val prior = atomsFor(target)[event.correlationId] ?: return
    acceptSendAtom(target, event.correlationId, event.messageId, promoteDelivered = event.agentReceived)
    releaseNativePendingAttachments(target, event.correlationId, prior)
}

private suspend fun WorkbenchSession.releaseNativePendingAttachments(threadId: String, clientId: String, prior: LocalSendAtom?) {
    val attachments = nativePendingSubmissions[clientId]?.takeIf { it.threadId == threadId }?.attachmentIds
        ?: returnedAttachmentIds(threadId, prior) ?: return
    nativePendingSubmissions.remove(clientId)
    if (failedSubmission?.clientMessageId == clientId) failedSubmission = null
    // 同一帧移除整批草稿引用，逐个归档期间其他已受理附件也不会重新出现。
    if (attachments.isEmpty()) return
    composerDrafts[threadId]?.let { saved ->
        composerDrafts[threadId] = saved.copy(attachments = saved.attachments.withoutAttachmentIds(attachments))
    }
    if (activeThreadId == threadId) update { state -> state.copy(attachments = state.attachments.withoutAttachmentIds(attachments)) }
    attachments.forEach { releaseSubmittedAttachment(threadId, it) }
}

// 断线后附件已离开待回执集合。晚到的受理只能收回该会话中与原上传引用一致的卡片。
private fun WorkbenchSession.returnedAttachmentIds(threadId: String, prior: LocalSendAtom?): List<String>? {
    if (prior?.lacksAcceptanceAfterFailure != true || prior.clientMessageId.value in inFlightAttachmentSubmissions) return null
    val refs = prior.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
    if (refs.isEmpty()) return null
    val drafts = if (threadId == activeThreadId) mutableState.value.editableAttachments else composerDrafts[threadId]?.attachments.orEmpty()
    return drafts.filter { attachmentCoordinator?.remoteAttachmentId(it.id.value) in refs }.map { it.id.value }
}

private suspend fun WorkbenchSession.applySendStatus(event: VerifiedConversationEvent.MessageStatus) {
    val threadId = event.conversationId.value
    val clientId = event.clientMessageId.value
    val prior = atomsFor(threadId)[clientId]
    changeSendAtom(threadId, clientId) { it?.applyMessageStatus(event) }
    if (event.status != AgentMessageStatus.QUEUED || prior?.lacksAcceptanceAfterFailure == true) {
        settleNativePendingAttachments(threadId, clientId, prior)
    }
}

private suspend fun WorkbenchSession.applyPendingSendDelivery(delivery: PendingDelivery) {
    val threadId = delivery.conversationId.value
    val clientId = delivery.clientMessageId.value
    changeSendAtom(threadId, clientId) { atom ->
        if (delivery.state == PendingDeliveryState.QUEUED) atom.withQueueAdmission()
        else atom?.takeUnless { it.submissionState == LocalSubmissionState.ACCEPTED || it.isDeleted }?.applyPendingDelivery(delivery)
    }
    if (delivery.finishedAttempt) settleNativePendingAttachments(threadId, clientId)
}

internal suspend fun WorkbenchSession.settleNativePendingAttachments(threadId: String, clientId: String, prior: LocalSendAtom? = null) {
    val atom = atomsFor(threadId)[clientId]?.takeUnless { it.isDeleted } ?: return
    if (atom.submissionState == LocalSubmissionState.ACCEPTED) return releaseNativePendingAttachments(threadId, clientId, prior)
    if (atom.submissionState != LocalSubmissionState.FAILED && !atom.hasUnconfirmedOutcome(atDispatch = true)) return
    val pending = nativePendingSubmissions[clientId]?.takeIf { it.threadId == threadId } ?: return
    nativePendingSubmissions.remove(clientId)
    restoreRejectedNativeDraft(threadId, pending.frozen, atom)
}

private suspend fun WorkbenchSession.restoreUndispatchedAttachments(event: VerifiedConversationEvent.GenerationCancelled) {
    val thread = event.conversationId?.value ?: return
    val client = event.undispatchedAttachmentClientId?.value ?: return
    changeSendAtom(thread, client) { it?.markAttachmentNotSent() }
    settleNativePendingAttachments(thread, client)
}

private fun WorkbenchSession.restoreRejectedNativeDraft(threadId: String, frozen: FrozenAttachmentSubmission?, atom: LocalSendAtom) {
    val (submission, drafts) = frozen ?: return
    if (activeThreadId != threadId) { restoreInactiveFailedDraft(threadId, submission, drafts); return }
    failedSubmission = submission.copy(conversationId = threadId)
    val attachments = failedDraftAttachments(threadId, submission, drafts)
    update { state -> state.restoreRejectedAttachmentDraft(submission, attachments, draftRevision, atom.canReturnFailedText()) }
}

private suspend fun WorkbenchSession.applySendBody(event: VerifiedConversationEvent.TimelineUpsert) {
    val threadId = event.message.conversationId?.value ?: return
    if (event.message.isDeleted) snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.add(event.message.id)
    val atom = loadSendAtomsOnIo(threadId).singleOrNull { it.matchesTimelineIdentity(event.message) } ?: return
    changeSendAtom(threadId, atom.clientMessageId.value) { it?.reconcileTimelineBody(event.message, event.revision) }
    if (atom.lacksAcceptanceAfterFailure) settleNativePendingAttachments(threadId, atom.clientMessageId.value, atom)
}

private suspend fun WorkbenchSession.applySendTombstone(event: VerifiedConversationEvent.TimelineTombstoned) {
    val threadId = event.conversationId?.value ?: return
    if (event.projectionOnly) return
    val atom = loadSendAtomsOnIo(threadId).firstOrNull { it.messageId == event.messageId } ?: return
    changeSendAtom(threadId, atom.clientMessageId.value) { it?.applyTimelineTombstone(event.revision) }
}

internal fun WorkbenchSession.generationAfterAcceptance(threadId: String, clientIds: List<String>, current: GenerationState): GenerationState =
    generationAfterAcceptedSubmit(current, clientIds.map { atomsFor(threadId)[it]?.status })

internal fun WorkbenchSession.generationAfterSubmissionFailure(current: GenerationState, outcomeUnknown: Boolean): GenerationState =
    generationAfterFailedSubmit(current, (repository as? GenerationTracker)?.generationState?.value, outcomeUnknown)

/** 统一收集已在镜像确认、已删除或已持有非占位远端身份的发送成员标识，消除时间线与 pendingBatch 判定分叉。 */
internal fun WorkbenchSession.settledClientIds(
    threadId: String?,
    acceptedCorrelationId: String? = null,
    messages: Collection<TimelineMessage> = mirrored.values,
    atoms: Collection<LocalSendAtom> = threadId?.let { atomsFor(it).values }.orEmpty(),
): Set<String> = buildSet {
    if (!acceptedCorrelationId.isNullOrBlank()) add(acceptedCorrelationId)
    messages.forEach { message ->
        if (!message.localPlaceholder && message.sender == "user") {
            message.clientMessageId?.value?.let(::add)
        }
    }
    atoms.forEach { atom ->
        if (settledAtom(atom)) add(atom.clientMessageId.value)
    }
}

private fun WorkbenchSession.settledAtom(atom: LocalSendAtom): Boolean =
    atom.isDeleted || (atom.submissionState == LocalSubmissionState.ACCEPTED &&
        (atom.status?.terminalGenerationState() != null ||
            (!atom.messageId.isNullOrBlank() && atom.messageId != atom.clientMessageId.value)))

/** 剔除已确认原生身份或已受理入列的消息占位，避免状态刷新时露出半结算 pendingBatch。 */
internal fun WorkbenchSession.settledPendingBatch(
    threadId: String?,
    pendingBatch: List<TimelineEntry>,
    acceptedCorrelationId: String? = null,
    terminalClients: Set<String> = emptySet(),
): List<TimelineEntry> {
    if (pendingBatch.isEmpty()) return pendingBatch
    val settled = settledClientIds(threadId, acceptedCorrelationId) + terminalClients
    if (settled.isEmpty()) return pendingBatch
    return pendingBatch.filterNot { entry -> entry.key.removePrefix("local_") in settled }
}

/** 统一在非权威受理返回后刷新编辑态、剔除已确认占位并按最新列表重绘时间线。 */
internal suspend fun WorkbenchSession.updateProvisionalAcceptanceState(
    threadId: String, clientId: String? = null,
    transform: (WorkbenchUiState) -> WorkbenchUiState = { it },
) {
    // 正式结果可能先于临时回执到达。
    clientId?.let { settleNativePendingAttachments(threadId, it) }
    if (activeThreadId != threadId) return
    update { state ->
        val reconciledPending = settledPendingBatch(threadId, state.pendingBatch)
        transform(state).copy(
            composer = ComposerState.EDITING,
            pendingBatch = reconciledPending,
            timeline = Loadable.Ready(renderTimeline(reconciledPending)),
        )
    }
}

/** 受理事件可能先于提交调用返回。迟到的传输错误不能把已受理的原稿退回。 */
internal suspend fun WorkbenchSession.settleAcceptedDraftAfterFailure(target: String?, submission: DraftSubmission): Boolean {
    if (target == null || atomsFor(target)[submission.clientMessageId]?.submissionState != LocalSubmissionState.ACCEPTED) return false
    updateProvisionalAcceptanceState(target)
    finishAcceptedDraft(target, submission)
    return true
}

/** 受理前保留附件供失败后重试，受理后释放提交引用。 */
internal suspend fun WorkbenchSession.finishAcceptedDraft(target: String, submission: DraftSubmission) {
    localSendRecovery.forget(submission.clientMessageId)
    submission.attachmentIds.forEach { releaseSubmittedAttachment(target, it) }
    if (failedSubmission?.clientMessageId == submission.clientMessageId) failedSubmission = null
    persistCheckpoint()
}

internal fun WorkbenchSession.withLatestMessageStatus(message: TimelineMessage): TimelineMessage {
    if (message.isDeleted) return message
    val latest = messageStatusesById[message.id]?.let { receipt ->
        message.copy(state = receipt.status.wireValue, errorCode = receipt.errorCode?.wireValue,
            failure = if (receipt.status == AgentMessageStatus.FAILED) receipt.failure ?: message.failure else null)
    } ?: message
    if (latest.state != "STREAMING") return latest
    val threadId = latest.conversationId?.value ?: activeThreadId ?: return latest
    return latestStreamStatus(threadId, latest)
}

private fun WorkbenchSession.latestStreamStatus(threadId: String, latest: TimelineMessage): TimelineMessage {
    val generationId = latest.generationId
    val terminal = generationId?.let { finishedGenerations[threadId to it] }
    return when {
        isCancelledMessage(threadId, generationId, latest.id, latest.clientMessageId?.value, confirmedOnly = true) ->
            latest.copy(state = "CANCELLED")
        terminal == GenerationState.FAILED || generationId == null && retiredStream(threadId, latest) ->
            latest.copy(state = "FAILED")
        terminal == GenerationState.COMPLETED -> latest.copy(state = "CONFIRMED")
        else -> latest
    }
}

private fun WorkbenchSession.retiredStream(threadId: String, latest: TimelineMessage) =
    threadId to latest.id in retiredLegacyMessageIds || legacyTerminalBarriers[threadId]?.let { latest.timestamp <= it } == true

/**
 * 助手已经开始输出，说明这一轮之前提交的 prompt 已被 Agent 接收。
 *
 * 只推进仍为 QUEUED 且已受理的本地原子；**不写 statusRevision**——
 * 服务端随后到达的 COMPLETED/FAILED 仍按 revision 单调规则正常生效。
 */
internal suspend fun WorkbenchSession.promotePromptsDelivered(threadId: String, reply: TimelineMessage) {
    val targets = deliveryEvidenceTargets(atomsFor(threadId).values, reply.generationId) { messageId ->
        messageGenerations[threadId to messageId]?.id
    }
    targets.forEach { atom ->
        changeSendAtom(threadId, atom.clientMessageId.value) { it?.markDeliveredIfQueued() }
    }
}

internal fun AgentMessageStatus.terminalGenerationState(): GenerationState? = when (this) {
    AgentMessageStatus.COMPLETED -> GenerationState.COMPLETED
    AgentMessageStatus.FAILED -> GenerationState.FAILED
    else -> null
}
