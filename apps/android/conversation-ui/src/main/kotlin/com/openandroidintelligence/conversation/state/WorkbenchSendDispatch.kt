package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.RecoveryDispatch
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

/** 输入已冻结，但本地校验在调用宿主前取消了这次派发。 */
internal class DraftDispatchNotSent(code: String) : IllegalStateException(code), ConfirmedUnsentFailure {
    override val confirmedNotDelivered = true
}

internal suspend fun WorkbenchSession.submitVerifiedMessage(
    submission: DraftSubmission, threadId: String, message: OutgoingMessage, revision: Long?, isRetry: Boolean,
): com.openandroidintelligence.conversation.ports.MessageAcceptance {
    val target = submission.recoveryTarget
    if (target == null || revision == null) {
        if (isRetry) persistDispatchBoundary(threadId, listOf(message.clientMessageId))
        else submission.voiceAttempt?.requestStarted = true
        return submitMessageToRepository(threadId, message)
    }
    val window = RecoveryDispatch {
        if (!canDispatchRecoveryDraft(target, threadId, revision)) 0L
        else target.deadline?.minus(localSendRecoveryClock()) ?: Long.MAX_VALUE
    }
    check(window.remainingMillis() > 0) { "REMOTE_SUBMISSION_NOT_SENT" }
    persistDispatchBoundary(threadId, listOf(message.clientMessageId))
    check(window.remainingMillis() > 0) { "REMOTE_SUBMISSION_NOT_SENT" }
    return withContext(window) { submitMessageToRepository(threadId, message) }
        .also { localSendRecovery.forget(submission.clientMessageId) }
}

private fun WorkbenchSession.canDispatchRecoveryDraft(target: RecoverySendTarget, threadId: String, revision: Long): Boolean =
    !closed && !retiring && remoteConversationOnline && remoteSendSupported && activeThreadId == threadId &&
        !state.value.activeThreadArchived && localSendRecovery.connectionRevision == revision &&
        localSendRecovery.validates(target, scopeFactory(), threadEpoch)

internal fun WorkbenchSession.publishFrozenDraft(
    frozen: DraftSubmission, generation: GenerationState, draftAttachments: List<AttachmentDraft>,
) {
    val prior = activeThreadId?.let { atomsFor(it)[frozen.clientMessageId] }
    // 尚在核对旧消息时没有新的提问，不能显示一条临时用户气泡。
    val localEntry = if (prior.hasUnconfirmedOutcome()) null
        else frozen.timelineEntry(prior?.timestamp ?: System.currentTimeMillis(), draftAttachments, attachmentPreviews)
    val pending = freezePendingDraft(frozen, localEntry, generation)
    pendingSubmission = pending
    // 点击发送即消费本草稿页点选的命令快照，防止下一条普通消息误继承。
    selectedDraftCommands.remove(activeThreadId)
    val waiting = draftAttachments.takeIf { it.isNotEmpty() }?.let {
        FrozenAttachmentSubmission(pending, it.associateBy { draft -> draft.id.value })
    }
    if (waiting != null) waitingAttachmentSubmissions[frozen.clientMessageId] = waiting
    clearRecoveredForFrozenDraft(pending)
    beginLocalSubmission(frozen.clientMessageId, frozen.conversationId)
    val localWait = frozen.recoveryTarget != null || localEntry == null
    if (!localWait) {
        beginLegacyTurn(activeThreadId)
        generationFactRevision++
    }
    update { it.withFrozenDraft(if (waiting == null) localEntry else waiting.visibleEntry, localWait) }
    if (localEntry != null) GatewayLog.protocolEvidence("T0.local_bubble", mapOf("clientMessageId" to frozen.clientMessageId,
        "conversationId" to frozen.conversationId))
}

/** 点击发送时固化空白草稿代次与目标文件夹，避免晚到附件借用后续草稿。 */
internal fun WorkbenchSession.freezePendingDraft(
    frozen: DraftSubmission, localEntry: TimelineEntry?, generation: GenerationState,
): DraftSubmission {
    val isNewDraft = frozen.conversationId == null && frozen.isolatedThreadEpoch == null
    val sourceEpoch = if (isNewDraft && frozen.draftSourceEpoch == null) threadEpoch else frozen.draftSourceEpoch
    val folderId = if (isNewDraft && frozen.draftTargetFolderId == null) {
        mutableState.value.draftTargetFolderId ?: mutableState.value.selectedFolderId
    } else frozen.draftTargetFolderId
    val creationId = if (isNewDraft) {
        val id = frozen.creationClientId ?: newCreationClientId()
        // 同页首次冻结或明确拒绝后改选重发时同步捕获预选；离页重试（draftSourceEpoch == -1L）绝不碰当前页草稿。
        if (frozen.draftSourceEpoch != -1L) captureDraftSelection(id)
        id
    } else frozen.creationClientId
    return frozen.copy(
        optimisticEntry = localEntry,
        generationBeforeSubmit = generation,
        expectedGenerationId = steeringTarget(frozen),
        draftSourceEpoch = sourceEpoch,
        draftTargetFolderId = folderId,
        creationClientId = creationId,
    )
}

// 引导只在首次点击时绑定轮次。重试用原消息保存的轮次，查询结果可以跨轮回来。
private fun WorkbenchSession.steeringTarget(frozen: DraftSubmission): String? {
    if (frozen.delivery != MessageDeliveryMode.STEER) return null
    val prior = frozen.conversationId?.let { atomsFor(it)[frozen.clientMessageId] }
    if (prior != null) return frozen.expectedGenerationId ?: prior.generationId
    return frozen.expectedGenerationId ?: (repository as? GenerationTracker)?.generationId?.value
}

private fun WorkbenchSession.captureDraftSelection(id: String) {
    val save = repository.captureDraftCreationSettings(id) ?: return
    if (persistence != null) pendingDraftWrites[id] = save
}

private fun WorkbenchSession.clearRecoveredForFrozenDraft(frozen: DraftSubmission) {
    if (frozen.conversationId != null) removeRecoveredSubmissionsFor(frozen.conversationId)
    else recoveredAttachmentSubmissions.entries.removeAll { (id, saved) ->
        id == frozen.clientMessageId || (saved.conversationId == null && frozen.creationClientId != null &&
            saved.creationClientId == frozen.creationClientId)
    }
}

internal suspend fun WorkbenchSession.submitMessageToRepository(
    threadId: String,
    message: OutgoingMessage,
): com.openandroidintelligence.conversation.ports.MessageAcceptance {
    if (message.delivery == MessageDeliveryMode.STEER) {
        // 上传、查询与发送记录落盘期间都可换轮，必须在真正交给宿主之前再核对一次。
        val original = atomsFor(threadId).getValue(message.clientMessageId.value)
        requireSteeringTarget(original)
        return repository.steerMessage(threadId, message)
    }
    if (message.delivery == MessageDeliveryMode.NORMAL) {
        localTurnClientsByThread[threadId] = setOf(message.clientMessageId.value)
    }
    return repository.submitMessage(threadId, message)
}

internal fun WorkbenchSession.requireSteeringTarget(atom: LocalSendAtom) {
    if (atom.delivery != MessageDeliveryMode.STEER) return
    val tracker = repository as? GenerationTracker
    val target = atom.generationId ?: failedSubmission?.takeIf { it.clientMessageId == atom.clientMessageId.value }?.expectedGenerationId
    val thread = tracker?.generationSnapshot?.value?.conversationId
    if (target != tracker?.generationId?.value || (thread != null && thread != atom.conversationId.value)) {
        throw DraftDispatchNotSent("STEERING_GENERATION_CHANGED")
    }
}

internal suspend fun WorkbenchSession.applyQueueAdmissionReceipt(queued: PendingDelivery): Boolean {
    val target = queued.conversationId.value
    val clientId = queued.clientMessageId.value
    var recorded = false
    changeSendAtom(target, clientId) { it.withQueueAdmission().also { updated -> recorded = updated != null } }
    val atom = atomsFor(target)[clientId]
    val admitted = recorded && atom?.submissionState == LocalSubmissionState.QUEUED && atom.canApplyQueueAdmission()
    if (activeThreadId == target) update { state ->
        state.withQueueReceipt(queued, admitted, atom, ownsComposer = failedSubmission?.clientMessageId == clientId) { pending, deliveries ->
            renderTimeline(pending, deliveries)
        }
    }
    return admitted
}

/** 点击只冻结一次草稿，后续上传进度最多释放同一次提交。 */
internal fun WorkbenchSession.submitWhenAttachmentsVerified(): Job? {
    var launched: Job? = null
    val pending = pendingSubmission
    val pendingIsWaiting = pending?.clientMessageId in waitingAttachmentSubmissions
    waitingAttachmentSubmissions.values.toList().forEach { frozen ->
        submitReadyDraft(frozen.submission, frozen.attachments)?.let { launched = it }
    }
    if (pending != null && !pendingIsWaiting &&
        (pending.attachmentIds.isEmpty() || pending.voiceAttempt != null))
        submitReadyDraft(pending, mutableState.value.attachments.associateBy { it.id.value })?.let { launched = it }
    return launched
}

private fun WorkbenchSession.submitReadyDraft(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): Job? =
    if (canReleaseRecoveryDraft(submission)) submitVerifiedSubmission(submission, drafts) else null

internal fun WorkbenchSession.submissionDisplayAttachments(submission: DraftSubmission, drafts: Map<String, AttachmentDraft>) =
    submission.attachmentIds.map { id ->
        val draft = drafts[id]
        com.openandroidintelligence.conversation.model.TimelineAttachment(
            draftId = id,
            filename = draft?.filename.orEmpty(),
            mediaType = draft?.mediaType.orEmpty(),
            previewBytes = attachmentPreviews[id],
        )
    }

internal fun WorkbenchSession.restoreRecoveryBeforeDispatch(submission: DraftSubmission, unknown: Boolean): Boolean {
    if (submission.recoveryTarget == null) return false
    if (unknown) localSendRecovery.forget(submission.clientMessageId)
    if (localSendRecovery.find(submission.clientMessageId) == null) return false
    restoreUnsentRecoveryDraft(submission)
    return true
}

internal fun WorkbenchSession.canHaveUnknownOutcome(failure: ConversationFailure?, code: String): Boolean =
    failure == null && !isConfirmedUnsentCode(code)

internal fun WorkbenchSession.canBatchVerifiedSubmission(submission: DraftSubmission, remoteIds: List<String>): Boolean =
    remoteIds.isEmpty() && submission.recoveryTarget == null && !submission.replyQuestion

internal fun WorkbenchSession.rememberVerifiedAttachmentSubmission(submission: DraftSubmission) {
    if (submission.recoveryTarget != null) return
    if (submission.conversationId != null) removeRecoveredSubmissionsFor(submission.conversationId)
    rememberRecoveredSubmission(submission)
}

internal fun WorkbenchSession.canSuggestTitleForSubmission(submission: DraftSubmission, threadId: String): Boolean =
    activeThreadId == threadId && submission.recoveryTarget == null

internal fun WorkbenchSession.beginVerifiedSubmission(submission: DraftSubmission) {
    if (submission.attachmentIds.isNotEmpty()) {
        inFlightAttachmentSubmissions[submission.clientMessageId] = submission.conversationId to submission.attachmentIds
    }
    activeWork.started(submission.clientMessageId)
}

internal fun WorkbenchSession.bindVerifiedSubmission(threadId: String, submission: DraftSubmission) {
    if (submission.attachmentIds.isNotEmpty()) {
        inFlightAttachmentSubmissions[submission.clientMessageId] = threadId to submission.attachmentIds
    }
    // 语音在落盘期间就能显示排队，先登记请求身份供旧轮回执校验。
    if (submission.voiceAttempt != null) localTurnClientsByThread[threadId] = setOf(submission.clientMessageId)
    rememberOpeningSubmission(threadId, submission.clientMessageId)
}

internal fun WorkbenchSession.finishAttachmentSubmission(submission: DraftSubmission) {
    val threadId = inFlightAttachmentSubmissions.remove(submission.clientMessageId)?.first
    if (threadId != null && submission.voiceAttempt?.requestStarted == false) {
        localTurnClientsByThread.remove(threadId, setOf(submission.clientMessageId))
    }
    update { state -> state.copy(inFlightAttachmentIds = state.inFlightAttachmentIds - submission.attachmentIds.toSet()) }
}

internal fun WorkbenchSession.restoreInactiveFailedDraft(threadId: String?, submission: DraftSubmission, drafts: Map<String, AttachmentDraft>) {
    val restored = failedDraftAttachments(threadId, submission, drafts)
    val saved = composerDrafts[threadId]
    val atom = threadId?.let { atomsFor(it)[submission.clientMessageId] }
    // 切页后按原会话离开时的草稿版本退回未发送正文，不能覆盖再次编辑或主动清空的内容。
    val restoreText = threadId !in deletedThreads && saved.canRestoreFailedText(submission, atom)
    // 仍在失败原稿里的附件已独立保存，不在目标输入框再放一份。
    if ((restoreText || restored.isNotEmpty()) && submission.clientMessageId !in failedDraftCreations) {
        composerDrafts[threadId] = restoreComposerAttachments(saved, threadId, submission, restored, restoreText)
    }
    persistCheckpoint()
}

private fun SavedComposerDraft?.canRestoreFailedText(
    submission: DraftSubmission, atom: LocalSendAtom?,
): Boolean = this != null && text.isEmpty() && revision == submission.revision && submission.voiceAttempt == null &&
    atom.canReturnFailedText()

internal fun WorkbenchSession.failedDraftAttachments(threadId: String?, submission: DraftSubmission, drafts: Map<String, AttachmentDraft>): List<AttachmentDraft> =
    submission.restorableAttachments(drafts, threadId in deletedThreads, threadId?.let { atomsFor(it)[submission.clientMessageId] })
