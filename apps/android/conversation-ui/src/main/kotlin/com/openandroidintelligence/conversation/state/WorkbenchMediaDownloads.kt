package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDownloadState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.OriginalImageState
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.workbench.readOriginalBytes
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun WorkbenchSession.downloadAttachment(attachmentId: String) {
    val threadId = activeThreadId ?: return
    val port = downloads ?: run { update { it.copy(notice="DOWNLOAD_UNAVAILABLE") }; return }
    val key = historicalAttachmentKey(threadId,attachmentId)
    if (closed || key in deletedMedia || downloadJobs[key]?.isActive == true) return
    val epoch=mediaEpochs[key] ?: 0L
    downloadJobs[key] = workScope.launch {
        publishDownload(key, AttachmentDownloadState.DOWNLOADING)
        timelineLoadResult {
            prepareDownload(threadId, attachmentId)
            val result = port.download(threadId,attachmentId)
            if (!mediaTaskCurrent(key,epoch)) return@launch
            publishDownload(key, AttachmentDownloadState.SAVED)
            update { it.copy(notice = WorkbenchNotices.download(result)) }
        }.onFailure { failure ->
            if (mediaTaskCurrent(key, epoch)) publishDownload(key, AttachmentDownloadState.FAILED, errorCodeOf(failure))
        }
    }
}

private fun WorkbenchSession.publishDownload(key: HistoricalAttachmentKey, state: AttachmentDownloadState, error: String? = null) {
    mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(downloadState = state, downloadError = error)
    repaintMedia(key.threadId)
}

private suspend fun WorkbenchSession.prepareDownload(threadId: String, attachmentId: String) {
    attachmentCoordinator?.restoredDrafts()?.firstOrNull {
        attachmentCoordinator.remoteAttachmentId(it.id.value) == attachmentId
    }?.let { draft ->
        val atoms=loadSendAtomsOnIo(threadId)
        val accepted=atoms.any { atom -> atom.submissionState == LocalSubmissionState.ACCEPTED &&
            atom.parts.any { part -> part is com.openandroidintelligence.conversation.model.MessagePart.Attachment && part.draftId.value == attachmentId } }
        if (accepted) releaseSubmittedAttachment(threadId,draft.id.value)
        else attachmentCoordinator.archiveSubmitted(threadId,draft.id.value,media ?: error("LOCAL_MEDIA_UNAVAILABLE"))
    }
}

internal fun WorkbenchSession.requestOriginalImage(attachmentId: String) {
    val threadId = activeThreadId ?: return
    if (closed) return
    val key = historicalAttachmentKey(threadId, attachmentId)
    // 已缓存的原图直接复用：重复打开预览不该再读一遍磁盘。
    if (key in deletedMedia || originalImages[key] != null || originalJobs[key]?.isActive == true) return
    val port = media
    val epoch = mediaEpochs[key] ?: 0L
    if (port == null) {
        originalJobs.remove(key)?.cancel()
        publishOriginalState(key, OriginalImageState.FAILED, "LOCAL_MEDIA_UNAVAILABLE")
        return
    }
    publishOriginalState(key, OriginalImageState.LOADING)
    val job = workScope.launch { fetchOriginal(key, epoch, port) }
    originalJobs[key] = job
    // 完成后从在途表里移除，避免一张张原图把任务表涨成泄漏；
    // 只移除自己，迟到的回调不能删掉后来者。
    job.invokeOnCompletion { if (originalJobs[key] === job) originalJobs.remove(key) }
}

private suspend fun WorkbenchSession.fetchOriginal(key: HistoricalAttachmentKey, epoch: Long, port: HistoricalMediaPort) {
    val threadId = key.threadId
    val attachmentId = key.attachmentId
    val portEpoch = timelineLoadResult { port.originalEpoch(threadId, attachmentId) }.getOrNull()
    timelineLoadResult {
        val compressed = readCompressedImage(key, port)
        if (mediaTaskCurrent(key, epoch)) commitOriginal(key, port, portEpoch, compressed)
    }.onFailure { failure ->
        if (mediaTaskCurrent(key, epoch)) publishOriginalState(key, OriginalImageState.FAILED, errorCodeOf(failure))
    }
}

private fun WorkbenchSession.publishOriginalState(key: HistoricalAttachmentKey, state: OriginalImageState, error: String? = null) {
    mediaPresentation[key] = (mediaPresentation[key] ?: MediaPresentation()).copy(originalState = state, originalError = error)
    repaintMedia(key.threadId)
}

private suspend fun WorkbenchSession.readCompressedImage(key: HistoricalAttachmentKey, port: HistoricalMediaPort): ByteArray {
    val threadId = key.threadId
    val attachmentId = key.attachmentId
    val raw = withContext(mediaDispatcher) {
        // 先确保原件在本地，再打开它；顺序与下载链路一致。
        port.ensureLocal(threadId, attachmentId)
        port.openOriginal(threadId, attachmentId).use { input -> readOriginalBytes(input) }
    }
    return try {
        withContext(mediaDispatcher) { originalImageCompressor(raw) }
            ?: error("ORIGINAL_DECODE_FAILED")
    } finally {
        // 原图字节可能带 EXIF/GPS；压缩成展示图之后立即清零，不在堆里留原件。
        raw.fill(0)
    }
}

private suspend fun WorkbenchSession.commitOriginal(
    key: HistoricalAttachmentKey, port: HistoricalMediaPort, portEpoch: String?, compressed: ByteArray,
) {
    val commit = {
        originalImages.put(key, compressed)
        publishOriginalState(key, OriginalImageState.READY)
    }
    if (portEpoch == null) commit()
    else timelineLoadResult {
        port.withOriginalEpoch(key.threadId, key.attachmentId, portEpoch) { commit() }
    }.onFailure { cause -> throw IllegalStateException("ORIGINAL_EPOCH_CHANGED", cause) }
}
