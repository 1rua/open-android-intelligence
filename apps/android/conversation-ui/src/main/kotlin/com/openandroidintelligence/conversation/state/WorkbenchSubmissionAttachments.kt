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
import com.openandroidintelligence.conversation.ports.AttachmentDraftState
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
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
    val recoveryTarget: RecoverySendTarget? = null,
    /** 点击发送时固化的空白草稿代次；切走后绝不能搭便车复用其他草稿的创建任务。 */
    val draftSourceEpoch: Long? = null,
    /** 点击发送时固化的目标文件夹，避免晚到附件借用后续草稿的预选目录。 */
    val draftTargetFolderId: String? = null,
    /** 离页失败原稿重试时携带的原创建请求号，用于恢复远端持久化预选。 */
    val creationClientId: String? = null,
    /** 点击发送时固化的句中点选命令/技能快照，防止后续编辑或合批丢失命令身份。 */
    val selectedCommand: SelectedDraftCommand? = null,
    /** 正文卡片的回答是独立的普通消息，不能解析成命令或与输入栏草稿合并。 */
    val replyQuestion: Boolean = false,
)

/** 判断该提交是否仍归属于当前页面上下文，防止两份空白草稿互串状态。 */
internal fun DraftSubmission.ownsActiveContext(activeThreadId: String?, threadEpoch: Long): Boolean =
    if (conversationId != null) activeThreadId == conversationId
    else activeThreadId == null && (draftSourceEpoch == null || draftSourceEpoch == threadEpoch)

/** 仅允许当前空白草稿页（或仍在原空白页的语音首发）发起并认领共享的 `bootstrapJob`。 */
internal fun DraftSubmission.usesCurrentDraftCreation(activeThreadId: String?, threadEpoch: Long): Boolean =
    conversationId == null && activeThreadId == null && (
        (isolatedThreadEpoch == null && draftSourceEpoch == threadEpoch) ||
            (voiceAttempt != null && isolatedThreadEpoch == threadEpoch)
        )
internal data class FrozenAttachmentSubmission(val submission: DraftSubmission, val attachments: Map<String, AttachmentDraft>) {
    /** 附件回到输入栏供重试或移除时，撤下整条本地占位。 */
    val visibleEntry: TimelineEntry?
        get() = submission.optimisticEntry.takeUnless { attachments.values.any { it.state in ATTACHMENT_UPLOAD_ERRORS } }
}

internal data class NativePendingSubmission(
    val threadId: String,
    val attachmentIds: List<String>,
    val frozen: FrozenAttachmentSubmission? = null,
)

/** 无错误码的未知状态是派发前的持久围栏，仍可接收入队结果。 */
internal fun LocalSendAtom?.canApplyQueueAdmission(): Boolean {
    if (this == null || isDeleted) return false
    return when (submissionState) {
        LocalSubmissionState.PREPARED, LocalSubmissionState.QUEUED -> true
        LocalSubmissionState.OUTCOME_UNKNOWN -> submissionErrorCode == null
        LocalSubmissionState.ACCEPTED, LocalSubmissionState.FAILED -> false
    }
}

internal fun LocalSendAtom?.withQueueAdmission(): LocalSendAtom? = this
    ?.takeIf { it.canApplyQueueAdmission() }
    ?.copy(submissionState = LocalSubmissionState.QUEUED, submissionErrorCode = null)

internal fun DraftSubmission.queuedDelivery(threadId: String, attachmentCount: Int) = PendingDelivery(
    clientMessageId = ClientMessageId(clientMessageId), conversationId = ConversationId(threadId),
    text = text, attachmentCount = attachmentCount, state = PendingDeliveryState.QUEUED,
)

internal inline fun WorkbenchUiState.withQueueReceipt(
    queued: PendingDelivery, admitted: Boolean, atom: LocalSendAtom?, ownsComposer: Boolean,
    render: (List<TimelineEntry>, List<PendingDelivery>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val withoutClient = pendingDeliveries.withoutClient(queued.clientMessageId)
    val deliveries = when {
        admitted -> withoutClient + queued
        atom?.submissionState == LocalSubmissionState.ACCEPTED || atom?.isDeleted == true || isConfirmedNotDelivered(atom) -> withoutClient
        else -> pendingDeliveries
    }
    val pending = pendingBatch.filterNot { it.clientMessageId == queued.clientMessageId }
    return copy(
        composer = if (composer == ComposerState.SUBMITTING && ownsComposer) ComposerState.EDITING else composer,
        timeline = if (timeline.isTimelinePublished()) Loadable.Ready(render(pending, deliveries)) else timeline,
        pendingBatch = pending,
        pendingDeliveries = deliveries,
        notice = if (admitted) null else notice,
    )
}

internal fun List<PendingDelivery>.withoutClient(clientId: ClientMessageId?): List<PendingDelivery> =
    if (clientId == null) this else filterNot { it.clientMessageId == clientId }

/** 确定未送达的原件归可恢复草稿，保留时间线上的失败事实和持久附件记录。 */
internal fun TimelineMessage.withoutReturnedAttachments(atom: LocalSendAtom?): TimelineMessage =
    if (localPlaceholder && isConfirmedNotDelivered(atom)) copy(parts = parts.filterNot { it is MessagePart.Attachment })
    else this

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

internal class LocalArchiveFailure(cause: Throwable) : Exception("LOCAL_SAVE_FAILED:${errorCodeOf(cause)}", cause)

/** 沿用原消息的附件顺序，并在新引用写回前核对原件完整性。 */
internal suspend fun AttachmentDraftCoordinator.recoverSubmittedParts(
    threadId: String, oldParts: List<MessagePart.Attachment>, frozenIds: List<String>, media: HistoricalMediaPort,
): List<Pair<String, MessagePart.Attachment>> = oldParts.mapIndexed { index, part ->
    val localId = frozenIds.getOrNull(index) ?: restoredDrafts().firstOrNull {
        remoteAttachmentId(it.id.value) == part.draftId.value
    }?.id?.value ?: media.submittedDraftIds(threadId, part.draftId.value).firstOrNull()
        ?: throw LocalArchiveFailure(IllegalStateException("ATTACHMENT_RECOVERY_UNAVAILABLE"))
    val draft = retrySubmittedSource(threadId, localId, media)
    val hash = draft.sha256.removePrefix("sha256:")
    check(part.sizeBytes?.let { it == draft.sizeBytes } != false && part.sha256?.removePrefix("sha256:")?.let { it == hash } != false) {
        "ATTACHMENT_SNAPSHOT_CHANGED"
    }
    val remoteId = remoteAttachmentId(localId) ?: error("ATTACHMENT_NOT_VERIFIED")
    localId to verifiedAttachmentPart(remoteId, part.filename, part.mediaType, draft)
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
    submission: DraftSubmission, restored: List<AttachmentDraft>, draftRevision: Long, restoreText: Boolean,
): WorkbenchUiState = copy(
    attachments = attachments.withRestoredAttachments(restored),
    draft = if (restoreText && draft.isEmpty() && draftRevision == submission.revision) submission.text else draft,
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

internal fun AttachmentDraft.withUploadState(update: AttachmentDraftState): AttachmentDraft = copy(
    state = update.state, progress = update.progress,
    transferredBytes = update.transferredBytes, totalBytes = update.totalBytes, errorMessage = update.errorMessage,
)

/** 同一次状态发布切换失败附件的输入栏与时间线位置。 */
internal inline fun WorkbenchUiState.withWaitingAttachmentRow(
    frozen: FrozenAttachmentSubmission, render: (List<TimelineEntry>, List<PendingDelivery>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val key = frozen.submission.optimisticEntry?.key ?: return this
    val pending = pendingBatch.filterNot { it.key == key } + listOfNotNull(frozen.visibleEntry)
    return copy(pendingBatch = pending, timeline = if (timeline.isTimelinePublished())
        Loadable.Ready(render(pending, pendingDeliveries)) else timeline)
}

internal fun List<AttachmentDraft>.withoutAttachmentIds(ids: Collection<String>): List<AttachmentDraft> =
    if (ids.isEmpty()) this else filterNot { it.id.value in ids }

internal fun List<AttachmentDraft>.withRestoredAttachments(drafts: Collection<AttachmentDraft>): List<AttachmentDraft> =
    if (drafts.isEmpty()) this else (this + drafts).distinctBy { it.id }

internal fun restoreComposerAttachments(
    saved: SavedComposerDraft?,
    threadId: String?,
    submission: DraftSubmission,
    attachments: Collection<AttachmentDraft>,
    restoreText: Boolean,
): SavedComposerDraft {
    val previous = saved ?: SavedComposerDraft(threadId, "", submission.revision, emptyList())
    val text = if (restoreText) submission.text else previous.text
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

/** 多条未发送消息可引用同一上传，这里只恢复原上传，重发时仍按正文和附件认领原消息。 */
internal fun List<LocalSendAtom>.matchUnsentAttachment(reference: String): LocalSendAtom? = asSequence()
    .filter { isConfirmedNotDelivered(it) }
    .filter { atom -> atom.parts.any { it is MessagePart.Attachment && it.draftId.value == reference } }
    .maxByOrNull { it.timestamp }

private fun LocalSendAtom.matchesFailedDraft(mode: MessageDeliveryMode, text: String, remoteAttachmentIds: List<String?>): Boolean =
    (submissionState == LocalSubmissionState.FAILED || isConfirmedNotDelivered(this)) &&
        matchesRetryMode(mode) && !steeringWasNotForwarded(this) &&
        matchesDraftContent(text, remoteAttachmentIds)

private fun LocalSendAtom.matchesRetryMode(mode: MessageDeliveryMode): Boolean =
    canRetryAttachmentMode(delivery, mode, this)

private fun canRetryAttachmentMode(original: MessageDeliveryMode, mode: MessageDeliveryMode, atom: LocalSendAtom?): Boolean =
    original == mode || (original == MessageDeliveryMode.QUEUE && mode == MessageDeliveryMode.NORMAL && isConfirmedNotDelivered(atom))

/** 仅在原消息确定未派发时允许调整投递方式并保留客户端消息身份。 */
internal fun DraftSubmission.canRetryWith(mode: MessageDeliveryMode, revision: Long, atom: LocalSendAtom?): Boolean {
    if (atom?.isDeleted == true || steeringWasNotForwarded(atom) || !canRetryAttachmentMode(delivery, mode, atom)) return false
    if (atom?.submissionState != LocalSubmissionState.OUTCOME_UNKNOWN || isConfirmedNotDelivered(atom)) return true
    return delivery == MessageDeliveryMode.NORMAL && this.revision == revision
}

internal fun LocalSendAtom.markAttachmentNotSent(): LocalSendAtom? = takeUnless {
    submissionState == LocalSubmissionState.ACCEPTED || isDeleted
}?.copy(
    submissionState = LocalSubmissionState.FAILED,
    submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT",
    confirmedNotDelivered = true,
)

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

/** 分离未派发事实与具体校验/传输原因码，避免非白名单 NOT_SENT 异常被降级为未知结果。 */
internal data class ResolvedSubmissionFailure(
    val code: String,
    val unknown: Boolean,
    val confirmedNotDelivered: Boolean,
)

// 建会话前的本地失败也可恢复。已经到达 Agent 的失败正文留在真实会话记录中。
internal fun ResolvedSubmissionFailure.canRestoreDraft(target: String?): Boolean =
    !unknown && (target == null || confirmedNotDelivered || canReturnRejectedText(code))

// 明确拒收时归还原文。旧通道的拒收不证明附件从未上传，重试仍要查询原请求。
internal fun canReturnRejectedText(code: String?): Boolean =
    code != null && (code == "SEND_REJECTED" || isConfirmedDeliveryFailureCode(code))

/** 同页与切页后的迟到回执都只在明确退稿时归还原文，未决请求仅归还附件供核对。 */
internal fun LocalSendAtom?.canReturnFailedText(): Boolean =
    this != null && submissionState == LocalSubmissionState.FAILED &&
        (confirmedNotDelivered || canReturnRejectedText(submissionErrorCode))

internal fun failureNotice(
    failure: com.openandroidintelligence.conversation.model.ConversationFailure?, resolved: ResolvedSubmissionFailure,
): String? = if (failure == null) {
    "${if (resolved.unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:${resolved.code}"
} else null

internal fun isConfirmedUnsentFailure(cause: Throwable, code: String): Boolean =
    (cause as? com.openandroidintelligence.conversation.model.ConfirmedUnsentFailure)?.confirmedNotDelivered == true ||
        isConfirmedUnsentCode(code)

/** 原请求已有未知结果，或本次派发后另收到了未知回执。单独写盘的派发标记不算回执。 */
internal fun LocalSendAtom?.hasUnconfirmedOutcome(atDispatch: Boolean = false): Boolean =
    this != null && submissionState == LocalSubmissionState.OUTCOME_UNKNOWN && !isConfirmedNotDelivered(this) &&
        (!atDispatch || submissionErrorCode != null)

internal fun resolveSubmissionFailure(
    cause: Throwable,
    priorAtom: LocalSendAtom?,
    recoveringAttachments: Boolean,
    alreadyUnknown: Boolean,
    failure: com.openandroidintelligence.conversation.model.ConversationFailure? = null,
): ResolvedSubmissionFailure {
    val code = errorCodeOf(cause)
    // 附件恢复阶段遭遇 IO 错误时，若重试前已确认未送达，必须保留原失败态、原原因码与未派发事实。
    if (recoveringAttachments && isConfirmedNotDelivered(priorAtom)) {
        return ResolvedSubmissionFailure(priorAtom?.submissionErrorCode ?: code, unknown = false, confirmedNotDelivered = true)
    }
    // 本次重试未发出，不代表上一次也未送达。错误码只解释本次失败，不能成为下一次免查凭据。
    if (alreadyUnknown) return ResolvedSubmissionFailure(unknownRetryCode(code), unknown = true, confirmedNotDelivered = false)
    // 原件归档失败中止于提交前，不能把原稿当成已经在网络中传输。
    val confirmedUnsent = isConfirmedUnsentFailure(cause, code) || cause is LocalArchiveFailure && !recoveringAttachments
    val unknown = failure == null && !confirmedUnsent &&
        !isConfirmedDeliveryFailureCode(code) && cause is java.io.IOException
    return ResolvedSubmissionFailure(code = code, unknown = unknown, confirmedNotDelivered = confirmedUnsent)
}

// 旧记录中的上传错误前缀单独证明正文尚未投递。核对旧请求时新发生的上传错误不能冒充这一凭据。
private fun unknownRetryCode(code: String): String =
    if (code.isUploadNotSentCode()) "ATTACHMENT_RECOVERY_FAILED:$code" else code

internal fun isConfirmedNotDelivered(atom: LocalSendAtom?): Boolean {
    if (atom == null) return false
    if (atom.confirmedNotDelivered) return true
    val code = atom.submissionErrorCode ?: return false
    if (code.isUploadNotSentCode()) return true
    return atom.submissionState == LocalSubmissionState.FAILED && isConfirmedDeliveryFailureCode(code)
}

private fun String.isUploadNotSentCode(): Boolean = startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:")

/** 发送前本地校验失败，确认消息从未向远端派发，重试时无需误查远端状态。 */
private val PRE_SEND_VALIDATION_ERROR_CODES = setOf(
    "MESSAGE_TEXT_TOO_LONG",
    "IMAGE_TOO_LARGE",
    "IMAGE_FORMAT_UNSUPPORTED",
    "IMAGE_DIMENSIONS_INVALID",
    "ATTACHMENT_COUNT_EXCEEDED",
    "IMAGE_ATTACHMENT_UNSUPPORTED",
    "STEERING_UNSUPPORTED",
    "STEER_UNAVAILABLE",
)

internal fun isConfirmedUnsentCode(code: String): Boolean =
    code == "REMOTE_SUBMISSION_NOT_SENT" ||
        code.startsWith("REMOTE_SUBMISSION_NOT_SENT:") ||
        code.isUploadNotSentCode() ||
        code in PRE_SEND_VALIDATION_ERROR_CODES

internal fun isConfirmedDeliveryFailureCode(code: String): Boolean =
    isConfirmedUnsentCode(code) || code == "REMOTE_SUBMISSION_REJECTED"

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

internal fun WorkbenchUiState.withFrozenDraft(entry: TimelineEntry?, localWait: Boolean): WorkbenchUiState = copy(
    draft = "", draftEpoch = draftEpoch + 1, composer = ComposerState.WAITING_ATTACHMENTS, notice = null,
    timeline = entry?.let { appendLocal(timeline, it) } ?: timeline,
    pendingBatch = entry?.let { row -> pendingBatch.filterNot { it.key == row.key } + row } ?: pendingBatch,
    generation = if (localWait || generation == GenerationState.RUNNING) generation else GenerationState.QUEUED,
)

internal fun WorkbenchUiState.cancelWaitingDraft(
    cancelled: DraftSubmission?, hasPending: Boolean, draftRevision: Long,
    renderTimeline: (List<TimelineEntry>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val pending = pendingBatch.filterNot { it.key == cancelled?.optimisticEntry?.key }
    return copy(
        composer = if (hasPending) ComposerState.WAITING_ATTACHMENTS else ComposerState.EDITING,
        notice = null,
        draft = if (cancelled != null && draft.isEmpty() && draftRevision == cancelled.revision) cancelled.text else draft,
        pendingBatch = pending,
        timeline = if (cancelled?.optimisticEntry != null) Loadable.Ready(renderTimeline(pending)) else timeline,
        generation = cancelled?.generationBeforeSubmit ?: generation,
    )
}

internal fun WorkbenchUiState.withoutDraftPlaceholder(key: String?): Loadable<List<TimelineEntry>> {
    if (activeThreadId != null || timeline !is Loadable.Ready || key == null) return timeline
    val kept = timeline.value.filterNot { it.localPlaceholder && it.key == key }
    return if (kept.isEmpty()) Loadable.Empty else Loadable.Ready(kept)
}
