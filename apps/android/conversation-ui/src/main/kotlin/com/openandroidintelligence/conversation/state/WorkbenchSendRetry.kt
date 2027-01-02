package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.queryForRetry
import kotlinx.coroutines.CancellationException

internal suspend fun WorkbenchSession.recoverOrdinary(atom: LocalSendAtom) {
    val threadId = atom.conversationId.value
    if (atom.isDeleted || atomsFor(threadId)[atom.clientMessageId.value]?.isDeleted == true) return
    OrdinaryRecovery(this, atom).recover()
}

/** 从持久提交取回正文，保留旧记录里以命令分片保存的原始输入。 */
internal fun LocalSendAtom.originalSubmissionText() = parts.joinToString("") { part ->
    when (part) {
        is MessagePart.Text -> part.value
        is MessagePart.Command -> part.rawText
        else -> ""
    }
}

private class OrdinaryRecovery(private val session: WorkbenchSession, private val atom: LocalSendAtom) {
    private val threadId = atom.conversationId.value
    private val clientId = atom.clientMessageId.value
    private var querying = true
    private var remotelyAccepted = false
    private var recoveringAttachments = false
    private val recoveredDraftRevision = session.draftRevision
    private val recoveredDraftOwner = session.failedSubmission?.takeIf {
        it.clientMessageId == clientId && it.revision == recoveredDraftRevision
    } != null

    suspend fun recover() {
        try {
            val result = try {
                timelineLoadResult { recoverMessage() }
            } catch (cancelled: CancellationException) {
                if (!querying) session.persistCancelledSendOutcomes(threadId, listOf(clientId))
                throw cancelled
            }
            result.onFailure { recordFailure(it) }
        } finally {
            session.activeWork.finishSubmission(clientId, session.atomsFor(threadId)[clientId])
        }
    }

    private suspend fun recoverMessage() = with(session) {
        val known = queryOutcome()
        if (clearDeleted(known, save = true)) return@with
        val text = atom.originalSubmissionText()
        val retried = retryAttachments(known)
        if (clearDeleted(null, save = false)) return@with
        val acceptedFromEvent = acceptedMessageId()
        val messageId = known?.id ?: acceptedFromEvent ?: resend(text, retried) ?: return@with
        finishRecovery(messageId, text, retried)
    }

    private suspend fun finishRecovery(messageId: String, text: String, retried: RetriedAttachmentRefs) = with(session) {
        remotelyAccepted = true
        acceptSendAtom(threadId, clientId, messageId)
        if (failedSubmission?.clientMessageId == clientId) failedSubmission = null
        if (activeThreadId == threadId) publishRecovery(text, retried) else persistCheckpoint()
        if (activeThreadId != threadId) retried.localDraftIds.forEach { releaseSubmittedAttachment(threadId, it) }
    }

    private suspend fun queryOutcome(): TimelineMessage? = with(session) {
        // 已确认本地前置校验或派发前拦截未送达时直接跳过远端查询，避免缺少查询端口时退化为结果未知。
        if (isConfirmedNotDelivered(atom)) {
            hydrateSendAtoms(threadId, refresh = true)
            querying = false
            return@with null
        }
        val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
            ?: throw java.io.IOException("MESSAGE_QUERY_UNAVAILABLE")
        val known = query.queryForRetry(threadId, atom.clientMessageId)
        hydrateSendAtoms(threadId,refresh=true)
        querying = false
        known
    }

    private fun clearDeleted(known: TimelineMessage?, save: Boolean): Boolean = with(session) {
        if (known?.isDeleted != true && atomsFor(threadId)[clientId]?.isDeleted != true) return@with false
        reconcileDeletedRecoveryUnits(threadId)
        if (activeThreadId == threadId) update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
        else if (save) persistCheckpoint()
        true
    }

    private fun acceptedMessageId() = session.atomsFor(threadId)[clientId]
        ?.takeIf { it.submissionState == LocalSubmissionState.ACCEPTED }?.messageId

    private suspend fun retryAttachments(known: TimelineMessage?): RetriedAttachmentRefs = with(session) {
        val attachmentIds = atom.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
        flushPendingPersistence()
        val acceptedBeforeRetry = acceptedMessageId()
        if (known == null && acceptedBeforeRetry == null) {
            recoveringAttachments = true
            retrySubmittedAttachments(threadId, atom).also { recoveringAttachments = false }
        } else RetriedAttachmentRefs(attachmentIds, emptyList())
    }

    private suspend fun resend(text: String, retried: RetriedAttachmentRefs): String? = with(session) {
        val attachmentIds = retried.remoteIds
        beginLegacyTurn(threadId)
        if (activeThreadId == threadId) generationFactRevision++
        persistDispatchBoundary(threadId, listOf(atom.clientMessageId))
        val acceptance = submitMessageToRepository(threadId,
            OutgoingMessage(atom.clientMessageId, text, attachmentIds, command = atom.command, delivery = atom.delivery))
        if (acceptance.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.QUEUE) {
            applyQueueAdmissionReceipt(PendingDelivery(atom.clientMessageId, ConversationId(threadId), text,
                attachmentIds.size, PendingDeliveryState.QUEUED))
            persistCheckpoint()
            return@with null
        }
        if (acceptance.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER) {
            recordSteering(threadId, clientId, acceptance, retried.localDraftIds)
            if (acceptance.authoritative) retried.localDraftIds.forEach { releaseSubmittedAttachment(threadId, it) }
            if (activeThreadId == threadId) update { state -> state.copy(composer=ComposerState.EDITING,
                timeline=Loadable.Ready(renderTimeline(state.pendingBatch)),notice="STEERED:CURRENT_TURN") }
            persistCheckpoint()
            return@with null
        }
        if (!acceptance.authoritative) {
            nativePendingSubmissions[atom.clientMessageId.value] = NativePendingSubmission(threadId, retried.localDraftIds)
            updateProvisionalAcceptanceState(threadId)
            persistCheckpoint()
            return@with null
        }
        acceptance.messageId
    }

    private suspend fun publishRecovery(text: String, retried: RetriedAttachmentRefs) = with(session) {
        val attachmentIds = retried.remoteIds
        val matchingDraft = draftRevision == recoveredDraftRevision &&
            recoveredDraftOwner && mutableState.value.draft == text &&
            mutableState.value.attachments.map { attachmentCoordinator?.remoteAttachmentId(it.id.value) } == attachmentIds
        update { state ->
            val pending = state.pendingBatch.filterNot { it.key == "local_${atom.clientMessageId.value}" }
            val deliveries = state.pendingDeliveries.withoutClient(atom.clientMessageId)
            state.copy(timeline = Loadable.Ready(renderTimeline(pending, deliveries)), pendingBatch = pending, pendingDeliveries = deliveries,
                draft = if (matchingDraft) "" else state.draft, composer = ComposerState.EDITING,
                generation = generationAfterAcceptance(threadId, listOf(atom.clientMessageId.value), state.generation), notice = null)
        }
        mutableState.value.attachments.filter { attachmentCoordinator?.remoteAttachmentId(it.id.value) in attachmentIds }
            .map { it.id.value }.plus(retried.localDraftIds).distinct().forEach { releaseSubmittedAttachment(threadId,it) }
    }

    private fun mustKeepUnknown(): Boolean = querying || remotelyAccepted || atom.hasUnconfirmedOutcome()

    private suspend fun recordFailure(cause: Throwable) = with(session) {
        // 恢复附件尚未返回时，原 prompt 未发送的事实不能被这次附件错误覆盖。
        val prior = if (recoveringAttachments) atom else (atomsFor(threadId)[clientId] ?: atom)
        val resolved = resolveSubmissionFailure(cause, prior, recoveringAttachments, mustKeepUnknown())
        changeSendAtom(threadId, atom.clientMessageId.value) { old ->
            old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                submissionState = if (resolved.unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                submissionErrorCode = resolved.code,
                confirmedNotDelivered = !resolved.unknown && resolved.confirmedNotDelivered,
            )
        }
        if (activeThreadId == threadId) update {
            it.copy(
                notice = "${if (resolved.unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:${resolved.code}",
                generation = if (resolved.unknown) GenerationState.OUTCOME_UNKNOWN else GenerationState.IDLE,
                timeline = Loadable.Ready(renderTimeline(it.pendingBatch)),
            )
        }
    }
}

internal suspend fun WorkbenchSession.recoverBatch(threadId: String, messages: List<OutgoingMessage>, frozenId: String?) {
    val live = messages.filterNot { atomsFor(threadId)[it.clientMessageId.value]?.isDeleted == true }
    val needsQuery = live.any { !isConfirmedNotDelivered(atomsFor(threadId)[it.clientMessageId.value]) }
    val query = repository as? com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
    if (needsQuery && query == null) {
        if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:MESSAGE_QUERY_UNAVAILABLE") }
        finishBatch(threadId, messages)
        return
    }
    try {
        timelineLoadResult {
            val known = live.map { message ->
                val atom = atomsFor(threadId)[message.clientMessageId.value]
                if (isConfirmedNotDelivered(atom)) null else requireNotNull(query).queryForRetry(threadId, message.clientMessageId)
            }
            hydrateSendAtoms(threadId, refresh = true)
            settleRecoveredBatch(threadId, messages, frozenId, live, known)
        }.onFailure { cause ->
            if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:${errorCodeOf(cause)}") }
        }
    } finally {
        finishBatch(threadId, messages)
    }
}

private suspend fun WorkbenchSession.settleRecoveredBatch(
    threadId: String, messages: List<OutgoingMessage>, frozenId: String?,
    liveMessages: List<OutgoingMessage>, known: List<TimelineMessage?>,
) {
    val hasDeletedMember=messages.any { atomsFor(threadId)[it.clientMessageId.value]?.isDeleted == true }
    if (known.all { it != null }) {
        liveMessages.zip(known).forEach { (message, accepted) -> acceptSendAtom(threadId, message.clientMessageId.value, accepted!!.id) }
        frozenId?.let(frozenBatches::remove)
        messages.forEach { collectingUnits.remove(it.clientMessageId.value) }
        persistCheckpoint()
        if (activeThreadId == threadId) reloadTimeline(threadId)
    } else if (hasDeletedMember) {
        reconcileDeletedRecoveryUnits(threadId)
        if (activeThreadId == threadId) update { it.copy(notice=WorkbenchNotices.BatchDeleted) }
        else persistCheckpoint()
    } else if (known.any { it != null }) {
        if (activeThreadId == threadId) update { it.copy(notice = "SEND_OUTCOME_UNKNOWN:BATCH_CONFIRMATION_INCOMPLETE") }
    } else retryUnconfirmedBatch(threadId, messages)
}

private suspend fun WorkbenchSession.retryUnconfirmedBatch(threadId: String, messages: List<OutgoingMessage>) {
    val retriedDrafts=mutableListOf<String>()
    val retriedMessages=messages.map { message ->
        if (message.attachmentIds.isEmpty()) message else {
            val atom=atomsFor(threadId)[message.clientMessageId.value] ?: error("LOCAL_SEND_ATOM_MISSING")
            val refs=retrySubmittedAttachments(threadId,atom)
            retriedDrafts+=refs.localDraftIds
            message.copy(attachmentIds=refs.remoteIds)
        }
    }
    if (messages.any { alreadySettled(threadId, it) }) {
        reconcileDeletedRecoveryUnits(threadId)
        if (activeThreadId == threadId) update { it.copy(notice=WorkbenchNotices.BatchAccepted) }
        return
    }
    submitBatch(scopeFactory(), threadId, retriedMessages)
    if (messages.all { atomsFor(threadId)[it.clientMessageId.value]?.submissionState==LocalSubmissionState.ACCEPTED }) {
        retriedDrafts.distinct().forEach { releaseSubmittedAttachment(threadId,it) }
    }
}

private fun WorkbenchSession.alreadySettled(threadId: String, message: OutgoingMessage): Boolean {
    val atom = atomsFor(threadId)[message.clientMessageId.value] ?: return false
    return atom.isDeleted || atom.submissionState == LocalSubmissionState.ACCEPTED
}
