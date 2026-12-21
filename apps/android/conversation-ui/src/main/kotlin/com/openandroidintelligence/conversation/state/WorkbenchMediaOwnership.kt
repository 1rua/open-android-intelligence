package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.OriginalImageState
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.HistoricalMediaTransition
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.withContext

internal data class HistoricalAttachmentKey(val scope: ConversationScope, val threadId: String, val attachmentId: String)

internal data class HistoricalAttachmentPreview(
    val attachment: com.openandroidintelligence.conversation.model.TimelineAttachment,
    val clientMessageId: ClientMessageId? = null,
    val messageId: String? = null,
    val contentRevision: Long = -1L,
)

internal data class MediaPresentation(
    val localState: com.openandroidintelligence.conversation.model.AttachmentLocalState = com.openandroidintelligence.conversation.model.AttachmentLocalState.PENDING,
    val localError: String? = null,
    val downloadState: com.openandroidintelligence.conversation.model.AttachmentDownloadState = com.openandroidintelligence.conversation.model.AttachmentDownloadState.IDLE,
    val downloadError: String? = null,
    /** 原图是独立于缩略图的一次按需加载，状态也必须独立记录。 */
    val originalState: OriginalImageState = OriginalImageState.IDLE,
    val originalError: String? = null,
)

internal data class MediaMessageKey(val scope: ConversationScope, val threadId: String, val messageId: String)

internal data class MediaDeletion(val revision: Long?)

internal fun WorkbenchSession.historicalAttachmentKey(threadId: String, attachmentId: String) =
    HistoricalAttachmentKey(scopeFactory(), threadId, attachmentId)

internal fun WorkbenchSession.rememberHistoricalAttachment(threadId: String, attachment: com.openandroidintelligence.conversation.model.TimelineAttachment,
    clientMessageId: ClientMessageId? = null, messageId: String? = null) {
    val key = historicalAttachmentKey(threadId, attachment.draftId)
    val previous = historicalAttachments[key]
    // 与选图入口的缩略图边界一致；超出预算仅省略预览，不影响上传的文件字节。
    val incoming = attachment.previewBytes?.takeIf { it.size <= MAX_HISTORY_PREVIEW_BYTES }
    val existing = previous?.attachment?.previewBytes
    val preview = when {
        incoming == null -> existing
        existing != null && existing.contentEquals(incoming) -> existing
        else -> incoming.copyOf()
    }
    historicalAttachments.put(key, HistoricalAttachmentPreview(attachment.copy(previewBytes = preview),
        clientMessageId ?: previous?.clientMessageId, messageId ?: previous?.messageId, previous?.contentRevision ?: -1L))
}

internal fun WorkbenchSession.identifyHistoricalAttachments(threadId: String, clientMessageId: ClientMessageId, messageId: String) {
    val account = scopeFactory()
    val atom = matchingAttachmentAtom(threadId, clientMessageId, messageId)
    historicalAttachments.snapshot().forEach { (key, value) ->
        if (key.scope == account && key.threadId == threadId && value.clientMessageId == clientMessageId &&
            (value.messageId == null || value.messageId == messageId)) {
            val contentRevision = maxOf(value.contentRevision, atom?.contentRevision ?: -1L)
            mediaOwners[key] = messageId
            // 删除可能先于回执落盘；补齐远端身份时同样遵守持久发送记录的删除屏障。
            if (atom?.isDeleted == true) { historicalAttachments.remove(key); cancelMessageMedia(threadId,messageId,
                atom.tombstoneRevision.takeUnless { atom.snapshotDeleted }) }
            else historicalAttachments.put(key, value.copy(messageId = messageId, contentRevision = contentRevision))
        }
    }
}

private fun WorkbenchSession.matchingAttachmentAtom(threadId: String, clientMessageId: ClientMessageId, messageId: String) =
    atomsFor(threadId).values.firstOrNull {
        it.clientMessageId == clientMessageId && (it.messageId == null || it.messageId == messageId)
    }

/** 删除事件也可能属于当前未显示的会话，必须按消息身份及时释放缩略图。 */
internal suspend fun WorkbenchSession.applyHistoricalAttachmentEvent(event: VerifiedConversationEvent) {
    when (event) {
        is VerifiedConversationEvent.MessageStatus ->
            identifyHistoricalAttachments(event.conversationId.value, event.clientMessageId, event.messageId)
        is VerifiedConversationEvent.TimelineUpsert -> updateHistoricalMedia(event)
        is VerifiedConversationEvent.TimelineTombstoned -> removeHistoricalMedia(event)
        else -> Unit
    }
}

private suspend fun WorkbenchSession.updateHistoricalMedia(event: VerifiedConversationEvent.TimelineUpsert) {
    val message = event.message
    val threadId = message.conversationId?.value ?: return
    if (message.isDeleted) cancelMessageMedia(threadId, message.id) else {
        if (ContextInjectionFilter.projectMessage(message) == null) return
        if (isLocalMediaEcho(message, threadId)) {
            message.clientMessageId?.let { identifyHistoricalAttachments(threadId, it, message.id) }
            return
        }
        val ids = message.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
        applyMediaTransition(threadId, message.id, event.revision, ids, false)
        scheduleHistoricalMedia(threadId, listOf(message.copy(contentRevision = event.revision)))
    }
    refreshAttachmentPreviews(event, threadId)
}

private fun WorkbenchSession.isLocalMediaEcho(message: TimelineMessage, threadId: String) =
    message.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && atomsFor(threadId).values.any {
        it.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && it.matchesTimelineIdentity(message)
    }

private fun WorkbenchSession.refreshAttachmentPreviews(event: VerifiedConversationEvent.TimelineUpsert, threadId: String) {
    val account = scopeFactory()
    val message = event.message
    val ids = message.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }.toSet()
    historicalAttachments.snapshot().forEach { (key, value) ->
        if (key.scope != account || key.threadId != threadId) return@forEach
        if (!matchesPreview(value, message)) return@forEach
        if (!message.isDeleted && event.revision <= value.contentRevision) return@forEach
        if (key.attachmentId in ids) historicalAttachments.put(key, value.copy(messageId = message.id, contentRevision = event.revision))
        else historicalAttachments.remove(key)
    }
}

private fun WorkbenchSession.matchesPreview(value: HistoricalAttachmentPreview, message: TimelineMessage) =
    value.messageId == message.id || (value.messageId == null && value.clientMessageId != null &&
        value.clientMessageId == message.clientMessageId)

private suspend fun WorkbenchSession.applyMediaTransition(threadId: String, messageId: String, revision: Long, ids: List<String>, deleted: Boolean) {
    if (ids.isNotEmpty() && media != null) withContext(mediaDispatcher) {
        media.applyTransition(HistoricalMediaTransition(threadId, messageId, revision, ids, deleted))
    }
}

private suspend fun WorkbenchSession.removeHistoricalMedia(event: VerifiedConversationEvent.TimelineTombstoned) {
    val threadId = event.conversationId?.value ?: return
    if (event.projectionOnly) return
    val ids=mediaOwners.filter { it.key.threadId == threadId && it.value == event.messageId }.keys.map { it.attachmentId }
    cancelMessageMedia(threadId,event.messageId,event.revision)
    applyMediaTransition(threadId, event.messageId, event.revision, ids, true)
    val account = scopeFactory()
    historicalAttachments.snapshot().forEach { (key, value) ->
        if (key.scope == account && key.threadId == threadId && value.messageId == event.messageId && event.revision >= value.contentRevision) {
            historicalAttachments.remove(key)
        }
    }
}

internal fun WorkbenchSession.clearRetainedMediaPreviews() {
    historicalAttachments.evictAll()
    // 退出账号/释放界面时原图同样不能留在堆里：它比缩略图大一个量级。
    originalImages.evictAll()
    val rows = renderTimeline()
    update { it.copy(timeline=if(rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)) }
}

internal fun WorkbenchSession.invalidateMediaTask(key: HistoricalAttachmentKey) {
    mediaEpochs[key]=Math.addExact(mediaEpochs[key] ?: 0L,1L)
    mediaJobs.remove(key)?.cancel(); downloadJobs.remove(key)?.cancel(); originalJobs.remove(key)?.cancel()
    localArchiveJobs.keys.filter { attachmentCoordinator?.remoteAttachmentId(it) == key.attachmentId }.toList()
        .forEach { localArchiveJobs.remove(it)?.cancel() }
    historicalAttachments.remove(key); mediaPresentation.remove(key)
    // LruCache 的淘汰回调会把字节清零；这里只是提前释放当前打开过的原图。
    originalImages.remove(key)
}

internal fun WorkbenchSession.mediaTaskCurrent(key: HistoricalAttachmentKey,epoch: Long): Boolean {
    val owner=mediaOwners[key]
    val deletedOwner=owner?.let { mediaDeletions[MediaMessageKey(key.scope,key.threadId,it)] } != null
    return !closed && key !in deletedMedia && !deletedOwner && scopeFactory()==key.scope && (mediaEpochs[key] ?: 0L)==epoch
}

internal fun WorkbenchSession.cancelMessageMedia(threadId: String,messageId: String,revision: Long? = null) {
    val messageKey=MediaMessageKey(scopeFactory(),threadId,messageId)
    if (staleDeletion(messageKey, revision)) return
    mediaDeletions[messageKey]=MediaDeletion(revision)
    if (revision != null) mediaContentRevisions[messageKey]=revision
    mediaOwners.filter { it.key.scope==messageKey.scope && it.key.threadId == threadId && it.value == messageId }.keys.toList().forEach { key ->
        deletedMedia.add(key)
        invalidateMediaTask(key)
    }
}

private fun WorkbenchSession.staleDeletion(messageKey: MediaMessageKey, revision: Long?): Boolean {
    val old = mediaDeletions[messageKey]
    if (old != null && (old.revision == null || (revision != null && revision <= old.revision))) return true
    return revision != null && revision < (mediaContentRevisions[messageKey] ?: -1L)
}
