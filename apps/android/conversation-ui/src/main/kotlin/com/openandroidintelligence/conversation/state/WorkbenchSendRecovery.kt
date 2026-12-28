package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun WorkbenchSession.refreshLocalSendRecovery(online: Boolean) {
    if (!localSendRecovery.isActive || !remoteSendSupported || (online && localSendRecovery.clientId == null)) {
        endLocalSendRecovery()
        if (!remoteSendSupported) cancelLocalRecoveryDraft(restoreComposer = false)
        return
    }
    localSendRecoveryExpiry?.cancel()
    localSendRecoveryExpiry = workScope.launch {
        delay(localSendRecovery.remainingMillis)
        if (!localSendRecovery.isActive) endLocalSendRecovery()
    }
    if (online) submitWhenAttachmentsVerified()
}

internal fun WorkbenchSession.endLocalSendRecovery() {
    localSendRecoveryExpiry?.cancel()
    localSendRecoveryExpiry = null
    localSendRecovery.closeWindow()
    if (pendingSubmission?.recoveryTarget?.deadline != null) cancelLocalRecoveryDraft()
    if (mutableState.value.localSendRecoveryActive) update { it }
}

internal fun WorkbenchSession.cancelLocalRecoveryDraft(restoreComposer: Boolean = true) {
    val id = localSendRecovery.clientId ?: return
    localSendRecovery.clientId = null
    val pending = pendingSubmission?.takeIf { it.clientMessageId == id } ?: return
    pendingSubmission = null
    waitingAttachmentSubmissions.remove(id)
    activeWork.cancelPending(id)
    restoreUnsentRecoveryDraft(pending, restoreComposer)
}

internal fun WorkbenchSession.restoreUnsentRecoveryDraft(submission: DraftSubmission, restoreComposer: Boolean = true) {
    val id = submission.clientMessageId
    val draft = localSendRecovery.find(id) ?: return
    val state = mutableState.value
    val inOriginal = draft.scope == scopeFactory() && draft.saved.conversationId == activeThreadId
    val inComposer = restoreComposer && inOriginal && state.draft.isEmpty() && draftRevision == submission.revision
    localSendRecovery.markFailed(id)
    if (inComposer) {
        localSendRecovery.forget(id)
        failedSubmission = draft.saved.submission()
    }
    if (inOriginal) {
        val pending = state.pendingBatch.filterNot { it.clientMessageId?.value == id }
        update { it.withFailedRecoveryDraft(draft.saved, pending, inComposer, renderTimeline(pending)) }
    } else persistCheckpoint()
}

internal fun WorkbenchSession.retryLocalRecoveryDraft(clientId: String) {
    val draft = localSendRecovery.find(clientId) ?: return
    if (!draft.failed || draft.scope != scopeFactory() || draft.saved.conversationId != activeThreadId ||
        !state.value.canRetryLocalRecovery || creationBlocksActiveThread()) return
    val attachments = draft.saved.attachments.associateBy { it.id.value }
    val target = RecoverySendTarget(draft.scope, threadEpoch, deadline = null)
    val submission = draft.saved.submission().copy(revision = -1L, recoveryTarget = target)
    localSendRecovery.markWaiting(clientId)
    pendingSubmission = submission
    beginLocalSubmission(clientId, submission.conversationId)
    if (attachments.isNotEmpty()) waitingAttachmentSubmissions[clientId] = FrozenAttachmentSubmission(submission, attachments)
    update { it.copy(attachments = it.attachments.withRestoredAttachments(attachments.values),
        composer = ComposerState.WAITING_ATTACHMENTS, notice = null) }
    attachmentCoordinator?.let { coordinator -> attachments.keys.forEach { observeAttachment(coordinator, it) } }
    submitWhenAttachmentsVerified()
}

internal fun WorkbenchSession.restoreLocalRecoveryDrafts(drafts: List<SavedLocalRecoveryDraft>) {
    val currentScope = scopeFactory()
    val existingAttachments = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id }
    drafts.filter { draft ->
        draft.conversationId !in deletedThreads && atomsFor(draft.conversationId)[draft.clientMessageId].canRestoreLocalRecovery()
    }.forEach { draft ->
        localSendRecovery.restore(currentScope, draft.copy(attachments = draft.attachments.map { existingAttachments[it.id] ?: it }))
    }
}

internal fun WorkbenchSession.canReleaseRecoveryDraft(submission: DraftSubmission): Boolean {
    val target = submission.recoveryTarget ?: return true
    if (!localSendRecovery.validates(target, scopeFactory(), threadEpoch) || !remoteSendSupported) {
        cancelLocalRecoveryDraft()
        return false
    }
    return remoteConversationOnline
}

internal fun WorkbenchSession.releaseRecoveryDraft(submission: DraftSubmission): Long? {
    if (submission.recoveryTarget == null) return null
    localSendRecovery.clientId = null
    beginLegacyTurn(activeThreadId)
    generationFactRevision++
    return localSendRecovery.connectionRevision
}

internal fun WorkbenchSession.recoverableOrdinaryAtoms(threadId: String): List<LocalSendAtom> {
    val batchMembers = collectingUnits.filterValues { it.first == threadId }.keys +
        frozenBatches.values.filter { it.conversationId == threadId }.flatMap { batch -> batch.messages.map { it.clientMessageId.value } }
    return atomsFor(threadId).values.filter {
        !it.isDeleted && it.bodyOrigin != MessageBodyOrigin.UNVERIFIED && it.batchId == null && it.clientMessageId.value !in batchMembers &&
            it.submissionState in setOf(LocalSubmissionState.OUTCOME_UNKNOWN, LocalSubmissionState.FAILED)
    }
}

internal fun WorkbenchSession.retryPendingSubmissions() {
    if (!mutableState.value.isOnline || !mutableState.value.historyHydrated) return
    val current = activeThreadId ?: run { resumeUntrackedUpload(null, emptyList()); return }
    reconcileDeletedRecoveryUnits(current)
    val ready=frozenBatches.values.filter { it.conversationId == current }
    val unsealed=collectingUnits.values.filter { it.first == current }.groupBy { it.first }
    val ordinary = recoverableOrdinaryAtoms(current).toList()
    resumeUntrackedUpload(current, ordinary)
    (ready.flatMap { it.messages } + unsealed.values.flatten().map { it.second }).forEach {
        beginLocalSubmission(it.clientMessageId.value, current); activeWork.started(it.clientMessageId.value)
    }
    ordinary.forEach { beginLocalSubmission(it.clientMessageId.value, current); activeWork.started(it.clientMessageId.value) }
    workScope.launch {
        ready.forEach { b -> recoverBatch(b.conversationId, b.messages, b.batchId) }
        unsealed.forEach { (id, units) -> resumePendingBatch(id, units) }
        ordinary.forEach { atom -> recoverOrdinary(atom) }
    }
}

private fun WorkbenchSession.resumeUntrackedUpload(threadId: String?, ordinary: List<LocalSendAtom>) {
    val trackedIds = ordinary.map { it.clientMessageId.value }.toSet()
    recoveredSubmissionsFor(threadId)
        .filterNot { it.clientMessageId in trackedIds }
        .forEach(::resumeFrozenUpload)
}

private suspend fun WorkbenchSession.resumePendingBatch(id: String, units: List<Pair<String, OutgoingMessage>>) {
    if (batcher.hasPending(id)) batcher.flush(id) else recoverBatch(id, units.map { it.second }, null)
}

private fun WorkbenchSession.resumeFrozenUpload(frozen: DraftSubmission) {
    val threadId = frozen.conversationId
    val restored = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id.value }
    val saved = composerDrafts[threadId]?.attachments.orEmpty().associateBy { it.id.value }
    val drafts = frozen.attachmentIds.mapNotNull { id -> (restored[id] ?: saved[id])?.let { id to it } }.toMap()
    if (drafts.size != frozen.attachmentIds.size) {
        update { it.copy(notice="ATTACHMENT_RECOVERY_UNAVAILABLE") }
        return
    }
    waitingAttachmentSubmissions[frozen.clientMessageId] = FrozenAttachmentSubmission(frozen,drafts)
    if (activeThreadId == threadId) update { it.copy(attachments = it.attachments.withRestoredAttachments(drafts.values)) }
    frozen.attachmentIds.forEach { id -> attachmentCoordinator?.let { observeAttachment(it,id) } }
    beginLocalSubmission(frozen.clientMessageId, threadId)
    submitWhenAttachmentsVerified()
    persistCheckpoint()
}
