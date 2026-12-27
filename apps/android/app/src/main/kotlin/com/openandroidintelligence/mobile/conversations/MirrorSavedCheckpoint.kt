package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*

private val MIRROR_MEDIA_DIGEST = Regex("sha256:[0-9a-f]{64}")

/** 删除事实、消息与生成轮次的关联须和事件游标同事务提交。 */
internal fun EncryptedConversationMirror.saveGenerationFacts(confirmedCancellations: List<SavedCancellation> = emptyList(), associations: List<SavedMessageGeneration> = emptyList()) {
    val old=read("generation-facts")
    val knownCancellations=old?.let(::cancellations).orEmpty()
    val knownLinks=old?.let(::messageGenerations).orEmpty()
    val cancelled=(knownCancellations+confirmedCancellations).distinct().filterNot { isConversationDeleted(it.conversationId) }
    val links=linkedMapOf<Pair<String,String>,SavedMessageGeneration>()
    (knownLinks+associations).filterNot { isConversationDeleted(it.conversationId) }.forEach { link ->
        val key=link.conversationId to link.messageId
        if (link.revision > (links[key]?.revision ?: Long.MIN_VALUE)) links[key]=link
    }
    if (cancelled == knownCancellations && links.values.toList() == knownLinks) return
    documents.write("generation-facts",encode(mapOf(
        "cancellations" to cancelled.map { mapOf("conversationId" to it.conversationId,"generationId" to it.generationId) },
        "messageGenerations" to links.values.map { mapOf("conversationId" to it.conversationId,"messageId" to it.messageId,"generationId" to it.generationId,"revision" to it.revision) })))
}
private fun EncryptedConversationMirror.sanitize(checkpoint: WorkbenchCheckpoint): WorkbenchCheckpoint {
    val removed=checkpoint.threadId?.let(::isConversationDeleted) == true
    val projectedMessages = ContextInjectionFilter.projectTimeline(
        checkpoint.messages.filterNot { row ->
            (row.conversationId?.value ?: checkpoint.threadId)?.let(::isConversationDeleted) == true
        },
    )
    return checkpoint.copy(
        threads=checkpoint.threads.filterNot { isConversationDeleted(it.id.value) }
            .map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) },
        threadId=checkpoint.threadId.takeUnless { removed },
        title=if (removed) "" else ContextInjectionFilter.sanitizeTitleText(checkpoint.title),
        messages=projectedMessages,
        revisions=if (removed) emptyMap() else checkpoint.revisions,
        submission=checkpoint.submission?.takeUnless { it.conversationId?.let(::isConversationDeleted) == true },
        composerDrafts=checkpoint.composerDrafts.filterNot { it.threadId?.let(::isConversationDeleted) == true },
        pendingSubmissions=checkpoint.pendingSubmissions.filterNot { it.conversationId?.let(::isConversationDeleted) == true },
        localRecoveryDrafts=checkpoint.localRecoveryDrafts.filterNot { isConversationDeleted(it.conversationId) },
        failedDraftCreations=checkpoint.failedDraftCreations.filterNot {
            it.submission.conversationId?.let(::isConversationDeleted) == true || isDeletedSubmission(it.submission)
        },
        batches=checkpoint.batches.filterNot { isConversationDeleted(it.conversationId) },
        cancellations=checkpoint.cancellations.filterNot { isConversationDeleted(it.conversationId) },
        messageGenerations=checkpoint.messageGenerations.filterNot { isConversationDeleted(it.conversationId) },
        pendingFolderAssignments=checkpoint.pendingFolderAssignments.filterNot { isConversationDeleted(it.conversationId) },
        deletedThreadIds=checkpoint.deletedThreadIds+documents.keys("deleted-conversation").map { it.removePrefix("deleted-conversation:") },
    )
}
internal fun EncryptedConversationMirror.writeCheckpoint(checkpoint: WorkbenchCheckpoint): Unit = documents.transaction {
    val hadGlobalHistory=storedThreads() != null
    checkpoint.deletedThreadIds.filterNot(::isConversationDeleted).forEach(::deleteConversation)
    val rawMessages = checkpoint.messages
    val checkpoint=sanitize(checkpoint.copy(messages = emptyList()))
    saveGenerationFacts(checkpoint.cancellations,checkpoint.messageGenerations)
    // 旧的工作台只为缺少历史的镜像补一次目录。
    if (checkpoint.threadsHydrated && !hadGlobalHistory) saveThreads(checkpoint.threads,checkpoint.threadsSnapshotRevision)
    lastThreads=threads() ?: lastThreads
    saveOrganization(checkpoint.organization)
    val s = checkpoint.submission?.takeUnless(::isDeletedSubmission)
    documents.write("workbench",encode(mapOf("version" to 3,"threads" to lastThreads.map(::encodeThread),"threadId" to checkpoint.threadId,
        "organization" to encodeOrganization(organization()),"threadsSnapshotRevision" to threadsSnapshotRevision(),"deletedThreadIds" to checkpoint.deletedThreadIds.toList(),
        "cancellations" to checkpoint.cancellations.map { mapOf("conversationId" to it.conversationId,"generationId" to it.generationId) },
        "messageGenerations" to checkpoint.messageGenerations.map { mapOf("conversationId" to it.conversationId,"messageId" to it.messageId,"generationId" to it.generationId,"revision" to it.revision) },
        "pendingFolderAssignments" to checkpoint.pendingFolderAssignments.map { mapOf("conversationId" to it.conversationId,"folderId" to it.folderId) },
        "pendingConversationCreation" to checkpoint.pendingConversationCreation?.let {
            mapOf("clientId" to it.clientId,"folderId" to it.folderId,"mayHaveBeenSent" to it.mayHaveBeenSent) },
        "title" to checkpoint.title,"messages" to rawMessages.filterNot { row ->
            val id = row.conversationId?.value ?: checkpoint.threadId
            id != null && (isConversationDeleted(id) || isTombstoned(id,row.id))
        }.map(::message),"revisions" to checkpoint.revisions,"draft" to checkpoint.draft,
        "draftRevision" to checkpoint.draftRevision,"draftVersion" to checkpoint.draftVersion,"draftExplicit" to checkpoint.draftExplicit,
        "composerDrafts" to checkpoint.composerDrafts.map { draft -> mapOf("threadId" to draft.threadId,
            "text" to draft.text,"revision" to draft.revision,"explicit" to draft.explicit,"attachments" to draft.attachments.map(::encodeCheckpointAttachment)) },
        "pendingSubmissions" to checkpoint.pendingSubmissions.map(::encodeSavedSubmission),
        "localRecoveryDrafts" to checkpoint.localRecoveryDrafts.map(::encodeLocalRecoveryDraft),
        "failedDraftCreations" to checkpoint.failedDraftCreations.map(::encodeFailedDraftCreation),
        "attachments" to checkpoint.attachments.map(::encodeCheckpointAttachment),"renamed" to checkpoint.renamedThreads.toList(),
        "events" to checkpoint.eventIds.toList(),"batches" to checkpoint.batches.map { b -> mapOf("batchId" to b.batchId,"conversationId" to b.conversationId,"sealed" to b.sealed,"members" to b.messages.map { cleanOutgoing(b.conversationId,it) }.map { m -> mapOf("id" to m.clientMessageId.value,"text" to m.text,"attachmentIds" to m.attachmentIds,"command" to m.command?.let { parts(listOf(it)).single() }) }) },"submission" to s?.let(::encodeSavedSubmission))))
}
internal fun EncryptedConversationMirror.loadCheckpoint(includeTimeline: Boolean): WorkbenchCheckpoint? = documents.transaction {
    val facts=read("generation-facts")
    val o = readIndexedCheckpoint() ?: return@transaction facts?.let {
        WorkbenchCheckpoint(threads().orEmpty(),null,"",emptyList(),emptyMap(),"",0,emptyList(),null,emptySet(),emptySet(),
            cancellations=cancellations(it).filterNot { fact -> isConversationDeleted(fact.conversationId) },
            messageGenerations=messageGenerations(it).filterNot { link -> isConversationDeleted(link.conversationId) })
    }
    val version = JsonFields.int(o, "version")
    check(version != null && version in 1..3) { "MIRROR_VERSION_UNSUPPORTED" }
    val checkpoint = readCheckpointState(o, facts)
    checkpoint.messages.groupBy { it.conversationId?.value ?: checkpoint.threadId }.forEach { (id,rows) ->
        id?.let { rememberSnapshotDeletions(it,TimelinePage(rows,null)) }
    }
    retainUnverifiedCheckpointRows(checkpoint)
    recoverSavedOriginals(checkpoint, seedMissing = version == 1)
    if (version == 1) save(checkpoint)
    val latestPage = checkpoint.threadId?.takeIf { includeTimeline }?.let(::readCheckpointTimeline)
    restoreCheckpointTimeline(checkpoint, latestPage)
}

private fun EncryptedConversationMirror.readIndexedCheckpoint(): JsonValue.JObject? = documents.readWorkbenchCheckpoint { doc, ids ->
    val id = JsonFields.string(doc, "threadId") ?: return@readWorkbenchCheckpoint ids
    val window = historyWindows.read(id) ?: return@readWorkbenchCheckpoint ids
    // 已在会话镜像中的旧行按下拉读取；没有对应记录的检查点行仍可恢复。
    val recent = window.checkpointIds().toSet()
    val stored = JsonFields.strings(documents.readTimelineIndex(id), "recordIndex").toSet()
    ids.filter { it in recent || it !in stored }
}?.let { bytes ->
    try { obj(Json.parse(bytes.decodeToString())) } finally { bytes.fill(0) }
}

private fun EncryptedConversationMirror.readCheckpointState(doc: JsonValue.JObject, facts: JsonValue.JObject?): WorkbenchCheckpoint {
    val currentThreads = threads()
    lastThreads = currentThreads ?: JsonFields.objects(doc, "threads").map(::decodeThread).filterNot { isConversationDeleted(it.id.value) }
    val savedOrganization = JsonFields.obj(JsonFields.field(doc, "organization"))?.let(::decodeOrganization) ?: ConversationOrganization()
    val organization = organization().takeIf { it.revision >= savedOrganization.revision } ?: savedOrganization
    val revision = if (currentThreads != null) threadsSnapshotRevision() else JsonFields.long(doc, "threadsSnapshotRevision")
    return decodeWorkbenchCheckpoint(doc, lastThreads, organization, revision, facts)
}

private fun EncryptedConversationMirror.restoreCheckpointTimeline(checkpoint: WorkbenchCheckpoint, latestPage: TimelinePage?): WorkbenchCheckpoint {
    val latestRows = latestPage?.messages.orEmpty()
    val rows = checkpoint.messages.associateByTo(linkedMapOf()) { it.id }
    latestRows.forEach { row -> rows[row.id] = row }
    val revisions = checkpoint.revisions.toMutableMap()
    checkpoint.messages.filter { it.bodyOrigin == MessageBodyOrigin.UNVERIFIED }.forEach { revisions.remove(it.id) }
    latestRows.forEach { row ->
        if (row.bodyOrigin == MessageBodyOrigin.UNVERIFIED) revisions.remove(row.id)
        else row.contentRevision?.let { revision -> revisions[row.id]=maxOf(revisions[row.id] ?: -1L,revision) }
    }
    return sanitize(checkpoint.copy(
        messages = rows.values.mapNotNull { restoreCheckpointRow(checkpoint.threadId, it) }, revisions = revisions,
        submission = checkpoint.submission?.takeUnless(::isDeletedSubmission),
        batches = checkpoint.batches.map { batch -> batch.copy(messages = batch.messages.map { cleanOutgoing(batch.conversationId, it) }) },
        hasCompleteHistory = latestPage?.hasCompleteHistory == true,
    ))
}

private fun EncryptedConversationMirror.restoreCheckpointRow(threadId: String?, row: TimelineMessage): TimelineMessage? {
    if (row.isDeleted) return null
    val id = row.conversationId?.value ?: threadId ?: return row
    if (isTombstoned(id, row.id) || isProjectionRetracted(id, row)) return null
    return settleFailedStreamingRow(id, row)
}

private fun EncryptedConversationMirror.isDeletedSubmission(submission: SavedSubmission): Boolean = submission.conversationId?.let { id ->
    loadSendAtoms(id).any { it.clientMessageId.value == submission.clientMessageId && it.isDeleted }
} == true

private fun EncryptedConversationMirror.cleanOutgoing(conversationId: String,message: OutgoingMessage): OutgoingMessage =
    if (loadSendAtoms(conversationId).any { it.clientMessageId == message.clientMessageId && it.isDeleted })
        message.copy(text="",attachmentIds=emptyList(),command=null) else message

/** 旧检查点后续可能被替换，先保留没有正文来源标记的加密副本。 */
private fun EncryptedConversationMirror.retainUnverifiedCheckpointRows(checkpoint: WorkbenchCheckpoint) {
    checkpoint.messages.filter { it.bodyOrigin == MessageBodyOrigin.UNVERIFIED && !it.isDeleted }
        .groupBy { it.conversationId?.value ?: checkpoint.threadId }.forEach { (id, rows) ->
            if (id == null || isConversationDeleted(id)) return@forEach
            val previous = legacySent(id)
            val existing = previous.associateByTo(linkedMapOf()) { it.id }
            rows.forEach { row ->
                if (!isTombstoned(id,row.id)) existing.putIfAbsent(row.id, row.copy(conversationId = ConversationId(id)))
            }
            if (existing.size != previous.size) saveLegacySent(id,existing.values.toList())
        }
}

/** 只从明确保存在本机的提交意图和批次恢复原稿，旧消息行只用于关联身份。 */
private fun checkpointOriginals(checkpoint: WorkbenchCheckpoint): List<LocalSendAtom> {
    val drafts = (checkpoint.attachments + checkpoint.composerDrafts.flatMap { it.attachments }).associateBy { it.id.value }
    fun savedParts(text: String, ids: List<String>, command: MessagePart.Command? = null): List<MessagePart> = buildList {
        if (command != null) add(command) else if (text.isNotEmpty()) add(MessagePart.Text(text))
        ids.forEach { id ->
            val draft = drafts[id]
            add(MessagePart.Attachment(AttachmentDraftId(id), draft?.filename.orEmpty(), draft?.mediaType.orEmpty(),
                draft?.sizeBytes?.takeIf { it >= 0 }, draft?.sha256?.takeIf(MIRROR_MEDIA_DIGEST::matches)))
        }
    }
    return buildList {
        (listOfNotNull(checkpoint.submission) + checkpoint.pendingSubmissions).forEach { item ->
            val id = item.conversationId ?: return@forEach
            add(LocalSendAtom(ConversationId(id), ClientMessageId(item.clientMessageId), savedParts(item.text, item.attachmentIds),
                0L, submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, delivery = item.delivery,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                command = item.selectedCommand?.toCommandPart(item.text, Loadable.Loading)))
        }
        checkpoint.batches.forEach { batch -> batch.messages.forEach { member ->
            add(LocalSendAtom(ConversationId(batch.conversationId), member.clientMessageId,
                savedParts(member.text, member.attachmentIds, member.command), 0L, batchId = batch.batchId,
                submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, delivery = member.delivery,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION))
        } }
    }
}

private fun EncryptedConversationMirror.recoverSavedOriginals(checkpoint: WorkbenchCheckpoint, seedMissing: Boolean) {
    checkpointOriginals(checkpoint).groupBy { it.conversationId.value }.forEach { (id, candidates) ->
        if (isConversationDeleted(id)) return@forEach
        val atoms = loadSendAtoms(id).associateByTo(linkedMapOf()) { it.clientMessageId }
        var changed = false
        candidates.distinctBy { it.clientMessageId }.forEach originalLoop@ { original ->
            val existing = atoms[original.clientMessageId]
            if (original.parts.isEmpty()) return@originalLoop
            val restored = if (existing == null) {
                if (!seedMissing) return@originalLoop
                recoverMissingAtom(id, checkpoint, original)
            } else restoreUnverifiedAtom(existing, original)
            if (restored == null) return@originalLoop
            atoms[original.clientMessageId] = restored
            changed = true
        }
        if (changed) saveSendAtoms(id,atoms.values.toList())
    }
}

private fun restoreUnverifiedAtom(existing: LocalSendAtom, original: LocalSendAtom): LocalSendAtom? {
    if (existing.isDeleted || existing.bodyOrigin != MessageBodyOrigin.UNVERIFIED) return null
    val originalText = original.parts.filterNot { it is MessagePart.Attachment }
    val archivedAttachments = existing.parts.filterIsInstance<MessagePart.Attachment>()
    val originalAttachments = original.parts.filterIsInstance<MessagePart.Attachment>()
    return existing.copy(
        parts = originalText + archivedAttachments.ifEmpty { originalAttachments },
        command = original.command,
        contentRevision = -1L,
        bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
    )
}

private fun EncryptedConversationMirror.recoverMissingAtom(
    id: String, checkpoint: WorkbenchCheckpoint, original: LocalSendAtom,
): LocalSendAtom? {
    val row = checkpoint.messages.singleOrNull { it.id != "local_${original.clientMessageId.value}" &&
        (it.conversationId?.value ?: checkpoint.threadId) == id && original.matchesTimelineIdentity(it) }
    if (row == null) return original
    if (isTombstoned(id, row.id)) return null
    return original.identified(row.id, row.batchId ?: original.batchId).copy(timestamp = row.timestamp)
}

private fun deletedSubmission(
    value: JsonValue, conversationId: String, fallback: String?, deletedClients: Set<String>,
): Boolean = value is JsonValue.JObject && (JsonFields.string(value, "conversationId") ?: fallback) == conversationId &&
    JsonFields.string(value, "clientMessageId") in deletedClients

private fun EncryptedConversationMirror.withoutMessage(document: JsonValue.JObject,conversationId: String,messageId: String,fallbackConversationId: String?): JsonValue.JObject {
    val deletedClients=loadSendAtoms(conversationId).filter { it.messageId == messageId }.map { it.clientMessageId.value }.toSet()
    return document.copy(fields=document.fields.map { (key,value) ->
        key to when {
            key == "messages" && value is JsonValue.JArray -> JsonValue.JArray(value.items.filterNot { item ->
                val row=obj(item)
                str(row,"id") == messageId && (JsonFields.string(row,"conversationId") ?: fallbackConversationId) == conversationId
            })
            key == "submission" && deletedSubmission(value, conversationId, fallbackConversationId, deletedClients) -> Json.of(null)
            key == "batches" && value is JsonValue.JArray -> JsonValue.JArray(value.items.map { item ->
                clearBatchMessages(obj(item), conversationId, deletedClients)
            })
            else -> value
        }
    })
}

private fun EncryptedConversationMirror.clearBatchMessages(batch: JsonValue.JObject, conversationId: String, deletedClients: Set<String>): JsonValue.JObject {
    if (JsonFields.string(batch, "conversationId") != conversationId) return batch
    return batch.copy(fields = batch.fields.map { (field, members) ->
        field to if (field == "members" && members is JsonValue.JArray) JsonValue.JArray(members.items.map { member ->
            val message=obj(member)
            if (JsonFields.string(message,"id") !in deletedClients) message else message.copy(fields=message.fields.map { (name,body) ->
                name to when(name) { "text" -> Json.of(""); "attachmentIds" -> Json.of(emptyList<String>()); "command" -> Json.of(null); else -> body }
            })
        }) else members
    })
}

/** 删除事件按明确消息身份清除历史副本，不能把正文藏在上一次检查点或恢复快照内。 */
internal fun EncryptedConversationMirror.removeRetainedHistory(conversationId: String,messageId: String) {
    read("workbench")?.let { checkpoint ->
        val cleaned=withoutMessage(checkpoint,conversationId,messageId,JsonFields.string(checkpoint,"threadId"))
        if (cleaned != checkpoint) documents.write("workbench",encode(cleaned))
    }
    documents.keys("snapshot").forEach { key ->
        val snapshot=read(key) ?: error("MIRROR_CORRUPTED")
        val cleaned=snapshot.copy(fields=snapshot.fields.map { (field,value) ->
            field to if (field == "timelines" && value is JsonValue.JArray) JsonValue.JArray(value.items.map { item ->
                val page=obj(item)
                withoutMessage(page,conversationId,messageId,str(page,"id"))
            }) else value
        })
        if (cleaned != snapshot) documents.write(key,encode(cleaned))
    }
}

internal fun EncryptedConversationMirror.restoreCheckpointRows() {
    val checkpoint = loadCheckpoint(includeTimeline = false) ?: return
    val messages = checkpoint.messages.filter { isAssistantSender(it.sender) }
    messages.groupBy { it.conversationId?.value ?: checkpoint.threadId }.forEach { (id,rows) ->
        if (id == null) return@forEach
        val stored = documents.readTimelineIndex(id)
        val storedIds = JsonFields.strings(stored, "recordIndex").toSet()
        val missingRows = rows.filterNot { it.id in storedIds }
        if (missingRows.isEmpty()) return@forEach
        // 检查点只能补回已见过的消息，沿用现有镜像的完整性标记。
        saveTimeline(id, TimelinePage(missingRows, null, hasCompleteHistory = JsonFields.bool(stored, "hasCompleteHistory") == true))
    }
}
