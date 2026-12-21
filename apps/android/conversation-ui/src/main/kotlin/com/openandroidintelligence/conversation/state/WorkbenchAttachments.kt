package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.state.WorkbenchController.AssistantHandoffEditorSnapshot
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun WorkbenchSession.beginAttachmentImport(count: Int = 1) {
    if (count > 0) pendingAttachmentImports.update { it + count }
}

internal fun WorkbenchSession.finishAttachmentImport(count: Int = 1) {
    if (count > 0) pendingAttachmentImports.update { (it - count).coerceAtLeast(0) }
}

internal suspend fun WorkbenchSession.awaitAssistantAttachmentPreparation(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) {
    combine(pendingAttachmentImports, attachmentPreparations) { imports, preparations -> imports + preparations }
        .first { it == 0 }
    isAssistantHandoffReady()
} ?: false

internal fun WorkbenchSession.occupiedAttachmentSlots(): Int = buildSet {
    mutableState.value.attachments.forEach { add(it.id.value) }
    waitingAttachmentSubmissions.values.filter { it.submission.conversationId == activeThreadId }
        .forEach { addAll(it.submission.attachmentIds) }
    inFlightAttachmentSubmissions.values.filter { it.first == activeThreadId }.forEach { addAll(it.second) }
    nativePendingSubmissions.values.filter { it.threadId == activeThreadId }.forEach { addAll(it.attachmentIds) }
}.size

internal fun WorkbenchSession.addAttachment(selection: com.openandroidintelligence.conversation.ports.LocalAttachmentSelection): Boolean {
    if (closed || mutableState.value.managingThreads || mutableState.value.activeThreadArchived) return false
    if (availableAttachmentSlots == 0) {
        update { it.copy(notice = WorkbenchNotices.AttachmentLimit) }
        return false
    }
    val coordinator = attachmentCoordinator ?: run {
        update { it.copy(notice = "ATTACHMENT_UNAVAILABLE:NO_COORDINATOR") }
        return false
    }
    cancelUnfrozenSubmission()
    draftRevision++
    val target = attachmentTargetRevision to threadEpoch
    attachmentPreparations.update { it + 1 }
    workScope.launch {
        try {
            val draft = coordinator.prepare(selection)
            val draftId = draft.id.value
            if (closed || target != (attachmentTargetRevision to threadEpoch)) {
                coordinator.discard(draftId)
                return@launch
            }
            selection.previewBytes?.let { attachmentPreviews[draftId] = it }
            update { state ->
                state.copy(attachments = state.attachments + draft)
            }
            observeAttachment(coordinator,draftId)
        } finally {
            attachmentPreparations.update { it - 1 }
        }
    }
    return true
}

internal suspend fun WorkbenchSession.awaitHandoffAttachments(timeoutMillis: Long): Boolean {
    if (timeoutMillis <= 0L) return false
    return withTimeoutOrNull(timeoutMillis) {
        val settled = combine(mutableState, pendingAttachmentImports) { state, imports -> state to imports }
            .first { (state, imports) ->
                val handoff = state.editableAttachments
                // 导入未结束就不能下结论：列表此刻的空是「还没到」而不是「没有」。
                imports == 0 && (
                    handoff.all { it.state == AttachmentState.VERIFIED } ||
                        handoff.any { it.state in ATTACHMENT_UPLOAD_ERRORS }
                    )
            }
        settled.second == 0 && settled.first.editableAttachments.all { it.state == AttachmentState.VERIFIED }
    } ?: false
}

internal fun WorkbenchSession.adoptAssistantDraft(
    draftText: String,
    attachments: List<com.openandroidintelligence.conversation.model.AttachmentDraft>,
): Int {
    if (closed) return attachments.size
    val verified = attachments.filter { it.state == AttachmentState.VERIFIED }
    val skipped = attachments.size - verified.size
    val kept = verified
        .fold(emptyList<com.openandroidintelligence.conversation.model.AttachmentDraft>()) { accepted, next ->
            // 槽位按主 App 自己的上限收口：多出来的部分同样算「未迁移」，不能静默丢弃。
            if (accepted.size >= MAX_COMPOSER_ATTACHMENTS) accepted else accepted + next
        }
    val coordinator = attachmentCoordinator
    update { state ->
        state.copy(
            draft = draftText.takeIf(String::isNotBlank) ?: state.draft,
            // 助手侧没有附件 = 没有要交接的附件：保留主 App 现有附件列表。
            attachments = if (kept.isEmpty()) state.attachments else kept,
        )
    }
    if (coordinator != null) kept.forEach { observeAttachment(coordinator, it.id.value) }
    return skipped + (verified.size - kept.size)
}

internal fun WorkbenchSession.assistantHandoffEditorSnapshot(threadId: String?): AssistantHandoffEditorSnapshot? {
    if (closed || retiring || threadId in deletedThreads) return null
    if (threadId == activeThreadId) {
        val state = mutableState.value
        return AssistantHandoffEditorSnapshot(draftRevision, state.draft, state.editableAttachments.map { it.id.value })
    }
    val saved = composerDrafts[threadId]
    val checkpoint = deferredThreadCheckpoint?.takeIf { it.threadId == threadId }
    return AssistantHandoffEditorSnapshot(
        saved?.revision ?: checkpoint?.draftRevision ?: 0L,
        saved?.text ?: checkpoint?.draft.orEmpty(),
        (saved?.attachments ?: checkpoint?.attachments.orEmpty()).map { it.id.value },
    )
}

internal fun WorkbenchSession.isAssistantHandoffReady(): Boolean =
    !closed && !retiring && pendingAttachmentImports.value == 0 && attachmentPreparations.value == 0

internal fun WorkbenchSession.assistantDraftForHandoff(): AssistantDraftSnapshot {
    val state = mutableState.value
    return AssistantDraftSnapshot(
        text = state.draft,
        attachments = state.editableAttachments,
    )
}

internal fun WorkbenchSession.observeAttachment(coordinator: com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator,draftId: String) {
    attachmentJobs[draftId]?.cancel()
    attachmentJobs[draftId] = workScope.launch {
        coordinator.observe(draftId).collect { draftState ->
            fun updated(draft: AttachmentDraft) = draft.withUploadState(draftState)
            val changedPlaceholder = updateWaitingAttachment(draftId, ::updated)
            localSendRecovery.updateAttachment(draftId, ::updated)
            // 非活动会话的输入草稿也持有快照，不能在回切时恢复旧上传状态。
            composerDrafts.entries.forEach { entry ->
                val saved = entry.value
                if (saved.attachments.any { it.id.value == draftId }) {
                    entry.setValue(saved.copy(attachments = saved.attachments.map {
                        if (it.id.value == draftId) updated(it) else it
                    }))
                }
            }
            update { state ->
                val next = state.copy(attachments = state.attachments.map { current ->
                    if (current.id.value == draftId) updated(current) else current
                })
                changedPlaceholder?.let { next.withWaitingAttachmentRow(it) { pending, deliveries -> renderTimeline(pending, deliveries) } }
                    ?: next
            }
            submitWhenAttachmentsVerified()
        }
    }
}

private fun WorkbenchSession.updateWaitingAttachment(draftId: String, transform: (AttachmentDraft) -> AttachmentDraft): FrozenAttachmentSubmission? {
    val (clientId, frozen) = waitingAttachmentSubmissions.entries.firstOrNull { draftId in it.value.attachments } ?: return null
    val draft = transform(frozen.attachments.getValue(draftId))
    val changed = frozen.copy(attachments = frozen.attachments + (draftId to draft))
    waitingAttachmentSubmissions[clientId] = changed
    return changed.takeIf { it.submission.conversationId == activeThreadId && it.visibleEntry != frozen.visibleEntry }
}

internal fun WorkbenchSession.removeAttachment(draftId: String) {
    if (mutableState.value.composerAttachments.none { it.id.value == draftId }) return
    val failedUpload = waitingAttachmentSubmissions.values.firstOrNull { draftId in it.submission.attachmentIds }
    if (failedUpload != null) cancelPendingSubmission(failedUpload.submission) else cancelUnfrozenSubmission()
    draftRevision++
    attachmentJobs.remove(draftId)?.cancel()
    attachmentPreviews.remove(draftId)
    attachmentCoordinator?.let { coordinator ->
        workScope.launch {
            timelineLoadResult {
                coordinator.discard(draftId)
            }.onFailure { cause ->
                update { it.copy(notice = "ATTACHMENT_CLEANUP_FAILED:${errorCodeOf(cause)}") }
            }
        }
    }
    update { state ->
        state.copy(attachments = state.attachments.filterNot { it.id.value == draftId })
    }
}
