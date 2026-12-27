package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.SEND_RECOVERY_MS
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PendingDeliveryState

/** 只在首次断线的五秒内接受发送，固定发起时的会话和身份。 */
internal class WorkbenchLocalSendRecovery(private val clock: () -> Long) {
    private var deadline: Long? = null
    private val drafts = linkedMapOf<String, FrozenRecoveryDraft>()
    var clientId: String? = null
    @Volatile var connectionRevision = 0L
        private set

    val remainingMillis: Long get() = deadline?.let { (it - clock()).coerceAtLeast(0L) } ?: 0L
    val isActive: Boolean get() = remainingMillis > 0L

    fun onDisconnect(wasOnline: Boolean, remainingMillis: Long?) {
        if (wasOnline) connectionRevision++
        if (remainingMillis == null) return
        val requested = clock() + remainingMillis.coerceIn(0L, SEND_RECOVERY_MS)
        deadline = deadline?.let { minOf(it, requested) } ?: requested.takeIf { wasOnline }
    }

    fun capture(scope: ConversationScope, threadEpoch: Long): RecoverySendTarget? =
        deadline?.takeIf { clock() < it }?.let { RecoverySendTarget(scope, threadEpoch, it) }

    fun validates(target: RecoverySendTarget, currentScope: ConversationScope, currentEpoch: Long): Boolean =
        target.scope == currentScope && target.threadEpoch == currentEpoch && target.deadline?.let { clock() < it } != false

    fun closeWindow() { deadline = null }

    fun keep(scope: ConversationScope, submission: DraftSubmission, attachments: List<AttachmentDraft>) {
        val saved = SavedLocalRecoveryDraft(requireNotNull(submission.conversationId), submission.clientMessageId,
            submission.text, submission.revision, attachments, submission.selectedCommand)
        drafts[submission.clientMessageId] = FrozenRecoveryDraft(scope, saved, failed = false)
        clientId = submission.clientMessageId
    }

    fun restore(scope: ConversationScope, saved: SavedLocalRecoveryDraft) {
        drafts[saved.clientMessageId] = FrozenRecoveryDraft(scope, saved, failed = true)
    }

    fun markWaiting(id: String) {
        val draft = drafts[id] ?: return
        drafts[id] = draft.copy(failed = false)
        clientId = id
    }

    fun markFailed(id: String) {
        val draft = drafts[id] ?: return
        drafts[id] = draft.copy(failed = true)
    }

    fun forget(id: String) = drafts.remove(id)

    fun forgetThread(scope: ConversationScope, thread: String) {
        drafts.entries.removeAll { (_, draft) -> draft.scope == scope && draft.saved.conversationId == thread }
    }

    fun find(id: String) = drafts[id]

    fun failures(scope: ConversationScope, thread: String?) = drafts.values.filter {
        it.failed && it.scope == scope && it.saved.conversationId == thread
    }.map { draft ->
        draft.saved.submission().queuedDelivery(draft.saved.conversationId, draft.saved.attachments.size)
            .copy(state = PendingDeliveryState.FAILED)
    }

    fun savedDrafts(scope: ConversationScope) = drafts.values.filter { it.scope == scope }.map { it.saved }

    fun updateAttachment(id: String, transform: (AttachmentDraft) -> AttachmentDraft) {
        val entry = drafts.entries.firstOrNull { (_, draft) -> draft.saved.attachments.any { it.id.value == id } } ?: return
        val updated = entry.value.saved.attachments.map { if (it.id.value == id) transform(it) else it }
        entry.setValue(entry.value.copy(saved = entry.value.saved.copy(attachments = updated)))
    }
}

internal data class FrozenRecoveryDraft(val scope: ConversationScope, val saved: SavedLocalRecoveryDraft, val failed: Boolean)

internal fun SavedLocalRecoveryDraft.submission() =
    DraftSubmission(text, attachments.map { it.id.value }, revision, conversationId, clientMessageId,
        selectedCommand = selectedCommand)

/** 回连后仍可能在订阅或附件准备阶段过期。等仓储登记真实轮次后再显示排队。 */
internal fun DraftSubmission.keepsGenerationWhilePreparing(current: GenerationState): Boolean =
    recoveryTarget != null || current == GenerationState.RUNNING

/** 本地恢复的消息在请求交接前会先写入明确的未知状态。 */
internal fun LocalSendAtom.afterRestart(localDraftIds: Set<String>): LocalSendAtom = when {
    submissionState != LocalSubmissionState.PREPARED -> this
    clientMessageId.value in localDraftIds -> copy(submissionState = LocalSubmissionState.FAILED,
        submissionErrorCode = "REMOTE_SUBMISSION_NOT_SENT")
    else -> copy(submissionState = LocalSubmissionState.OUTCOME_UNKNOWN)
}

internal fun LocalSendAtom?.canRestoreLocalRecovery(): Boolean =
    this == null || (!isDeleted && isConfirmedNotDelivered(this))

internal fun WorkbenchUiState.withFailedRecoveryDraft(
    saved: SavedLocalRecoveryDraft, pending: List<TimelineEntry>, inComposer: Boolean, rendered: List<TimelineEntry>,
): WorkbenchUiState {
    val retained = attachments.withoutAttachmentIds(saved.attachments.map { it.id.value })
    return copy(
        composer = ComposerState.FAILED,
        draft = if (inComposer) saved.text else draft,
        attachments = if (inComposer) retained.withRestoredAttachments(saved.attachments) else retained,
        pendingBatch = pending,
        timeline = Loadable.Ready(rendered),
        notice = LOCAL_RECOVERY_SEND_FAILED,
    )
}

internal data class RecoverySendTarget(val scope: ConversationScope, val threadEpoch: Long, val deadline: Long?)

/** 已确认未发出，回到原输入稿供用户主动重试。 */
internal const val LOCAL_RECOVERY_SEND_FAILED = "LOCAL_RECOVERY_SEND_FAILED"
