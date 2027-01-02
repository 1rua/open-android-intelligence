package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ComposerState
import kotlinx.coroutines.Job

/** 切走后首发创建失败而按提交身份保留的未送达原稿，保存原创建号以承接远端预选。 */
internal data class FailedDraftCreation(
    val submission: DraftSubmission,
    val attachments: List<AttachmentDraft>,
    val errorCode: String,
    val creationClientId: String? = null,
    val retrying: Boolean = false,
)

internal fun WorkbenchSession.savedFailedDraftCreations(): List<SavedFailedDraftCreation> =
    failedDraftCreations.values.mapNotNull { failed ->
        failed.submission.toSavedSubmission()?.let { saved ->
            SavedFailedDraftCreation(
                submission = saved.copy(creationClientId = failed.creationClientId),
                attachments = failed.attachments,
                errorCode = failed.errorCode,
                targetFolderId = failed.submission.draftTargetFolderId,
                creationClientId = failed.creationClientId,
            )
        }
    }

internal fun SavedFailedDraftCreation.toFailedDraftCreation(
    restoredDrafts: Map<AttachmentDraftId, AttachmentDraft>,
): FailedDraftCreation = FailedDraftCreation(
    submission = submission.toDraftSubmission().copy(
        draftTargetFolderId = targetFolderId,
        creationClientId = creationClientId,
    ),
    attachments = attachments.map { restoredDrafts[it.id] ?: it },
    errorCode = errorCode,
    creationClientId = creationClientId,
)

/** 在不污染当前页面的前提下，按提交身份保存未送达的首发原稿。 */
internal fun WorkbenchSession.saveFailedDraftCreation(
    submission: DraftSubmission,
    drafts: Map<String, AttachmentDraft>,
    cause: Throwable,
    creationClientId: String? = null,
) {
    val restored = failedDraftAttachments(null, submission, drafts)
    val preservedCreationId = creationClientId ?: submission.creationClientId
    failedDraftCreations[submission.clientMessageId] = FailedDraftCreation(
        submission = submission.copy(conversationId = null, creationClientId = preservedCreationId),
        attachments = restored,
        errorCode = errorCodeOf(cause),
        creationClientId = preservedCreationId,
    )
}

/** 切离仍在建会话的空白草稿前先固化未落盘的原稿，标记 retrying=true 防止误重试并在落盘后移除。 */
internal fun WorkbenchSession.preserveInFlightDraftCreation(previousJob: Job?) {
    if (previousJob == null || activeThreadId != null) return
    val candidate = inFlightDraftCandidate() ?: return
    val existing = failedDraftCreations[candidate.clientMessageId]
    val preservedCreationId = candidate.creationClientId ?: bootstrapAttemptRef?.attempt?.clientId ?: existing?.creationClientId
    val drafts = mutableState.value.attachments.associateBy { it.id.value }
    failedDraftCreations[candidate.clientMessageId] = existing?.copy(retrying = true, creationClientId = preservedCreationId)
        ?: FailedDraftCreation(
            submission = candidate.copy(conversationId = null, creationClientId = preservedCreationId),
            attachments = failedDraftAttachments(null, candidate, drafts),
            errorCode = "CONVERSATION_CREATING",
            creationClientId = preservedCreationId,
            retrying = true,
        )
}

private fun WorkbenchSession.inFlightDraftCandidate(): DraftSubmission? {
    val active = failedSubmission?.takeIf { it.isUnboundActiveDraft(threadEpoch) }
        ?: pendingSubmission?.takeIf { it.optimisticEntry != null && it.isUnboundActiveDraft(threadEpoch) }
    return active?.takeUnless { it.clientMessageId in waitingAttachmentSubmissions }
}

private fun DraftSubmission.isUnboundActiveDraft(threadEpoch: Long): Boolean =
    conversationId == null && recoveryTarget == null && ownsActiveContext(null, threadEpoch)

/** 按 `clientMessageId` 索引的待校验提交集合查询辅助，避免多份新建页 `conversationId == null` 互覆。 */
internal fun WorkbenchSession.recoveredSubmissionsFor(threadId: String?): List<DraftSubmission> =
    recoveredAttachmentSubmissions.values.filter { it.conversationId == threadId }

internal fun WorkbenchSession.recoveredSubmissionFor(threadId: String?): DraftSubmission? =
    recoveredAttachmentSubmissions.values.lastOrNull { it.conversationId == threadId }

/** 只记录当前空白页未绑定会话的失败原文，后续另写的文字不能继承创建号。 */
internal fun SavedComposerDraft.withFailedText(submission: DraftSubmission?, epoch: Long): SavedComposerDraft {
    val original = submission?.takeIf { it.isUnboundActiveDraft(epoch) }?.toSavedSubmission()
    return if (original != null && ownsText(original)) copy(failedText = original) else this
}

private fun SavedComposerDraft.ownsText(original: SavedSubmission) =
    threadId == null && original.conversationId == null && !original.creationClientId.isNullOrBlank() &&
        attachments.isEmpty() && original.attachmentIds.isEmpty() &&
        text.isNotBlank() && text == original.text && revision == original.revision

/** 只承接原输入框快照或确实回填的失败图片，待校验的其他提交仍按各自消息号恢复。 */
internal fun WorkbenchSession.recoveredComposerSubmission(attachments: List<AttachmentDraft>): DraftSubmission? {
    if (attachments.isEmpty()) {
        val draft = composerDrafts[null] ?: return null
        return draft.failedText?.takeIf(draft::ownsText)?.toDraftSubmission()?.copy(draftSourceEpoch = threadEpoch)
    }
    val ids = attachments.map { it.id.value }
    return recoveredSubmissionsFor(null).singleOrNull { it.attachmentIds == ids }
        ?.copy(draftSourceEpoch = threadEpoch)
}

internal fun WorkbenchSession.hasRecoveredSubmission(threadId: String?): Boolean =
    recoveredAttachmentSubmissions.values.any { it.conversationId == threadId }

internal fun WorkbenchSession.removeRecoveredSubmissionsFor(threadId: String) {
    recoveredAttachmentSubmissions.entries.removeAll { it.value.conversationId == threadId }
    if (threadId in deletedThreads) failedDraftCreations.entries.removeAll { it.value.submission.conversationId == threadId }
}

internal fun WorkbenchSession.rememberRecoveredSubmission(submission: DraftSubmission) {
    recoveredAttachmentSubmissions[submission.clientMessageId] = submission
}

/** 仅在空白草稿页/新建页发布可恢复的首发原稿摘要，避免打扰已有会话编辑。 */
internal fun WorkbenchSession.failedDraftCreationSummaries(activeThreadId: String?): List<FailedDraftCreationSummary> {
    if (activeThreadId != null || failedDraftCreations.isEmpty()) return emptyList()
    return failedDraftCreations.values.map { failed ->
        FailedDraftCreationSummary(
            clientMessageId = failed.submission.clientMessageId,
            text = failed.submission.text,
            attachmentCount = failed.attachments.size,
            errorCode = failed.errorCode,
            targetFolderId = failed.submission.draftTargetFolderId,
            retrying = failed.retrying,
            restoreOnly = catalogRepository.handlesCommand(failed.submission.text),
        )
    }
}

/** 判断当前空白草稿页是否有进行中的建会话、待提交或待上传任务，防止取回旧稿串入其会话。 */
internal fun WorkbenchSession.isActiveDraftCreationBusy(threadId: String?): Boolean {
    if (threadId != null) return false
    return creationBlocksActiveThread() ||
        (bootstrapJob?.isActive == true && bootstrapJobEpoch == threadEpoch) ||
        pendingSubmission?.ownsActiveContext(null, threadEpoch) == true ||
        waitingAttachmentSubmissions.values.any { it.submission.ownsActiveContext(null, threadEpoch) }
}

/** 仅当停留在空且空闲的新建页时取回指定原稿至输入框，绝不覆盖草稿或串入在建会话。 */
internal fun WorkbenchSession.restoreFailedDraftCreation(clientId: String): Boolean {
    if (!canRestoreFailedDraftCreation(clientId)) return false
    val failed = failedDraftCreations[clientId] ?: return false
    // 已经拿到会话编号的失败稿只能回到原会话，保留该会话后来另写的内容。
    failed.submission.conversationId?.let { target ->
        if (target in deletedThreads || hasSavedDraft(target)) return false
        openThread(target)
    }
    failedDraftCreations.remove(clientId)
    draftRevision++
    val restoredSubmission = failed.submission.copy(
        revision = draftRevision,
        draftSourceEpoch = threadEpoch,
        creationClientId = failed.creationClientId,
    )
    failedSubmission = restoredSubmission
    update { state ->
        state.copy(
            draft = restoredSubmission.text,
            attachments = state.attachments.withRestoredAttachments(failed.attachments),
            draftTargetFolderId = if (activeThreadId == null) restoredSubmission.draftTargetFolderId ?: state.draftTargetFolderId else null,
            composer = ComposerState.EDITING,
            notice = null,
        )
    }
    attachmentCoordinator?.let { coordinator ->
        failed.attachments.forEach { observeAttachment(coordinator, it.id.value) }
    }
    return true
}

private fun WorkbenchSession.hasSavedDraft(target: String): Boolean {
    val deferred = deferredThreadCheckpoint?.takeIf { it.threadId == target }
    val saved = composerDrafts[target]
    return !deferred?.draft.isNullOrEmpty() || !deferred?.attachments.isNullOrEmpty() ||
        !saved?.text.isNullOrEmpty() || !saved?.attachments.isNullOrEmpty()
}

private fun WorkbenchSession.canRestoreFailedDraftCreation(clientId: String): Boolean {
    if (closed || activeThreadId != null) return false
    val current = mutableState.value
    val isEmptyDraft = current.draft.isEmpty() && current.editableAttachments.isEmpty() && !current.managingThreads
    val isIdleDraft = current.composer == ComposerState.EDITING && !isActiveDraftCreationBusy(activeThreadId)
    return isEmptyDraft && isIdleDraft && failedDraftCreations[clientId]?.retrying != true
}

/** 按原提交身份、原创建号与目标文件夹独立重试失败原稿；落盘前保留记录防止重启丢稿。 */
internal fun WorkbenchSession.retryFailedDraftCreation(clientId: String) {
    if (!canRetryFailedDraftCreation()) return
    val failed = failedDraftCreations[clientId] ?: return
    if (failed.retrying || failed.submission.conversationId in deletedThreads) return
    // 命令原稿只能取回输入框，禁止由普通消息的重发通路派发。
    if (catalogRepository.handlesCommand(failed.submission.text)) return
    val creationId = failed.creationClientId ?: newCreationClientId()
    failedDraftCreations[clientId] = failed.copy(retrying = true, creationClientId = creationId)
    val submission = failed.submission.copy(
        draftSourceEpoch = -1L,
        creationClientId = creationId,
    )
    update { it }
    dispatchRetriedFailedDraft(submission, failed.attachments.associateBy { it.id.value })
}

/** 新会话下的正式发送记录已持久落盘或已确认删除后，才移除对应的失败首发恢复记录。 */
internal fun WorkbenchSession.confirmFailedDraftCreationPersisted(clientId: String) {
    if (failedDraftCreations.remove(clientId) != null) update { it }
}

/** 重试失败时解除重试中状态、保留原稿与原创建号并刷新错误码。 */
internal fun WorkbenchSession.handleRetriedFailedDraftFailure(clientId: String, cause: Throwable) {
    val existing = failedDraftCreations[clientId] ?: return
    failedDraftCreations[clientId] = existing.copy(retrying = false, errorCode = errorCodeOf(cause))
    update { it }
}

/** 取消或提前退出派发时解除重试中标记，避免条目永久锁定。 */
internal fun WorkbenchSession.clearFailedDraftCreationRetrying(clientId: String) {
    val existing = failedDraftCreations[clientId] ?: return
    if (!existing.retrying) return
    failedDraftCreations[clientId] = existing.copy(retrying = false)
    update { it }
}

private fun WorkbenchSession.canRetryFailedDraftCreation(): Boolean =
    !closed && allowSending && remoteSendSupported && remoteConversationOnline &&
        mutableState.value.historyHydrated && !creationBlocksActiveThread()

private fun WorkbenchSession.dispatchRetriedFailedDraft(
    submission: DraftSubmission,
    draftMap: Map<String, AttachmentDraft>,
) {
    if (draftMap.isEmpty() || draftMap.values.all { it.state == AttachmentState.VERIFIED }) {
        if (submitVerifiedSubmission(submission, draftMap) == null) {
            clearFailedDraftCreationRetrying(submission.clientMessageId)
        }
        return
    }
    waitingAttachmentSubmissions[submission.clientMessageId] = FrozenAttachmentSubmission(submission, draftMap)
    attachmentCoordinator?.let { coordinator -> draftMap.keys.forEach { observeAttachment(coordinator, it) } }
    submitWhenAttachmentsVerified()
}
