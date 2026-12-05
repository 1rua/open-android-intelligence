package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import java.util.UUID

internal class VoiceAttempt(var conversationId: String? = null, var requestStarted: Boolean = false)
internal data class DraftSubmission(
    val text: String,
    val attachmentIds: List<String>,
    val revision: Long,
    val conversationId: String?,
    val clientMessageId: String = "cm_" + UUID.randomUUID().toString(),
    val isolatedThreadEpoch: Long? = null,
    val voiceAttempt: VoiceAttempt? = null,
    val delivery: MessageDeliveryMode =
        MessageDeliveryMode.NORMAL,
    val optimisticEntry: TimelineEntry? = null,
    val generationBeforeSubmit: GenerationState? = null,
    val expectedGenerationId: String? = null,
)
internal data class FrozenAttachmentSubmission(val submission: DraftSubmission, val attachments: Map<String, AttachmentDraft>)

internal data class NativePendingSubmission(
    val threadId: String,
    val attachmentIds: List<String>,
    val frozen: FrozenAttachmentSubmission? = null,
)

/** 入队回执只记录等待投递，不能覆盖先到的确定结果。 */
internal fun LocalSendAtom?.withQueueAdmission(): LocalSendAtom? = this
    ?.takeUnless { it.submissionState == LocalSubmissionState.ACCEPTED || it.isDeleted || isConfirmedNotDelivered(it) }
    ?.copy(submissionState = LocalSubmissionState.QUEUED, submissionErrorCode = null)

internal fun DraftSubmission.queuedDelivery(threadId: String, attachmentCount: Int) = PendingDelivery(
    clientMessageId = ClientMessageId(clientMessageId), conversationId = ConversationId(threadId),
    text = text, attachmentCount = attachmentCount, state = PendingDeliveryState.QUEUED,
)

/** 附件准备已结束时，用时间线和草稿承载失败，无需保留待出队按钮。 */
internal fun PendingDelivery.isTerminalAttachmentDelivery(): Boolean = state == PendingDeliveryState.FAILED &&
    (generationId != null || (attachmentCount > 0 && errorCode == "REMOTE_SUBMISSION_NOT_SENT"))

internal fun LocalSendAtom.canRecordAttachmentRecoveryError(): Boolean =
    !isDeleted && submissionState != LocalSubmissionState.ACCEPTED && !isConfirmedNotDelivered(this)

internal suspend fun AttachmentDraftCoordinator.retryAttachmentSource(
    threadId: String?, draftId: String, media: HistoricalMediaPort?, atom: LocalSendAtom?,
) {
    if (threadId != null && media != null) {
        if (isConfirmedNotDelivered(atom)) {
            retrySubmittedSource(threadId, draftId, media)
            return
        }
        ensureSubmittedSource(threadId, draftId, media)
    }
    retry(draftId)
}

internal fun DraftSubmission.provisionalAttachments(threadId: String, drafts: Map<String, AttachmentDraft>): NativePendingSubmission =
    NativePendingSubmission(threadId, attachmentIds, FrozenAttachmentSubmission(this, drafts))

internal fun DraftSubmission.restorableAttachments(
    drafts: Map<String, AttachmentDraft>, deleted: Boolean, atom: LocalSendAtom?,
): List<AttachmentDraft> {
    if (voiceAttempt != null || deleted || atom?.isDeleted == true) return emptyList()
    if (atom?.submissionState == LocalSubmissionState.ACCEPTED) return emptyList()
    return attachmentIds.mapNotNull(drafts::get)
}

internal fun WorkbenchUiState.restoreRejectedAttachmentDraft(
    submission: DraftSubmission, restored: List<AttachmentDraft>, draftRevision: Long,
): WorkbenchUiState = copy(
    attachments = attachments.withRestoredAttachments(restored),
    draft = if (draft.isEmpty() && draftRevision == submission.revision) submission.text else draft,
)

internal fun submissionAttachmentIds(waiting: List<List<String>>, provisional: List<List<String>>): Set<String> =
    (waiting.asSequence() + provisional.asSequence()).flatten().toSet()

/** 上传失败的附件仍须提供原有的重试或移除入口。 */
internal fun waitingUploadErrors(
    threadId: String?,
    waiting: List<Pair<String?, Collection<AttachmentDraft>>>,
): Set<String> = waiting.asSequence().filter { it.first == threadId }.flatMap { it.second }
    .filter { it.state in ATTACHMENT_UPLOAD_ERRORS }.map { it.id.value }.toSet()

internal val ATTACHMENT_UPLOAD_ERRORS = setOf(
    AttachmentState.RETRYABLE_FAILURE, AttachmentState.TERMINAL_FAILURE,
    AttachmentState.CANCELLED, AttachmentState.OUTCOME_UNKNOWN,
)

internal fun List<AttachmentDraft>.withoutAttachmentIds(ids: Collection<String>): List<AttachmentDraft> =
    if (ids.isEmpty()) this else filterNot { it.id.value in ids }

internal fun List<AttachmentDraft>.withRestoredAttachments(drafts: Collection<AttachmentDraft>): List<AttachmentDraft> =
    if (drafts.isEmpty()) this else (this + drafts).distinctBy { it.id }

internal fun restoreComposerAttachments(
    saved: SavedComposerDraft?,
    threadId: String?,
    submission: DraftSubmission,
    attachments: Collection<AttachmentDraft>,
): SavedComposerDraft {
    val previous = saved ?: SavedComposerDraft(threadId, "", submission.revision, emptyList())
    val text = if (previous.text.isEmpty() && previous.revision == submission.revision) submission.text else previous.text
    return previous.copy(text = text, attachments = previous.attachments.withRestoredAttachments(attachments))
}

internal fun appendLocal(
    currentTimeline: Loadable<List<TimelineEntry>>,
    entry: TimelineEntry,
): Loadable<List<TimelineEntry>> {
    val current = (currentTimeline as? Loadable.Ready)?.value.orEmpty()
    // 重试复用本地消息身份，先移除同一占位再追加，避免列表键重复。
    return Loadable.Ready(current.filterNot { it.key == entry.key } + entry)
}
/** 完整性元数据只来自已经校验的原草稿，显示用的缩略图不充当文件原件。 */
internal fun verifiedAttachmentPart(remoteId: String, filename: String, mediaType: String, draft: AttachmentDraft?): MessagePart.Attachment {
    val verified = draft?.takeIf { it.state == AttachmentState.VERIFIED }
    val sha256 = verified?.sha256?.removePrefix("sha256:")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
    return MessagePart.Attachment(AttachmentDraftId(remoteId), filename, mediaType,
        verified?.sizeBytes?.takeIf { sha256 != null }, sha256?.let { "sha256:$it" })
}

internal fun MessageDeliveryMode.forGeneration(generation: GenerationState): MessageDeliveryMode =
    if (this == MessageDeliveryMode.QUEUE && generation !in queueableGenerations) MessageDeliveryMode.NORMAL else this

private val queueableGenerations = setOf(GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.CANCEL_REQUESTED)

internal fun List<LocalSendAtom>.matchFailedAttachmentDraft(
    mode: MessageDeliveryMode, text: String, ids: List<String>, coordinator: AttachmentDraftCoordinator?,
): LocalSendAtom? {
    val remoteIds = ids.map { coordinator?.remoteAttachmentId(it) }
    return singleOrNull { it.matchesFailedDraft(mode, text, remoteIds) }
}

private fun LocalSendAtom.matchesFailedDraft(mode: MessageDeliveryMode, text: String, remoteAttachmentIds: List<String?>): Boolean =
    submissionState == LocalSubmissionState.FAILED && matchesRetryMode(mode) && !steeringWasNotForwarded(this) &&
        matchesDraftContent(text, remoteAttachmentIds)

private fun LocalSendAtom.matchesRetryMode(mode: MessageDeliveryMode): Boolean =
    canRetryAttachmentMode(delivery, mode, this)

private fun canRetryAttachmentMode(original: MessageDeliveryMode, mode: MessageDeliveryMode, atom: LocalSendAtom?): Boolean =
    original == mode || (original == MessageDeliveryMode.QUEUE && mode == MessageDeliveryMode.NORMAL && isConfirmedNotDelivered(atom))

/** 仅在原消息确定未派发时允许调整投递方式并保留客户端消息身份。 */
internal fun DraftSubmission.canRetryWith(mode: MessageDeliveryMode, revision: Long, atom: LocalSendAtom?): Boolean {
    if (atom?.isDeleted == true || steeringWasNotForwarded(atom) || !canRetryAttachmentMode(delivery, mode, atom)) return false
    if (atom?.submissionState != LocalSubmissionState.OUTCOME_UNKNOWN) return true
    return delivery == MessageDeliveryMode.NORMAL && this.revision == revision
}

internal fun LocalSendAtom.markAttachmentNotSent(): LocalSendAtom? = takeUnless {
    submissionState == LocalSubmissionState.ACCEPTED || isDeleted
}?.copy(submissionState = LocalSubmissionState.FAILED, submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT")

private fun LocalSendAtom.matchesDraftContent(text: String, remoteAttachmentIds: List<String?>): Boolean =
    parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value } == text &&
        parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value } == remoteAttachmentIds

/** 补充消息发送失败时，旧的 Agent 轮次仍可继续运行。 */
internal fun generationAfterFailedSubmit(current: GenerationState, tracked: GenerationState?, outcomeUnknown: Boolean): GenerationState = when {
    tracked != null && tracked in terminalGenerations -> tracked
    current in terminalGenerations -> current
    tracked == GenerationState.CANCEL_REQUESTED || current == GenerationState.CANCEL_REQUESTED -> GenerationState.CANCEL_REQUESTED
    tracked == GenerationState.RUNNING || current == GenerationState.RUNNING -> GenerationState.RUNNING
    outcomeUnknown -> GenerationState.OUTCOME_UNKNOWN
    else -> GenerationState.IDLE
}

private val terminalGenerations = setOf(GenerationState.COMPLETED, GenerationState.CANCELLED, GenerationState.FAILED)

internal fun steeringWasNotForwarded(atom: LocalSendAtom?): Boolean =
    atom != null && atom.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER &&
        atom.submissionState == LocalSubmissionState.FAILED && atom.submissionErrorCode == "STEER_UNAVAILABLE"

internal fun isConfirmedNotDelivered(atom: LocalSendAtom?): Boolean {
    val code = atom?.submissionErrorCode ?: return false
    return code.startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:") ||
        (atom.submissionState == LocalSubmissionState.FAILED &&
            (code == "REMOTE_SUBMISSION_NOT_SENT" || code == "REMOTE_SUBMISSION_REJECTED"))
}


internal fun generationAfterAcceptedSubmit(current: GenerationState, statuses: List<AgentMessageStatus?>): GenerationState = when {
    current in terminalGenerations -> current
    statuses.isNotEmpty() && statuses.all { it == AgentMessageStatus.COMPLETED } -> GenerationState.COMPLETED
    statuses.any { it == AgentMessageStatus.FAILED } -> GenerationState.FAILED
    statuses.any { it == AgentMessageStatus.DELIVERED } || current == GenerationState.RUNNING -> GenerationState.RUNNING
    else -> GenerationState.QUEUED
}

internal fun DraftSubmission.timelineEntry(
    timestamp: Long,
    drafts: List<AttachmentDraft>,
    previews: Map<String, ByteArray>,
): TimelineEntry = TimelineEntry(
    key = "local_$clientMessageId", sender = "user", text = text, isUser = true, timestamp = timestamp,
    pendingAcceptance = true, batchGroupId = null, clientMessageId = ClientMessageId(clientMessageId), localPlaceholder = true,
    attachments = drafts.map { TimelineAttachment(it.id.value, it.filename, it.mediaType, previewBytes = previews[it.id.value]) },
)

internal fun WorkbenchUiState.withFrozenDraft(entry: TimelineEntry): WorkbenchUiState = copy(
    draft = "", draftEpoch = draftEpoch + 1, composer = ComposerState.WAITING_ATTACHMENTS, notice = null,
    timeline = appendLocal(timeline, entry), pendingBatch = pendingBatch.filterNot { it.key == entry.key } + entry,
    generation = if (generation == GenerationState.RUNNING) generation else GenerationState.QUEUED,
)
