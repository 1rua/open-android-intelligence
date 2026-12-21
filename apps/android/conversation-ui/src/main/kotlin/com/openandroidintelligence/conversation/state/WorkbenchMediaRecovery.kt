package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.ports.TimelineMessage
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal fun WorkbenchSession.recoverKnownMedia() {
    val durable=persistence as? AwaitableWorkbenchPersistence ?: return
    if (media == null || closed) return
    workScope.launch {
        timelineLoadResult {
            // 启动补存逐个入队并等待，避免大量旧引用一次性创建无界数量的任务。
            withContext(persistenceDispatcher) { durable.loadKnownMediaMessages() }.forEach { message ->
                val threadId=message.conversationId?.value ?: return@forEach
                message.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Attachment>().forEach { part ->
                    if (closed) return@launch
                    recoverMediaPart(threadId, message, part, media)
                }
            }
        }.onFailure { failure ->
            if (!closed) update { it.copy(notice = "LOCAL_MEDIA_RECOVERY_FAILED:${errorCodeOf(failure)}") }
        }
    }
}

private suspend fun WorkbenchSession.recoverMediaPart(
    threadId: String, message: TimelineMessage, part: MessagePart.Attachment, port: HistoricalMediaPort,
) {
    val key = historicalAttachmentKey(threadId, part.draftId.value)
    val size = part.sizeBytes
    val digest = part.sha256
    if (size != null && digest != null) {
        timelineLoadResult {
            withContext(mediaDispatcher) { port.restoreKnownOriginal(threadId, part.draftId.value, size, digest) }
        }.onFailure {
            update { it.copy(notice = "LOCAL_MEDIA_RECOVERY_FAILED:LOCAL_MEDIA_UNAVAILABLE") }
        }
    }
    scheduleHistoricalMedia(threadId,listOf(message.copy(parts=listOf(part))))
    mediaJobs[key]?.join()
    attachmentCoordinator?.restoredDrafts()?.firstOrNull { attachmentCoordinator.remoteAttachmentId(it.id.value)==part.draftId.value }
        ?.let { localArchiveJobs[it.id.value]?.join() }
}

/** 附件保存独立于消息读取；已保存原件优先读本地，队列不阻塞会话首屏和事件确认。 */
internal fun WorkbenchSession.scheduleHistoricalMedia(threadId: String,messages: List<TimelineMessage>) {
    val port = media ?: return
    messages.forEach { message ->
        if (message.isDeleted) { cancelMessageMedia(threadId,message.id); return@forEach }
        val messageKey=MediaMessageKey(scopeFactory(),threadId,message.id)
        val revision=message.contentRevision
        val barrier=mediaDeletions[messageKey]
        if (ignoreHistoricalMedia(messageKey, revision, barrier)) return@forEach
        if (barrier != null) restoreMediaOwners(messageKey, message)
        if (revision != null) mediaContentRevisions[messageKey] = revision
        message.parts.filterIsInstance<MessagePart.Attachment>().forEach { attachment ->
            scheduleAttachment(threadId, message, attachment, port)
        }
    }
}

private fun WorkbenchSession.ignoreHistoricalMedia(key: MediaMessageKey, revision: Long?, barrier: MediaDeletion?): Boolean {
    if (snapshotDeletedIdsByThread[key.threadId]?.contains(key.messageId) == true) return true
    if (barrier != null && (barrier.revision == null || revision == null || revision <= barrier.revision)) return true
    return revision != null && revision < (mediaContentRevisions[key] ?: -1L)
}

private fun WorkbenchSession.restoreMediaOwners(messageKey: MediaMessageKey, message: TimelineMessage) {
    mediaDeletions.remove(messageKey)
    val ids = message.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }.toSet()
    mediaOwners.filter {
        it.key.scope == messageKey.scope && it.key.threadId == messageKey.threadId &&
            it.value == message.id && it.key.attachmentId in ids
    }.keys.toList().forEach { key ->
        deletedMedia.remove(key)
        invalidateMediaTask(key)
    }
}

private fun WorkbenchSession.scheduleAttachment(
    threadId: String, message: TimelineMessage, attachment: MessagePart.Attachment, port: HistoricalMediaPort,
) {
    val key = historicalAttachmentKey(threadId,attachment.draftId.value)
    mediaOwners[key] = message.id
    if (key in deletedMedia || mediaJobs[key]?.isActive == true || closed) return
    val epoch=mediaEpochs[key] ?: 0L
    val localDraft = attachmentCoordinator?.restoredDrafts()?.firstOrNull {
        attachmentCoordinator.remoteAttachmentId(it.id.value) == attachment.draftId.value
    }
    if (localDraft != null) {
        val id = localDraft.id.value
        if (localArchiveJobs[id]?.isActive != true) localArchiveJobs[id] = workScope.launch {
            recoverArchive(message, attachment, port, key, epoch, id)
        }
        return
    }
    mediaJobs[key] = workScope.launch {
        mediaParallelism.withPermit {
            timelineLoadResult {
                val metadata = port.localMetadata(threadId,attachment.draftId.value)
                    ?: port.ensureLocal(threadId,attachment.draftId.value)
                if (mediaTaskCurrent(key,epoch)) publishLocalMedia(threadId,message,attachment,metadata,port,key,epoch)
            }.onFailure { failure ->
                if (mediaTaskCurrent(key, epoch)) reportMediaReadFailure(key, failure)
            }
        }
    }
}

private suspend fun WorkbenchSession.recoverArchive(
    message: TimelineMessage, attachment: MessagePart.Attachment, port: HistoricalMediaPort,
    key: HistoricalAttachmentKey, epoch: Long, draftId: String,
) {
    val threadId = key.threadId
    val atoms=loadSendAtomsOnIo(threadId)
    val accepted=atoms.any { atom ->
        atom.submissionState == LocalSubmissionState.ACCEPTED &&
            ((message.clientMessageId != null && atom.clientMessageId == message.clientMessageId) || atom.messageId == message.id)
    }
    if (accepted) releaseSubmittedAttachment(threadId,draftId)
    else if (port.localMetadata(threadId,attachment.draftId.value) == null) {
        // 本地未知结果仍有重试义务：可以保存副本，但不能提前释放唯一上传暂存。
        timelineLoadResult {
            requireNotNull(attachmentCoordinator).archiveSubmitted(threadId, draftId, port)
        }.onFailure { failure ->
            if (mediaTaskCurrent(key, epoch)) {
                mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
                    localState = AttachmentLocalState.FAILED, localError = errorCodeOf(failure),
                )
                repaintMedia(threadId)
            }
            return
        }
    }
    if (mediaTaskCurrent(key, epoch)) reloadLocalMedia(threadId, message, attachment, port, key, epoch)
}

private fun WorkbenchSession.reportMediaReadFailure(key: HistoricalAttachmentKey, failure: Throwable) {
    val error = errorCodeOf(failure)
    val unavailable = error.contains("REMOTE_UNAVAILABLE") || error.contains("NOT_FOUND") || error.contains("EXPIRED")
    mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(
        localState = if (unavailable) AttachmentLocalState.UNAVAILABLE else AttachmentLocalState.FAILED, localError = error,
    )
    repaintMedia(key.threadId)
}

private suspend fun WorkbenchSession.reloadLocalMedia(threadId: String,message: TimelineMessage,
    attachment: com.openandroidintelligence.conversation.model.MessagePart.Attachment,
    port: com.openandroidintelligence.conversation.ports.HistoricalMediaPort,key: HistoricalAttachmentKey,epoch: Long = mediaEpochs[key] ?: 0L) {
    port.localMetadata(threadId,attachment.draftId.value)?.let { publishLocalMedia(threadId,message,attachment,it,port,key,epoch) }
}

private suspend fun WorkbenchSession.publishLocalMedia(threadId: String,message: TimelineMessage,
    attachment: com.openandroidintelligence.conversation.model.MessagePart.Attachment,
    metadata: com.openandroidintelligence.conversation.ports.HistoricalMediaMetadata,
    port: com.openandroidintelligence.conversation.ports.HistoricalMediaPort,key: HistoricalAttachmentKey,epoch: Long = mediaEpochs[key] ?: 0L) {
    val preview = withContext(mediaDispatcher) { port.preview(threadId,attachment.draftId.value) }
    if (!mediaTaskCurrent(key,epoch)) { preview?.fill(0); return }
    rememberHistoricalAttachment(threadId,com.openandroidintelligence.conversation.model.TimelineAttachment(
        attachment.draftId.value,metadata.filename,metadata.mediaType,preview,true),message.clientMessageId,message.id)
    mediaPresentation[key]=(mediaPresentation[key] ?: MediaPresentation()).copy(
        localState=com.openandroidintelligence.conversation.model.AttachmentLocalState.SAVED,localError=null)
    repaintMedia(threadId)
}

internal fun WorkbenchSession.repaintMedia(threadId: String) {
    if (!closed && activeThreadId == threadId) update { it.copy(timeline=Loadable.Ready(renderTimeline(it.pendingBatch))) }
}
