package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun WorkbenchSession.canSendVoiceAttachment(expectedThreadId: String?): Boolean =
    attachmentCoordinator != null && !closed && !retiring && allowSending && remoteConversationOnline &&
        remoteSendSupported && activeThreadId == expectedThreadId && canPrepareVoice()

private fun WorkbenchSession.canPrepareVoice() =
    !mutableState.value.managingThreads && !mutableState.value.activeThreadArchived &&
        !creationBlocksActiveThread() && pendingSubmission == null &&
        mutableState.value.composer !in setOf(ComposerState.SUBMITTING, ComposerState.WAITING_ATTACHMENTS) &&
        mutableState.value.generation !in setOf(GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.CANCEL_REQUESTED)

internal suspend fun WorkbenchSession.sendVoiceAttachment(
    selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection,
    expectedThreadId: String?,
): Boolean {
    val coordinator = attachmentCoordinator ?: return false
    val epoch = threadEpoch
    if (!canSendVoiceAttachment(expectedThreadId) || threadEpoch != epoch) return false
    return VoiceSubmission(this, coordinator, expectedThreadId, epoch).send(selection)
}

/** 语音按单独提交处理，发送失败时保留可恢复的原件，不占用下一次文字草稿。 */
private class VoiceSubmission(
    private val session: WorkbenchSession,
    private val coordinator: AttachmentDraftCoordinator,
    private val expectedThreadId: String?,
    private val epoch: Long,
) {
    private var draftId: String? = null
    private var sendJob: Job? = null
    private var submitted = false
    private var voiceClientId: String? = null
    private val previousGeneration = session.mutableState.value.generation
    private val attempt = VoiceAttempt()

    suspend fun send(selection: LocalAttachmentSelection): Boolean {
        try {
            return timelineLoadResult { prepareAndSend(selection) }.getOrElse { failure ->
                if (session.activeThreadId == expectedThreadId && session.threadEpoch == epoch) {
                    session.update { it.copy(notice = "VOICE_SEND_FAILED:${errorCodeOf(failure)}") }
                }
                false
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { cancelVoice() }
            throw cancelled
        } finally {
            finishVoice()
        }
    }

    private suspend fun prepareAndSend(selection: LocalAttachmentSelection): Boolean = with(session) {
        val draft = coordinator.prepare(selection)
        draftId = draft.id.value
        val verified = coordinator.observe(draft.id.value).first { it.state in setOf(
            AttachmentState.VERIFIED,AttachmentState.RETRYABLE_FAILURE,AttachmentState.TERMINAL_FAILURE,
            AttachmentState.OUTCOME_UNKNOWN,AttachmentState.CANCELLED,
        ) }
        if (verified.state != AttachmentState.VERIFIED) error(verified.errorMessage ?: "VOICE_UPLOAD_FAILED")
        if (!canSendVoiceAttachment(expectedThreadId) || threadEpoch != epoch) return@with false
        val currentDraft = coordinator.restoredDrafts().firstOrNull { it.id == draft.id }
            ?: draft.copy(state=AttachmentState.VERIFIED)
        update { it.copy(attachments=it.attachments + currentDraft.copy(state=AttachmentState.VERIFIED)) }
        val submission = DraftSubmission("",listOf(draft.id.value),-1L,expectedThreadId,isolatedThreadEpoch=epoch,voiceAttempt=attempt)
        voiceClientId = submission.clientMessageId
        beginLegacyTurn(expectedThreadId)
        generationFactRevision++
        pendingSubmission = submission
        attachmentTargetRevision++
        beginLocalSubmission(submission.clientMessageId, submission.conversationId)
        submitted = true
        sendJob = submitWhenAttachmentsVerified()
        sendJob?.join()
        accepted(submission.clientMessageId)
    }

    private fun accepted(clientId: String): Boolean = with(session) {
        val target = attempt.conversationId ?: expectedThreadId ?: activeThreadId
        val atom = target?.let { atomsFor(it)[clientId] }
        attempt.requestStarted && atom?.submissionState in setOf(LocalSubmissionState.PREPARED, LocalSubmissionState.ACCEPTED)
    }

    private suspend fun cancelVoice() = with(session) {
        sendJob?.cancelAndJoin()
        val target = attempt.conversationId ?: expectedThreadId ?: activeThreadId
        val atom = target?.let { thread -> voiceClientId?.let { atomsFor(thread)[it] } }
        if (submitted && attempt.requestStarted) discardArchivedVoice(target, atom)
        publishCancellation(atom)
    }

    private suspend fun discardArchivedVoice(target: String?, atom: LocalSendAtom?) = with(session) {
        val id = draftId ?: return@with
        val archived = target?.let { thread -> coordinator.remoteAttachmentId(id)?.let { remote ->
            historicalAttachmentKey(thread,remote) in preSubmittedMedia
        } } == true
        if (atom == null || atom.submissionState == LocalSubmissionState.ACCEPTED || archived) coordinator.discard(id)
    }

    private fun publishCancellation(atom: LocalSendAtom?) = with(session) {
        if (threadEpoch == epoch) update { state ->
            val pending = state.pendingBatch.filterNot { it.key == "local_$voiceClientId" }
            state.copy(attachments=state.attachments.filterNot { it.id.value==draftId },
                composer=ComposerState.EDITING,pendingBatch=pending,
                timeline=if (state.timeline is Loadable.Ready) Loadable.Ready(renderTimeline(pending)) else state.timeline,
                generation=if (atom?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN) GenerationState.OUTCOME_UNKNOWN
                    else if (atom == null) previousGeneration else state.generation,
                notice=if (atom?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN) "VOICE_SEND_OUTCOME_UNKNOWN" else "VOICE_SEND_CANCELLED")
        }
        else update { state -> state.copy(attachments=state.attachments.filterNot { it.id.value==draftId }) }
    }

    private suspend fun finishVoice() = with(session) {
        if (!submitted) draftId?.let { id -> withContext(NonCancellable) { coordinator.discard(id) } }
        else if (!attempt.requestStarted) withContext(NonCancellable) { cleanUnsentVoice() }
        else {
            val ownsFailure = failedSubmission?.clientMessageId == voiceClientId
            update { state -> state.copy(
                attachments=state.attachments.filterNot { it.id.value == draftId },
                composer=if (threadEpoch == epoch && ownsFailure && state.composer == ComposerState.FAILED) ComposerState.EDITING else state.composer,
            ) }
            persistCheckpoint()
        }
    }

    private suspend fun cleanUnsentVoice() = with(session) {
        val id = draftId ?: return@with
        val clientId = voiceClientId
        if (!closed && clientId != null) attempt.conversationId?.let { removeUnsentAtom(it, clientId) }
        resetVoiceDraft(id, clientId)
        // 关闭后可能已写入发送记录，应保留恢复来源。
        if (!closed || attempt.conversationId == null) coordinator.discard(id)
        persistCheckpoint()
    }

    private fun resetVoiceDraft(id: String, clientId: String?) = with(session) {
        if (failedSubmission?.clientMessageId == clientId) failedSubmission = null
        update { state ->
            val pending = state.pendingBatch.filterNot { it.key == "local_$clientId" }
            state.copy(attachments=state.attachments.filterNot { it.id.value == id },pendingBatch=pending,
                composer=if (threadEpoch == epoch) ComposerState.EDITING else state.composer,
                generation=if (threadEpoch == epoch) previousGeneration else state.generation,
                timeline=if (state.timeline is Loadable.Ready) Loadable.Ready(renderTimeline(pending)) else state.timeline)
        }
    }

    private suspend fun removeUnsentAtom(target: String, clientId: String) = with(session) {
        sendAtomsMutex.withLock {
            val latest = loadSendAtomsOnIo(target)
            val remaining = latest.filterNot { it.clientMessageId.value == clientId && it.submissionState != LocalSubmissionState.ACCEPTED }
            if (latest != remaining) saveAtoms(target,remaining)
            sendAtomsByThread[target] = remaining.associateByTo(linkedMapOf()) { it.clientMessageId.value }
            activeWork.finishSubmission(clientId, remaining.firstOrNull { atom -> atom.clientMessageId.value == clientId })
        }
    }
}
