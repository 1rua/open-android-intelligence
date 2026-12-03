package com.openandroidintelligence.mobile.conversations

import android.content.Context
import com.openandroidintelligence.mobile.plugins.EncryptedDocuments
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.openandroidintelligence.encrypted.store.AndroidKeystoreOutboxKeyProvider
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** 本机镜像身份沿用既有安全字符范围；该约束不依赖网络协议或登录。 */
private val MIRROR_ID_ALPHABET = Regex("[A-Za-z0-9._~-]{1,128}")
private val MIRROR_MEDIA_DIGEST = Regex("sha256:[0-9a-f]{64}")

/** 事件检查点是 SQLite 值中的不透明身份，不继承旧请求 ID 的路径字母表。 */
private fun validEventCheckpoint(value: String): Boolean {
    if (value.isBlank() || value.any(Char::isISOControl)) return false
    return try {
        Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .encode(java.nio.CharBuffer.wrap(value)).remaining() <= 4096
    } catch (_: java.nio.charset.CharacterCodingException) { false }
}

/** 加密范围包含 Gateway 身份；不同宿主的同名账号不会共用文档。 */
class EncryptedConversationMirror(context: Context, private val scope: ConversationScope,
    keyProvider:com.openandroidintelligence.encrypted.store.AesGcmKeyProvider?=null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : AwaitableWorkbenchPersistence, ConversationManagementOperationStore {
    private val documentScope="conversation-mirror-v1:"+Json.canonical(Json.of(listOf(scope.profileId,scope.gatewayId,scope.accountId,scope.installId)))
    private val scopeHash = SqliteConversationRecords.digest(documentScope)
    private val managementLock = managementLockForScope(scopeHash)
    private val legacyKey = keyProvider ?: AndroidKeystoreOutboxKeyProvider("oai_documents_$scopeHash")
    private val legacyDirectory = File(context.noBackupFilesDir, "private-documents/$scopeHash")
    private val documents = SqliteConversationRecords(context, scopeHash,
        keyProvider ?: AndroidKeystoreOutboxKeyProvider("open_android_intelligence_mirror_v1_$scopeHash"),
        EncryptedDocuments(context,documentScope,legacyKey))
    private var lastThreads: List<ConversationSummary> = emptyList()
    private val mediaTransitions = Mutex()
    private companion object {
        private const val REMOTE_PROJECTION_REVISION_RANGE = 1L shl 32
        private const val REMOTE_PROJECTION_REVISION_RESERVATION = "remote-projection-revision-reservation"
        private const val TURN_FILE_CHANGE_VERSION = "turn-file-change-version"
        private val managementLocks = mutableMapOf<String, java.lang.ref.WeakReference<Mutex>>()
        @Synchronized fun managementLockForScope(scope: String): Mutex {
            managementLocks.entries.removeAll { it.value.get() == null }
            return managementLocks[scope]?.get() ?: Mutex().also {
                managementLocks[scope] = java.lang.ref.WeakReference(it)
            }
        }
    }
    private fun isUserSender(sender: String?): Boolean =
        ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.USER

    private fun isAssistantSender(sender: String?): Boolean =
        ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.ASSISTANT

    init {
        documents.transaction {
            load()?.let { checkpoint ->
                checkpoint.messages.filter { isAssistantSender(it.sender) }.groupBy { it.conversationId?.value ?: checkpoint.threadId }
                    .forEach { (id,rows) ->
                        if (id != null) {
                            val stored = timeline(id)
                            val storedIds = stored?.messages.orEmpty().mapTo(hashSetOf()) { it.id }
                            val missingRows = rows.filterNot { it.id in storedIds }
                            if (missingRows.isNotEmpty()) {
                                // 检查点只能补回已见过的消息，沿用现有镜像的完整性标记。
                                saveTimeline(id, TimelinePage(missingRows, null, hasCompleteHistory = stored?.hasCompleteHistory ?: false))
                            }
                        }
                    }
            }
        }
        // 已提交的新库是唯一写入权威；旧文档只移入复核目录，失败时不触碰原文件。
        if (legacyDirectory.isDirectory) {
            val retained = File(legacyDirectory.parentFile, "$scopeHash-migrated-${UUID.randomUUID()}")
            check(legacyDirectory.renameTo(retained)) { "MIRROR_MIGRATION_CLEANUP_FAILED" }
            if (keyProvider == null) legacyKey.delete()
        }
    }
    private fun obj(value: JsonValue?) = JsonFields.obj(value) ?: error("MIRROR_CORRUPTED")
    private fun str(o: JsonValue.JObject, key: String) = JsonFields.string(o,key) ?: error("MIRROR_CORRUPTED")
    private fun encode(value: Any?) = Json.canonical(Json.of(value)).toByteArray()
    private fun read(key: String) = documents.read(key)?.let { obj(Json.parse(it.decodeToString())) }
    private fun encodeFailure(failure: ConversationFailure) = mapOf(
        "origin" to failure.origin.name, "code" to failure.code, "message" to failure.message,
        "reason" to failure.reason, "details" to failure.details, "rawText" to failure.rawText,
    )
    private fun decodeFailure(o: JsonValue.JObject): ConversationFailure? =
        JsonFields.obj(JsonFields.field(o,"failure"))?.let { failure ->
            val origin = JsonFields.string(failure,"origin")
            ConversationFailure(
                origin = ConversationFailureOrigin.entries.firstOrNull { it.name == origin } ?: ConversationFailureOrigin.UNKNOWN,
                code = JsonFields.string(failure,"code"), message = JsonFields.string(failure,"message"),
                reason = JsonFields.string(failure,"reason"), details = JsonFields.string(failure,"details"),
                rawText = JsonFields.string(failure,"rawText"),
            )
        }
    private fun bodyOrigin(o: JsonValue.JObject): MessageBodyOrigin =
        JsonFields.string(o,"bodyOrigin")?.let { name -> MessageBodyOrigin.entries.firstOrNull { it.name == name } }
            ?: MessageBodyOrigin.UNVERIFIED
    private fun decodeManagementOperation(value: JsonValue.JObject): PendingConversationManagementOperation {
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
    private fun pendingManagementOperation(id: String): PendingConversationManagementOperation? =
        read("management-operation:$id")?.let(::decodeManagementOperation)?.also {
            check(it.intent.conversationId == id) { "MIRROR_CORRUPTED" }
        }
    override suspend fun <T> withManagementLock(block: suspend () -> T): T = managementLock.withLock { block() }
    override suspend fun pendingManagementOperations(): List<PendingConversationManagementOperation> = withContext(ioDispatcher) {
        documents.transaction {
            documents.keys("management-operation").sorted().map { key ->
                pendingManagementOperation(key.removePrefix("management-operation:")) ?: error("MIRROR_CORRUPTED")
            }
        }
    }
    override suspend fun reserveManagementOperation(intent: ConversationManagementIntent): PendingConversationManagementOperation = withContext(ioDispatcher) {
        documents.transaction {
            val pending = pendingManagementOperation(intent.conversationId)
            if (pending != null) {
                check(pending.intent == intent) { "CONVERSATION_MANAGEMENT_PENDING" }
                pending
            } else {
                val operation = PendingConversationManagementOperation("management_${UUID.randomUUID()}", intent)
                val archived = (intent as? ConversationManagementIntent.Archive)?.archived
                documents.write("management-operation:${intent.conversationId}", encode(mapOf(
                    "requestId" to operation.requestId, "conversationId" to intent.conversationId,
                    "operation" to if (intent is ConversationManagementIntent.Archive) "archive" else "delete", "archived" to archived)))
                operation
            }
        }.also { documents.flush() }
    }
    override suspend fun finishManagementOperation(operation: PendingConversationManagementOperation, confirmed: Boolean) = withContext(ioDispatcher) {
        synchronized(this@EncryptedConversationMirror) {
            documents.transaction {
                val intent = operation.intent
                check(pendingManagementOperation(intent.conversationId) == operation) { "CONVERSATION_MANAGEMENT_PENDING" }
                if (confirmed) when (intent) {
                    is ConversationManagementIntent.Archive -> archiveConversation(intent.conversationId, intent.archived)
                    is ConversationManagementIntent.Delete -> deleteConversation(intent.conversationId)
                }
                documents.delete("management-operation:${intent.conversationId}")
            }
        }
        documents.flush()
    }
    private fun thread(t: ConversationSummary) = mapOf("id" to t.id.value,"title" to t.title,"updatedAt" to t.updatedAt,"archived" to t.archived)
    private fun decodeThread(o: JsonValue.JObject) = ConversationSummary(ConversationId(str(o,"id")),str(o,"title"),JsonFields.long(o,"updatedAt") ?: 0L,JsonFields.bool(o,"archived") ?: false)
    private fun encodeOrganization(value: ConversationOrganization) = mapOf("revision" to value.revision,"sortMode" to value.sortMode.wireValue,
        "customOrder" to value.customOrder,"folders" to value.folders.map { mapOf("folderId" to it.folderId,"name" to it.name) },"assignments" to value.assignments)
    private fun decodeOrganization(value: JsonValue.JObject) = ConversationOrganization(
        JsonFields.long(value,"revision") ?: 0L,
        ConversationSortMode.entries.firstOrNull { it.wireValue == JsonFields.string(value,"sortMode") } ?: error("MIRROR_CORRUPTED"),
        JsonFields.strings(value,"customOrder"),JsonFields.objects(value,"folders").map { ConversationFolder(str(it,"folderId"),str(it,"name")) },
        JsonFields.obj(JsonFields.field(value,"assignments"))?.fields.orEmpty().associate { (id,folder) -> id to ((folder as? JsonValue.JString)?.value ?: error("MIRROR_CORRUPTED")) })
    @Synchronized fun organization(): ConversationOrganization = read("organization")?.let(::decodeOrganization) ?: ConversationOrganization()
    @Synchronized fun saveOrganization(value: ConversationOrganization): Unit = documents.transaction {
        if (value.revision < organization().revision) return@transaction
        documents.write("organization",encode(encodeOrganization(value.copy(customOrder=value.customOrder.filterNot(::isConversationDeleted),
            assignments=value.assignments.filterKeys { !isConversationDeleted(it) }))))
    }

    /** 用已提交的组织修订同步已有检查点和离线仓库，保留其余检查点字段。 */
    @Synchronized fun updateCheckpointOrganization(organization: ConversationOrganization): Unit = documents.transaction {
        val checkpoint = read("workbench") ?: return@transaction
        val saved = JsonFields.obj(JsonFields.field(checkpoint, "organization"))
        val savedRevision = JsonFields.long(saved, "revision") ?: 0L
        if (organization.revision < maxOf(savedRevision, this.organization().revision)) return@transaction
        saveOrganization(organization)
        val updated = read("organization") ?: error("MIRROR_CORRUPTED")
        if (saved == updated) return@transaction
        val fields = checkpoint.fields.filterNot { it.first == "organization" } + ("organization" to updated)
        documents.write("workbench", encode(checkpoint.copy(fields = fields)))
    }
    @Synchronized fun isConversationDeleted(id: String): Boolean = read("deleted-conversation:$id") != null
    private fun cancellations(o: JsonValue.JObject) = JsonFields.objects(o,"cancellations").map { SavedCancellation(str(it,"conversationId"),str(it,"generationId")) }
    private fun messageGenerations(o: JsonValue.JObject) = JsonFields.objects(o,"messageGenerations").map {
        SavedMessageGeneration(str(it,"conversationId"),str(it,"messageId"),str(it,"generationId"),JsonFields.long(it,"revision") ?: -1L)
    }
    /** SSE commits its cursor before delivery to a controller. Keep these facts in that same transaction. */
    private fun saveGenerationFacts(confirmedCancellations: List<SavedCancellation> = emptyList(), associations: List<SavedMessageGeneration> = emptyList()) {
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
    private fun sanitize(checkpoint: WorkbenchCheckpoint): WorkbenchCheckpoint {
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
            batches=checkpoint.batches.filterNot { isConversationDeleted(it.conversationId) },
            cancellations=checkpoint.cancellations.filterNot { isConversationDeleted(it.conversationId) },
            messageGenerations=checkpoint.messageGenerations.filterNot { isConversationDeleted(it.conversationId) },
            pendingFolderAssignments=checkpoint.pendingFolderAssignments.filterNot { isConversationDeleted(it.conversationId) },
            deletedThreadIds=checkpoint.deletedThreadIds+documents.keys("deleted-conversation").map { it.removePrefix("deleted-conversation:") },
        )
    }
    private fun parts(value: List<MessagePart>) = value.map { p -> when(p) {
        is MessagePart.Text -> mapOf("type" to "text","text" to p.value)
        is MessagePart.Attachment -> mapOf("type" to "attachment","id" to p.draftId.value,"name" to p.filename,"mediaType" to p.mediaType,
            "sizeBytes" to p.sizeBytes,"sha256" to p.sha256)
        is MessagePart.Command -> mapOf("type" to "command","text" to p.rawText,"catalogVersion" to p.catalogVersion?.value)
    } }
    private fun decodeParts(o: JsonValue.JObject, key: String = "parts") = JsonFields.objects(o, key).map { p -> when(str(p,"type")) {
        "text" -> MessagePart.Text(str(p,"text"))
        "attachment" -> MessagePart.Attachment(AttachmentDraftId(str(p,"id")),str(p,"name"),str(p,"mediaType"),
            JsonFields.long(p,"sizeBytes"),JsonFields.string(p,"sha256"))
        "command" -> MessagePart.Command(str(p,"text"),JsonFields.string(p,"catalogVersion")?.let(::CatalogVersion))
        else -> error("MIRROR_CORRUPTED")
    } }
    private fun encodeFileChange(file: FileChangeEntry): Map<String, Any?> = mapOf(
        "path" to file.path,
        "oldPath" to file.oldPath,
        "kind" to file.kind.name,
        "addedLines" to file.addedLines,
        "removedLines" to file.removedLines,
        "unifiedDiff" to file.unifiedDiff,
        "oldText" to file.oldText,
        "newText" to file.newText,
        "sourceStepId" to file.sourceStepId,
    )

    private fun decodeFileChange(value: JsonValue.JObject): FileChangeEntry {
        val kind = JsonFields.string(value, "kind")
        return FileChangeEntry(
            path = str(value, "path"),
            oldPath = JsonFields.string(value, "oldPath"),
            kind = FileChangeKind.entries.firstOrNull { it.name == kind } ?: FileChangeKind.UNKNOWN,
            addedLines = JsonFields.int(value, "addedLines"),
            removedLines = JsonFields.int(value, "removedLines"),
            unifiedDiff = JsonFields.string(value, "unifiedDiff"),
            oldText = JsonFields.string(value, "oldText"),
            newText = JsonFields.string(value, "newText"),
            sourceStepId = JsonFields.string(value, "sourceStepId"),
        )
    }

    private fun encodeExecutionStep(step: com.openandroidintelligence.conversation.model.NativeExecutionStep): Map<String, Any?> = mapOf(
        "stepId" to step.stepId, "eventId" to step.eventId, "toolName" to step.toolName,
        "arguments" to step.arguments, "output" to step.output, "status" to step.status.name,
        "revision" to step.revision, "sourceMessageId" to step.sourceMessageId,
        "occurredAt" to step.occurredAt, "orderSequence" to step.orderSequence,
        "fileChanges" to step.fileChanges.map(::encodeFileChange),
    )
    private fun decodeExecutionStep(step: JsonValue.JObject) = com.openandroidintelligence.conversation.model.NativeExecutionStep(
        str(step, "stepId"), str(step, "eventId"), str(step, "toolName"), str(step, "arguments"),
        JsonFields.string(step, "output"),
        com.openandroidintelligence.conversation.model.NativeExecutionStatus.valueOf(str(step, "status")),
        JsonFields.long(step, "revision") ?: 0L,
        JsonFields.string(step, "sourceMessageId"),
        JsonFields.long(step, "occurredAt"),
        JsonFields.long(step, "orderSequence"),
        fileChanges = JsonFields.objects(step, "fileChanges").map(::decodeFileChange),
    )
    private fun message(m: TimelineMessage): Map<String,Any?> = mapOf("id" to m.id,"sender" to m.sender,"parts" to parts(m.parts),
        "timestamp" to m.timestamp,"state" to m.state,"conversationId" to m.conversationId?.value,"errorCode" to m.errorCode,
        "batchId" to m.batchId,"clientMessageId" to m.clientMessageId?.value,"localSubmissionFailure" to m.localSubmissionFailure,
        "contentRevision" to m.contentRevision,"generationId" to m.generationId,"localPlaceholder" to m.localPlaceholder,
        "isMeta" to m.isMeta,"visibility" to m.visibility,"messageType" to m.messageType,
        "rawParts" to m.rawParts?.let(::parts),
        "reasoning" to m.reasoning.map { mapOf("id" to it.id, "text" to it.text, "bodyOffset" to it.bodyOffset, "complete" to it.complete) },
        "executionSteps" to m.executionSteps.map(::encodeExecutionStep),
        "timelineSteps" to m.timelineSteps.map { step -> when (step) {
            is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep -> mapOf(
                "kind" to "thinking", "stepId" to step.stepId, "text" to step.text,
                "bodyOffset" to step.bodyOffset, "complete" to step.complete, "orderIndex" to step.orderIndex,
            )
            is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep -> mapOf(
                "kind" to "tool_call", "bodyOffset" to step.bodyOffset, "orderIndex" to step.orderIndex,
                "step" to encodeExecutionStep(step.step),
            )
        } },
        "orderSequence" to m.orderSequence,"bodyOrigin" to m.bodyOrigin.name,"hasUnverifiedBody" to m.hasUnverifiedBody,
        "verifiedBodyRevision" to m.verifiedBodyRevision,"failure" to m.failure?.let(::encodeFailure))
    private fun decodeMessage(o: JsonValue.JObject) = TimelineMessage(str(o,"id"),str(o,"sender"),decodeParts(o),
        JsonFields.long(o,"timestamp") ?: 0L,str(o,"state"),JsonFields.string(o,"conversationId")?.let(::ConversationId),
        JsonFields.string(o,"errorCode"),JsonFields.string(o,"batchId"),JsonFields.string(o,"clientMessageId")?.let(::ClientMessageId),
        JsonFields.string(o,"localSubmissionFailure"),JsonFields.long(o,"contentRevision"),JsonFields.string(o,"generationId"),
        localPlaceholder=JsonFields.bool(o,"localPlaceholder") ?: false,
        reasoning=JsonFields.objects(o,"reasoning").map { block -> MessageReasoning(str(block,"id"), str(block,"text"),
            JsonFields.int(block,"bodyOffset") ?: error("MIRROR_CORRUPTED"), JsonFields.bool(block,"complete") ?: error("MIRROR_CORRUPTED")) },
        isMeta=JsonFields.bool(o,"isMeta") ?: false,
        visibility=JsonFields.string(o,"visibility"),
        messageType=JsonFields.string(o,"messageType"),
        rawParts=(JsonFields.field(o, "rawParts") as? JsonValue.JArray)?.let { decodeParts(o, "rawParts") },
        executionSteps=JsonFields.objects(o,"executionSteps").map(::decodeExecutionStep),
        timelineSteps=JsonFields.objects(o,"timelineSteps").mapNotNull { item -> when (JsonFields.string(item,"kind")) {
            "thinking" -> com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep(
                stepId = str(item,"stepId"),
                text = str(item,"text"),
                bodyOffset = JsonFields.int(item,"bodyOffset") ?: 0,
                complete = JsonFields.bool(item,"complete") ?: true,
                orderIndex = JsonFields.int(item,"orderIndex") ?: 0,
            )
            "tool_call" -> (JsonFields.field(item,"step") as? JsonValue.JObject)?.let { step ->
                com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep(
                    step = decodeExecutionStep(step),
                    bodyOffset = JsonFields.int(item,"bodyOffset") ?: 0,
                    orderIndex = JsonFields.int(item,"orderIndex") ?: 0,
                )
            }
            else -> null
        } },
        orderSequence=JsonFields.long(o,"orderSequence"),bodyOrigin=bodyOrigin(o),
        hasUnverifiedBody=JsonFields.bool(o,"hasUnverifiedBody") == true,
        verifiedBodyRevision=JsonFields.long(o,"verifiedBodyRevision"),failure=decodeFailure(o))
    private fun attachment(a: AttachmentDraft) = mapOf("id" to a.id.value,"name" to a.filename,"mediaType" to a.mediaType,
        "size" to a.sizeBytes,"sha256" to a.sha256,"state" to a.state.name)
    private fun decodeAttachment(o: JsonValue.JObject) = AttachmentDraft(AttachmentDraftId(str(o,"id")),str(o,"name"),str(o,"mediaType"),
        JsonFields.long(o,"size") ?: 0L,str(o,"sha256"),AttachmentState.valueOf(str(o,"state")))
    @Synchronized fun commitNativeEvents(events: List<VerifiedConversationEvent>) {
        documents.transaction { events.forEach(::apply) }
        documents.flush()
    }

    /** 旧 native 工作台以 checkpoint 为列表来源；新权威读取接管后不再允许旧 checkpoint 覆盖。 */
    @Synchronized fun saveNativeCheckpoint(checkpoint: WorkbenchCheckpoint): Unit = documents.transaction {
        if (checkpoint.threadsHydrated && read("native-threads-authority") == null) {
            saveThreads(checkpoint.threads, checkpoint.threadsSnapshotRevision)
        }
        save(checkpoint)
    }

    suspend fun saveNativeConversations(page: ConversationPage, expectedEpoch: Long? = null): Boolean = withContext(ioDispatcher) {
        check(page.authoritative && page.nextCursor == null) { "NATIVE_HISTORY_INCOMPLETE" }
        val saved = synchronized(this@EncryptedConversationMirror) {
            documents.transaction {
                if (!saveThreads(page.conversations, page.snapshotRevision, expectedEpoch)) return@transaction false
                documents.write("native-threads-authority", encode(mapOf("version" to 1)))
                true
            }
        }
        if (saved) documents.flush()
        saved
    }

    @Synchronized override fun save(checkpoint: WorkbenchCheckpoint): Unit = documents.transaction {
        val hadGlobalHistory=threads() != null
        checkpoint.deletedThreadIds.filterNot(::isConversationDeleted).forEach(::deleteConversation)
        val rawMessages = checkpoint.messages
        val checkpoint=sanitize(checkpoint.copy(messages = emptyList()))
        saveGenerationFacts(checkpoint.cancellations,checkpoint.messageGenerations)
        // A workbench may still display an older account snapshot. Only seed a
        // missing mirror here; complete remote reads own all subsequent lists.
        if (checkpoint.threadsHydrated && !hadGlobalHistory) saveThreads(checkpoint.threads,checkpoint.threadsSnapshotRevision)
        lastThreads=threads() ?: lastThreads
        saveOrganization(checkpoint.organization)
        val s = checkpoint.submission?.takeUnless { submission -> submission.conversationId?.let { id ->
            loadSendAtoms(id).any { it.clientMessageId.value == submission.clientMessageId && it.isDeleted }
        } == true }
        documents.write("workbench",encode(mapOf("version" to 3,"threads" to lastThreads.map(::thread),"threadId" to checkpoint.threadId,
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
                "text" to draft.text,"revision" to draft.revision,"explicit" to draft.explicit,"attachments" to draft.attachments.map(::attachment)) },
            "pendingSubmissions" to checkpoint.pendingSubmissions.map { item -> mapOf("text" to item.text,
                "ids" to item.attachmentIds,"revision" to item.revision,"conversationId" to item.conversationId,"clientMessageId" to item.clientMessageId,"delivery" to item.delivery.wireValue,"generationId" to item.generationId) },
            "attachments" to checkpoint.attachments.map(::attachment),"renamed" to checkpoint.renamedThreads.toList(),
            "events" to checkpoint.eventIds.toList(),"batches" to checkpoint.batches.map { b -> mapOf("batchId" to b.batchId,"conversationId" to b.conversationId,"sealed" to b.sealed,"members" to b.messages.map { cleanOutgoing(b.conversationId,it) }.map { m -> mapOf("id" to m.clientMessageId.value,"text" to m.text,"attachmentIds" to m.attachmentIds,"command" to m.command?.let { parts(listOf(it)).single() }) }) },"submission" to s?.let { mapOf("text" to it.text,"ids" to it.attachmentIds,"revision" to it.revision,
                "conversationId" to it.conversationId,"clientMessageId" to it.clientMessageId,
                    "delivery" to it.delivery.wireValue,"generationId" to it.generationId) })))
    }
    @Synchronized override fun load(): WorkbenchCheckpoint? = documents.transaction {
        val facts=read("generation-facts")
        val o = read("workbench") ?: return@transaction facts?.let {
            WorkbenchCheckpoint(threads().orEmpty(),null,"",emptyList(),emptyMap(),"",0,emptyList(),null,emptySet(),emptySet(),
                cancellations=cancellations(it).filterNot { fact -> isConversationDeleted(fact.conversationId) },
                messageGenerations=messageGenerations(it).filterNot { link -> isConversationDeleted(link.conversationId) })
        }
        val version=JsonFields.int(o,"version")
        check(version == 1 || version == 2 || version == 3) { "MIRROR_VERSION_UNSUPPORTED" }
        val currentThreads=threads()
        lastThreads = currentThreads ?: JsonFields.objects(o,"threads").map(::decodeThread).filterNot { isConversationDeleted(it.id.value) }
        val savedOrganization=JsonFields.obj(JsonFields.field(o,"organization"))?.let(::decodeOrganization) ?: ConversationOrganization()
        val organization=organization().takeIf { it.revision >= savedOrganization.revision } ?: savedOrganization
        val r = JsonFields.obj(JsonFields.field(o,"revisions"))?.fields.orEmpty().associate { (k,v) -> k to ((v as? JsonValue.JNumber)?.raw?.toLongOrNull() ?: error("MIRROR_CORRUPTED")) }
        val s = JsonFields.obj(JsonFields.field(o,"submission"))?.let { SavedSubmission(str(it,"text"),JsonFields.strings(it,"ids"),JsonFields.long(it,"revision") ?: 0L,
            JsonFields.string(it,"conversationId"),str(it,"clientMessageId"),
            MessageDeliveryMode.entries.firstOrNull { mode -> mode.wireValue == JsonFields.string(it,"delivery") } ?: MessageDeliveryMode.NORMAL,
            JsonFields.string(it,"generationId")) }
        val checkpoint=WorkbenchCheckpoint(lastThreads,JsonFields.string(o,"threadId"),str(o,"title"),JsonFields.objects(o,"messages").map(::decodeMessage),r,str(o,"draft"),
            JsonFields.long(o,"draftRevision") ?: 0L,JsonFields.objects(o,"attachments").map(::decodeAttachment),s,JsonFields.strings(o,"renamed").toSet(),JsonFields.strings(o,"events").toSet(),JsonFields.objects(o,"batches").map { b -> SavedBatch(str(b,"batchId"),str(b,"conversationId"),JsonFields.objects(b,"members").map { m ->
                val command=JsonFields.obj(JsonFields.field(m,"command"))?.let { MessagePart.Command(str(it,"text"),JsonFields.string(it,"catalogVersion")?.let(::CatalogVersion)) }
                OutgoingMessage(ClientMessageId(str(m,"id")),str(m,"text"),JsonFields.strings(m,"attachmentIds"),command)
            },JsonFields.bool(b,"sealed")!=false) },organization=organization,
            threadsSnapshotRevision=if (currentThreads != null) threadsSnapshotRevision() else JsonFields.long(o,"threadsSnapshotRevision"),
            deletedThreadIds=JsonFields.strings(o,"deletedThreadIds").toSet(),
            cancellations=(cancellations(o)+facts?.let(::cancellations).orEmpty()).distinct(),
            messageGenerations=(facts?.let(::messageGenerations).orEmpty()+messageGenerations(o))
                .groupBy { it.conversationId to it.messageId }.values.map { links -> links.maxBy { it.revision } },
            pendingFolderAssignments=JsonFields.objects(o,"pendingFolderAssignments").map { SavedFolderAssignment(str(it,"conversationId"),str(it,"folderId")) },
            pendingConversationCreation=JsonFields.obj(JsonFields.field(o,"pendingConversationCreation"))?.let {
                SavedConversationCreation(str(it,"clientId"),JsonFields.string(it,"folderId"),JsonFields.bool(it,"mayHaveBeenSent") != false) },
            draftExplicit=JsonFields.bool(o,"draftExplicit") == true,
            draftVersion=JsonFields.long(o,"draftVersion") ?: JsonFields.long(o,"draftRevision") ?: 0L,
            composerDrafts=JsonFields.objects(o,"composerDrafts").map { draft -> SavedComposerDraft(
                JsonFields.string(draft,"threadId"),str(draft,"text"),JsonFields.long(draft,"revision") ?: 0,
                JsonFields.objects(draft,"attachments").map(::decodeAttachment),JsonFields.bool(draft,"explicit") != false) },
            pendingSubmissions=JsonFields.objects(o,"pendingSubmissions").map { item -> SavedSubmission(str(item,"text"),
                JsonFields.strings(item,"ids"),JsonFields.long(item,"revision") ?: 0,JsonFields.string(item,"conversationId"),str(item,"clientMessageId"),
                MessageDeliveryMode.entries.firstOrNull { mode -> mode.wireValue == JsonFields.string(item,"delivery") } ?: MessageDeliveryMode.NORMAL,
                JsonFields.string(item,"generationId")) })
        checkpoint.messages.groupBy { it.conversationId?.value ?: checkpoint.threadId }.forEach { (id,rows) ->
            id?.let { rememberSnapshotDeletions(it,TimelinePage(rows,null)) }
        }
        retainUnverifiedCheckpointRows(checkpoint)
        recoverSavedOriginals(checkpoint, seedMissing = version == 1)
        if (version == 1) save(checkpoint)
        val latestPage = checkpoint.threadId?.let(::timeline)
        val latestRows = latestPage?.messages.orEmpty()
        val rows = checkpoint.messages.associateByTo(linkedMapOf()) { it.id }
        latestRows.forEach { row -> rows[row.id] = row }
        val revisions = checkpoint.revisions.toMutableMap()
        checkpoint.messages.filter { it.bodyOrigin == MessageBodyOrigin.UNVERIFIED }.forEach { revisions.remove(it.id) }
        latestRows.forEach { row ->
            if (row.bodyOrigin == MessageBodyOrigin.UNVERIFIED) revisions.remove(row.id)
            else row.contentRevision?.let { revision -> revisions[row.id]=maxOf(revisions[row.id] ?: -1L,revision) }
        }
        sanitize(checkpoint.copy(messages=rows.values.map { row ->
            (row.conversationId?.value ?: checkpoint.threadId)?.let { settleFailedStreamingRow(it,row) } ?: row
        }.filterNot { row ->
            row.isDeleted || (row.conversationId?.value ?: checkpoint.threadId)?.let {
                isTombstoned(it,row.id) || isProjectionRetracted(it,row)
            } == true
        },revisions=revisions,submission=checkpoint.submission?.takeUnless { submission -> submission.conversationId?.let { id ->
            loadSendAtoms(id).any { it.clientMessageId.value == submission.clientMessageId && it.isDeleted }
        } == true },batches=checkpoint.batches.map { b -> b.copy(messages=b.messages.map { cleanOutgoing(b.conversationId,it) }) },
            hasCompleteHistory = latestPage?.hasCompleteHistory == true))
    }

    private fun cleanOutgoing(conversationId: String,message: OutgoingMessage): OutgoingMessage =
        if (loadSendAtoms(conversationId).any { it.clientMessageId == message.clientMessageId && it.isDeleted })
            message.copy(text="",attachmentIds=emptyList(),command=null) else message

    private fun sendAtom(a: LocalSendAtom): Map<String,Any?> = mapOf("conversationId" to a.conversationId.value,
        "clientMessageId" to a.clientMessageId.value,"parts" to parts(a.parts),"timestamp" to a.timestamp,"messageId" to a.messageId,
        "batchId" to a.batchId,"submissionState" to a.submissionState.name,"status" to a.status?.wireValue,
        "statusRevision" to a.statusRevision,"errorCode" to a.errorCode?.wireValue,"submissionErrorCode" to a.submissionErrorCode,
        "contentRevision" to a.contentRevision,"tombstoneRevision" to a.tombstoneRevision,"snapshotDeleted" to a.snapshotDeleted,
        "delivery" to a.delivery.wireValue,"bodyOrigin" to a.bodyOrigin.name,"failure" to a.failure?.let(::encodeFailure))

    private fun decodeSendAtom(o: JsonValue.JObject) = LocalSendAtom(ConversationId(str(o,"conversationId")),
        ClientMessageId(str(o,"clientMessageId")),decodeParts(o),JsonFields.long(o,"timestamp") ?: 0L,
        JsonFields.string(o,"messageId"),JsonFields.string(o,"batchId"),LocalSubmissionState.valueOf(str(o,"submissionState")),
        decodeStatus(JsonFields.string(o,"status")),JsonFields.long(o,"statusRevision") ?: -1L,
        decodeAgentError(JsonFields.string(o,"errorCode")),JsonFields.string(o,"submissionErrorCode"),
        JsonFields.long(o,"contentRevision") ?: -1L,JsonFields.long(o,"tombstoneRevision"),JsonFields.bool(o,"snapshotDeleted") == true,
        JsonFields.string(o,"delivery")?.let { wire ->
            MessageDeliveryMode.entries.firstOrNull { it.wireValue == wire } ?: error("MIRROR_CORRUPTED")
        } ?: MessageDeliveryMode.NORMAL,bodyOrigin=bodyOrigin(o),failure=decodeFailure(o))

    private fun decodeStatus(value: String?) = value?.let { text -> AgentMessageStatus.entries.firstOrNull { it.wireValue == text }
        ?: error("MIRROR_CORRUPTED") }
    private fun decodeAgentError(value: String?) = value?.let { text -> AgentMessageErrorCode.entries.firstOrNull { it.wireValue == text }
        ?: error("MIRROR_CORRUPTED") }

    @Synchronized override fun loadSendAtoms(conversationId: String): List<LocalSendAtom> =
        if (isConversationDeleted(conversationId)) emptyList() else read("send-atoms:$conversationId")?.let { doc ->
            check(JsonFields.int(doc,"version") == 1) { "MIRROR_VERSION_UNSUPPORTED" }
            JsonFields.objects(doc,"atoms").map(::decodeSendAtom).also { atoms ->
                check(atoms.all { it.conversationId.value == conversationId } && atoms.map { it.clientMessageId }.distinct().size == atoms.size) { "MIRROR_CORRUPTED" }
            }.map { withDeletionBarrier(conversationId,it) }
        }.orEmpty()

    /** 磁盘上先到的事件修订优先，较晚的 HTTP 回执不能倒退 Agent 状态或撤销删除。 */
    @Synchronized override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>): Unit = documents.transaction {
        if (isConversationDeleted(conversationId)) return@transaction
        require(atoms.all { it.conversationId.value == conversationId }) { "MESSAGE_CONVERSATION_CONFLICT" }
        require(atoms.map { it.clientMessageId }.distinct().size == atoms.size) { "MESSAGE_ID_CONFLICT" }
        val merged=loadSendAtoms(conversationId).associateByTo(linkedMapOf()) { it.clientMessageId }
        atoms.forEach { incoming -> merged[incoming.clientMessageId]=merged[incoming.clientMessageId]?.let { mergeAtom(it,incoming) } ?: incoming }
        merged.replaceAll { _,atom -> withDeletionBarrier(conversationId,atom) }
        val serverIds=merged.values.mapNotNull { it.messageId }
        check(serverIds.all { it.isNotBlank() } && serverIds.distinct().size == serverIds.size) { "MESSAGE_ID_CONFLICT" }
        documents.write("send-atoms:$conversationId",encode(mapOf("version" to 1,"atoms" to merged.values.map(::sendAtom))))
    }

    private fun mergeAtom(existing: LocalSendAtom,incoming: LocalSendAtom): LocalSendAtom {
        val steering = existing.delivery == MessageDeliveryMode.STEER && incoming.delivery == MessageDeliveryMode.STEER
        fun provisional(atom: LocalSendAtom) = atom.messageId == atom.clientMessageId.value ||
            (steering && LocalSendAtom.isLegacySyntheticSteerId(atom.messageId,atom.clientMessageId))
        val existingProvisional=provisional(existing)
        val incomingProvisional=provisional(incoming)
        check(existing.messageId == null || incoming.messageId == null || existing.messageId == incoming.messageId ||
            existingProvisional || incomingProvisional) { "MESSAGE_ID_CONFLICT" }
        // 明确客户端占位可以升级；迟到的占位回写不能把已取得的原生身份降回去。
        val messageId=if (existing.messageId != null && !existingProvisional && incomingProvisional) existing.messageId
            else incoming.messageId ?: existing.messageId
        val content=when {
            incoming.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> existing
            existing.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> incoming
            existing.contentRevision >= 0L && existing.contentRevision >= incoming.contentRevision -> existing
            else -> incoming
        }
        val status=if (existing.status != null && existing.statusRevision >= incoming.statusRevision) existing else incoming
        val contentRevision=if (existing.bodyOrigin == MessageBodyOrigin.UNVERIFIED && content == incoming) incoming.contentRevision
            else maxOf(existing.contentRevision,incoming.contentRevision)
        val tombstone=listOfNotNull(existing.tombstoneRevision,incoming.tombstoneRevision).maxOrNull()?.takeIf { it >= contentRevision }
        val snapshotDeleted=existing.snapshotDeleted || incoming.snapshotDeleted
        val submission=if (existing.submissionState == LocalSubmissionState.ACCEPTED) LocalSubmissionState.ACCEPTED else incoming.submissionState
        val failure = when {
            snapshotDeleted || tombstone != null -> null
            status.status == AgentMessageStatus.FAILED -> {
                if (existing.statusRevision == incoming.statusRevision && incoming.status == AgentMessageStatus.FAILED) {
                    preserveFailure(incoming.failure, status.failure)
                } else status.failure
            }
            submission == LocalSubmissionState.FAILED -> incoming.failure
            else -> null
        }
        return incoming.copy(
            messageId=messageId,batchId=incoming.batchId ?: existing.batchId,
            timestamp=existing.timestamp.takeIf { it > 0L } ?: incoming.timestamp,
            parts=if (snapshotDeleted || tombstone != null) emptyList() else if (content.contentRevision >= 0L || content.bodyOrigin != existing.bodyOrigin) content.parts else content.parts.ifEmpty { existing.parts },
            bodyOrigin=content.bodyOrigin,
            contentRevision=contentRevision,tombstoneRevision=tombstone,snapshotDeleted=snapshotDeleted,status=status.status,statusRevision=status.statusRevision,
            errorCode=status.errorCode,submissionState=submission,failure=failure,
            // 仅保留本次明确提交的“prompt 未发送、附件结果未知”事实；空值必须消费旧许可。
            submissionErrorCode=when {
                submission == LocalSubmissionState.FAILED -> incoming.submissionErrorCode
                submission == LocalSubmissionState.OUTCOME_UNKNOWN &&
                    incoming.submissionErrorCode?.startsWith("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:") == true -> incoming.submissionErrorCode
                else -> null
            },
        )
    }

    private fun legacySent(conversationId: String): List<TimelineMessage> =
        read("legacy-sent:$conversationId")?.let { JsonFields.objects(it,"messages").map(::decodeMessage) }.orEmpty()

    private fun saveLegacySent(conversationId: String,messages: List<TimelineMessage>) =
        documents.write("legacy-sent:$conversationId",encode(mapOf("messages" to messages.map(::message))))

    /** 旧检查点后续可能被替换，先保留没有正文来源标记的加密副本。 */
    private fun retainUnverifiedCheckpointRows(checkpoint: WorkbenchCheckpoint) {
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
    private fun recoverSavedOriginals(checkpoint: WorkbenchCheckpoint, seedMissing: Boolean) {
        val drafts = (checkpoint.attachments + checkpoint.composerDrafts.flatMap { it.attachments }).associateBy { it.id.value }
        fun savedParts(text: String, ids: List<String>, command: MessagePart.Command? = null): List<MessagePart> = buildList {
            if (command != null) add(command) else if (text.isNotEmpty()) add(MessagePart.Text(text))
            ids.forEach { id ->
                val draft = drafts[id]
                add(MessagePart.Attachment(AttachmentDraftId(id), draft?.filename.orEmpty(), draft?.mediaType.orEmpty(),
                    draft?.sizeBytes?.takeIf { it >= 0 }, draft?.sha256?.takeIf(MIRROR_MEDIA_DIGEST::matches)))
            }
        }
        val originals = buildList {
            (listOfNotNull(checkpoint.submission) + checkpoint.pendingSubmissions).forEach { item ->
                val id = item.conversationId ?: return@forEach
                add(LocalSendAtom(ConversationId(id), ClientMessageId(item.clientMessageId), savedParts(item.text, item.attachmentIds),
                    0L, submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, delivery = item.delivery,
                    bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION))
            }
            checkpoint.batches.forEach { batch -> batch.messages.forEach { member ->
                add(LocalSendAtom(ConversationId(batch.conversationId), member.clientMessageId,
                    savedParts(member.text, member.attachmentIds, member.command), 0L, batchId = batch.batchId,
                    submissionState = LocalSubmissionState.OUTCOME_UNKNOWN, delivery = member.delivery,
                    bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION))
            } }
        }
        originals.groupBy { it.conversationId.value }.forEach { (id, candidates) ->
            if (isConversationDeleted(id)) return@forEach
            val atoms = loadSendAtoms(id).associateByTo(linkedMapOf()) { it.clientMessageId }
            var changed = false
            candidates.distinctBy { it.clientMessageId }.forEach originalLoop@ { original ->
                val existing = atoms[original.clientMessageId]
                if (existing != null) {
                    if (!existing.isDeleted && existing.bodyOrigin == MessageBodyOrigin.UNVERIFIED && original.parts.isNotEmpty()) {
                        val originalText = original.parts.filterNot { it is MessagePart.Attachment }
                        val archivedAttachments = existing.parts.filterIsInstance<MessagePart.Attachment>()
                        val originalAttachments = original.parts.filterIsInstance<MessagePart.Attachment>()
                        atoms[original.clientMessageId] = existing.copy(
                            parts = originalText + archivedAttachments.ifEmpty { originalAttachments },
                            contentRevision = -1L,
                            bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION,
                        )
                        changed = true
                    }
                } else if (seedMissing && original.parts.isNotEmpty()) {
                    val row = checkpoint.messages.singleOrNull { it.id != "local_${original.clientMessageId.value}" &&
                        (it.conversationId?.value ?: checkpoint.threadId) == id && original.matchesTimelineIdentity(it) }
                    if (row != null && isTombstoned(id,row.id)) return@originalLoop
                    val restored = if (row == null) original
                        else original.identified(row.id, row.batchId ?: original.batchId).copy(timestamp = row.timestamp)
                    atoms[original.clientMessageId] = restored
                    changed = true
                }
            }
            if (changed) saveSendAtoms(id,atoms.values.toList())
        }
    }

    private data class ContentRevision(val revision: Long,val tombstoned: Boolean,val deletedAttachmentIds: List<String> = emptyList(),val snapshotDeleted: Boolean = false)
    private fun contentRevision(id: String,messageId: String): ContentRevision = read("event-revision:$id:$messageId")?.let {
        ContentRevision(JsonFields.long(it,"revision") ?: -1L,JsonFields.bool(it,"tombstoned") == true,JsonFields.strings(it,"deletedAttachmentIds"),JsonFields.bool(it,"snapshotDeleted") == true)
    } ?: ContentRevision(-1L,false)
    private fun isTombstoned(id: String,messageId: String) = contentRevision(id,messageId).let { it.tombstoned || it.snapshotDeleted }
    private fun projectionRetraction(id: String, messageId: String): Long =
        read("projection-retraction:$id:$messageId")?.let { JsonFields.long(it,"revision") } ?: -1L

    /** 同一次授权建链共用计数器，持久化保留范围后才允许历史和实时投影发出修订。 */
    fun openRemoteProjectionSource(): () -> Long {
        val (floor, end) = documents.transaction {
            val floor = read(REMOTE_PROJECTION_REVISION_RESERVATION)?.let { JsonFields.long(it,"end") }
                ?: sequenceOf("event-revision", "projection-retraction").flatMap { documents.keys(it).asSequence() }
                    .mapNotNull { JsonFields.long(read(it),"revision") }.maxOrNull()?.coerceAtLeast(0L) ?: 0L
            val end = Math.addExact(floor, REMOTE_PROJECTION_REVISION_RANGE)
            documents.write(REMOTE_PROJECTION_REVISION_RESERVATION,encode(mapOf("end" to end)))
            floor to end
        }
        val revision = AtomicLong(floor)
        return { revision.updateAndGet { previous ->
            check(previous < end) { "REMOTE_PROJECTION_REVISION_RANGE_EXHAUSTED" }
            previous + 1L
        } }
    }

    private fun isProjectionRetracted(id: String, row: TimelineMessage): Boolean =
        row.bodyOrigin != MessageBodyOrigin.LOCAL_SUBMISSION &&
            projectionRetraction(id,row.id) >= row.bodyVisibilityRevision

    /** 标记为不完整的行中，较新的附件修订不能替代正文通过校验时的修订。 */
    private fun retractionVisibilityRevision(row: TimelineMessage?, recordedRevision: Long): Long = when {
        row == null -> recordedRevision
        row.hasUnverifiedBody || row.bodyOrigin == MessageBodyOrigin.UNVERIFIED -> row.bodyVisibilityRevision
        else -> maxOf(recordedRevision,row.bodyVisibilityRevision)
    }

    private fun incompleteAssistantBody(row: TimelineMessage): Boolean = row.hasUnverifiedBody &&
        !row.isDeleted && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && isAssistantSender(row.sender)

    /** 附件或工具更新无法解除已撤下正文的展示屏障。 */
    private fun incompleteBodyIsRetracted(id: String, row: TimelineMessage, previous: TimelineMessage?, pageRetraction: Long? = null): Boolean {
        if (!incompleteAssistantBody(row)) return false
        val retraction = maxOf(projectionRetraction(id,row.id), pageRetraction ?: -1L)
        return retraction >= (previous?.bodyVisibilityRevision ?: 0L)
    }

    internal suspend fun readRemoteTimeline(
        repository: ConversationRepository,
        conversationId: String,
        page: PageRequest,
        media: HistoricalMediaPort?,
    ): TimelinePage = try {
        if (page.cursor == null) {
            val turnFileChangeReadVersion = withContext(ioDispatcher) { beginTurnFileChangeRead() }
            commitTimeline(conversationId, repository.completeTimeline(conversationId), media, turnFileChangeReadVersion)
        } else {
            projectHistoricalPage(conversationId, repository.timeline(conversationId, page))
        }
    } catch (e: java.io.IOException) {
        if (page.cursor != null) throw e
        loadTimeline(conversationId) ?: throw e
    }

    internal suspend fun projectHistoricalPage(id: String, page: TimelinePage): TimelinePage = withContext(ioDispatcher) {
        if (page.messages.none { incompleteAssistantBody(it) || it.state == "STREAMING" || it.state.equals("FAILED",ignoreCase = true) }) {
            return@withContext page.copy(messages = ContextInjectionFilter.projectTimeline(page.messages))
        }
        synchronized(this@EncryptedConversationMirror) {
            documents.transaction {
                if (isConversationDeleted(id)) return@transaction TimelinePage(emptyList(), null, hasCompleteHistory = page.hasCompleteHistory)
                val baseline by lazy { timeline(id)?.messages.orEmpty().associateBy { it.id } }
                page.copy(messages = page.messages.mapNotNull { row ->
                    if (row.conversationId?.value?.let { it != id } == true || isLateFailedStreaming(id,row)) return@mapNotNull null
                    val candidate = if (incompleteAssistantBody(row)) {
                        val previous = baseline[row.id]
                        if (row.id in page.deletedMessageIds || isTombstoned(id,row.id) ||
                            incompleteBodyIsRetracted(id,row,previous,page.projectionRetractions[row.id])) return@mapNotNull null
                        row.copy(conversationId = ConversationId(id)).retainingVerifiedBody(previous)
                    } else if (row.state.equals("FAILED", ignoreCase = true)) {
                        if (row.id in page.deletedMessageIds || isTombstoned(id,row.id)) return@mapNotNull null
                        retainTimelineFailure(row,baseline[row.id])
                    } else row
                    ContextInjectionFilter.projectMessage(candidate)
                })
            }
        }
    }

    private fun projectionRetractionIds(id: String): List<String> =
        read("projection-retraction-index:$id")?.let { JsonFields.strings(it,"ids") }.orEmpty()

    private fun retractProjection(id: String, retractions: Map<String, Long>) {
        if (retractions.isEmpty()) return
        val ids = projectionRetractionIds(id).toMutableSet()
        val previousSize = ids.size
        val previousRows by lazy { timeline(id)?.messages.orEmpty().associateBy { it.id } }
        retractions.forEach { (messageId, revision) ->
            val content = contentRevision(id,messageId)
            if (revision < 0L || content.tombstoned || content.snapshotDeleted) return@forEach
            if (revision < retractionVisibilityRevision(previousRows[messageId],content.revision)) return@forEach
            if (revision > projectionRetraction(id,messageId)) {
                documents.write("projection-retraction:$id:$messageId",encode(mapOf("revision" to revision)))
            }
            ids.add(messageId)
        }
        if (ids.size != previousSize) documents.write("projection-retraction-index:$id",encode(mapOf("ids" to ids.toList())))
    }

    /** 兼容已绑定的旧发送记录。Remote 正文只接受明确且一致的身份关联。 */
    private fun alignedUserUpsert(row: TimelineMessage, atoms: Collection<LocalSendAtom>): TimelineMessage? {
        val clientId = row.clientMessageId ?: return row
        if (!isUserSender(row.sender) || row.isDeleted) return row
        if (atoms.any { it.messageId == row.id && it.clientMessageId != clientId }) return null
        val atom = atoms.firstOrNull { it.clientMessageId == clientId } ?: return row
        if (atom.messageId == row.id || atom.matchesTimelineIdentity(row)) return row
        if (row.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT || atom.bodyOrigin != MessageBodyOrigin.LEGACY_COMPAT) return null
        return atom.messageId?.let { row.copy(id = it) }?.takeIf(atom::matchesTimelineIdentity)
    }
    @Synchronized fun deletedMediaIds(conversationId: String,messageId: String): List<String> =
        contentRevision(conversationId,messageId).let { if (it.tombstoned || it.snapshotDeleted) it.deletedAttachmentIds else emptyList() }
    /** 向界面投影明确的快照删除屏障，不让迟到正文事件重新进入显示缓存。 */
    private fun eventConversationId(event: VerifiedConversationEvent): String? = when(event) {
        is VerifiedConversationEvent.TimelineUpsert -> event.message.conversationId?.value
        is VerifiedConversationEvent.TimelineTombstoned -> event.conversationId?.value
        is VerifiedConversationEvent.MessageStatus -> event.conversationId.value
        is VerifiedConversationEvent.TitleUpdated -> event.conversationId.value
        is VerifiedConversationEvent.MessageAccepted -> event.conversationId?.value
        is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value
        is VerifiedConversationEvent.TurnFileChangesUpdated -> event.conversationId.value
        is VerifiedConversationEvent.ConversationsChanged -> event.conversationId?.value
        is VerifiedConversationEvent.ApprovalTextFallback -> event.conversationId.value
        is VerifiedConversationEvent.PendingDeliveryUpdated -> event.delivery.conversationId.value
        else -> null
    }
    @Synchronized fun projectEvent(event: VerifiedConversationEvent): VerifiedConversationEvent? {
        if (event !is VerifiedConversationEvent.ConversationsChanged && eventConversationId(event)?.let(::isConversationDeleted) == true) return null
        return when(event) {
        is VerifiedConversationEvent.TimelineUpsert -> {
            val id = event.message.conversationId?.value
            val rawMessage = if (id != null && isUserSender(event.message.sender) && event.message.clientMessageId != null) {
                alignedUserUpsert(event.message,loadSendAtoms(id)) ?: return null
            } else event.message
            if (id != null) {
                val known = contentRevision(id,rawMessage.id)
                if (known.snapshotDeleted) {
                    return event.copy(message = rawMessage.copy(parts = emptyList(), rawParts = null, state = "DELETED", failure = null,
                        reasoning = emptyList(), executionSteps = emptyList(), timelineSteps = emptyList()))
                }
                if (event.revision == known.revision && known.tombstoned) {
                    return VerifiedConversationEvent.TimelineTombstoned(event.eventId,event.occurredAt,rawMessage.id,event.revision,rawMessage.conversationId)
                }
                if (known.tombstoned && rawMessage.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE) return null
                if (event.revision < known.revision) {
                    val verifiesOldBody = !known.tombstoned && rawMessage.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE &&
                        timeline(id)?.messages?.any { it.id == rawMessage.id && it.bodyOrigin == MessageBodyOrigin.UNVERIFIED } == true
                    if (!verifiesOldBody) return null
                }
                if (event.revision < projectionRetraction(id,rawMessage.id)) return null
                if (isLateFailedStreaming(id,rawMessage)) return null
            }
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
            if (id != null && event.revision == projectionRetraction(id,rawMessage.id)) null
            else if (projected == event.message) event else event.copy(message = projected)
        }
        is VerifiedConversationEvent.TitleUpdated -> {
            val cleanTitle = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
            if (cleanTitle.isEmpty()) null else event.copy(newTitle = cleanTitle)
        }
        is VerifiedConversationEvent.TimelineTombstoned -> event.conversationId?.value?.let { id ->
            val content = contentRevision(id,event.messageId)
            if (!event.projectionOnly) {
                event.takeIf { it.revision >= content.revision }
            } else if (content.tombstoned || content.snapshotDeleted || event.revision < projectionRetraction(id,event.messageId)) {
                null
            } else {
                val row = timeline(id)?.messages?.firstOrNull { it.id == event.messageId }
                event.takeIf { it.revision >= retractionVisibilityRevision(row,content.revision) }
            }
        } ?: if (event.conversationId == null) event else null
        is VerifiedConversationEvent.MessageStatus -> {
            val id = event.conversationId.value
            val known = statusRevision(id,event.messageId)
            when {
                known != null && !known.accepts(event) -> null
                isTombstoned(id,event.messageId) -> event.copy(failure = null)
                known != null && known.revision == event.revision -> event.copy(failure = known.failure)
                else -> event
            }
        }
        else -> event
        }
    }
    private fun withDeletionBarrier(conversationId: String,atom: LocalSendAtom): LocalSendAtom {
        val messageId=atom.messageId ?: return atom
        val content=contentRevision(conversationId,messageId)
        return if (content.snapshotDeleted || atom.snapshotDeleted) atom.copy(parts=emptyList(),snapshotDeleted=true,failure=null)
        else if (content.tombstoned && content.revision >= atom.contentRevision) atom.copy(parts=emptyList(),
            contentRevision=content.revision,tombstoneRevision=content.revision,failure=null) else atom
    }
    private fun saveContentRevision(id: String,messageId: String,revision: Long,tombstoned: Boolean,deletedAttachmentIds: List<String> = emptyList(),snapshotDeleted: Boolean = false) =
        documents.write("event-revision:$id:$messageId",encode(mapOf("revision" to revision,"tombstoned" to tombstoned,
            "deletedAttachmentIds" to deletedAttachmentIds,"snapshotDeleted" to (snapshotDeleted || contentRevision(id,messageId).snapshotDeleted))))

    /** 与正文、删除事实和游标共用事务；完成媒体提交后才退休这条保存意图。 */
    private fun enqueueMediaTransition(conversationId: String, messageId: String, revision: Long?, attachmentIds: List<String>, deleted: Boolean) {
        if (attachmentIds.isEmpty()) return
        val sequence = Math.addExact(read("media-transition-sequence")?.let { JsonFields.long(it, "value") } ?: 0L, 1L)
        documents.write("media-transition-sequence", encode(mapOf("value" to sequence)))
        documents.write("media-transition:" + sequence.toString().padStart(20, '0'), encode(mapOf("conversationId" to conversationId,
            "messageId" to messageId, "revision" to revision, "attachmentIds" to attachmentIds.distinct(), "deleted" to deleted)))
    }
    private fun attachmentIds(parts: List<MessagePart>) = parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }.distinct()
    /** 必须在恢复下载与本地已知附件之前等待完成；异常保留原记录供下次重试。 */
    suspend fun applyPendingMediaTransitions(media: HistoricalMediaPort) = withContext(ioDispatcher) {
        mediaTransitions.withLock {
            try {
                while (true) {
                    val keys = synchronized(this@EncryptedConversationMirror) { documents.keys("media-transition").sorted() }
                    if (keys.isEmpty()) break
                    // 一批只认证待办资源一次，批后再接续新提交的序号，避免逐条扫描变成平方成本。
                    for (key in keys) {
                        val pending = synchronized(this@EncryptedConversationMirror) {
                            val value = read(key) ?: error("MEDIA_TRANSITION_INVALID")
                            HistoricalMediaTransition(str(value, "conversationId"), str(value, "messageId"),
                                JsonFields.long(value, "revision"), JsonFields.strings(value, "attachmentIds"),
                                JsonFields.bool(value, "deleted") ?: error("MEDIA_TRANSITION_INVALID"))
                        }
                        media.applyTransition(pending)
                        synchronized(this@EncryptedConversationMirror) { documents.transaction { documents.delete(key) } }
                        documents.flush()
                    }
                }
                (media as? EncryptedHistoryMediaCache)?.setPendingTransitionsBlocked(false)
            } catch (failure: Throwable) {
                // 正文提交仍可读取；媒体保持封锁，直到同一持久待办被真实补做并确认。
                (media as? EncryptedHistoryMediaCache)?.setPendingTransitionsBlocked(true)
                throw failure
            }
        }
    }

    private fun withoutMessage(document: JsonValue.JObject,conversationId: String,messageId: String,fallbackConversationId: String?): JsonValue.JObject {
        val deletedClients=loadSendAtoms(conversationId).filter { it.messageId == messageId }.map { it.clientMessageId.value }.toSet()
        return document.copy(fields=document.fields.map { (key,value) ->
            key to when {
                key == "messages" && value is JsonValue.JArray -> JsonValue.JArray(value.items.filterNot { item ->
                    val row=obj(item)
                    str(row,"id") == messageId && (JsonFields.string(row,"conversationId") ?: fallbackConversationId) == conversationId
                })
                key == "submission" && value is JsonValue.JObject &&
                    (JsonFields.string(value,"conversationId") ?: fallbackConversationId) == conversationId &&
                    JsonFields.string(value,"clientMessageId") in deletedClients -> Json.of(null)
                key == "batches" && value is JsonValue.JArray -> JsonValue.JArray(value.items.map { item ->
                    val batch=obj(item)
                    if (JsonFields.string(batch,"conversationId") != conversationId) batch else batch.copy(fields=batch.fields.map { (field,members) ->
                        field to if (field == "members" && members is JsonValue.JArray) JsonValue.JArray(members.items.map { member ->
                            val message=obj(member)
                            if (JsonFields.string(message,"id") !in deletedClients) message else message.copy(fields=message.fields.map { (name,body) ->
                                name to when(name) { "text" -> Json.of(""); "attachmentIds" -> Json.of(emptyList<String>()); "command" -> Json.of(null); else -> body }
                            })
                        }) else members
                    })
                })
                else -> value
            }
        })
    }

    /** 删除事件按明确消息身份清除历史副本，不能把正文藏在上一次检查点或恢复快照内。 */
    private fun removeRetainedHistory(conversationId: String,messageId: String) {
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

    private data class StatusRevision(
        val status: AgentMessageStatus,
        val revision: Long,
        val errorCode: AgentMessageErrorCode?,
        val failure: ConversationFailure?,
        val generationId: String?,
        val clientMessageId: ClientMessageId?,
    ) {
        fun matches(clientId: ClientMessageId?, generation: String?) =
            (clientId == null || clientMessageId == null || clientId == clientMessageId) &&
                (generation == null || generationId == null || generation == generationId)

        fun accepts(event: VerifiedConversationEvent.MessageStatus): Boolean {
            if (event.revision < revision || !matches(event.clientMessageId, null)) return false
            val sameIdentity = matches(event.clientMessageId, event.generationId)
            val upgradesRequestId = clientMessageId == event.clientMessageId &&
                generationId == "request:${event.clientMessageId.value}" && !event.generationId.isNullOrBlank()
            if (event.failure != null && !sameIdentity && !upgradesRequestId) return false
            if (event.revision == revision && (!sameIdentity || event.status != status)) return false
            val lateProgress = event.status == AgentMessageStatus.QUEUED || event.status == AgentMessageStatus.DELIVERED
            return !(sameIdentity && status == AgentMessageStatus.FAILED && lateProgress)
        }
    }

    private fun statusRevision(id: String,messageId: String): StatusRevision? = read("message-status:$id:$messageId")?.let {
        StatusRevision(decodeStatus(str(it,"status"))!!,JsonFields.long(it,"revision") ?: -1L,
            decodeAgentError(JsonFields.string(it,"errorCode")),decodeFailure(it),JsonFields.string(it,"generationId"),
            JsonFields.string(it,"clientMessageId")?.let(::ClientMessageId))
    }

    private fun saveStatusRevision(id: String, messageId: String, status: StatusRevision) =
        documents.write("message-status:$id:$messageId",encode(mapOf(
            "status" to status.status.wireValue,"revision" to status.revision,"errorCode" to status.errorCode?.wireValue,
            "failure" to status.failure?.let(::encodeFailure),"generationId" to status.generationId,
            "clientMessageId" to status.clientMessageId?.value,
        )))

    private fun clearStatusFailure(id: String, messageId: String) {
        val status = statusRevision(id,messageId) ?: return
        if (status.failure != null) saveStatusRevision(id,messageId,status.copy(failure = null))
    }

    private fun withDurableStatus(id: String, row: TimelineMessage): TimelineMessage {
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

    private fun failedGenerationKey(id: String, generationId: String) =
        "failed-generation:$id:${SqliteConversationRecords.digest(generationId)}"

    private fun rememberFailedGeneration(id: String, generationId: String?) {
        if (generationId.isNullOrBlank()) return
        val key = failedGenerationKey(id,generationId)
        if (documents.read(key) == null) documents.write(key,encode(mapOf("failed" to true)))
    }

    private fun isVerifiedTurnFailure(row: TimelineMessage): Boolean =
        row.failure != null && row.state.equals("FAILED", ignoreCase = true) && isAssistantSender(row.sender) &&
            row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !ContextInjectionFilter.isNonConversationalMessage(
                row.sender, row.isMeta, row.visibility, row.messageType,
            )

    private fun isLateFailedStreaming(id: String, row: TimelineMessage): Boolean =
        row.state == "STREAMING" && isAssistantSender(row.sender) && row.generationId?.takeIf(String::isNotBlank)?.let {
            documents.read(failedGenerationKey(id,it)) != null
        } == true

    /** 保留已接收的正文，关闭失败轮次的流式占位。 */
    private fun settleFailedStreamingRow(id: String, row: TimelineMessage): TimelineMessage =
        if (isLateFailedStreaming(id,row)) row.copy(state = "CONFIRMED") else row

    private fun retainTimelineFailure(row: TimelineMessage, previous: TimelineMessage?): TimelineMessage {
        if (!row.state.equals("FAILED", ignoreCase = true) || previous == null ||
            !previous.state.equals("FAILED", ignoreCase = true) || previous.generationId != row.generationId
        ) return row
        return row.copy(failure = preserveFailure(row.failure, previous.failure))
    }

    /** 同一个错误的后续回执可补齐字段，缺省字段不覆盖已接收的详情。 */
    private fun preserveFailure(incoming: ConversationFailure?, previous: ConversationFailure?): ConversationFailure? {
        if (incoming == null) return previous
        if (incoming == ConversationFailure(ConversationFailureOrigin.UNKNOWN)) return previous ?: incoming
        if (previous == null || previous.origin != incoming.origin ||
            (incoming.code != null && previous.code != null && incoming.code != previous.code)
        ) return incoming
        return incoming.copy(
            code = incoming.code ?: previous.code, message = incoming.message ?: previous.message,
            reason = incoming.reason ?: previous.reason, details = incoming.details ?: previous.details,
            rawText = incoming.rawText ?: previous.rawText,
        )
    }

    /** 快照没有单条删除修订，按身份持久保存删除事实，不能借用分页摘要排序。 */
    private fun rememberSnapshotDeletions(conversationId: String,page: TimelinePage) {
        val deletedRows=page.messages.filter { it.isDeleted }.associateBy { it.id }
        (page.deletedMessageIds + deletedRows.keys).forEach { messageId ->
            val row=deletedRows[messageId]
            check(row?.conversationId?.value?.let { it == conversationId } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
            val atoms=loadSendAtoms(conversationId)
            val existing=atoms.firstOrNull { it.messageId == messageId || (row?.clientMessageId != null && it.clientMessageId == row.clientMessageId) }
            check(existing == null || row?.clientMessageId == null || existing.clientMessageId == row.clientMessageId) { "MESSAGE_ID_CONFLICT" }
            val baseline=timeline(conversationId)
            val legacy=legacySent(conversationId)
            val content=contentRevision(conversationId,messageId)
            val mediaIds=(row?.parts.orEmpty() + baseline?.messages.orEmpty().filter { it.id == messageId }.flatMap { it.parts } +
                legacy.filter { it.id == messageId }.flatMap { it.parts } + existing?.parts.orEmpty())
                .filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
            // 屏障先落盘；后续正文清理失败时，同一快照仍可重试完成清理。
            saveContentRevision(conversationId,messageId,content.revision,content.tombstoned,
                (content.deletedAttachmentIds + mediaIds).distinct(),snapshotDeleted=true)
            clearStatusFailure(conversationId,messageId)
            enqueueMediaTransition(conversationId,messageId,null,content.deletedAttachmentIds + mediaIds,true)
            val clientId=existing?.clientMessageId ?: row?.clientMessageId
            if ((existing != null || isUserSender(row?.sender)) && clientId != null) {
                val deleted=(existing ?: LocalSendAtom(ConversationId(conversationId),clientId,emptyList(),row?.timestamp ?: 0L))
                    .identified(messageId,row?.batchId ?: existing?.batchId).copy(parts=emptyList(),snapshotDeleted=true)
                saveSendAtoms(conversationId,atoms.filterNot { it.clientMessageId == clientId } + deleted)
            }
            if (legacy.any { it.id == messageId }) saveLegacySent(conversationId,legacy.filterNot { it.id == messageId })
            baseline?.let { writeTimeline(conversationId,it.copy(messages=it.messages.filterNot { message -> message.id == messageId },
                deletedMessageIds=it.deletedMessageIds + messageId)) }
            removeRetainedHistory(conversationId,messageId)
        }
    }

    /** 纯远端基线和本地发送事实只在读取时合并，空快照不删除发送事实。 */
    @Synchronized fun mergeTimeline(conversationId: String,page: TimelinePage): TimelinePage = documents.transaction {
        if (isConversationDeleted(conversationId)) return@transaction TimelinePage(emptyList(), null, hasCompleteHistory = page.hasCompleteHistory)
        retractProjection(conversationId,page.projectionRetractions)
        val canonical=reconcileSnapshotContent(conversationId,page)
        rememberSnapshotDeletions(conversationId,canonical)
        val rows=legacySent(conversationId).associateByTo(linkedMapOf()) { it.id }
        canonical.messages.forEach { rows[it.id]=it }
        val deletedIds = canonical.deletedMessageIds + canonical.messages.filter { it.isDeleted ||
            contentRevision(conversationId,it.id).snapshotDeleted }.map { it.id }
        val archivedRows by lazy { timeline(conversationId)?.messages.orEmpty().associateBy { it.id } }
        val retractions = (rows.keys + projectionRetractionIds(conversationId)).mapNotNull { id ->
            val revision = projectionRetraction(conversationId,id)
            if (revision < 0L || id in deletedIds) return@mapNotNull null
            val content = contentRevision(conversationId,id)
            val currentRevision = retractionVisibilityRevision(rows[id] ?: archivedRows[id],content.revision)
            if (!content.tombstoned && !content.snapshotDeleted && revision >= currentRevision) id to revision else null
        }.toMap()
        val visible = rows.values.filterNot { it.id in deletedIds || isTombstoned(conversationId,it.id) ||
            (it.id in retractions && it.bodyOrigin != MessageBodyOrigin.LOCAL_SUBMISSION) }
            .map { settleFailedStreamingRow(conversationId,withDurableStatus(conversationId,it)) }
        val merged = mergeLocalSendAtoms(visible,loadSendAtoms(conversationId).map { withDeletionBarrier(conversationId,it) })
        // 磁盘记录已经过写入仲裁，也可能含有显式空补丁；输入页只补磁盘尚未保存的轮次。
        val mergedTurnFileChanges = canonical.turnFileChanges + readTurnFileChanges(conversationId)
        // 原始只读镜像完整保留在磁盘，在输出投影出口执行确定性过滤与信封剥离
        canonical.copy(messages=ContextInjectionFilter.projectTimeline(merged),
            deletedMessageIds=deletedIds,projectionRetractions=retractions,
            turnFileChanges=mergedTurnFileChanges)
    }

    /** 只比较明确单条正文版本。Remote 回声和缺少正文的快照不能删除本机附件。 */
    private fun reconcileSnapshotContent(id: String,page: TimelinePage): TimelinePage {
        val baseline = timeline(id)?.messages.orEmpty().associateBy { it.id }
        val atoms by lazy { loadSendAtoms(id).associateByTo(linkedMapOf()) { it.clientMessageId } }
        var atomsChanged = false
        val messages = page.messages.mapNotNull { incoming ->
            if (incoming.isDeleted) return@mapNotNull incoming
            check(incoming.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
            val previous = baseline[incoming.id]
            if (isLateFailedStreaming(id,incoming)) return@mapNotNull previous?.takeIf { it.generationId == incoming.generationId }
            if (incompleteBodyIsRetracted(id,incoming,previous,page.projectionRetractions[incoming.id])) return@mapNotNull previous
            val row = retainTimelineFailure(incoming.retainingVerifiedBody(previous),previous)
            val content = contentRevision(id,row.id)
            if (content.snapshotDeleted) return@mapNotNull row
            if (content.tombstoned && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE) return@mapNotNull previous ?: row
            if (row.bodyOrigin == MessageBodyOrigin.UNVERIFIED) return@mapNotNull previous ?: row
            val atom = if (!isUserSender(row.sender)) null else atoms.values.singleOrNull { candidate ->
                candidate.matchesTimelineIdentity(row) && (candidate.messageId == row.id ||
                    page.messages.count(candidate::matchesTimelineIdentity) == 1)
            }
            val revision = row.contentRevision
            if (revision == null && previous != null && previous.bodyOrigin != MessageBodyOrigin.UNVERIFIED &&
                (previous.contentRevision ?: -1L) >= 0L && previous.state != "STREAMING") return@mapNotNull previous
            val verifiesOldBody = previous?.bodyOrigin == MessageBodyOrigin.UNVERIFIED &&
                row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !content.tombstoned
            if (revision != null && !verifiesOldBody && (revision < content.revision ||
                    (revision == content.revision && content.tombstoned))) {
                return@mapNotNull previous ?: atom?.let { row.copy(parts = it.parts, rawParts = null,
                    bodyOrigin = it.bodyOrigin, contentRevision = it.contentRevision) } ?: row
            }
            if (isProjectionRetracted(id,row)) return@mapNotNull previous ?: row
            val identityOnly = atom?.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE
            val projected = ContextInjectionFilter.projectMessage(row)
            if (projected == null) {
                if (revision != null) retractProjection(id,mapOf(row.id to revision))
                return@mapNotNull previous ?: row
            }
            if (atom != null && (revision != null || identityOnly)) {
                val changed = atom.reconcileTimelineBody(row)
                if (changed != atom) {
                    atoms[atom.clientMessageId] = changed
                    atomsChanged = true
                }
            }
            if (revision != null && (revision > content.revision || verifiesOldBody)) {
                saveContentRevision(id,row.id,revision,false)
                if (!identityOnly) {
                    val current = attachmentIds(row.parts)
                    enqueueMediaTransition(id,row.id,revision,(attachmentIds(previous?.parts.orEmpty()) + content.deletedAttachmentIds).distinct() - current.toSet(),true)
                    enqueueMediaTransition(id,row.id,revision,current,false)
                }
            }
            row
        }
        if (atomsChanged) saveSendAtoms(id,atoms.values.toList())
        return page.copy(messages = messages)
    }

    @Synchronized fun reconcileQuery(conversationId: String,clientMessageId: ClientMessageId,row: TimelineMessage): TimelineMessage = documents.transaction {
        row.conversationId?.let { check(it.value == conversationId) { "MESSAGE_CONVERSATION_CONFLICT" } }
        check(row.clientMessageId == null || row.clientMessageId == clientMessageId) { "MESSAGE_ID_CONFLICT" }
        val identified = row.copy(conversationId = ConversationId(conversationId),clientMessageId = clientMessageId)
        if (row.isDeleted) return@transaction identified.also {
            rememberSnapshotDeletions(conversationId,TimelinePage(listOf(it),null))
        }
        if (row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && isTombstoned(conversationId,row.id)) {
            return@transaction identified.copy(parts = emptyList(),rawParts = null,state = "DELETED")
        }
        val canonical = reconcileSnapshotContent(conversationId, TimelinePage(listOf(identified),null)).messages.singleOrNull()
            ?.takeUnless { incompleteAssistantBody(identified) && isProjectionRetracted(conversationId,it) }
            ?: identified.copy(parts = emptyList(),rawParts = null,isMeta = true)
        val atoms = loadSendAtoms(conversationId)
        val original = atoms.singleOrNull { it.clientMessageId == clientMessageId && it.matchesTimelineIdentity(identified) }
        val resolved = if (original == null || original.isDeleted) canonical else {
            val accepted = original.reconcileTimelineBody(identified)
            if (accepted != original) saveSendAtoms(conversationId, atoms.map { if (it == original) accepted else it })
            mergeLocalSendAtoms(listOf(canonical),loadSendAtoms(conversationId).filter { it.clientMessageId == clientMessageId })
                .firstOrNull { it.id == identified.id } ?: canonical
        }
        if (contentRevision(conversationId,row.id).snapshotDeleted || original?.isDeleted == true) {
            return@transaction identified.copy(parts = emptyList(),rawParts = null,state = "DELETED")
        }
        ContextInjectionFilter.projectMessage(resolved) ?: resolved.copy(parts = emptyList(),rawParts = null,isMeta = true)
    }
    fun wipe() {
        documents.wipe()
        if (legacyDirectory.exists()) {
            check(legacyDirectory.renameTo(File(legacyDirectory.parentFile,"$scopeHash-removed-${UUID.randomUUID()}"))) { "MIRROR_ERASE_FAILED" }
            legacyKey.delete()
        }
    }
    override suspend fun loadConversations(): ConversationPage? = withContext(ioDispatcher) {
        synchronized(this@EncryptedConversationMirror) {
            threads()?.let { ConversationPage(it, null, threadsSnapshotRevision(), authoritative = false) }
        }
    }
    override suspend fun loadTimeline(conversationId: String): TimelinePage? = withContext(ioDispatcher) {
        val page = timeline(conversationId)
        if (page == null && loadSendAtoms(conversationId).isEmpty() && legacySent(conversationId).isEmpty() &&
            projectionRetractionIds(conversationId).isEmpty() && readTurnFileChanges(conversationId).isEmpty()) null
        else mergeTimeline(conversationId, page ?: TimelinePage(emptyList(), null, hasCompleteHistory = false))
    }
    /** 已保存的附件引用就是可恢复的保存意图，不扫描尚未读过的服务器会话。 */
    override suspend fun loadKnownMediaMessages(): List<TimelineMessage> = withContext(ioDispatcher) {
        val ids = listOf("timeline", "send-atoms", "legacy-sent").flatMap { type ->
            documents.keys(type).map { it.removePrefix("$type:") }
        }.distinct()
        ids.flatMap { id -> mergeTimeline(id, timeline(id) ?: TimelinePage(emptyList(), null, hasCompleteHistory = false)).messages.mapNotNull { row ->
            check(row.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
            val attachments=row.parts.filterIsInstance<MessagePart.Attachment>()
            if (row.isDeleted || attachments.isEmpty()) null else row.copy(conversationId=ConversationId(id),parts=attachments)
        } }
    }
    override suspend fun saveCheckpoint(checkpoint: WorkbenchCheckpoint) = withContext(ioDispatcher) { save(checkpoint) }
    override suspend fun saveSendAtomsDurably(conversationId: String, atoms: List<LocalSendAtom>) =
        withContext(ioDispatcher) { saveSendAtoms(conversationId,atoms) }
    override suspend fun flush() = withContext(ioDispatcher) { documents.flush() }
    override suspend fun closeStore() = withContext(ioDispatcher) { closeNativeStore() }
    internal fun closeNativeStore() = documents.close()
    suspend fun saveThreadsDurably(threads: List<ConversationSummary>,revision: Long? = null,expectedEpoch: Long? = null) = withContext(ioDispatcher) { saveThreads(threads,revision,expectedEpoch) }
    suspend fun saveOrganizationDurably(value: ConversationOrganization) = withContext(ioDispatcher) { saveOrganization(value) }
    suspend fun deleteConversationDurably(id: String) = withContext(ioDispatcher) { deleteConversation(id); documents.flush() }
    suspend fun archiveConversationDurably(id: String,archived: Boolean) = withContext(ioDispatcher) { archiveConversation(id,archived); documents.flush() }
    suspend fun commitTimeline(
        conversationId: String,
        page: TimelinePage,
        media: HistoricalMediaPort?,
        turnFileChangeReadVersion: Long? = null,
    ): TimelinePage = withContext(ioDispatcher) {
        saveTimeline(conversationId, page, turnFileChangeReadVersion)
        val result = mergeTimeline(conversationId,timeline(conversationId) ?: page)
        if (media != null) applyPendingMediaTransitions(media)
        result
    }
    suspend fun removeDeletedMedia(conversationId: String,messageId: String,media: HistoricalMediaPort?) = withContext(ioDispatcher) {
        documents.transaction {
            val content = contentRevision(conversationId,messageId)
            if (content.tombstoned || content.snapshotDeleted) enqueueMediaTransition(conversationId,messageId,
                content.revision.takeUnless { content.snapshotDeleted },content.deletedAttachmentIds,true)
        }
        if (media != null) applyPendingMediaTransitions(media)
    }
    fun loadCursor(accountId: String): String? {
        require(accountId == scope.accountId) { "MIRROR_SCOPE_MISMATCH" }
        return read("cursor")?.let { document -> JsonFields.string(document,"value")?.also {
            check(validEventCheckpoint(it)) { "MIRROR_CORRUPTED" }
        } }
    }
    fun saveCursor(accountId: String,cursor: String) {
        require(accountId == scope.accountId) { "MIRROR_SCOPE_MISMATCH" }
        require(validEventCheckpoint(cursor)) { "SNAPSHOT_BASELINE_INVALID" }
        documents.transaction { documents.write("cursor",encode(mapOf("value" to cursor))) }
    }
    fun clearCursor(accountId: String) {
        require(accountId == scope.accountId) { "MIRROR_SCOPE_MISMATCH" }
        documents.delete("cursor")
    }
    @Synchronized fun historyEpoch(): Long = read("history-epoch")?.let { JsonFields.long(it,"value") } ?: 0L
    private fun advanceHistoryEpoch() = documents.write("history-epoch",encode(mapOf("value" to Math.addExact(historyEpoch(),1L))))
    /** SQLite reserves a unique read fence even across separate mirror instances. */
    @Synchronized fun beginHistoryRead(): Long = documents.transaction {
        advanceHistoryEpoch()
        historyEpoch()
    }
    @Synchronized fun archiveConversation(id: String,archived: Boolean): Unit = documents.transaction {
        if (isConversationDeleted(id)) return@transaction
        advanceHistoryEpoch()
        documents.write("archive-state:$id",encode(mapOf("archived" to archived,"epoch" to historyEpoch())))
        threads()?.let { current -> saveThreads(current.map { if (it.id.value == id) it.copy(archived=archived) else it }) }
    }
    @Synchronized fun saveThreads(threads: List<ConversationSummary>,revision: Long? = null,expectedEpoch: Long? = null): Boolean = documents.transaction {
        if (expectedEpoch != null && historyEpoch() != expectedEpoch) return@transaction false
        if (expectedEpoch == null) advanceHistoryEpoch()
        lastThreads=threads.filterNot { isConversationDeleted(it.id.value) }.map { summary ->
            val receipt=read("archive-state:${summary.id.value}") ?: return@map summary
            val barrier=JsonFields.long(receipt,"epoch")
            // Only a complete authoritative read begun after the receipt can
            // replace it. Legacy receipts are cleared by that same fresh read.
            if (expectedEpoch != null && (barrier == null || expectedEpoch > barrier)) {
                documents.delete("archive-state:${summary.id.value}")
                summary
            } else summary.copy(archived=JsonFields.bool(receipt,"archived") ?: summary.archived)
        }
        val token=if (expectedEpoch != null) revision else revision ?: threadsSnapshotRevision()
        val acceptedReadEpoch=expectedEpoch ?: read("threads")?.let { JsonFields.long(it,"acceptedReadEpoch") }
        documents.write("threads",encode(mapOf("threads" to lastThreads.map(::thread),"snapshotRevision" to token,
            "acceptedReadEpoch" to acceptedReadEpoch)))
        true
    }
    @Synchronized fun threadsSnapshotRevision(): Long? = read("threads")?.let { JsonFields.long(it,"snapshotRevision") }
    @Synchronized fun threads(): List<ConversationSummary>? = read("threads")?.let {
        JsonFields.objects(it,"threads")
            .map(::decodeThread)
            .filterNot { thread -> isConversationDeleted(thread.id.value) }
            .map { thread -> thread.copy(title = ContextInjectionFilter.sanitizeTitleText(thread.title)) }
    }

    private fun turnFileChangeIndexKey(conversationId: String) = "turn-file-change-index:$conversationId"
    private fun turnFileChangeKey(conversationId: String, generationId: String) = "turn-file-change:$conversationId:$generationId"
    private fun turnFileChangeIds(conversationId: String): List<String> =
        JsonFields.strings(read(turnFileChangeIndexKey(conversationId)), "generationIds")

    private enum class TurnFileChangeSource(val wireValue: String) {
        LIVE("live"),
        HISTORY("history"),
    }

    /** 在发出远端请求前预留版本，同一镜像的不同句柄按请求次序比较历史补丁。 */
    @Synchronized internal fun beginTurnFileChangeRead(): Long = documents.transaction {
        nextTurnFileChangeVersion()
    }

    private fun nextTurnFileChangeVersion(): Long {
        val previous = JsonFields.long(read(TURN_FILE_CHANGE_VERSION), "value") ?: 0L
        val version = Math.addExact(previous, 1L)
        documents.write(TURN_FILE_CHANGE_VERSION, encode(mapOf("value" to version)))
        return version
    }

    /** 只读取目标会话的权威轮次补丁，空补丁也是有效快照。 */
    @Synchronized fun readTurnFileChanges(conversationId: String): Map<String, TurnFileChangeSummary> = documents.transaction {
        if (isConversationDeleted(conversationId)) return@transaction emptyMap()
        turnFileChangeIds(conversationId).associateWith { generationId ->
            val value = read(turnFileChangeKey(conversationId, generationId)) ?: error("MIRROR_CORRUPTED")
            TurnFileChangeSummary(
                files = JsonFields.objects(value, "files").map(::decodeFileChange),
                totalAddedLines = JsonFields.int(value, "totalAddedLines"),
                totalRemovedLines = JsonFields.int(value, "totalRemovedLines"),
                authoritativeTurnDiff = true,
            )
        }
    }

    private fun saveTurnFileChanges(event: VerifiedConversationEvent.TurnFileChangesUpdated) {
        saveTurnFileChangeEntry(event.conversationId.value, event.generationId, event.summary, TurnFileChangeSource.LIVE)
    }

    private fun saveTurnFileChangeEntry(
        conversationId: String,
        generationId: String,
        summary: TurnFileChangeSummary,
        source: TurnFileChangeSource,
        readVersion: Long? = null,
    ) {
        if (!summary.authoritativeTurnDiff || generationId.isBlank()) return
        val key = turnFileChangeKey(conversationId, generationId)
        if (source == TurnFileChangeSource.HISTORY) {
            val existing = read(key)
            // 缺少元数据的旧记录按历史版本零处理。远端分页标识没有跨读取的单调保证。
            if (JsonFields.string(existing, "source") == TurnFileChangeSource.LIVE.wireValue) return
            if (readVersion != null && (JsonFields.long(existing, "version") ?: 0L) > readVersion) return
        }
        val ids = turnFileChangeIds(conversationId)
        // 独立保存每轮补丁，只在出现新轮次时更新索引。
        documents.write(key, encode(mapOf(
            "source" to source.wireValue,
            "version" to (readVersion ?: nextTurnFileChangeVersion()),
            "files" to summary.files.map(::encodeFileChange),
            "totalAddedLines" to summary.totalAddedLines,
            "totalRemovedLines" to summary.totalRemovedLines,
        )))
        if (generationId !in ids) {
            documents.write(turnFileChangeIndexKey(conversationId), encode(mapOf("generationIds" to ids + generationId)))
        }
    }

    /** A durable barrier prevents an in-flight read, old checkpoint or replay from reopening a deleted identity. */
    @Synchronized fun deleteConversation(id: String): Unit = documents.transaction {
        if (isConversationDeleted(id)) return@transaction
        val storedRows = timeline(id)?.messages.orEmpty() + legacySent(id)
        val atomRows = mergeLocalSendAtoms(emptyList(),loadSendAtoms(id))
        (storedRows + atomRows).groupBy { it.id }.forEach { (messageId, rows) ->
            enqueueMediaTransition(id,messageId,null,attachmentIds(rows.flatMap { it.parts }),true)
        }
        advanceHistoryEpoch()
        documents.write("deleted-conversation:$id",encode(mapOf("deleted" to true)))
        listOf("timeline", "send-atoms", "legacy-sent", "archive-state", "projection-retraction-index")
            .forEach { type -> documents.delete("$type:$id") }
        listOf("event-revision", "message-status", "projection-retraction", "failed-generation").forEach { type ->
            documents.keys(type).filter { it.startsWith("$type:$id:") }.forEach(documents::delete)
        }
        turnFileChangeIds(id).forEach { generationId -> documents.delete(turnFileChangeKey(id, generationId)) }
        documents.delete(turnFileChangeIndexKey(id))
        saveThreads((threads() ?: lastThreads).filterNot { it.id.value == id })
        val organization=organization()
        saveOrganization(organization.copy(customOrder=organization.customOrder.filterNot { it == id },assignments=organization.assignments-id))
        load()?.let(::save)
    }
    private fun writeTimeline(id: String, page: TimelinePage) = documents.write("timeline:$id", encode(mapOf(
        "revision" to page.snapshotRevision,
        "deletedMessageIds" to page.deletedMessageIds.toList(),
        "hasCompleteHistory" to page.hasCompleteHistory,
        "messages" to page.messages.map(::message),
    )))

    private fun decodeTimeline(document: JsonValue.JObject) = TimelinePage(
        messages = JsonFields.objects(document, "messages").map(::decodeMessage),
        nextCursor = null,
        snapshotRevision = JsonFields.long(document, "revision"),
        deletedMessageIds = JsonFields.strings(document, "deletedMessageIds").toSet(),
        // 旧镜像和旧快照缺少完整性记录，保留原消息供离线回退。
        hasCompleteHistory = JsonFields.bool(document, "hasCompleteHistory") ?: false,
    )

    @Synchronized fun saveTimeline(
        id: String,
        page: TimelinePage,
        turnFileChangeReadVersion: Long? = null,
    ): Unit = documents.transaction {
        if (isConversationDeleted(id)) return@transaction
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
        writeTimeline(id,canonical.copy(messages=retained.map { settleFailedStreamingRow(id,it) }.sortedWith(timelineOrderComparator),
            deletedMessageIds=canonical.deletedMessageIds + previous?.deletedMessageIds.orEmpty() + canonical.messages.filter { it.isDeleted }.map { it.id }))
        page.turnFileChanges.forEach { (generationId, summary) ->
            saveTurnFileChangeEntry(id, generationId, summary, TurnFileChangeSource.HISTORY, turnFileChangeReadVersion)
        }
    }
    @Synchronized fun timeline(id: String): TimelinePage? =
        if (isConversationDeleted(id)) null else read("timeline:$id")?.let { document ->
            val page = decodeTimeline(document)
            page.copy(messages = page.messages.map { settleFailedStreamingRow(id, it) })
        }
    @Synchronized fun apply(event: VerifiedConversationEvent): Unit = documents.transaction {
        if (eventConversationId(event)?.let(::isConversationDeleted) == true && event !is VerifiedConversationEvent.ConversationsChanged) return@transaction
        when(event) {
            is VerifiedConversationEvent.ConversationsChanged -> if (event.deleted) event.conversationId?.value?.let(::deleteConversation) else Unit
            is VerifiedConversationEvent.TurnFileChangesUpdated -> saveTurnFileChanges(event)
            is VerifiedConversationEvent.TimelineUpsert -> event.message.conversationId?.value?.let { id ->
                // 原生历史将无修订撤回包装为 revision=0；先按身份保存删除事实，不能被旧正文版本挡住。
                if (event.message.isDeleted && event.message.contentRevision == null) {
                    rememberSnapshotDeletions(id,TimelinePage(listOf(event.message),null))
                    return@let
                }
                if (event.message.isDeleted) {
                    apply(VerifiedConversationEvent.TimelineTombstoned(event.eventId,event.occurredAt,event.message.id,event.revision,event.message.conversationId))
                    return@let
                }
                val atoms=loadSendAtoms(id)
                val incoming = alignedUserUpsert(event.message,atoms) ?: return@let
                if (isLateFailedStreaming(id,incoming)) return@let
                val revision=contentRevision(id,incoming.id)
                if (revision.snapshotDeleted || event.revision <= projectionRetraction(id,incoming.id)) return@let
                if (revision.tombstoned && incoming.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE) return@let
                val old = timeline(id) ?: TimelinePage(emptyList(), null, hasCompleteHistory = false)
                val previousRow = old.messages.firstOrNull { it.id == incoming.id }
                if (incompleteBodyIsRetracted(id,incoming,previousRow)) return@let
                val upsert = retainTimelineFailure(incoming.retainingVerifiedBody(previousRow),previousRow)
                val verifiesOldBody = upsert.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !revision.tombstoned &&
                    previousRow?.bodyOrigin == MessageBodyOrigin.UNVERIFIED
                if (!verifiesOldBody && (event.revision < revision.revision || (event.revision == revision.revision && revision.tombstoned))) return@let
                val versionedMessage = upsert.copy(contentRevision = upsert.contentRevision ?: event.revision)
                val existing = atoms.singleOrNull { it.matchesTimelineIdentity(versionedMessage) }
                val projected = ContextInjectionFilter.projectMessage(versionedMessage)
                if (existing != null) {
                    val atom = existing.reconcileTimelineBody(versionedMessage,event.revision)
                    if (atom != existing) saveSendAtoms(id,atoms.map { if (it == existing) atom else it })
                } else if (projected?.bodyOrigin == MessageBodyOrigin.LEGACY_COMPAT && isUserSender(projected.sender)) {
                    projected.clientMessageId?.takeIf { client -> atoms.none { it.clientMessageId == client || it.messageId == projected.id } }?.let { client ->
                        val status = statusRevision(id,projected.id)
                        val atom = LocalSendAtom(ConversationId(id),client,projected.parts,projected.timestamp,
                            contentRevision = event.revision,bodyOrigin = projected.bodyOrigin).identified(projected.id,projected.batchId)
                        saveSendAtoms(id,atoms + if (status == null) atom else atom.copy(
                            status = status.status,statusRevision = status.revision,errorCode = status.errorCode,failure = status.failure))
                    }
                }
                if (projected == null && upsert.bodyOrigin != MessageBodyOrigin.UNVERIFIED) {
                    retractProjection(id,mapOf(upsert.id to event.revision))
                }
                val legacy=legacySent(id)
                if (projected != null && legacy.any { it.id == upsert.id }) saveLegacySent(id,legacy.map {
                    if (it.id == upsert.id) withDurableStatus(id,upsert) else it
                })
                val previousMedia = (attachmentIds(previousRow?.parts.orEmpty()) +
                    attachmentIds(existing?.parts.orEmpty()) + attachmentIds(legacy.filter { it.id == upsert.id }.flatMap { it.parts }) +
                    revision.deletedAttachmentIds).distinct()
                val currentMedia = attachmentIds(upsert.parts)
                val identityOnly = existing?.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION && upsert.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE
                val validated = projected != null && upsert.bodyOrigin != MessageBodyOrigin.UNVERIFIED
                if (validated && !identityOnly) {
                    enqueueMediaTransition(id,upsert.id,event.revision,previousMedia - currentMedia.toSet(),true)
                    enqueueMediaTransition(id,upsert.id,event.revision,currentMedia,false)
                }
                val updatedRows = old.messages.associateByTo(linkedMapOf()) { it.id }
                if (validated || previousRow == null) {
                    val incomingMessage = upsert.copy(contentRevision = event.revision,
                        orderSequence = upsert.orderSequence ?: previousRow?.orderSequence)
                    updatedRows[upsert.id] = withDurableStatus(id, incomingMessage)
                }
                if (validated && isVerifiedTurnFailure(upsert)) rememberFailedGeneration(id,upsert.generationId)
                writeTimeline(id, old.copy(messages = updatedRows.values.map { settleFailedStreamingRow(id,it) }.sortedWith(timelineOrderComparator)))
                if (validated) saveContentRevision(id,upsert.id,event.revision,false)
            }
            is VerifiedConversationEvent.TimelineTombstoned -> event.conversationId?.value?.let { id ->
                if (event.projectionOnly) {
                    retractProjection(id,mapOf(event.messageId to event.revision))
                    return@let
                }
                val content=contentRevision(id,event.messageId)
                if (event.revision < content.revision) return@let
                val atoms=loadSendAtoms(id)
                if (event.revision < (atoms.firstOrNull { it.messageId == event.messageId }?.contentRevision ?: -1L)) return@let
                val baseline=timeline(id)
                val legacy=legacySent(id)
                val mediaIds=(baseline?.messages.orEmpty().filter { it.id == event.messageId }.flatMap { it.parts } +
                    legacy.filter { it.id == event.messageId }.flatMap { it.parts } +
                    atoms.filter { it.messageId == event.messageId }.flatMap { it.parts })
                    .filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
                // 删除屏障与附件身份先落盘，后续正文清理失败时仍可按原事件重放。
                saveContentRevision(id,event.messageId,event.revision,true,(content.deletedAttachmentIds + mediaIds).distinct())
                clearStatusFailure(id,event.messageId)
                enqueueMediaTransition(id,event.messageId,event.revision,content.deletedAttachmentIds + mediaIds,true)
                if (atoms.any { it.messageId == event.messageId }) saveSendAtoms(id,atoms.map {
                    if (it.messageId == event.messageId) it.copy(parts=emptyList(),contentRevision=event.revision,tombstoneRevision=event.revision) else it
                })
                if (legacy.any { it.id == event.messageId }) saveLegacySent(id,legacy.filterNot { it.id == event.messageId })
                baseline?.let { page -> saveTimeline(id,page.copy(messages=page.messages.filterNot { it.id == event.messageId })) }
                removeRetainedHistory(id,event.messageId)
            }
            is VerifiedConversationEvent.MessageStatus -> {
                val id=event.conversationId.value
                val knownStatus = statusRevision(id,event.messageId)
                if (knownStatus?.accepts(event) == false) return@transaction
                val deleted = isTombstoned(id,event.messageId)
                val atoms=loadSendAtoms(id)
                val existing=atoms.firstOrNull { it.clientMessageId == event.clientMessageId || it.messageId == event.messageId }
                // 身份映射分叉时丢弃这条事件：它不属于本地这个原子，带正确 clientMessageId 的
                // 后续事件仍会把状态推进；把可恢复的镜像做成硬崩溃没有任何收益。
                if (existing != null && existing.clientMessageId != event.clientMessageId) return@transaction
                if (event.revision < (existing?.statusRevision ?: -1L)) return@transaction
                val baseline=timeline(id)
                val knownRow=baseline?.messages?.firstOrNull { it.id == event.messageId && isUserSender(it.sender) }
                if (knownRow?.clientMessageId?.let { it != event.clientMessageId } == true) return@transaction
                val rowGeneration = knownRow?.generationId
                if (event.failure != null && rowGeneration != null && event.generationId != null && rowGeneration != event.generationId &&
                    !(rowGeneration == "request:${event.clientMessageId.value}" && knownRow?.clientMessageId == event.clientMessageId)
                ) return@transaction
                event.generationId?.let { generation -> saveGenerationFacts(associations=listOf(event.messageId,event.clientMessageId.value).map {
                    SavedMessageGeneration(id,it,generation,event.revision)
                }) }
                val generationId = event.generationId ?: knownStatus?.generationId ?: rowGeneration
                val failure = if (event.status == AgentMessageStatus.FAILED && !deleted) {
                    if (event.failure != null && existing?.delivery != MessageDeliveryMode.STEER) rememberFailedGeneration(id,event.generationId)
                    preserveFailure(event.failure,knownStatus?.failure?.takeIf { knownStatus.matches(event.clientMessageId,event.generationId) })
                } else null
                val status = StatusRevision(event.status,event.revision,event.errorCode,failure,generationId,event.clientMessageId)
                saveStatusRevision(id,event.messageId,status)
                val projectedKnownRow = knownRow?.let { ContextInjectionFilter.projectMessage(it) }
                if (existing != null || projectedKnownRow != null) {
                    val atom=(existing ?: LocalSendAtom(
                        ConversationId(id),
                        event.clientMessageId,
                        projectedKnownRow!!.parts,
                        projectedKnownRow.timestamp,
                        bodyOrigin = projectedKnownRow.bodyOrigin,
                    )).identified(event.messageId).copy(status=event.status,statusRevision=event.revision,errorCode=event.errorCode,failure=failure)
                    saveSendAtoms(id,atoms.filterNot { it.clientMessageId == atom.clientMessageId } + atom)
                }
                baseline?.let { page -> saveTimeline(id,page.copy(messages=page.messages.map {
                    if (it.id == event.messageId) it.copy(state=event.status.wireValue,errorCode=event.errorCode?.wireValue,
                        clientMessageId=event.clientMessageId,generationId=generationId ?: it.generationId,failure=failure) else it
                })) }
            }
            is VerifiedConversationEvent.TitleUpdated -> {
                val cleanTitle = ContextInjectionFilter.sanitizeTitleText(event.newTitle)
                if (cleanTitle.isNotEmpty()) {
                    threads()?.let { list -> saveThreads(list.map { if (it.id == event.conversationId) it.copy(title = cleanTitle) else it }) }
                }
            }
            is VerifiedConversationEvent.GenerationCancelled -> event.conversationId?.value?.let { id ->
                saveGenerationFacts(confirmedCancellations=listOf(SavedCancellation(id,event.generationId)))
            }
            else -> Unit
        }
    }
    suspend fun applyAndCommit(event: VerifiedConversationEvent) = withContext(ioDispatcher) {
        synchronized(this@EncryptedConversationMirror) {
            documents.transaction {
                apply(event)
                if (event.eventId.isNotBlank()) saveCursor(scope.accountId,event.eventId)
            }
        }
        documents.flush()
    }
    /** 原子切换一个加密快照；重建失败时，前一代快照仍然可读。 */
    @Synchronized fun installBaseline(threads: List<ConversationSummary>, pages: Map<String,TimelinePage>, cursor: String,
        expectedHistoryEpoch: Long? = null, threadsSnapshotRevision: Long? = null): Boolean = documents.transaction {
        val epoch=expectedHistoryEpoch ?: beginHistoryRead()
        if (historyEpoch() != epoch) return@transaction false
        pages.forEach { (id,page) -> rememberSnapshotDeletions(id,page) }
        val cleanPages=pages.mapValues { (id,page) -> page.copy(messages=page.messages.filterNot { it.isDeleted || isTombstoned(id,it.id) },
            deletedMessageIds=page.deletedMessageIds + page.messages.filter { it.isDeleted }.map { it.id }) }
        check(saveThreads(threads,threadsSnapshotRevision,epoch)) { "SNAPSHOT_STALE" }
        // 所有线程、消息和基线游标同事务提交，进程中断不能产生半代快照。
        cleanPages.forEach { (id,page) -> saveTimeline(id,page) }
        documents.keys("timeline").filter { it.removePrefix("timeline:") !in cleanPages }.forEach(documents::delete)
        // 删除屏障与状态修订属于发送事实，不能随空的历史快照丢弃。
        documents.keys("snapshot").forEach(documents::delete)
        documents.delete("baseline")
        saveCursor(scope.accountId,cursor)
        true
    }
    suspend fun installBaselineAndCommit(threads: List<ConversationSummary>,pages: Map<String,TimelinePage>,cursor: String,
        expectedHistoryEpoch: Long? = null, threadsSnapshotRevision: Long? = null) = withContext(ioDispatcher) {
        installBaseline(threads,pages,cursor,expectedHistoryEpoch,threadsSnapshotRevision).also { installed ->
            if (installed) documents.flush()
        }
    }
    @Synchronized fun finishBaselineRecovery(): Unit = documents.transaction {
        val key = read("baseline")?.let { JsonFields.string(it,"generation") } ?: return@transaction
        // Legacy staged snapshots have no request fence. Once a fresh complete
        // read has committed, they cannot replace its rows, timelines or cursor.
        if (read("threads")?.let { JsonFields.long(it,"acceptedReadEpoch") } != null) {
            documents.delete("baseline")
            return@transaction
        }
        val snap = read(key) ?: error("MIRROR_CORRUPTED")
        saveThreads(JsonFields.objects(snap,"threads").map(::decodeThread))
        val pages=JsonFields.objects(snap,"timelines")
        pages.forEach { p -> saveTimeline(str(p,"id"), decodeTimeline(p)) }
        val ids=pages.map { str(it,"id") }.toSet()
        documents.keys("timeline").filter { it.removePrefix("timeline:") !in ids }.forEach(documents::delete)
        JsonFields.string(snap,"cursor")?.let { saveCursor(scope.accountId,it) }
        documents.delete("baseline")
    }
}

class MirroredConversationRepository(private val delegate: ConversationRepository, private val mirror: EncryptedConversationMirror,private val media:HistoricalMediaPort?=null,
    /** The delegate's shared operation store already commits these receipts while holding its lock. */
    private val managementCommittedByDelegate: Boolean = false,
    /** 中间流式快照的落盘合并间隔；终态与非流式事件不受影响。 */
    private val streamingPersistIntervalMillis: Long = 500L,
    /** 可注入时钟：测试用假时钟验证合并不必真的等待。 */
    private val clock: () -> Long = { System.nanoTime() },
) : ConversationRepository by delegate, GenerationTracker, EventCommitBarrier, com.openandroidintelligence.conversation.model.StreamHealthSource, MessageOutcomeQuery {
    private var lastStreamingPersistAtNanos: Long? = null
    private val inFlightEventCommits = MutableStateFlow(0)
    override val generationId get()=(delegate as GenerationTracker).generationId
    override val generationState get()=(delegate as GenerationTracker).generationState
    override val generationSnapshot get()=(delegate as GenerationTracker).generationSnapshot
    override val streamHealth get()=(delegate as com.openandroidintelligence.conversation.model.StreamHealthSource).streamHealth
    override val streamFailureDetail get()=(delegate as? StreamHealthSource)?.streamFailureDetail ?: emptyFlow()
    override suspend fun awaitPendingEventCommits() {
        val delegateBarrier = delegate as? EventCommitBarrier
        do {
            delegateBarrier?.awaitPendingEventCommits()
            inFlightEventCommits.first { it == 0 }
        } while (inFlightEventCommits.value > 0)
    }
    override suspend fun queryMessage(conversationId:String,clientMessageId:ClientMessageId):TimelineMessage? =
        (delegate as? MessageOutcomeQuery)?.queryMessage(conversationId,clientMessageId)?.let {
            val reconciled = mirror.reconcileQuery(conversationId,clientMessageId,it)
            if (media != null) mirror.applyPendingMediaTransitions(media)
            if (reconciled.isDeleted) reconciled else ContextInjectionFilter.projectMessage(reconciled)
        }
    override suspend fun listConversations(scope: ConversationScope, page: PageRequest): ConversationPage = try {
        if (page.cursor == null) refreshCompleteHistory(scope)
        else delegate.listConversations(scope,page).let { paged ->
            paged.copy(conversations = paged.conversations.map {
                it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title))
            })
        }
    } catch (c: CancellationException) { throw c } catch (e: java.io.IOException) {
        if (page.cursor == null) withContext(Dispatchers.IO) { mirror.threads()?.let { ConversationPage(it,null,mirror.threadsSnapshotRevision(),authoritative=false) } } ?: throw e else throw e
    }
    private suspend fun refreshCompleteHistory(scope: ConversationScope): ConversationPage {
        repeat(2) { attempt ->
            currentCoroutineContext().ensureActive()
            val epoch=withContext(Dispatchers.IO) { mirror.beginHistoryRead() }
            val page=delegate.completeConversations(scope)
            val sanitizedPage = page.copy(conversations = page.conversations.map {
                it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title))
            })
            if (!page.authoritative || page.nextCursor != null) return sanitizedPage
            if (mirror.saveThreadsDurably(sanitizedPage.conversations,page.snapshotRevision,epoch) || attempt == 1) return sanitizedPage
            // Pending native operation recovery can advance the mirror after
            // this read reserved its fence; refetch once from the new baseline.
        }
        error("CONVERSATIONS_RESYNC_FAILED")
    }
    override suspend fun readOrganization(): ConversationOrganization = try {
        delegate.readOrganization().also { mirror.saveOrganizationDurably(it) }
    } catch (c: CancellationException) { throw c } catch (e: java.io.IOException) { withContext(Dispatchers.IO) { mirror.organization() } }
    override suspend fun updateOrganization(expectedRevision: Long,organization: ConversationOrganization): ConversationOrganization =
        delegate.updateOrganization(expectedRevision,organization).also { mirror.saveOrganizationDurably(it) }
    override suspend fun setArchived(conversationId: String,archived: Boolean) {
        delegate.setArchived(conversationId,archived)
        if (!managementCommittedByDelegate) mirror.archiveConversationDurably(conversationId,archived)
    }
    override suspend fun deleteConversation(conversationId: String) {
        delegate.deleteConversation(conversationId)
        if (!managementCommittedByDelegate) mirror.deleteConversationDurably(conversationId)
        if (media != null) mirror.applyPendingMediaTransitions(media)
    }
    override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
        mirror.readRemoteTimeline(delegate, conversationId, page, media)
    override fun observeEvents(scope: ConversationScope) = flow {
        if (media != null) mirror.applyPendingMediaTransitions(media)
        delegate.observeEvents(scope).collect { event ->
            inFlightEventCommits.update { it + 1 }
            try {
                val streaming = event is VerifiedConversationEvent.TimelineUpsert &&
                    ContextInjectionFilter.classifySender(event.message.sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
                    event.message.state == "STREAMING"
                val now = clock()
                val intervalNanos = streamingPersistIntervalMillis * 1_000_000L
                // 中间流式快照不是最终事实：按间隔合并落盘，避免每帧一次加密事务把上游读流压成背压。
                // 终态/用户消息/状态事件始终立即落盘，崩溃最多丢一个间隔内的中间文本。
                val persist = !streaming || lastStreamingPersistAtNanos.let { last -> last == null || now - last >= intervalNanos }
                if (persist) {
                    if (streaming) lastStreamingPersistAtNanos = now
                    mirror.applyAndCommit(event)
                    if (media != null) mirror.applyPendingMediaTransitions(media)
                }
                mirror.projectEvent(event)?.let { emit(it) }
            } finally {
                inFlightEventCommits.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }
}

private val timelineOrderComparator = compareBy<TimelineMessage>(
    { it.timestamp },
    { it.orderSequence ?: Long.MAX_VALUE },
)
