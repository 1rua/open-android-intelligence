package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.queryForRetry
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 受理后先归档本地原件，成功才释放上传暂存；归档失败不重复发送已受理消息。 */
internal suspend fun WorkbenchSession.releaseSubmittedAttachment(threadId: String,draftId: String) {
    val initialKey=attachmentCoordinator?.remoteAttachmentId(draftId)?.let { historicalAttachmentKey(threadId,it) }
    if (initialKey != null) rememberArchiveOwner(threadId, initialKey)
    val initialEpoch=initialKey?.let { mediaEpochs[it] ?: 0L }
    val currentJob=currentCoroutineContext()[Job]
    if (archiveReleased(draftId, currentJob)) return
    if (archiveExpired(initialKey, initialEpoch)) return
    currentJob?.let { localArchiveJobs[draftId]=it }
    attachmentJobs.remove(draftId)?.cancel()
    update { state -> state.copy(attachments = state.attachments.filterNot { it.id.value == draftId }) }
    archiveAndRelease(threadId, draftId, initialKey, initialEpoch)
    repaintMedia(threadId)
}

private fun WorkbenchSession.rememberArchiveOwner(threadId: String, key: HistoricalAttachmentKey) {
    atomsFor(threadId).values.firstOrNull { atom -> atom.parts.any { part ->
        part is com.openandroidintelligence.conversation.model.MessagePart.Attachment && part.draftId.value==key.attachmentId
    } }?.messageId?.let { mediaOwners[key]=it }
}

private suspend fun WorkbenchSession.archiveAndRelease(
    threadId: String, draftId: String, initialKey: HistoricalAttachmentKey?, initialEpoch: Long?,
) {
    val coordinator = attachmentCoordinator ?: return
    val archiveKey = coordinator.remoteAttachmentId(draftId)?.let { historicalAttachmentKey(threadId, it) }
    timelineLoadResult {
        if (archiveKey != null && archiveKey in deletedMedia) {
            coordinator.releaseAfterSubmit(draftId)
            return
        }
        archiveCurrentMedia(threadId, draftId, archiveKey, initialEpoch)
        if (archiveExpired(initialKey, initialEpoch)) return
        coordinator.releaseAfterSubmit(draftId)
        attachmentPreviews.remove(draftId)
    }.onFailure { cause ->
        if (closed || (archiveExpired(initialKey, initialEpoch))) return
        archiveKey?.let { key ->
            mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
                localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.FAILED,localError=errorCodeOf(cause)) }
        reportOtherPersistenceFailure(PersistenceFailurePhase.ATTACHMENT_ARCHIVE, cause)
        update { it.copy(notice = "LOCAL_SAVE_FAILED:${errorCodeOf(cause)}") }
    }
}

private suspend fun WorkbenchSession.archiveCurrentMedia(
    threadId: String, draftId: String, key: HistoricalAttachmentKey?, initialEpoch: Long?,
) {
    val port = media ?: return
    val coordinator = attachmentCoordinator ?: return
    if (key == null || key !in preSubmittedMedia) coordinator.archiveSubmitted(threadId, draftId, port)
    if (key == null || initialEpoch == null || !mediaTaskCurrent(key, initialEpoch)) return
    mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
        localState = AttachmentLocalState.SAVED, localError = null,
    )
}

private suspend fun WorkbenchSession.archiveReleased(draftId: String, currentJob: Job?): Boolean {
    val archive = localArchiveJobs[draftId]?.takeIf { it.isActive && it !== currentJob } ?: return false
    archive.join()
    return attachmentCoordinator?.remoteAttachmentId(draftId) == null
}

private fun WorkbenchSession.archiveExpired(key: HistoricalAttachmentKey?, epoch: Long?) =
    key != null && !mediaTaskCurrent(key, requireNotNull(epoch))

/** 用户已确认发送的原件先持久归档；任何失败都发生在消息请求之前。 */
internal suspend fun WorkbenchSession.archiveBeforeMessageSubmit(threadId:String,draftIds:List<String>) {
    if (draftIds.isEmpty() || media == null) return
    val coordinator=attachmentCoordinator ?: throw LocalArchiveFailure(IllegalStateException("ATTACHMENT_ARCHIVE_UNAVAILABLE"))
    timelineLoadResult {
        draftIds.forEach { draftId ->
            coordinator.archiveSubmitted(threadId, draftId, media)
            currentCoroutineContext().ensureActive()
            coordinator.remoteAttachmentId(draftId)?.let { id -> preSubmittedMedia.add(historicalAttachmentKey(threadId, id)) }
        }
    }.onFailure { failure -> throw LocalArchiveFailure(failure) }
}

internal suspend fun WorkbenchSession.ensureArchivedMessageParts(threadId:String,attachmentIds:List<String>) {
    val port=media ?: return
    attachmentIds.forEach { id ->
        if (port.localMetadata(threadId,id) == null) {
            val local=attachmentCoordinator?.restoredDrafts()?.firstOrNull { attachmentCoordinator.remoteAttachmentId(it.id.value)==id }
                ?: throw LocalArchiveFailure(IllegalStateException("LOCAL_MEDIA_SOURCE_UNAVAILABLE"))
            archiveBeforeMessageSubmit(threadId,listOf(local.id.value))
        }
    }
}

internal data class RetriedAttachmentRefs(val remoteIds:List<String>,val localDraftIds:List<String>)

/** 只在确认原消息未受理后执行手动重试，保留文件来源和客户端消息身份。 */
internal suspend fun WorkbenchSession.retrySubmittedAttachments(threadId:String,atom:LocalSendAtom):RetriedAttachmentRefs {
    // 查不到旧消息才会走到这里。旧轮次已经结束时不再上传本次附件。
    requireSteeringTarget(atom)
    val oldParts=atom.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>()
    val port=media ?: return RetriedAttachmentRefs(oldParts.map { it.draftId.value },emptyList())
    if (oldParts.isEmpty()) return RetriedAttachmentRefs(emptyList(),emptyList())
    val coordinator=attachmentCoordinator ?: throw LocalArchiveFailure(IllegalStateException("ATTACHMENT_RECOVERY_UNAVAILABLE"))
    val frozenIds=failedSubmission?.takeIf { it.clientMessageId==atom.clientMessageId.value }?.attachmentIds.orEmpty()
    val (localIds, replacements) = coordinator.recoverSubmittedParts(threadId, oldParts, frozenIds, port).unzip()
    archiveBeforeMessageSubmit(threadId,localIds)
    var next=0
    val parts=atom.parts.map { part -> if (part is com.openandroidintelligence.conversation.model.MessagePart.Attachment) replacements[next++] else part }
    changeSendAtom(threadId,atom.clientMessageId.value) { old ->
        if (old?.isDeleted == true || old?.submissionState==LocalSubmissionState.ACCEPTED) old else old?.copy(parts=parts,submissionErrorCode=null)
    }
    flushPendingPersistence()
    return RetriedAttachmentRefs(replacements.map { it.draftId.value },localIds)
}

internal fun WorkbenchSession.retryAttachment(draftId: String) {
    val coordinator = attachmentCoordinator ?: return
    if (closed || !mutableState.value.isOnline) return
    val target = activeThreadId
    val expectedClientId = attachmentRetryClientId(target, draftId)
    workScope.launch {
        var clientId = expectedClientId
        timelineLoadResult {
            val atom = attachmentRetryAtom(target, expectedClientId, draftId, coordinator)
            if (atom != null) clientId = atom.clientMessageId.value
            if (reconcileAttachmentRetry(atom, draftId)) return@launch
            coordinator.retryAttachmentSource(target, draftId, media, atom)
        }.onFailure { failure ->
            publishAttachmentRetryFailure(clientId, target, failure)
        }
    }
}

private fun WorkbenchSession.attachmentRetryClientId(thread: String?, draftId: String): String? =
    listOfNotNull(failedSubmission, pendingSubmission).firstOrNull {
        it.conversationId == thread && draftId in it.attachmentIds
    }?.clientMessageId

private suspend fun WorkbenchSession.attachmentRetryAtom(
    thread: String?, clientId: String?, draftId: String,
    coordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator,
): LocalSendAtom? {
    if (thread == null) return null
    hydrateSendAtoms(thread)
    if (clientId != null) return atomsFor(thread)[clientId]
    // COMMIT_UNKNOWN 时协调器尚无可提交引用，从原会话的归档查回持久消息身份。
    val reference = coordinator.remoteAttachmentId(draftId)
        ?: media?.submittedMetadata(thread, draftId)?.attachmentId ?: return null
    return recoverableOrdinaryAtoms(thread).matchUnsentAttachment(reference)
}

private suspend fun WorkbenchSession.publishAttachmentRetryFailure(clientId: String?, thread: String?, failure: Throwable) {
    val notice = "ATTACHMENT_RECOVERY_FAILED:${errorCodeOf(failure)}"
    if (clientId != null && thread != null && thread !in deletedThreads) {
        changeSendAtom(thread, clientId) { old ->
            old?.takeIf { it.canRecordAttachmentRecoveryError() }?.copy(submissionErrorCode = notice)
        }
    }
    if (activeThreadId != thread) return
    update { state -> state.copy(notice = notice,
        timeline = if (clientId != null && thread != null) Loadable.Ready(renderTimeline(state.pendingBatch)) else state.timeline) }
}

private suspend fun WorkbenchSession.reconcileAttachmentRetry(atom: LocalSendAtom?, draftId: String): Boolean {
    if (atom == null || isConfirmedNotDelivered(atom)) return false
    val thread = atom.conversationId.value
    val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
        ?: error("MESSAGE_QUERY_UNAVAILABLE")
    val known = query.queryForRetry(thread, atom.clientMessageId) ?: return false
    if (!known.isDeleted) {
        acceptSendAtom(thread, atom.clientMessageId.value, known.id)
        releaseSubmittedAttachment(thread, draftId)
    }
    if (activeThreadId == thread) reloadTimeline(thread)
    return true
}
