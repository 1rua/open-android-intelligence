package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ComposerState

/** 切走后首发创建失败而按提交身份保留的未送达原稿，保存原创建号以承接远端预选。 */
internal data class FailedDraftCreation(
    val submission: DraftSubmission,
    val attachments: List<AttachmentDraft>,
    val errorCode: String,
    val creationClientId: String? = null,
)

internal fun WorkbenchSession.savedFailedDraftCreations(): List<SavedFailedDraftCreation> =
    failedDraftCreations.values.mapNotNull { failed ->
        failed.submission.toSavedSubmission()?.let { saved ->
            SavedFailedDraftCreation(
                submission = saved.copy(conversationId = null),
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
        conversationId = null,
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
        )
    }
}

/** 仅当停留在空的新建页时取回指定原稿至输入框，绝不覆盖任何已有草稿或附件。 */
internal fun WorkbenchSession.restoreFailedDraftCreation(clientId: String): Boolean {
    if (closed || activeThreadId != null) return false
    val current = mutableState.value
    if (current.draft.isNotEmpty() || current.editableAttachments.isNotEmpty()) return false
    val failed = failedDraftCreations.remove(clientId) ?: return false
    draftRevision++
    val restoredSubmission = failed.submission.copy(
        revision = draftRevision,
        conversationId = null,
        draftSourceEpoch = threadEpoch,
        creationClientId = null,
    )
    failedSubmission = restoredSubmission
    update { state ->
        state.copy(
            draft = restoredSubmission.text,
            attachments = state.attachments.withRestoredAttachments(failed.attachments),
            draftTargetFolderId = restoredSubmission.draftTargetFolderId ?: state.draftTargetFolderId,
            composer = ComposerState.EDITING,
            notice = null,
        )
    }
    attachmentCoordinator?.let { coordinator ->
        failed.attachments.forEach { observeAttachment(coordinator, it.id.value) }
    }
    return true
}

/** 按原提交身份、原创建号与目标文件夹独立重试失败的首发原稿，绝不干扰当前新草稿预选与锁。 */
internal fun WorkbenchSession.retryFailedDraftCreation(clientId: String) {
    if (!canRetryFailedDraftCreation()) return
    val failed = failedDraftCreations.remove(clientId) ?: return
    val submission = failed.submission.copy(
        conversationId = null,
        draftSourceEpoch = -1L,
        creationClientId = failed.creationClientId,
    )
    dispatchRetriedFailedDraft(submission, failed.attachments.associateBy { it.id.value })
    persistCheckpoint()
}

private fun WorkbenchSession.canRetryFailedDraftCreation(): Boolean =
    !closed && allowSending && remoteSendSupported && remoteConversationOnline &&
        mutableState.value.historyHydrated && !creationBlocksActiveThread()

private fun WorkbenchSession.dispatchRetriedFailedDraft(
    submission: DraftSubmission,
    draftMap: Map<String, AttachmentDraft>,
) {
    if (draftMap.isEmpty() || draftMap.values.all { it.state == AttachmentState.VERIFIED }) {
        submitVerifiedSubmission(submission, draftMap)
        return
    }
    waitingAttachmentSubmissions[submission.clientMessageId] = FrozenAttachmentSubmission(submission, draftMap)
    attachmentCoordinator?.let { coordinator -> draftMap.keys.forEach { observeAttachment(coordinator, it) } }
    submitWhenAttachmentsVerified()
}
