package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode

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
    attachments: Collection<AttachmentDraft>,
): SavedComposerDraft {
    val previous = saved ?: SavedComposerDraft(threadId, "", 0L, emptyList())
    return previous.copy(attachments = previous.attachments.withRestoredAttachments(attachments))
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

internal fun LocalSendAtom.matchesDraftContent(text: String, remoteAttachmentIds: List<String?>): Boolean =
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
