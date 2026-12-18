package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.BatchAcceptance
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import kotlinx.coroutines.CancellationException

internal suspend fun WorkbenchSession.submitBatch(
    conversationScope: ConversationScope,
    conversationId: String,
    messages: List<OutgoingMessage>,
) {
    if (messages.isEmpty()) return
    messages.forEach { activeWork.started(it.clientMessageId.value) }
    runCatching { hydrateSendAtoms(conversationId) }.onFailure { failure ->
        if (failure is Exception) finishBatch(conversationId, messages)
    }.getOrThrow()
    if (messages.any { atomsFor(conversationId)[it.clientMessageId.value]?.isDeleted == true }) {
        val clients = messages.map { it.clientMessageId }
        val frozen = frozenBatches.values.firstOrNull { batch ->
            batch.conversationId == conversationId && batch.messages.map { it.clientMessageId } == clients
        }
        recoverBatch(conversationId, messages, frozen?.batchId)
        return
    }
    val batchId = batchIdentity(conversationId, messages)
    if (!submittingBatches.add(batchId)) return
    var remotelyAccepted = false
    try {
        val result = try {
            timelineLoadResult {
                val acceptance = submitFrozenBatch(batchId, conversationId, messages)
                if (acceptance.authoritative) {
                    remotelyAccepted = true
                    acceptBatch(batchId, conversationId, messages, acceptance)
                } else {
                    updateProvisionalAcceptanceState(conversationId)
                    persistCheckpoint()
                }
            }
        } catch (cancelled: CancellationException) {
            persistCancelledSendOutcomes(conversationId, messages.map { it.clientMessageId.value })
            throw cancelled
        }
        result.onFailure { recordBatchFailure(conversationId, messages, remotelyAccepted, it) }
    } finally {
        submittingBatches.remove(batchId)
        finishBatch(conversationId, messages)
    }
}

internal fun WorkbenchSession.finishBatch(conversationId: String, messages: List<OutgoingMessage>) {
    messages.forEach { message ->
        val clientId = message.clientMessageId.value
        activeWork.finishSubmission(clientId, atomsFor(conversationId)[clientId])
    }
}

private fun WorkbenchSession.batchIdentity(conversationId: String, messages: List<OutgoingMessage>): String {
    val identity = conversationId + "\u0000" + messages.joinToString("\u0000") { it.clientMessageId.value }
    val hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
    return "batch_" + hash.joinToString("") { "%02x".format(it) }
}

private suspend fun WorkbenchSession.submitFrozenBatch(
    batchId: String, conversationId: String, messages: List<OutgoingMessage>,
): BatchAcceptance {
    frozenBatches[batchId]=SavedBatch(batchId,conversationId,messages.toList())
    messages.forEach { msg -> changeSendAtom(conversationId, msg.clientMessageId.value) { old -> old?.copy(batchId = batchId) } }
    messages.forEach { collectingUnits.remove(it.clientMessageId.value) }
    persistCheckpoint()
    flushPendingPersistence()
    ensureArchivedMessageParts(conversationId,messages.flatMap { it.attachmentIds })
    beginLegacyTurn(conversationId)
    if (activeThreadId == conversationId) generationFactRevision++
    val normalClients = messages.filter { it.delivery == com.openandroidintelligence.conversation.ports.MessageDeliveryMode.NORMAL }
        .mapTo(linkedSetOf()) { it.clientMessageId.value }
    if (normalClients.isNotEmpty()) localTurnClientsByThread[conversationId] = normalClients
    persistDispatchBoundary(conversationId, messages.map { it.clientMessageId })
    return repository.submitBatch(conversationId, com.openandroidintelligence.conversation.ports.MessageBatch(
        batchId = batchId, messages = messages, clientConversationId = conversationId,
    ))
}

private suspend fun WorkbenchSession.acceptBatch(
    batchId: String, conversationId: String, messages: List<OutgoingMessage>, acceptance: BatchAcceptance,
) {
    messages.forEach { msg ->
        val id = acceptance.memberIds[msg.clientMessageId.value]?.takeIf { it.isNotBlank() } ?: error("SUBMIT_BATCH_FAILED:missing-member-ids")
        acceptSendAtom(conversationId, msg.clientMessageId.value, id, acceptance.batchId, acceptance.generationId)
    }
    frozenBatches.remove(batchId)
    if (activeThreadId != conversationId) { persistCheckpoint(); refreshThreads(); return }
    val pendingEntries = mutableState.value.pendingBatch
    messages.forEach { mirrorBatchMember(conversationId, it, pendingEntries, acceptance) }
    val flushedKeys = messages.map { "local_" + it.clientMessageId.value }.toSet()
    update { state ->
        val remainingBatch = state.pendingBatch.filterNot { it.key in flushedKeys }
        state.copy(
            timeline = Loadable.Ready(renderTimeline(remainingBatch)),
            pendingBatch = remainingBatch,
            notice = null,
            generation = generationAfterAcceptance(conversationId, messages.map { it.clientMessageId.value }, state.generation),
        )
    }
    if (mutableState.value.generation !in setOf(GenerationState.COMPLETED, GenerationState.CANCELLED, GenerationState.FAILED)) {
        armReplyWatchdog(conversationId, messages.map { it.clientMessageId.value }, acceptance.generationId)
    }
    refreshThreads()
}

private fun WorkbenchSession.mirrorBatchMember(
    conversationId: String, msg: OutgoingMessage, pendingEntries: List<TimelineEntry>, acceptance: BatchAcceptance,
) {
    val localId = msg.clientMessageId.value
    if (atomsFor(conversationId)[localId]?.isDeleted == true) return
    if (mirrored.containsKey(acceptance.memberIds.getValue(localId))) return
    // 键来自网关，后续实时回显沿用同一身份。
    val id = acceptance.memberIds.getValue(localId)
    val entry = pendingEntries.firstOrNull { it.key == "local_$localId" || it.key == localId }
    val timestamp = atomsFor(conversationId)[localId]?.timestamp ?: entry?.timestamp ?: 0L
    val parts = buildList {
        if (msg.text.isNotEmpty()) add(com.openandroidintelligence.conversation.model.MessagePart.Text(msg.text))
        entry?.attachments?.forEach { att ->
            add(
                com.openandroidintelligence.conversation.model.MessagePart.Attachment(
                    draftId = com.openandroidintelligence.conversation.model.AttachmentDraftId(att.draftId),
                    filename = att.filename,
                    mediaType = att.mediaType,
                )
            )
        }
    }
    ingestMirroredMessage(
        threadId = conversationId,
        rawMessage = TimelineMessage(
            id = id,
            sender = "user",
            parts = parts,
            timestamp = timestamp,
            state = atomsFor(conversationId)[localId]?.status?.wireValue ?: "queued",
            errorCode = atomsFor(conversationId)[localId]?.errorCode?.wireValue,
            batchId = acceptance.batchId,
            clientMessageId = msg.clientMessageId,
            bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
        ),
        revisionOverride = 0L,
        presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        removeIfFiltered = false,
    )
    if (!mirroredRevisions.containsKey(id)) {
        mirroredRevisions[id] = 0L
    }
}

private suspend fun WorkbenchSession.recordBatchFailure(
    conversationId: String, messages: List<OutgoingMessage>, remotelyAccepted: Boolean, cause: Throwable,
) {
    var unknown = remotelyAccepted || cause is java.io.IOException
    var failureCode = errorCodeOf(cause)
    timelineLoadResult {
        messages.forEach { msg ->
            changeSendAtom(conversationId, msg.clientMessageId.value) { old ->
                old?.takeIf { it.submissionState != LocalSubmissionState.ACCEPTED }?.copy(
                    submissionState = if (unknown) LocalSubmissionState.OUTCOME_UNKNOWN else LocalSubmissionState.FAILED,
                    submissionErrorCode = errorCodeOf(cause),
                    failure = (cause as? ConversationFailureException)?.failure)
            }
        }
    }.onFailure { storageFailure ->
        unknown = true
        failureCode = "LOCAL_SEND_PERSIST_FAILED:${errorCodeOf(storageFailure)}"
    }
    if (activeThreadId == conversationId) {
        update { state -> state.copy(
            notice = if (unknown || cause !is ConversationFailureException)
                "${if (unknown) "SEND_OUTCOME_UNKNOWN" else "SEND_FAILED"}:$failureCode" else null,
            generation = generationAfterSubmissionFailure(state.generation, unknown),
            timeline = Loadable.Ready(renderTimeline(state.pendingBatch)),
        ) }
    }
}

internal suspend fun WorkbenchSession.recordSteering(
    threadId: String, clientId: String, acceptance: MessageAcceptance, draftIds: List<String>,
) {
    val statusToApply = if (acceptance.authoritative) com.openandroidintelligence.conversation.ports.AgentMessageStatus.COMPLETED
        else com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED
    changeSendAtom(threadId, clientId) { old ->
        val updated = if (acceptance.authoritative) old?.identified(acceptance.messageId) else old
        updated?.copy(
            messageId = if (acceptance.authoritative) acceptance.messageId else old?.messageId,
            delivery = com.openandroidintelligence.conversation.ports.MessageDeliveryMode.STEER,
            submissionState = LocalSubmissionState.ACCEPTED,
            status = old?.status ?: statusToApply,
            statusRevision = maxOf(old?.statusRevision ?: -1L, 0L),
            submissionErrorCode = null,
        )
    }
    acceptance.generationId?.let { gen ->
        rememberMessageGeneration(threadId, acceptance.messageId, clientId, gen)
    }
    activeWork.accepted(clientId, threadId, acceptance.generationId)
    if (acceptance.authoritative) {
        activeWork.settledClient(threadId, clientId)
    } else {
        nativePendingSubmissions[clientId] = NativePendingSubmission(threadId, draftIds)
    }
}
