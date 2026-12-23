package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.data.remote.isCumulativeTextPrefixOf
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.logRemoteRuntimeFailure
import kotlinx.coroutines.withContext

internal fun EncryptedConversationMirror.contentRevision(id: String,messageId: String): ContentRevision = read("event-revision:$id:$messageId")?.let {
    ContentRevision(JsonFields.long(it,"revision") ?: -1L,JsonFields.bool(it,"tombstoned") == true,JsonFields.strings(it,"deletedAttachmentIds"),JsonFields.bool(it,"snapshotDeleted") == true)
} ?: ContentRevision(-1L,false)
internal fun EncryptedConversationMirror.isTombstoned(id: String,messageId: String) = contentRevision(id,messageId).let { it.tombstoned || it.snapshotDeleted }
internal fun EncryptedConversationMirror.projectionRetraction(id: String, messageId: String): Long =
    read("projection-retraction:$id:$messageId")?.let { JsonFields.long(it,"revision") } ?: -1L

internal fun EncryptedConversationMirror.isProjectionRetracted(id: String, row: TimelineMessage): Boolean =
    row.bodyOrigin != MessageBodyOrigin.LOCAL_SUBMISSION &&
        projectionRetraction(id,row.id) >= row.bodyVisibilityRevision

/** 附件或工具更新无法解除已撤下正文的展示屏障。 */
internal fun EncryptedConversationMirror.incompleteBodyIsRetracted(id: String, row: TimelineMessage, previous: TimelineMessage?, pageRetraction: Long? = null): Boolean {
    if (!incompleteAssistantBody(row)) return false
    val retraction = maxOf(projectionRetraction(id,row.id), pageRetraction ?: -1L)
    return retraction >= (previous?.bodyVisibilityRevision ?: 0L)
}

internal suspend fun EncryptedConversationMirror.projectHistoricalPage(id: String, page: TimelinePage): TimelinePage = withContext(ioDispatcher) {
    if (page.messages.none { incompleteAssistantBody(it) || it.state == "STREAMING" || it.state.equals("FAILED",ignoreCase = true) }) {
        return@withContext page.copy(messages = ContextInjectionFilter.projectTimeline(page.messages))
    }
    synchronized(this@projectHistoricalPage) {
        documents.transaction {
            if (isConversationDeleted(id)) return@transaction TimelinePage(emptyList(), null, hasCompleteHistory = page.hasCompleteHistory)
            val baseline by lazy { timeline(id)?.messages.orEmpty().associateBy { it.id } }
            page.copy(messages = page.messages.mapNotNull { row -> projectPageMessage(id, page, row) { baseline[row.id] } })
        }
    }
}

private fun EncryptedConversationMirror.projectPageMessage(id: String, page: TimelinePage, row: TimelineMessage, stored: () -> TimelineMessage?): TimelineMessage? {
    if (row.conversationId?.value?.let { it != id } == true || isLateFailedStreaming(id,row)) return null
    val incomplete = incompleteAssistantBody(row)
    if (!incomplete && !row.state.equals("FAILED", ignoreCase = true)) return ContextInjectionFilter.projectMessage(row)
    if (row.id in page.deletedMessageIds || isTombstoned(id,row.id)) return null
    if (!incomplete) return ContextInjectionFilter.projectMessage(retainTimelineFailure(row, stored()))
    val previous = stored()
    if (incompleteBodyIsRetracted(id,row,previous,page.projectionRetractions[row.id])) return null
    return ContextInjectionFilter.projectMessage(row.copy(conversationId = ConversationId(id)).retainingVerifiedBody(previous))
}

internal fun EncryptedConversationMirror.projectionRetractionIds(id: String): List<String> =
    read("projection-retraction-index:$id")?.let { JsonFields.strings(it,"ids") }.orEmpty()

internal fun EncryptedConversationMirror.activeProjectionRetractions(
    id: String, messageIds: Collection<String>, findRow: (String) -> TimelineMessage?,
): Map<String, Long> = messageIds.mapNotNull { messageId ->
    val revision = projectionRetraction(id, messageId)
    if (revision < 0L) return@mapNotNull null
    val content = contentRevision(id, messageId)
    val currentRevision = retractionVisibilityRevision(findRow(messageId), content.revision)
    if (!content.tombstoned && !content.snapshotDeleted && revision >= currentRevision) messageId to revision else null
}.toMap()

internal fun EncryptedConversationMirror.retractProjection(id: String, retractions: Map<String, Long>): Set<String> = buildSet {
    if (retractions.isEmpty()) return@buildSet
    val ids = projectionRetractionIds(id).toMutableSet()
    val previousSize = ids.size
    retractions.forEach { (messageId, revision) ->
        val content = contentRevision(id, messageId)
        if (revision < 0L || content.tombstoned || content.snapshotDeleted) return@forEach
        val row = documents.readTimelineRow(id, messageId)
        if (revision < retractionVisibilityRevision(row, content.revision)) return@forEach
        val stored = projectionRetraction(id, messageId)
        if (revision > stored) documents.write("projection-retraction:$id:$messageId",encode(mapOf("revision" to revision)))
        ids.add(messageId)
        if (canReplaceProjection(row, revision, stored)) add(messageId)
    }
    if (ids.size != previousSize) documents.write("projection-retraction-index:$id",encode(mapOf("ids" to ids.toList())))
}

/** 兼容已绑定的旧发送记录。Remote 正文只接受明确且一致的身份关联。 */
private fun canReplaceProjection(row: TimelineMessage?, revision: Long, stored: Long): Boolean =
    revision >= stored && row != null && !row.isDeleted && row.bodyOrigin != MessageBodyOrigin.LOCAL_SUBMISSION

internal fun alignedUserUpsert(row: TimelineMessage, atoms: Collection<LocalSendAtom>): TimelineMessage? {
    val clientId = row.clientMessageId ?: return row
    if (!isUserSender(row.sender) || row.isDeleted) return row
    if (atoms.any { it.messageId == row.id && it.clientMessageId != clientId }) return null
    val atom = atoms.firstOrNull { it.clientMessageId == clientId } ?: return row
    if (atom.messageId == row.id || atom.matchesTimelineIdentity(row)) return row
    return legacyEcho(row, atom)
}

private fun legacyEcho(row: TimelineMessage, atom: LocalSendAtom): TimelineMessage? {
    if (row.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT || atom.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT) return null
    return atom.messageId?.let { row.copy(id = it) }?.takeIf(atom::matchesTimelineIdentity)
}

internal fun EncryptedConversationMirror.projectStoredEvent(event: VerifiedConversationEvent): VerifiedConversationEvent? {
    if (event !is VerifiedConversationEvent.ConversationsChanged && eventConversationId(event)?.let(::isConversationDeleted) == true) return null
    return when(event) {
        is VerifiedConversationEvent.TimelineUpsert -> projectUpsert(event)
        is VerifiedConversationEvent.TitleUpdated -> {
            val cleanTitle = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
            if (cleanTitle.isEmpty()) null else event.copy(newTitle = cleanTitle)
        }
        is VerifiedConversationEvent.TimelineTombstoned -> projectTombstone(event)
        is VerifiedConversationEvent.MessageStatus -> projectStatus(event)
        else -> event
    }
}

/** 共享提交按队列顺序交付。正文过时时，已生效的旧气泡撤回仍须单独送达窗口。 */
internal fun EncryptedConversationMirror.projectQueuedEvent(event: VerifiedConversationEvent): List<VerifiedConversationEvent> = synchronized(this) {
    if (event !is VerifiedConversationEvent.TimelineUpsert) return listOfNotNull(projectEvent(event))
    val conversation = event.message.conversationId ?: return listOfNotNull(projectEvent(event))
    val id = conversation.value
    if (isConversationDeleted(id)) return emptyList()
    val projected = projectUpsert(event, queued = true)
    if (event.projectionRetractions.isEmpty()) return listOfNotNull(projected)
    val stored = activeProjectionRetractions(id, event.projectionRetractions.keys) { documents.readTimelineRow(id, it) }
    val active = event.projectionRetractions.filter { (key, revision) -> revision >= 0 && revision <= (stored[key] ?: -1L) }
    if (projected is VerifiedConversationEvent.TimelineUpsert && !projected.message.isDeleted) {
        return listOf(projected.copy(projectionRetractions = active))
    }
    listOfNotNull(projected) + active.map { (messageId, revision) ->
        VerifiedConversationEvent.TimelineTombstoned(
            "retraction:${event.eventId}:$messageId", event.occurredAt, messageId, revision, conversation, projectionOnly = true,
        )
    }
}

internal fun EncryptedConversationMirror.projectUpsert(event: VerifiedConversationEvent.TimelineUpsert, queued: Boolean = false): VerifiedConversationEvent? {
    val id = event.message.conversationId?.value
    val rawMessage = if (id != null && isUserSender(event.message.sender) && event.message.clientMessageId != null) {
        alignedUserUpsert(event.message,loadSendAtoms(id)) ?: return null
    } else event.message
    if (id == null) return displayUpsert(event, rawMessage, id)
    val known = contentRevision(id, rawMessage.id)
    if (known.snapshotDeleted) {
        return event.copy(message = rawMessage.copy(parts = emptyList(), rawParts = null, state = "DELETED", failure = null,
            reasoning = emptyList(), executionSteps = emptyList(), timelineSteps = emptyList()))
    }
    if (event.revision == known.revision && known.tombstoned) {
        return VerifiedConversationEvent.TimelineTombstoned(event.eventId,event.occurredAt,rawMessage.id,event.revision,rawMessage.conversationId)
    }
    if (!acceptsBodyRevision(id, rawMessage, event, known, queued)) return null
    return displayUpsert(event, rawMessage, id)
}

private fun EncryptedConversationMirror.acceptsBodyRevision(
    id: String, rawMessage: TimelineMessage, event: VerifiedConversationEvent.TimelineUpsert, known: ContentRevision, queued: Boolean,
): Boolean {
    val revision = event.revision
    val visible = rawMessage.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE
    if (known.tombstoned && visible) return false
    if (revision < known.revision) {
        if (!canDeliverOlderUpsert(id, rawMessage, event, known.revision, visible, queued)) return false
    }
    return revision >= projectionRetraction(id, rawMessage.id) && !isLateFailedStreaming(id, rawMessage)
}

private fun EncryptedConversationMirror.canDeliverOlderUpsert(
    id: String, row: TimelineMessage, event: VerifiedConversationEvent.TimelineUpsert, currentRevision: Long, visible: Boolean, queued: Boolean,
): Boolean {
    if (!visible) return false
    val stored = documents.readTimelineRow(id, row.id) ?: return false
    if (stored.bodyOrigin == MessageBodyOrigin.UNVERIFIED) return true
    // 镜像可先于慢订阅者写入后续分片，仍允许同一回复的较早前缀依原顺序显示。
    return queued && event.presentationOrigin == StreamPresentationOrigin.LIVE && event.projectionRetractions.isEmpty() &&
        row.contentRevision == event.revision && stored.contentRevision == currentRevision && row.isCumulativeTextPrefixOf(stored)
}

private fun EncryptedConversationMirror.displayUpsert(event: VerifiedConversationEvent.TimelineUpsert, rawMessage: TimelineMessage, id: String?): VerifiedConversationEvent? {
    val body = if (id != null && (incompleteAssistantBody(rawMessage) || rawMessage.state.equals("FAILED", ignoreCase = true))) {
        val previous = timeline(id)?.messages?.firstOrNull { it.id == rawMessage.id }
        if (incompleteBodyIsRetracted(id,rawMessage,previous)) return null
        retainTimelineFailure(rawMessage.retainingVerifiedBody(previous),previous)
    } else rawMessage
    val projected = ContextInjectionFilter.projectMessage(body)
        ?: return if (rawMessage.conversationId == null) null else VerifiedConversationEvent.TimelineTombstoned(
            eventId = event.eventId,
            occurredAt = event.occurredAt,
            messageId = rawMessage.id,
            revision = event.revision,
            conversationId = rawMessage.conversationId,
            projectionOnly = true,
        )
    return if (id != null && event.revision == projectionRetraction(id,rawMessage.id)) null
    else if (projected == event.message) event else event.copy(message = projected)
}

internal fun EncryptedConversationMirror.projectTombstone(event: VerifiedConversationEvent.TimelineTombstoned): VerifiedConversationEvent? {
    val id = event.conversationId?.value ?: return event
    val content = contentRevision(id, event.messageId)
    if (!event.projectionOnly) return event.takeIf { it.revision >= content.revision }
    if (content.tombstoned || content.snapshotDeleted || event.revision < projectionRetraction(id, event.messageId)) return null
    val row = timeline(id)?.messages?.firstOrNull { it.id == event.messageId }
    return event.takeIf { it.revision >= retractionVisibilityRevision(row, content.revision) }
}

internal fun EncryptedConversationMirror.projectStatus(event: VerifiedConversationEvent.MessageStatus): VerifiedConversationEvent? {
    val id = event.conversationId.value
    val known = statusRevision(id,event.messageId)
    return when {
        known != null && !known.accepts(event) -> null
        isTombstoned(id,event.messageId) -> event.copy(failure = null)
        known != null && known.revision == event.revision -> event.copy(failure = known.failure)
        else -> event
    }
}

internal fun EncryptedConversationMirror.withDeletionBarrier(conversationId: String,atom: LocalSendAtom): LocalSendAtom {
    val messageId=atom.messageId ?: return atom
    val content=contentRevision(conversationId,messageId)
    return if (content.snapshotDeleted || atom.snapshotDeleted) atom.copy(parts=emptyList(),snapshotDeleted=true,failure=null)
    else if (content.tombstoned && content.revision >= atom.contentRevision) atom.copy(parts=emptyList(),
        contentRevision=content.revision,tombstoneRevision=content.revision,failure=null) else atom
}
internal fun EncryptedConversationMirror.saveContentRevision(id: String,messageId: String,revision: Long,tombstoned: Boolean,deletedAttachmentIds: List<String> = emptyList(),snapshotDeleted: Boolean = false) =
    documents.write("event-revision:$id:$messageId",encode(mapOf("revision" to revision,"tombstoned" to tombstoned,
        "deletedAttachmentIds" to deletedAttachmentIds,"snapshotDeleted" to (snapshotDeleted || contentRevision(id,messageId).snapshotDeleted))))

internal fun EncryptedConversationMirror.statusRevision(id: String,messageId: String): MirrorStatusRevision? = read("message-status:$id:$messageId")?.let {
    MirrorStatusRevision(decodeStatus(str(it,"status"))!!,JsonFields.long(it,"revision") ?: -1L,
        decodeAgentError(JsonFields.string(it,"errorCode")),decodeFailure(it),JsonFields.string(it,"generationId"),
        JsonFields.string(it,"clientMessageId")?.let(::ClientMessageId))
}

internal fun EncryptedConversationMirror.saveStatusRevision(id: String, messageId: String, status: MirrorStatusRevision) =
    documents.write("message-status:$id:$messageId",encode(mapOf(
        "status" to status.status.wireValue,"revision" to status.revision,"errorCode" to status.errorCode?.wireValue,
        "failure" to status.failure?.let(::encodeFailure),"generationId" to status.generationId,
        "clientMessageId" to status.clientMessageId?.value,
    )))

internal fun EncryptedConversationMirror.clearStatusFailure(id: String, messageId: String) {
    val status = statusRevision(id,messageId) ?: return
    if (status.failure != null) saveStatusRevision(id,messageId,status.copy(failure = null))
}

internal fun EncryptedConversationMirror.withDurableStatus(id: String, row: TimelineMessage): TimelineMessage {
    if (row.isDeleted) return row.copy(failure = null)
    val status = statusRevision(id,row.id)?.takeIf { it.matches(row.clientMessageId,row.generationId) } ?: return row
    return row.copy(
        state = status.status.wireValue,
        errorCode = status.errorCode?.wireValue,
        generationId = row.generationId ?: status.generationId,
        failure = if (status.status == AgentMessageStatus.FAILED) {
            val rowClientId = row.clientMessageId
            val rowGenerationId = row.generationId
            val belongsToRow = (rowClientId != null && rowClientId == status.clientMessageId) ||
                (rowGenerationId != null && rowGenerationId == status.generationId)
            preserveFailure(status.failure.takeIf { belongsToRow },row.failure.takeIf { row.state.equals("FAILED", ignoreCase = true) })
        } else null,
    )
}

private fun EncryptedConversationMirror.failedGenerationKey(id: String, generationId: String) =
    "failed-generation:$id:${SqliteConversationRecords.digest(generationId)}"

internal fun EncryptedConversationMirror.rememberFailedGeneration(id: String, generationId: String?) {
    if (generationId.isNullOrBlank()) return
    val key = failedGenerationKey(id,generationId)
    if (documents.read(key) == null) documents.write(key,encode(mapOf("failed" to true)))
}

internal fun isVerifiedTurnFailure(row: TimelineMessage): Boolean =
    row.failure != null && row.state.equals("FAILED", ignoreCase = true) && isAssistantSender(row.sender) &&
        row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !ContextInjectionFilter.isNonConversationalMessage(
            row.sender, row.isMeta, row.visibility, row.messageType,
        )

internal fun EncryptedConversationMirror.isLateFailedStreaming(id: String, row: TimelineMessage): Boolean =
    row.state == "STREAMING" && isAssistantSender(row.sender) && row.generationId?.takeIf(String::isNotBlank)?.let {
        documents.read(failedGenerationKey(id,it)) != null
    } == true

/** 保留已接收的正文，关闭失败轮次的流式占位。 */
internal fun EncryptedConversationMirror.settleFailedStreamingRow(id: String, row: TimelineMessage): TimelineMessage =
    if (isLateFailedStreaming(id,row)) row.copy(state = "CONFIRMED") else row

internal fun retainTimelineFailure(row: TimelineMessage, previous: TimelineMessage?): TimelineMessage {
    if (!row.state.equals("FAILED", ignoreCase = true) || previous == null ||
        !previous.state.equals("FAILED", ignoreCase = true) || previous.generationId != row.generationId
    ) return row
    return row.copy(failure = preserveFailure(row.failure, previous.failure))
}

/** 重连只核对同一镜像的实时窗口。已撤回、已删除和未核实的正文都不能作为认领证据。 */
internal suspend fun EncryptedConversationMirror.readPriorStreams(id: String): List<TimelineMessage> = withContext(ioDispatcher) {
    synchronized(this@readPriorStreams) {
        documents.transaction {
            if (isConversationDeleted(id)) return@transaction emptyList()
            val window = optionalStreamEvidence { historyWindows.load(id) } ?: return@transaction emptyList()
            val candidates = window.liveIds.filter {
                it.startsWith("remote-stream:") || it.startsWith("remote-stream-segment:") || it.startsWith("remote-acp-stream:")
            }
            if (candidates.isEmpty()) return@transaction emptyList()
            val ids = (window.recentIds + window.liveIds).distinct()
            val prior = (candidates + ids.filter { it.startsWith("remote-acp-user:") }).mapNotNull { priorRow(id, it) }
            if (prior.none { it.endsExecutionSegment }) return@transaction prior
            val boundaries = prior.mapTo(hashSetOf()) { it.id }
            val archives = (ids - boundaries).mapNotNull { priorRow(id, it) }.filter { it.executionPrefixIds.isNotEmpty() }
            prior + archives
        }
    }
}

private fun EncryptedConversationMirror.priorRow(id: String, key: String): TimelineMessage? = optionalStreamEvidence {
    val row = documents.readTimelineRow(id, key) ?: return@optionalStreamEvidence null
    if (isTombstoned(id, key) || isProjectionRetracted(id, row)) null else ContextInjectionFilter.projectMessage(row)
}

private inline fun <T> optionalStreamEvidence(read: () -> T?): T? = try {
    read()
} catch (failure: MirrorRecordCorruptionException) {
    logRemoteRuntimeFailure("STREAM_EVIDENCE_UNAVAILABLE", failure)
    null
}
