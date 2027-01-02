package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.*

/** 快照没有单条删除修订，按身份持久保存删除事实，不能借用分页摘要排序。 */
internal fun EncryptedConversationMirror.rememberSnapshotDeletions(conversationId: String,page: TimelinePage) {
    val deletedRows=page.messages.filter { it.isDeleted }.associateBy { it.id }
    (page.deletedMessageIds + deletedRows.keys).forEach { messageId ->
        rememberSnapshotDeletion(conversationId, messageId, deletedRows[messageId])
    }
}

private fun EncryptedConversationMirror.rememberSnapshotDeletion(id: String, messageId: String, row: TimelineMessage?) {
    check(row?.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
    val atoms = loadSendAtoms(id)
    val existing = atoms.firstOrNull { it.messageId == messageId || it.clientMessageId == row?.clientMessageId }
    val clientId = row?.clientMessageId
    check(existing == null || clientId == null || existing.clientMessageId == clientId) { "MESSAGE_ID_CONFLICT" }
    val legacy = legacySent(id)
    val content = contentRevision(id, messageId)
    val parts = row?.parts.orEmpty() + documents.readTimelineRow(id, messageId)?.parts.orEmpty() +
        legacy.filter { it.id == messageId }.flatMap { it.parts } + existing?.parts.orEmpty()
    val deletedMedia = (content.deletedAttachmentIds + attachmentIds(parts)).distinct()
    // 屏障先落盘；后续正文清理失败时，同一快照仍可重试完成清理。
    saveContentRevision(id, messageId, content.revision, content.tombstoned, deletedMedia, snapshotDeleted = true)
    clearStatusFailure(id, messageId)
    enqueueMediaTransition(id, messageId, null, deletedMedia, true)
    deleteSnapshotAtom(id, messageId, row, atoms, existing)
    if (legacy.any { it.id == messageId }) saveLegacySent(id, legacy.filterNot { it.id == messageId })
    removeSnapshotRow(id, messageId)
    removeRetainedHistory(id, messageId)
}

private fun EncryptedConversationMirror.deleteSnapshotAtom(
    id: String, messageId: String, row: TimelineMessage?, atoms: List<LocalSendAtom>, existing: LocalSendAtom?,
) {
    val clientId = existing?.clientMessageId ?: row?.clientMessageId ?: return
    if (existing == null && !isUserSender(row?.sender)) return
    val atom = existing ?: LocalSendAtom(ConversationId(id), clientId, emptyList(), row?.timestamp ?: 0L)
    val deleted = atom.identified(messageId, row?.batchId ?: existing?.batchId).copy(parts = emptyList(), snapshotDeleted = true)
    saveSendAtoms(id, atoms.filterNot { it.clientMessageId == clientId } + deleted)
}

internal fun EncryptedConversationMirror.projectTimelineRows(
    conversationId: String, canonical: TimelinePage, legacy: List<TimelineMessage>,
    atoms: List<LocalSendAtom>, storedDiffs: Map<String, TurnFileChangeSummary>, indexedWindow: Boolean = false,
): TimelinePage {
    val rows = legacy.associateByTo(linkedMapOf()) { it.id }
    canonical.messages.forEach { rows[it.id]=it }
    val deletedIds = canonical.deletedMessageIds + canonical.messages.filter { it.isDeleted ||
        contentRevision(conversationId,it.id).snapshotDeleted }.map { it.id }
    val retractionIds = if (indexedWindow) canonical.projectionRetractions.keys else projectionRetractionIds(conversationId)
    val retractions = activeProjectionRetractions(conversationId, rows.keys + retractionIds - deletedIds) {
        rows[it] ?: documents.readTimelineRow(conversationId, it)
    }
    val visible = rows.values.filterNot { it.id in deletedIds || isTombstoned(conversationId,it.id) ||
        (it.id in retractions && it.bodyOrigin != MessageBodyOrigin.LOCAL_SUBMISSION) }
        .map { settleFailedStreamingRow(conversationId,withDurableStatus(conversationId,it)) }
    val merged = mergeLocalSendAtoms(visible,atoms.map { withDeletionBarrier(conversationId,it) },
        completeHistory = canonical.hasCompleteHistory)
    // 保留磁盘原文，输出时净化；轮次文件变动以磁盘仲裁结果为准，包括显式空补丁。
    return canonical.copy(messages=ContextInjectionFilter.projectTimeline(merged),
        deletedMessageIds=deletedIds,projectionRetractions=retractions,
        turnFileChanges=canonical.turnFileChanges + storedDiffs)
}

/** 只比较明确单条正文版本。Remote 回声和缺少正文的快照不能删除本机附件。 */
internal fun EncryptedConversationMirror.reconcileSnapshotContent(id: String, page: TimelinePage): TimelinePage {
    val atoms by lazy { loadSendAtoms(id).associateByTo(linkedMapOf()) { it.clientMessageId } }
    val changed = linkedMapOf<ClientMessageId, LocalSendAtom>()
    val messages = page.messages.claimUserEchoes(atoms.values.toList(), page.hasCompleteHistory).mapNotNull { incoming ->
        val find = { row: TimelineMessage ->
            if (isUserSender(row.sender)) matchingSnapshotAtom(row, page, atoms.values) else null
        }
        reconcileSnapshotRow(id, page, incoming, find) { atom ->
            atoms[atom.clientMessageId] = atom
            changed[atom.clientMessageId] = atom
        }
    }
    if (changed.isNotEmpty()) saveSendAtoms(id, changed.values.toList())
    return page.copy(messages = messages)
}

private fun matchingSnapshotAtom(
    row: TimelineMessage, page: TimelinePage, atoms: Collection<LocalSendAtom>,
): LocalSendAtom? = atoms.singleOrNull { candidate ->
    candidate.matchesTimelineIdentity(row) &&
        (candidate.messageId == row.id || page.messages.count(candidate::matchesTimelineIdentity) == 1)
}

private fun EncryptedConversationMirror.reconcileSnapshotRow(
    id: String, page: TimelinePage, incoming: TimelineMessage,
    findAtom: (TimelineMessage) -> LocalSendAtom?, updateAtom: (LocalSendAtom) -> Unit,
): TimelineMessage? {
    if (incoming.isDeleted) return incoming
    check(incoming.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
    val previous = documents.readTimelineRow(id, incoming.id)
    if (isLateFailedStreaming(id, incoming)) return previous?.takeIf { it.generationId == incoming.generationId }
    if (incompleteBodyIsRetracted(id, incoming, previous, page.projectionRetractions[incoming.id])) return previous
    val row = retainTimelineFailure(incoming.retainingVerifiedBody(previous).retainingTimelineEvidence(previous), previous)
    val content = contentRevision(id, row.id)
    if (content.snapshotDeleted) return row
    if (needsVerifiedSnapshotBody(row, content)) return previous ?: row
    return reconcileVerifiedSnapshotRow(id, row, previous, content, findAtom(row), updateAtom)
}

private fun needsVerifiedSnapshotBody(row: TimelineMessage, content: ContentRevision): Boolean =
    row.bodyOrigin == MessageBodyOrigin.UNVERIFIED ||
        content.tombstoned && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE

private fun EncryptedConversationMirror.reconcileVerifiedSnapshotRow(
    id: String, row: TimelineMessage, previous: TimelineMessage?, content: ContentRevision,
    atom: LocalSendAtom?, updateAtom: (LocalSendAtom) -> Unit,
): TimelineMessage {
    val revision = row.contentRevision
    val verifiesOldBody = previous?.bodyOrigin == MessageBodyOrigin.UNVERIFIED &&
        row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !content.tombstoned
    retainedSnapshotRow(row, previous, content, atom, verifiesOldBody)?.let { return it }
    if (isProjectionRetracted(id, row)) return previous ?: row
    if (retractHiddenSnapshot(id, row, revision)) return previous ?: row
    reconcileSnapshotSendAtom(id, row, previous, content, atom, verifiesOldBody, updateAtom)
    return row
}

private fun EncryptedConversationMirror.retractHiddenSnapshot(id: String, row: TimelineMessage, revision: Long?): Boolean {
    if (ContextInjectionFilter.projectMessage(row) != null) return false
    if (revision != null) retractProjection(id, mapOf(row.id to revision))
    return true
}

private fun EncryptedConversationMirror.reconcileSnapshotSendAtom(
    id: String, row: TimelineMessage, previous: TimelineMessage?, content: ContentRevision,
    atom: LocalSendAtom?, verifiesOldBody: Boolean, updateAtom: (LocalSendAtom) -> Unit,
) {
    val revision = row.contentRevision
    val identityOnly = atom?.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE
    if (atom != null && (revision != null || identityOnly)) {
        atom.reconcileTimelineBody(row).takeUnless { it == atom }?.let(updateAtom)
    }
    if (revision != null && (revision > content.revision || verifiesOldBody)) {
        saveSnapshotContentRevision(id, row, revision, previous, content, identityOnly)
    }
}

private fun EncryptedConversationMirror.saveSnapshotContentRevision(
    id: String, row: TimelineMessage, revision: Long, previous: TimelineMessage?,
    content: ContentRevision, identityOnly: Boolean,
) {
    saveContentRevision(id, row.id, revision, false)
    if (identityOnly) return
    val current = attachmentIds(row.parts)
    val removed = (attachmentIds(previous?.parts.orEmpty()) + content.deletedAttachmentIds).distinct() - current.toSet()
    enqueueMediaTransition(id, row.id, revision, removed, true)
    enqueueMediaTransition(id, row.id, revision, current, false)
}

internal fun EncryptedConversationMirror.resolveQuery(conversationId: String, clientMessageId: ClientMessageId, identified: TimelineMessage): TimelineMessage {
    val canonical = reconcileSnapshotContent(conversationId, TimelinePage(listOf(identified),null)).messages.singleOrNull()
        ?.takeUnless { incompleteAssistantBody(identified) && isProjectionRetracted(conversationId,it) }
        ?: identified.copy(parts = emptyList(),rawParts = null,isMeta = true)
    val atoms = loadSendAtoms(conversationId)
    val original = atoms.singleOrNull { it.clientMessageId == clientMessageId && it.matchesTimelineIdentity(identified) }
    val resolved = if (original == null || original.isDeleted) canonical
        else acceptQueryAtom(conversationId, atoms, original, identified, canonical)
    if (contentRevision(conversationId,identified.id).snapshotDeleted || original?.isDeleted == true) {
        return identified.copy(parts = emptyList(),rawParts = null,state = "DELETED")
    }
    return ContextInjectionFilter.projectMessage(resolved) ?: resolved.copy(parts = emptyList(),rawParts = null,isMeta = true)
}

private fun EncryptedConversationMirror.acceptQueryAtom(
    conversationId: String, atoms: List<LocalSendAtom>, original: LocalSendAtom, identified: TimelineMessage, canonical: TimelineMessage,
): TimelineMessage {
    val accepted = original.reconcileTimelineBody(identified)
    if (accepted != original) saveSendAtoms(conversationId, atoms.map { if (it == original) accepted else it })
    val saved = loadSendAtoms(conversationId).filter { it.clientMessageId == original.clientMessageId }
    return mergeLocalSendAtoms(listOf(canonical), saved).firstOrNull { it.id == identified.id } ?: canonical
}

internal fun EncryptedConversationMirror.readCheckpointTimeline(id: String): TimelinePage? {
    if (isConversationDeleted(id)) return null
    val window = historyWindows.read(id) ?: return timeline(id)
    val slice = historyWindows.recentSlice(id, window, online = false)
    val ids = window.checkpointIds()
    return slice.metadata.copy(messages = readWindowRows(id, ids),
        hasCompleteHistory = slice.metadata.hasCompleteHistory && ids == slice.ids)
}

internal fun EncryptedConversationMirror.projectHistorySlice(id: String, slice: MirrorHistorySlice, recent: Boolean): TimelinePage {
    val rows = readWindowRows(id, slice.ids)
    val page = slice.metadata.copy(messages = rows, deletedMessageIds = slice.metadata.deletedMessageIds + storedDeletedIds(id))
    val ids = slice.ids.toHashSet()
    val storedIds by lazy { JsonFields.strings(documents.readTimelineIndex(id), "recordIndex").toHashSet() }
    val legacy = legacySent(id).filter { it.id in ids || recent && it.id !in storedIds }
    val generations = rows.mapNotNullTo(mutableSetOf()) { it.generationId } + page.turnFileChanges.keys
    val (atoms, outside) = loadSendAtoms(id).partition { atom ->
        atom.messageId in ids || rows.any(atom::matchesTimelineIdentity) ||
            atom.generationId in generations || recent && atom.messageId !in storedIds
    }
    val projected = projectTimelineRows(id, page, legacy, atoms, turnFileChanges.read(id, generations), indexedWindow = true)
        .withExecutionEvents(id, recent)
    val result = projected.withVisibleTurnStarts(slice.ids)
    if (!recent || page.nextCursor == null || outside.isEmpty()) return result
    // 只传递索引已确认的旧消息编号，避免工作台重新补出旧页提问或额外读取旧页正文。
    return result.copy(olderSendMessageIds = outside.mapNotNullTo(hashSetOf()) { it.messageId })
}

private fun EncryptedConversationMirror.readWindowRows(id: String, ids: List<String>) = readLocalTimelineRecord(true) {
    ids.mapNotNull { messageId -> documents.readTimelineRow(id, messageId) }
}

private fun EncryptedConversationMirror.storedDeletedIds(id: String): Set<String> = JsonFields.strings(documents.readTimelineIndex(id), "deletedMessageIds").toSet()

internal fun EncryptedConversationMirror.patchHistoryPage(
    id: String, page: TimelinePage, window: MirrorHistoryWindow?, readVersion: Long, preserveExistingRows: Boolean = false,
): TimelinePage {
    val incoming = page.messages.map { row ->
        check(row.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
        row.copy(conversationId = ConversationId(id))
    }
    retractProjection(id, page.projectionRetractions)
    val candidates = if (preserveExistingRows) incoming.mapNotNull { reconcileOlderRow(id, it) } else incoming
    val canonical = reconcileSnapshotContent(id, page.copy(messages = candidates))
    rememberSnapshotDeletions(id, canonical)
    val removed = storedDeletedIds(id) + canonical.deletedMessageIds + canonical.messages.filter { it.isDeleted }.map { it.id }
    val rows = canonical.messages.filterNot { it.id in removed || isTombstoned(id, it.id) }
    val fields = mutableMapOf<String, Any?>("deletedMessageIds" to removed.toList())
    if (window != null) {
        fields["revision"] = window.snapshotRevision
        fields["hasCompleteHistory"] = window.hasCompleteHistory
        historyWindows.save(id, window)
    }
    rows.filter(::isVerifiedTurnFailure).forEach { rememberFailedGeneration(id, it.generationId) }
    documents.patchTimeline(id, fields, rows.associate { it.id to message(settleFailedStreamingRow(id, it)) }, removed)
    turnFileChanges.saveHistory(id, canonical.turnFileChanges, readVersion)
    saveExecutionEvents(id, canonical, recentCandidate = !preserveExistingRows)
    return canonical.copy(messages = incoming)
}

private fun EncryptedConversationMirror.reconcileOlderRow(id: String, incoming: TimelineMessage): TimelineMessage? {
    if (incoming.isDeleted) return incoming
    val previous = documents.readTimelineRow(id, incoming.id)
    if (previous == null || previous.bodyOrigin == MessageBodyOrigin.UNVERIFIED) return incoming
    return previous.addingOlderTimelineEvidence(incoming).takeUnless { it == previous }
}

private fun EncryptedConversationMirror.removeSnapshotRow(id: String, messageId: String) {
    val meta = documents.readTimelineIndex(id) ?: return
    val removed = JsonFields.strings(meta, "deletedMessageIds").toSet() + messageId
    documents.patchTimeline(id, mapOf("deletedMessageIds" to removed.toList()), emptyMap(), setOf(messageId))
}

private fun EncryptedConversationMirror.writeTimeline(id: String, page: TimelinePage) = documents.write("timeline:$id", encode(mapOf(
    "revision" to page.snapshotRevision,
    "deletedMessageIds" to page.deletedMessageIds.toList(),
    "hasCompleteHistory" to page.hasCompleteHistory,
    "messages" to page.messages.map(::message),
)))

internal fun EncryptedConversationMirror.decodeTimeline(document: JsonValue.JObject) = TimelinePage(
    messages = JsonFields.objects(document, "messages").map(::decodeMessage),
    nextCursor = null,
    snapshotRevision = JsonFields.long(document, "revision"),
    deletedMessageIds = JsonFields.strings(document, "deletedMessageIds").toSet(),
    // 旧镜像和旧快照缺少完整性记录，保留原消息供离线回退。
    hasCompleteHistory = JsonFields.bool(document, "hasCompleteHistory") ?: false,
)

internal fun EncryptedConversationMirror.readStoredTimeline(id: String, reportLocalFailure: Boolean = false): TimelinePage? {
    if (isConversationDeleted(id)) return null
    val page = readLocalTimelineRecord(reportLocalFailure) { read("timeline:$id")?.let(::decodeTimeline) } ?: return null
    return page.copy(messages = page.messages.map { settleFailedStreamingRow(id, it) }.inTimelineOrder())
}

private fun EncryptedConversationMirror.saveExecutionEvents(id: String, page: TimelinePage, recentCandidate: Boolean) =
    page.executionEvents.filter { it.conversationId.value == id }.forEach { executionEvents.save(it, recentCandidate) }

internal fun EncryptedConversationMirror.readSendAtoms(conversationId: String): List<LocalSendAtom> =
    if (isConversationDeleted(conversationId)) emptyList() else read("send-atoms:$conversationId")?.let { doc ->
        check(JsonFields.int(doc,"version") == 1) { "MIRROR_VERSION_UNSUPPORTED" }
        JsonFields.objects(doc,"atoms").map(::decodeSendAtom).also { atoms ->
            check(atoms.all { it.conversationId.value == conversationId } && atoms.map { it.clientMessageId }.distinct().size == atoms.size) { "MIRROR_CORRUPTED" }
        }.map { withDeletionBarrier(conversationId,it) }.withGenerationFacts(conversationId) { read("generation-facts")?.let(::messageGenerations).orEmpty() }
    }.orEmpty()

/** 磁盘上先到的事件修订优先，较晚的 HTTP 回执不能倒退 Agent 状态或撤销删除。 */
internal fun EncryptedConversationMirror.writeSendAtoms(conversationId: String, atoms: List<LocalSendAtom>): Unit = documents.transaction {
    if (isConversationDeleted(conversationId)) return@transaction
    require(atoms.all { it.conversationId.value == conversationId }) { "MESSAGE_CONVERSATION_CONFLICT" }
    require(atoms.map { it.clientMessageId }.distinct().size == atoms.size) { "MESSAGE_ID_CONFLICT" }
    val merged=loadSendAtoms(conversationId).associateByTo(linkedMapOf()) { it.clientMessageId }
    val baseline by lazy { documents.submissionBoundary(conversationId, historyWindows.read(conversationId)) }
    atoms.forEach { incoming ->
        merged[incoming.clientMessageId] = merged[incoming.clientMessageId]?.let { mergeMirrorSendAtom(it, incoming) }
            ?: incoming.copy(sentAfterSequence = incoming.sentAfterSequence ?: baseline)
    }
    merged.replaceAll { _,atom -> withDeletionBarrier(conversationId,atom) }
    val serverIds=merged.values.mapNotNull { it.messageId }
    check(serverIds.all { it.isNotBlank() } && serverIds.distinct().size == serverIds.size) { "MESSAGE_ID_CONFLICT" }
    documents.write("send-atoms:$conversationId",encode(mapOf("version" to 1,"atoms" to merged.values.map(::encodeSendAtom))))
}

internal fun EncryptedConversationMirror.knownMediaMessages(id: String, rows: List<TimelineMessage>): List<TimelineMessage> {
    val clients = rows.mapNotNullTo(hashSetOf()) { it.clientMessageId }
    val saved = loadSendAtoms(id).filterNot { it.clientMessageId in clients }.mapNotNull { it.recoverableMediaMessage() }
    return (rows + saved).mapNotNull { row ->
        check(row.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
        val attachments = row.parts.filterIsInstance<MessagePart.Attachment>()
        if (row.isDeleted || attachments.isEmpty()) null else row.copy(conversationId = ConversationId(id), parts = attachments)
    }
}

internal fun EncryptedConversationMirror.persistTimeline(id: String, page: TimelinePage, turnFileChangeReadVersion: Long?) {
    if (isConversationDeleted(id)) return
    retractProjection(id,page.projectionRetractions)
    val previous = timeline(id)
    val canonical=reconcileSnapshotContent(id,page.copy(messages=page.messages.map { message ->
        check(message.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
        message.copy(conversationId=ConversationId(id))
    }))
    rememberSnapshotDeletions(id,canonical)
    val rows = previous?.messages.orEmpty().associateByTo(linkedMapOf()) { it.id }
    canonical.messages.forEach { rows[it.id] = it }
    val retained = rows.values.filterNot { it.isDeleted || isTombstoned(id,it.id) }
    retained.filter(::isVerifiedTurnFailure).forEach { rememberFailedGeneration(id,it.generationId) }
    writeTimeline(id,canonical.copy(messages=retained.map { settleFailedStreamingRow(id,it) }.inTimelineOrder(),
        deletedMessageIds=canonical.deletedMessageIds + previous?.deletedMessageIds.orEmpty() + canonical.messages.filter { it.isDeleted }.map { it.id }))
    turnFileChanges.saveHistory(id, page.turnFileChanges, turnFileChangeReadVersion)
    saveExecutionEvents(id, page, recentCandidate = page.hasRecentHistory)
}
