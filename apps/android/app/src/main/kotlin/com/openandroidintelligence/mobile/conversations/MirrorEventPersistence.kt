package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.logRemoteRuntimeFailure
import com.openandroidintelligence.mobile.runWorkspaceOperation
import kotlinx.coroutines.CancellationException

/** 本机镜像身份沿用既有安全字符范围；该约束不依赖网络协议或登录。 */
private val MIRROR_ID_ALPHABET = Regex("[A-Za-z0-9._~-]{1,128}")

private fun EncryptedConversationMirror.decodeManagementOperation(value: JsonValue.JObject): PendingConversationManagementOperation {
    val id = str(value,"conversationId")
    val intent = when (str(value,"operation")) {
        "archive" -> ConversationManagementIntent.Archive(id, JsonFields.bool(value,"archived") ?: error("MIRROR_CORRUPTED"))
        "delete" -> ConversationManagementIntent.Delete(id)
        else -> error("MIRROR_CORRUPTED")
    }
    return PendingConversationManagementOperation(str(value,"requestId").also {
        check(MIRROR_ID_ALPHABET.matches(it)) { "MIRROR_CORRUPTED" }
    }, intent)
}
internal fun EncryptedConversationMirror.pendingManagementOperation(id: String): PendingConversationManagementOperation? =
    read("management-operation:$id")?.let(::decodeManagementOperation)?.also {
        check(it.intent.conversationId == id) { "MIRROR_CORRUPTED" }
    }

internal fun isUserSender(sender: String?): Boolean =
    ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.USER

internal fun EncryptedConversationMirror.legacySent(conversationId: String): List<TimelineMessage> =
    read("legacy-sent:$conversationId")?.let { JsonFields.objects(it,"messages").map(::decodeMessage) }.orEmpty()

internal fun EncryptedConversationMirror.saveLegacySent(conversationId: String,messages: List<TimelineMessage>) =
    documents.write("legacy-sent:$conversationId",encode(mapOf("messages" to messages.map(::message))))

/** 与正文、删除事实和游标共用事务；完成媒体提交后才退休这条保存意图。 */
internal fun EncryptedConversationMirror.enqueueMediaTransition(conversationId: String, messageId: String, revision: Long?, attachmentIds: List<String>, deleted: Boolean) {
    if (attachmentIds.isEmpty()) return
    mediaTransitionsPending = true
    val sequence = Math.addExact(read("media-transition-sequence")?.let { JsonFields.long(it, "value") } ?: 0L, 1L)
    documents.write("media-transition-sequence", encode(mapOf("value" to sequence)))
    documents.write("media-transition:" + sequence.toString().padStart(20, '0'), encode(mapOf("conversationId" to conversationId,
        "messageId" to messageId, "revision" to revision, "attachmentIds" to attachmentIds.distinct(), "deleted" to deleted)))
}
internal fun attachmentIds(parts: List<MessagePart>) = parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }.distinct()

internal fun EncryptedConversationMirror.applyArchiveReceipt(summary: ConversationSummary, expectedEpoch: Long?): ConversationSummary {
    val receipt=read("archive-state:${summary.id.value}") ?: return summary
    val barrier=JsonFields.long(receipt,"epoch")
    // 仅在归档回执之后开始的完整读取可清除该回执。
    return if (expectedEpoch != null && (barrier == null || expectedEpoch > barrier)) {
        documents.delete("archive-state:${summary.id.value}")
        summary
    } else summary.copy(archived=JsonFields.bool(receipt,"archived") ?: summary.archived)
}

internal fun EncryptedConversationMirror.storedThreads(): List<ConversationSummary>? = read("threads")?.let {
    JsonFields.objects(it,"threads")
        .map(::decodeThread)
        .filterNot { thread -> isConversationDeleted(thread.id.value) }
        .map { thread -> thread.copy(title = ContextInjectionFilter.sanitizeTitleText(thread.title)) }
}

internal fun EncryptedConversationMirror.applyConversationEvent(event: VerifiedConversationEvent) {
    when (event) {
        is VerifiedConversationEvent.ConversationsChanged -> if (event.deleted) event.conversationId?.value?.let(::deleteConversation)
        is VerifiedConversationEvent.TurnFileChangesUpdated -> turnFileChanges.saveLive(event)
        is VerifiedConversationEvent.TitleUpdated -> applyTitleUpdated(event)
        is VerifiedConversationEvent.MessageAccepted -> applyMessageAccepted(event)
        is VerifiedConversationEvent.ExecutionStepsUpdated -> executionEvents.save(event)
        is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let { id ->
            saveGenerationFacts(confirmedCancellations = listOf(SavedCancellation(id, event.generationId)))
        }
        else -> Unit
    }
}

private fun EncryptedConversationMirror.applyMessageAccepted(event: VerifiedConversationEvent.MessageAccepted) {
    val id = event.conversationId?.value ?: return
    if (event.messageId.isBlank() || isTombstoned(id, event.messageId)) return
    val atoms = loadSendAtoms(id)
    val atom = atoms.firstOrNull { it.clientMessageId.value == event.correlationId } ?: return
    if (atom.isDeleted || atoms.any { it !== atom && it.messageId == event.messageId }) return
    val row = documents.readTimelineRow(id, event.messageId)
    if (!row.canLinkAcceptance(atom.clientMessageId)) return
    val accepted = atom.withMirrorAcceptance(event)
    if (accepted != atom) saveSendAtoms(id, listOf(accepted))
}

private fun TimelineMessage?.canLinkAcceptance(client: ClientMessageId): Boolean =
    this == null || isUserSender(sender) && (clientMessageId == null || clientMessageId == client)

private fun EncryptedConversationMirror.applyTitleUpdated(event: VerifiedConversationEvent.TitleUpdated) {
    val title = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
    if (title.isEmpty()) return
    val previous = storedThreads() ?: return
    saveThreads(previous.map { if (it.id == event.conversationId) it.copy(title = title) else it })
}

internal fun EncryptedConversationMirror.applyTimelineUpsert(event: VerifiedConversationEvent.TimelineUpsert) {
    val id = event.message.conversationId?.value ?: return
    if (event.message.isDeleted) return applyDeletedUpsert(id, event)
    val atoms = loadSendAtoms(id)
    val incoming = alignedUserUpsert(event.message, atoms) ?: return
    if (isLateFailedStreaming(id, incoming)) return
    val revision = contentRevision(id, incoming.id)
    if (blocksUpsert(id, incoming, revision, event.revision)) return
    val previous = documents.readTimelineRow(id, incoming.id)
    val upsert = prepareUpsert(id, incoming, previous, revision, event.revision) ?: return
    commitTimelineUpsert(id, upsert, previous, atoms, revision, event)
}

private fun EncryptedConversationMirror.applyDeletedUpsert(id: String, event: VerifiedConversationEvent.TimelineUpsert) {
    // 无修订的撤回按消息身份保存，不能被旧正文版本挡住。
    if (event.message.contentRevision == null) {
        rememberSnapshotDeletions(id, TimelinePage(listOf(event.message), null))
        return
    }
    apply(VerifiedConversationEvent.TimelineTombstoned(
        event.eventId, event.occurredAt, event.message.id, event.revision, event.message.conversationId,
    ))
}

private fun EncryptedConversationMirror.blocksUpsert(id: String, incoming: TimelineMessage, revision: ContentRevision, eventRevision: Long): Boolean =
    revision.snapshotDeleted || eventRevision <= projectionRetraction(id, incoming.id) ||
        (revision.tombstoned && incoming.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE)

private fun EncryptedConversationMirror.prepareUpsert(
    id: String, incoming: TimelineMessage, previous: TimelineMessage?, revision: ContentRevision, eventRevision: Long,
): TimelineMessage? {
    if (incompleteBodyIsRetracted(id, incoming, previous)) return null
    val upsert = retainTimelineFailure(incoming.retainingVerifiedBody(previous).retainingTimelineEvidence(previous), previous)
    val verifiesOldBody = upsert.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !revision.tombstoned &&
        previous?.bodyOrigin == MessageBodyOrigin.UNVERIFIED
    val stale = eventRevision < revision.revision || (eventRevision == revision.revision && revision.tombstoned)
    return upsert.takeUnless { !verifiesOldBody && stale }
}

private fun EncryptedConversationMirror.commitTimelineUpsert(
    id: String, upsert: TimelineMessage, previous: TimelineMessage?,
    atoms: List<LocalSendAtom>, revision: ContentRevision, event: VerifiedConversationEvent.TimelineUpsert,
) {
    val eventRevision = event.revision
    val versioned = upsert.copy(contentRevision = upsert.contentRevision ?: eventRevision)
    val existing = atoms.singleOrNull { it.matchesTimelineIdentity(versioned) }
    val projected = ContextInjectionFilter.projectMessage(versioned)
    reconcileUpsertAtom(id, versioned, projected, atoms, existing, eventRevision)
    val verifiedBody = upsert.bodyOrigin != MessageBodyOrigin.UNVERIFIED
    if (projected == null && verifiedBody) retractProjection(id, mapOf(upsert.id to eventRevision))
    val legacy = legacySent(id)
    if (projected != null) updateLegacyUpsert(id, upsert, legacy)
    val validated = projected != null && verifiedBody
    if (validated) reconcileUpsertMedia(id, upsert, previous, existing, legacy, revision, eventRevision)
    writeUpsertTimeline(id, upsert, previous, event, validated)
}

private fun EncryptedConversationMirror.reconcileUpsertAtom(
    id: String, versioned: TimelineMessage, projected: TimelineMessage?, atoms: List<LocalSendAtom>,
    existing: LocalSendAtom?, eventRevision: Long,
) {
    if (existing != null) {
        val atom = existing.reconcileTimelineBody(versioned, eventRevision)
        if (atom != existing) saveSendAtoms(id, atoms.map { if (it == existing) atom else it })
        return
    }
    if (projected?.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT || !isUserSender(projected.sender)) return
    val client = projected.clientMessageId ?: return
    if (atoms.any { it.clientMessageId == client || it.messageId == projected.id }) return
    val status = statusRevision(id, projected.id)
    val atom = LocalSendAtom(ConversationId(id), client, projected.parts, projected.timestamp,
        contentRevision = eventRevision, bodyOrigin = projected.bodyOrigin).identified(projected.id, projected.batchId)
    saveSendAtoms(id, atoms + if (status == null) atom else atom.copy(
        status = status.status, statusRevision = status.revision, errorCode = status.errorCode, failure = status.failure,
    ))
}

private fun EncryptedConversationMirror.updateLegacyUpsert(id: String, upsert: TimelineMessage, legacy: List<TimelineMessage>) {
    if (legacy.none { it.id == upsert.id }) return
    saveLegacySent(id, legacy.map { if (it.id == upsert.id) withDurableStatus(id, upsert) else it })
}

private fun EncryptedConversationMirror.reconcileUpsertMedia(
    id: String, upsert: TimelineMessage, previous: TimelineMessage?, existing: LocalSendAtom?,
    legacy: List<TimelineMessage>, revision: ContentRevision, eventRevision: Long,
) {
    if (existing?.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && upsert.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE) return
    val previousMedia = (attachmentIds(previous?.parts.orEmpty()) + attachmentIds(existing?.parts.orEmpty()) +
        attachmentIds(legacy.filter { it.id == upsert.id }.flatMap { it.parts }) + revision.deletedAttachmentIds).distinct()
    val currentMedia = attachmentIds(upsert.parts)
    enqueueMediaTransition(id, upsert.id, eventRevision, previousMedia - currentMedia.toSet(), true)
    enqueueMediaTransition(id, upsert.id, eventRevision, currentMedia, false)
}

private fun EncryptedConversationMirror.writeUpsertTimeline(
    id: String, upsert: TimelineMessage, previous: TimelineMessage?, event: VerifiedConversationEvent.TimelineUpsert, validated: Boolean,
) {
    if (!validated && previous != null) return
    val updated = upsert.copy(
        contentRevision = event.revision,
        orderSequence = upsert.orderSequence ?: previous?.orderSequence,
        localOrderSource = if (upsert.orderSequence != null) upsert.localOrderSource else previous?.localOrderSource,
        archiveRequestIds = upsert.archiveRequestIds.ifEmpty { previous?.archiveRequestIds.orEmpty() },
        sentAfterSequence = upsert.sentAfterSequence ?: previous?.sentAfterSequence,
    )
    val fields = if (documents.readTimelineIndex(id) == null) mapOf("hasCompleteHistory" to false) else emptyMap()
    val row = withDurableStatus(id, updated)
    documents.patchTimeline(id, fields, mapOf(row.id to message(row)), emptySet())
    if (!validated) return
    if (isVerifiedTurnFailure(upsert)) rememberFailedGeneration(id, upsert.generationId)
    saveContentRevision(id, upsert.id, event.revision, false)
    val replacedIds = retractProjection(id, event.projectionRetractions)
    historyWindows.includeLive(id, row, wasStored = previous != null, replacedIds = replacedIds, origin = event.presentationOrigin)
}

internal fun EncryptedConversationMirror.applyTimelineTombstone(event: VerifiedConversationEvent.TimelineTombstoned) {
    val id = event.conversationId?.value ?: return
    if (event.projectionOnly) {
        retractProjection(id, mapOf(event.messageId to event.revision))
        return
    }
    val content = contentRevision(id, event.messageId)
    if (event.revision < content.revision) return
    val atoms = loadSendAtoms(id)
    if (event.revision < (atoms.firstOrNull { it.messageId == event.messageId }?.contentRevision ?: -1L)) return
    val baseline = timeline(id)
    val legacy = legacySent(id)
    val mediaIds = (baseline?.messages.orEmpty().filter { it.id == event.messageId }.flatMap { it.parts } +
        legacy.filter { it.id == event.messageId }.flatMap { it.parts } +
        atoms.filter { it.messageId == event.messageId }.flatMap { it.parts })
        .filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
    // 删除屏障与附件身份先落盘，后续正文清理失败时仍可按原事件重放。
    saveContentRevision(id, event.messageId, event.revision, true, (content.deletedAttachmentIds + mediaIds).distinct())
    clearStatusFailure(id, event.messageId)
    enqueueMediaTransition(id, event.messageId, event.revision, content.deletedAttachmentIds + mediaIds, true)
    clearTombstonedRows(id, event, atoms, legacy, baseline)
    removeRetainedHistory(id, event.messageId)
}

private fun EncryptedConversationMirror.clearTombstonedRows(
    id: String, event: VerifiedConversationEvent.TimelineTombstoned, atoms: List<LocalSendAtom>,
    legacy: List<TimelineMessage>, baseline: TimelinePage?,
) {
    if (atoms.any { it.messageId == event.messageId }) saveSendAtoms(id, atoms.map {
        if (it.messageId == event.messageId) it.copy(parts = emptyList(), contentRevision = event.revision,
            tombstoneRevision = event.revision) else it
    })
    if (legacy.any { it.id == event.messageId }) saveLegacySent(id, legacy.filterNot { it.id == event.messageId })
    baseline?.let { page -> saveTimeline(id, page.copy(messages = page.messages.filterNot { it.id == event.messageId })) }
}

internal fun EncryptedConversationMirror.applyMessageStatus(event: VerifiedConversationEvent.MessageStatus) {
    val id = event.conversationId.value
    val knownStatus = statusRevision(id, event.messageId)
    if (knownStatus?.accepts(event) == false) return
    val deleted = isTombstoned(id, event.messageId)
    val atoms = loadSendAtoms(id)
    val existing = atoms.firstOrNull { it.clientMessageId == event.clientMessageId || it.messageId == event.messageId }
    if (!acceptsStatusForAtom(event, existing)) return
    val baseline = timeline(id)
    val knownRow = baseline?.messages?.firstOrNull { it.id == event.messageId && isUserSender(it.sender) }
    if (!acceptsStatusForRow(event, knownRow)) return
    recordStatusGeneration(event)
    val generationId = event.generationId ?: knownStatus?.generationId ?: knownRow?.generationId
    val failure = resolveStatusFailure(event, existing, knownStatus, deleted)
    val status = MirrorStatusRevision(event.status, event.revision, event.errorCode, failure, generationId, event.clientMessageId)
    saveStatusRevision(id, event.messageId, status)
    saveStatusAtom(event, status, atoms, existing, knownRow)
    updateStatusTimeline(id, event.messageId, status, baseline)
}

private fun EncryptedConversationMirror.recordStatusGeneration(event: VerifiedConversationEvent.MessageStatus) {
    val generation = event.generationId ?: return
    saveGenerationFacts(associations = listOf(event.messageId, event.clientMessageId.value).map {
        SavedMessageGeneration(event.conversationId.value, it, generation, event.revision)
    })
}

private fun EncryptedConversationMirror.resolveStatusFailure(
    event: VerifiedConversationEvent.MessageStatus, existing: LocalSendAtom?, knownStatus: MirrorStatusRevision?, deleted: Boolean,
): ConversationFailure? {
    if (event.status != AgentMessageStatus.FAILED || deleted) return null
    if (event.failure != null && existing?.delivery != MessageDeliveryMode.STEER) {
        rememberFailedGeneration(event.conversationId.value, event.generationId)
    }
    val previous = knownStatus?.failure?.takeIf { knownStatus.matches(event.clientMessageId, event.generationId) }
    return preserveFailure(event.failure, previous)
}

private fun EncryptedConversationMirror.saveStatusAtom(
    event: VerifiedConversationEvent.MessageStatus, status: MirrorStatusRevision, atoms: List<LocalSendAtom>,
    existing: LocalSendAtom?, knownRow: TimelineMessage?,
) {
    val projected = knownRow?.let { ContextInjectionFilter.projectMessage(it) }
    val atom = existing ?: projected?.let {
        LocalSendAtom(event.conversationId, event.clientMessageId, it.parts, it.timestamp, bodyOrigin = it.bodyOrigin)
    } ?: return
    val updated = atom.identified(event.messageId).copy(
        status = status.status, statusRevision = status.revision, errorCode = status.errorCode, failure = status.failure,
    )
    saveSendAtoms(event.conversationId.value, atoms.filterNot { it.clientMessageId == updated.clientMessageId } + updated)
}

private fun EncryptedConversationMirror.updateStatusTimeline(id: String, messageId: String, status: MirrorStatusRevision, baseline: TimelinePage?) {
    val page = baseline ?: return
    val messages = page.messages.map { row ->
        if (row.id != messageId) row else row.copy(
            state = status.status.wireValue, errorCode = status.errorCode?.wireValue, clientMessageId = status.clientMessageId,
            generationId = status.generationId ?: row.generationId, failure = status.failure,
        )
    }
    saveTimeline(id, page.copy(messages = messages))
}

/** 已提交的正文照常交付。失败的媒体待办保留并封锁访问，下次提交或恢复时补做。 */
internal suspend fun EncryptedConversationMirror.applyPendingStreamMedia(media: HistoricalMediaPort) {
    if (!mediaTransitionsPending) return
    runWorkspaceOperation(onFailure = { failure ->
        if (failure is CancellationException) throw failure
        logRemoteRuntimeFailure("STREAM_MEDIA_TRANSITION_PENDING", failure)
    }) { applyPendingMediaTransitions(media) }
}

internal suspend fun EncryptedConversationMirror.drainMediaTransitions(media: HistoricalMediaPort) {
    while (true) {
        val keys = synchronized(this@drainMediaTransitions) {
            // 清空标记和检查队列使用写入待办的同一把锁，不覆盖随后提交的新待办。
            documents.keys("media-transition").sorted().also { mediaTransitionsPending = it.isNotEmpty() }
        }
        if (keys.isEmpty()) break
        // 一批只认证待办资源一次，批后再接续新提交的序号，避免逐条扫描变成平方成本。
        for (key in keys) {
            val pending = synchronized(this@drainMediaTransitions) {
                val value = read(key) ?: error("MEDIA_TRANSITION_INVALID")
                HistoricalMediaTransition(str(value, "conversationId"), str(value, "messageId"),
                    JsonFields.long(value, "revision"), JsonFields.strings(value, "attachmentIds"),
                    JsonFields.bool(value, "deleted") ?: error("MEDIA_TRANSITION_INVALID"))
            }
            media.applyTransition(pending)
            synchronized(this@drainMediaTransitions) { documents.transaction { documents.delete(key) } }
            documents.flush()
        }
    }
}
