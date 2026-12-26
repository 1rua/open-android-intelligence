package com.openandroidintelligence.mobile.conversations

import android.content.Context
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.gateway.schema.*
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

/** 加密范围包含 Gateway 身份；不同宿主的同名账号不会共用文档。 */
class EncryptedConversationMirror(context: Context, private val scope: ConversationScope,
    keyProvider:com.openandroidintelligence.encrypted.store.AesGcmKeyProvider?=null,
    internal val ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : AwaitableWorkbenchPersistence, ConversationManagementOperationStore {
    private val documentScope="conversation-mirror-v1:"+Json.canonical(Json.of(listOf(scope.profileId,scope.gatewayId,scope.accountId,scope.installId)))
    private val scopeHash = SqliteConversationRecords.digest(documentScope)
    private val managementLock = managementLockForScope(scopeHash)
    private val legacyKey = keyProvider ?: AndroidKeystoreOutboxKeyProvider("oai_documents_$scopeHash")
    private val legacyDirectory = File(context.noBackupFilesDir, "private-documents/$scopeHash")
    internal val documents = SqliteConversationRecords(context, scopeHash,
        keyProvider ?: AndroidKeystoreOutboxKeyProvider("open_android_intelligence_mirror_v1_$scopeHash"),
        EncryptedDocuments(context,documentScope,legacyKey))
    private val readingProgress = MirrorReadingProgress(this)
    internal val readingProgressStore = ConversationReadingProgressStore(
        scope, readingProgress::load, readingProgress::save, ioDispatcher,
    )
    internal val turnFileChanges = MirrorTurnFileChanges(documents)
    internal val executionEvents = MirrorExecutionEvents(documents)
    internal val historyWindows = MirrorHistoryWindows(documents, scopeHash)
    internal val progressiveHistory = MirrorProgressiveHistory(this, documents, historyWindows, turnFileChanges, ioDispatcher)
    internal var lastThreads: List<ConversationSummary> = emptyList()
    private val mediaTransitions = Mutex()
    // 新句柄先恢复前次未完成的附件待办。纯文本流不逐段全表扫描。
    @Volatile internal var mediaTransitionsPending = true
    private companion object {
        private const val REMOTE_PROJECTION_REVISION_RANGE = 1L shl 32
        private const val REMOTE_PROJECTION_REVISION_RESERVATION = "remote-projection-revision-reservation"
        private val managementLocks = mutableMapOf<String, java.lang.ref.WeakReference<Mutex>>()
        @Synchronized fun managementLockForScope(scope: String): Mutex {
            managementLocks.entries.removeAll { it.value.get() == null }
            return managementLocks[scope]?.get() ?: Mutex().also {
                managementLocks[scope] = java.lang.ref.WeakReference(it)
            }
        }
    }

    init {
        documents.transaction { restoreCheckpointRows() }
        // 已提交的新库是唯一写入权威；旧文档只移入复核目录，失败时不触碰原文件。
        if (legacyDirectory.isDirectory) {
            val retained = File(legacyDirectory.parentFile, "$scopeHash-migrated-${UUID.randomUUID()}")
            check(legacyDirectory.renameTo(retained)) { "MIRROR_MIGRATION_CLEANUP_FAILED" }
            if (keyProvider == null) legacyKey.delete()
        }
    }
    internal fun obj(value: JsonValue?) = JsonFields.obj(value) ?: error("MIRROR_CORRUPTED")
    internal fun str(o: JsonValue.JObject, key: String) = JsonFields.string(o,key) ?: error("MIRROR_CORRUPTED")
    internal fun encode(value: Any?) = Json.canonical(Json.of(value)).toByteArray()
    internal fun read(key: String) = documents.read(key)?.let { obj(Json.parse(it.decodeToString())) }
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

    @Synchronized override fun save(checkpoint: WorkbenchCheckpoint) = writeCheckpoint(checkpoint)
    @Synchronized override fun load(): WorkbenchCheckpoint? = loadCheckpoint(includeTimeline = true)

    @Synchronized override fun loadSendAtoms(conversationId: String) = readSendAtoms(conversationId)

    /** 磁盘上先到的事件修订优先，较晚的 HTTP 回执不能倒退 Agent 状态或撤销删除。 */
    @Synchronized override fun saveSendAtoms(conversationId: String, atoms: List<LocalSendAtom>) =
        writeSendAtoms(conversationId, atoms)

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

    /** 按归档候选读取已核验的正文和撤回。 */
    internal suspend fun readCodexArchiveEvidence(id: String, messageIds: Set<String>) =
        withContext(ioDispatcher) { documents.transaction { documents.readCodexArchiveEvidence(id, messageIds, ::decodeMessage) } }

    @Synchronized fun deletedMediaIds(conversationId: String,messageId: String): List<String> =
        contentRevision(conversationId,messageId).let { if (it.tombstoned || it.snapshotDeleted) it.deletedAttachmentIds else emptyList() }
    /** 向界面投影明确的快照删除屏障，不让迟到正文事件重新进入显示缓存。 */
    @Synchronized fun projectEvent(event: VerifiedConversationEvent): VerifiedConversationEvent? = projectStoredEvent(event)

    /** 必须在恢复下载与本地已知附件之前等待完成；异常保留原记录供下次重试。 */
    suspend fun applyPendingMediaTransitions(media: HistoricalMediaPort) = withContext(ioDispatcher) {
        mediaTransitions.withLock {
            var complete = false
            try {
                drainMediaTransitions(media)
                complete = true
            } finally {
                // 正文提交仍可读取；媒体保持封锁，直到同一持久待办被真实补做并确认。
                (media as? EncryptedHistoryMediaCache)?.setPendingTransitionsBlocked(!complete)
            }
        }
    }

    /** 纯远端基线和本地发送事实只在读取时合并，空快照不删除发送事实。 */
    @Synchronized fun mergeTimeline(conversationId: String,page: TimelinePage): TimelinePage = documents.transaction {
        if (isConversationDeleted(conversationId)) return@transaction TimelinePage(emptyList(), null, hasCompleteHistory = page.hasCompleteHistory)
        retractProjection(conversationId,page.projectionRetractions)
        val canonical=reconcileSnapshotContent(conversationId,page)
        rememberSnapshotDeletions(conversationId,canonical)
        projectTimelineRows(conversationId, canonical, legacySent(conversationId), loadSendAtoms(conversationId),
            readTurnFileChanges(conversationId)).withExecutionEvents(conversationId, recent = null)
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
        resolveQuery(conversationId, clientMessageId, identified)
    }

    @Synchronized fun wipe() {
        readingProgressStore.close()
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
        readLocalTimelineIo(true) { localTimeline(conversationId, reportLocalFailure = true) }
    }
    /** 先锁镜像实例，再用同一数据库事务读取正文、撤回和本地发送记录。 */
    @Synchronized private fun localTimeline(id: String, reportLocalFailure: Boolean): TimelinePage? = documents.transaction {
        val page = readStoredTimeline(id, reportLocalFailure)
        if (page == null && loadSendAtoms(id).isEmpty() && legacySent(id).isEmpty() &&
            projectionRetractionIds(id).isEmpty() && readTurnFileChanges(id).isEmpty() &&
            !executionEvents.hasEvents(id)) return@transaction null
        mergeTimeline(id, page ?: TimelinePage(emptyList(), null, hasCompleteHistory = false))
    }

    override suspend fun loadRecentTimeline(conversationId: String): TimelinePage? = progressiveHistory.loadRecentWindow(conversationId, online = false)

    internal fun hasLocalWindowRows(id: String): Boolean =
        loadSendAtoms(id).isNotEmpty() || legacySent(id).isNotEmpty() || executionEvents.hasEvents(id)

    @Synchronized internal fun <T> readWindow(id: String, action: () -> T?): T? = readLocalTimelineIo(true) {
        documents.transaction { if (isConversationDeleted(id)) null else action() }
    }

    internal fun TimelinePage.withExecutionEvents(id: String, recent: Boolean?): TimelinePage {
        val store = this@EncryptedConversationMirror.executionEvents
        val supplied = executionEvents.asSequence().filter { it.conversationId.value == id }.map { it.generationId }.toSet()
        val events = if (recent == null) store.readAll(id) else store.readWindow(id, messages, recent, supplied)
        val visible = events.mapNotNull { event ->
            val steps = event.steps.filterNot { step -> step.sourceMessageId?.let { isTombstoned(id, it) } == true }
            event.copy(steps = steps).takeIf { steps.isNotEmpty() }
        }
        return copy(executionEvents = visible)
    }

    /** 读取预缓存对应的目录更新时间。 */
    internal suspend fun isPrefetchCurrent(conversationId: String, updatedAt: Long): Boolean =
        progressiveHistory.isPrefetchCurrent(conversationId, updatedAt)

    /** 后台任务提交已核验的最近窗口。 */
    internal suspend fun commitPrefetchedRecent(
        summary: ConversationSummary, page: TimelinePage, backend: String? = null, stillCurrent: () -> Boolean,
    ): Boolean = progressiveHistory.commitPrefetchedRecent(summary, page, backend, stillCurrent)

    /** 已保存的附件引用就是可恢复的保存意图，不扫描尚未读过的服务器会话。 */
    override suspend fun loadKnownMediaMessages(): List<TimelineMessage> = withContext(ioDispatcher) {
        val ids = listOf("timeline", "send-atoms", "legacy-sent").flatMap { type ->
            documents.keys(type).map { it.removePrefix("$type:") }
        }.distinct()
        ids.flatMap { id -> localTimeline(id, reportLocalFailure = false)?.messages.orEmpty().mapNotNull { row ->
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
    @Synchronized internal fun closeNativeStore() {
        readingProgressStore.close()
        documents.close()
    }
    suspend fun saveThreadsDurably(threads: List<ConversationSummary>,revision: Long? = null,expectedEpoch: Long? = null) = withContext(ioDispatcher) { saveThreads(threads,revision,expectedEpoch) }
    suspend fun saveOrganizationDurably(value: ConversationOrganization) = withContext(ioDispatcher) { saveOrganization(value) }
    suspend fun deleteConversationDurably(id: String) = withContext(ioDispatcher) { deleteConversation(id); documents.flush() }
    suspend fun archiveConversationDurably(id: String,archived: Boolean) = withContext(ioDispatcher) { archiveConversation(id,archived); documents.flush() }
    suspend fun commitTimeline(
        conversationId: String,
        page: TimelinePage,
        media: HistoricalMediaPort?,
        turnFileChangeReadVersion: Long? = null,
        allowCodexMirrorRecovery: Boolean = false,
    ): TimelinePage = withContext(ioDispatcher) {
        val (result, persisted) = synchronized(this@EncryptedConversationMirror) {
            documents.commitTimelineWithRecovery(conversationId, page, allowCodexMirrorRecovery, ::decodeMessage) {
                saveTimeline(conversationId, page, turnFileChangeReadVersion)
                mergeTimeline(conversationId, timeline(conversationId) ?: page)
            }
        }
        if (persisted && media != null) applyPendingMediaTransitions(media)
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
    /** 同一数据库的所有镜像实例都使用唯一的读取序号。 */
    @Synchronized fun beginHistoryRead(): Long = documents.transaction {
        advanceHistoryEpoch()
        historyEpoch()
    }
    @Synchronized fun archiveConversation(id: String,archived: Boolean): Unit = documents.transaction {
        if (isConversationDeleted(id)) return@transaction
        advanceHistoryEpoch()
        documents.write("archive-state:$id",encode(mapOf("archived" to archived,"epoch" to historyEpoch())))
        storedThreads()?.let { current -> saveThreads(current.map { if (it.id.value == id) it.copy(archived=archived) else it }) }
    }
    @Synchronized fun saveThreads(threads: List<ConversationSummary>,revision: Long? = null,expectedEpoch: Long? = null): Boolean = documents.transaction {
        if (expectedEpoch != null && historyEpoch() != expectedEpoch) return@transaction false
        if (expectedEpoch == null) advanceHistoryEpoch()
        lastThreads = threads.filterNot { isConversationDeleted(it.id.value) }.map { applyArchiveReceipt(it, expectedEpoch) }
        val token=if (expectedEpoch != null) revision else revision ?: threadsSnapshotRevision()
        val acceptedReadEpoch=expectedEpoch ?: read("threads")?.let { JsonFields.long(it,"acceptedReadEpoch") }
        documents.write("threads",encode(mapOf("threads" to lastThreads.map(::encodeThread),"snapshotRevision" to token,
            "acceptedReadEpoch" to acceptedReadEpoch)))
        true
    }
    @Synchronized fun threadsSnapshotRevision(): Long? = read("threads")?.let { JsonFields.long(it,"snapshotRevision") }
    @Synchronized fun threads(): List<ConversationSummary>? = documents.transaction {
        val saved = storedThreads()
        val supplemental = progressiveHistory.prefetchSummaries().filterNot { isConversationDeleted(it.id.value) }
        if (supplemental.isEmpty()) return@transaction saved
        val entries = supplemental.associateByTo(linkedMapOf()) { it.id }
        saved?.forEach { entries[it.id] = it }
        entries.values.map { summary ->
            val archived = JsonFields.bool(read("archive-state:${summary.id.value}"), "archived") ?: summary.archived
            summary.copy(archived = archived)
        }
    }

    /** 在发出远端请求前预留版本，同一镜像的不同句柄按请求次序比较历史补丁。 */
    @Synchronized internal fun beginTurnFileChangeRead(): Long = documents.transaction {
        turnFileChanges.reserveVersion()
    }

    @Synchronized fun readTurnFileChanges(conversationId: String): Map<String, TurnFileChangeSummary> = documents.transaction {
        if (isConversationDeleted(conversationId)) emptyMap() else turnFileChanges.read(conversationId)
    }

    /** 持久删除标记防止进行中的读取、旧检查点或重放重新打开已删除会话。 */
    @Synchronized fun deleteConversation(id: String): Unit = documents.transaction {
        if (isConversationDeleted(id)) return@transaction
        val storedRows = timeline(id)?.messages.orEmpty() + legacySent(id)
        val atomRows = mergeLocalSendAtoms(emptyList(),loadSendAtoms(id))
        (storedRows + atomRows).groupBy { it.id }.forEach { (messageId, rows) ->
            enqueueMediaTransition(id,messageId,null,attachmentIds(rows.flatMap { it.parts }),true)
        }
        advanceHistoryEpoch()
        documents.write("deleted-conversation:$id",encode(mapOf("deleted" to true)))
        listOf("timeline", "send-atoms", "legacy-sent", "archive-state", "projection-retraction-index", "history-window", "prefetch-summary", READING_PROGRESS_RECORD)
            .forEach { type -> documents.delete("$type:$id") }
        listOf("event-revision", "message-status", "projection-retraction", "failed-generation").forEach { type ->
            documents.keys(type).filter { it.startsWith("$type:$id:") }.forEach(documents::delete)
        }
        turnFileChanges.delete(id)
        executionEvents.delete(id)
        saveThreads((storedThreads() ?: lastThreads).filterNot { it.id.value == id })
        val organization=organization()
        saveOrganization(organization.copy(customOrder=organization.customOrder.filterNot { it == id },assignments=organization.assignments-id))
        load()?.let(::save)
        readingProgressStore.invalidate(id)
    }
    @Synchronized fun saveTimeline(
        id: String,
        page: TimelinePage,
        turnFileChangeReadVersion: Long? = null,
    ): Unit = documents.transaction {
        persistTimeline(id, page, turnFileChangeReadVersion)
    }
    @Synchronized fun timeline(id: String): TimelinePage? = readStoredTimeline(id)

    @Synchronized fun apply(event: VerifiedConversationEvent): Unit = documents.transaction {
        if (eventConversationId(event)?.let(::isConversationDeleted) == true && event !is VerifiedConversationEvent.ConversationsChanged) {
            return@transaction
        }
        when (event) {
            is VerifiedConversationEvent.TimelineUpsert -> applyTimelineUpsert(event)
            is VerifiedConversationEvent.TimelineTombstoned -> applyTimelineTombstone(event)
            is VerifiedConversationEvent.MessageStatus -> applyMessageStatus(event)
            else -> applyConversationEvent(event)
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
        if (historyEpoch() != epoch) return@transaction null
        pages.forEach { (id,page) -> rememberSnapshotDeletions(id,page) }
        val cleanPages=pages.mapValues { (id,page) -> page.copy(messages=page.messages.filterNot { it.isDeleted || isTombstoned(id,it.id) },
            deletedMessageIds=page.deletedMessageIds + page.messages.filter { it.isDeleted }.map { it.id }) }
        check(saveThreads(threads,threadsSnapshotRevision,epoch)) { "SNAPSHOT_STALE" }
        // 所有线程、消息和基线游标同事务提交，进程中断不能产生半代快照。
        cleanPages.forEach { (id,page) -> saveTimeline(id,page) }
        val retained = replaceBaselineTimelines(cleanPages.keys)
        // 删除屏障与状态修订属于发送事实，不能随空的历史快照丢弃。
        documents.keys("snapshot").forEach(documents::delete)
        documents.delete("baseline")
        saveCursor(scope.accountId,cursor)
        retained
    }?.also(readingProgressStore::retainConversations) != null
    suspend fun installBaselineAndCommit(threads: List<ConversationSummary>,pages: Map<String,TimelinePage>,cursor: String,
        expectedHistoryEpoch: Long? = null, threadsSnapshotRevision: Long? = null) = withContext(ioDispatcher) {
        installBaseline(threads,pages,cursor,expectedHistoryEpoch,threadsSnapshotRevision).also { installed ->
            if (installed) documents.flush()
        }
    }
    @Synchronized fun finishBaselineRecovery() {
        val retained = documents.transaction {
            val key = read("baseline")?.let { JsonFields.string(it,"generation") } ?: return@transaction null
            // 已提交的新读取优先，旧暂存快照不能覆盖目录、正文和游标。
            if (read("threads")?.let { JsonFields.long(it,"acceptedReadEpoch") } != null) {
                documents.delete("baseline")
                return@transaction null
            }
            val snap = read(key) ?: error("MIRROR_CORRUPTED")
            saveThreads(JsonFields.objects(snap,"threads").map(::decodeThread))
            val pages=JsonFields.objects(snap,"timelines")
            pages.forEach { p -> saveTimeline(str(p,"id"), decodeTimeline(p)) }
            val ids=pages.map { str(it,"id") }.toSet()
            val progressIds = replaceBaselineTimelines(ids)
            JsonFields.string(snap,"cursor")?.let { saveCursor(scope.accountId,it) }
            documents.delete("baseline")
            progressIds
        }
        retained?.let(readingProgressStore::retainConversations)
    }

    /** 保留新目录中尚无时间线的会话位置，同时清理已被替换的时间线和位置。 */
    private fun replaceBaselineTimelines(pageIds: Set<String>): Set<String> {
        val obsolete = documents.keys("timeline").map { it.removePrefix("timeline:") }.filterNot(pageIds::contains)
        obsolete.forEach { documents.delete("timeline:$it") }
        val retained = (lastThreads.mapTo(hashSetOf()) { it.id.value } + pageIds) - obsolete.toSet()
        documents.retainReadingProgress(retained)
        return retained
    }
}
