package com.openandroidintelligence.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.batch.DebouncePolicy
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.*
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.storage.EncryptedDocuments
import java.io.File
import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.time.Duration

internal abstract class EncryptedSendAtomFixture {
    protected val context get() = ApplicationProvider.getApplicationContext<Application>()
    protected val key = object : AesGcmKeyProvider {
        override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 11 }, "AES")
        override fun delete() = Unit
    }
    protected val accountScope = ConversationScope("profile_atoms", "https://gateway.example", "acct_atoms", "install_atoms")

    protected fun controller(scope: CoroutineScope, host: Host, mirror: EncryptedConversationMirror) = WorkbenchController(
        scope, MirroredConversationRepository(host, mirror), object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) = AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }, { accountScope }, debouncePolicy = DebouncePolicy(delay = Duration.ZERO), supportsMessageBatches = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false), clock = { 1000 }, persistence = mirror,
        persistenceDispatcher = Dispatchers.Unconfined,
    )

    protected fun userTexts(controller: WorkbenchController) =
        (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().filter { it.isUser }.map { it.text }

    protected suspend fun awaitReadyThread(controller: WorkbenchController, threadId: String) {
        withTimeout(5_000) {
            controller.state.first { state ->
                state.activeThreadId == threadId && state.historyHydrated && state.threads is Loadable.Ready &&
                    (state.timeline is Loadable.Ready || state.timeline is Loadable.Empty)
            }
        }
    }

    /** 恢复没有变化时可能不会发布新状态，直接等待本轮任务结束。 */
    protected suspend fun awaitLaunchedWork(parent: Job, action: () -> Unit) {
        fun descendants(job: Job): List<Job> = job.children.flatMap { child ->
            sequenceOf(child) + descendants(child).asSequence()
        }.toList()
        val existing = descendants(parent).toSet()
        action()
        val launched = descendants(parent).filterNot { it in existing }
        withTimeout(5_000) { launched.forEach { it.join() } }
    }

    protected fun atom(id: String, text: String) = LocalSendAtom(ConversationId("conv_a"), ClientMessageId(id), listOf(MessagePart.Text(text)), 1000)
    protected fun row(id: String, text: String, clientId: String? = null) = TimelineMessage(id, "user", listOf(MessagePart.Text(text)), 1000,
        conversationId = ConversationId("conv_a"), clientMessageId = clientId?.let(::ClientMessageId))
    protected fun status(eventId: String, clientId: String, state: AgentMessageStatus, revision: Long) =
        VerifiedConversationEvent.MessageStatus(eventId, 1000, ConversationId("conv_a"), "msg_$clientId", ClientMessageId(clientId), state, revision, null)

    protected fun documentScope() = "conversation-mirror-v1:" + Json.canonical(Json.of(
        listOf(accountScope.profileId, accountScope.gatewayId, accountScope.accountId, accountScope.installId)))
    protected fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    protected fun rawWorkbench() = JsonFields.obj(Json.parse(EncryptedDocuments(context, documentScope(), key).read("workbench")!!.decodeToString()))!!
    protected fun testDatabase(): SQLiteDatabase {
        val directory=File(context.noBackupFilesDir,"conversation-mirror/${digest(documentScope())}")
        check(directory.isDirectory || directory.mkdirs())
        return SQLiteDatabase.openOrCreateDatabase(File(directory,"mirror-v1.db"),null).also { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS records(row_id TEXT PRIMARY KEY,resource_type TEXT NOT NULL,lookup_key TEXT NOT NULL UNIQUE,revision INTEGER NOT NULL,sort_key INTEGER NOT NULL,tombstone INTEGER NOT NULL,payload BLOB)")
            db.execSQL("CREATE TABLE IF NOT EXISTS migrations(version INTEGER PRIMARY KEY)")
            db.version=1
        }
    }
    /** 用真实 SQLite 写失败验证回滚与重放，避免依赖旧文件写入路径。 */
    protected fun failRecordWrites(resourceType: String) {
        require(resourceType.matches(Regex("[a-z-]+")))
        testDatabase().use { db -> db.execSQL("CREATE TRIGGER fail_test_write BEFORE INSERT ON records WHEN NEW.resource_type='$resourceType' BEGIN SELECT RAISE(ABORT,'TEST_COMMIT_FAILURE'); END") }
    }
    protected fun allowRecordWrites() { testDatabase().use { it.execSQL("DROP TRIGGER fail_test_write") } }
    protected fun writeVersionOne(
        messages: List<TimelineMessage>, submission: Map<String, Any?>?,
        attachments: List<Map<String, Any?>> = emptyList(), batches: List<Map<String, Any?>> = emptyList(),
    ) {
        val payload = mapOf("version" to 1, "threads" to listOf(mapOf("id" to "conv_a", "title" to "会话", "updatedAt" to 1)),
            "threadId" to "conv_a", "title" to "会话", "messages" to messages.map {
                mapOf("id" to it.id, "sender" to it.sender, "parts" to it.parts.map { p -> mapOf("type" to "text", "text" to (p as MessagePart.Text).value) },
                    "timestamp" to it.timestamp, "state" to it.state, "conversationId" to it.conversationId?.value,
                    "clientMessageId" to it.clientMessageId?.value, "contentRevision" to it.contentRevision)
            }, "revisions" to emptyMap<String, Long>(), "draft" to "保留的草稿", "draftRevision" to 7,
            "attachments" to attachments, "submission" to submission, "renamed" to emptyList<String>(), "events" to emptyList<String>(), "batches" to batches)
        EncryptedDocuments(context, documentScope(), key).write("workbench", Json.canonical(Json.of(payload)).toByteArray())
    }

    protected class Host(private val events: List<VerifiedConversationEvent> = emptyList()) : ConversationRepository, GenerationTracker, StreamHealthSource, MessageOutcomeQuery {
        override val generationId = MutableStateFlow<String?>(null)
        override val streamHealth = MutableStateFlow(StreamHealth.LIVE)
        var rows = emptyList<TimelineMessage>()
        var pages: MutableList<TimelinePage>? = null
        var query: TimelineMessage? = null
        val queryIds = mutableListOf<ClientMessageId>()
        var cursor = "evt_before"
        var submissionCount = 0
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(
            listOf("conv_a", "conv_b").mapIndexed { i, id -> ConversationSummary(ConversationId(id), id, i.toLong()) }, null)
        override suspend fun timeline(conversationId: String, page: PageRequest) = pages?.removeAt(0) ?: TimelinePage(rows, null, 0)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String) = Conversation(ConversationId("conv_a"), "conv_a", 0)
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance {
            submissionCount++
            return MessageAcceptance("msg_${message.clientMessageId.value}", message.clientMessageId.value)
        }
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance {
            submissionCount++
            return BatchAcceptance("server_${batch.batchId}", batch.messages.associate { it.clientMessageId.value to "msg_${it.clientMessageId.value}" })
        }
        override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt {
            queryIds += clientMessageId
            return query?.let(MessageReceipt::Found) ?: MessageReceipt.NotFound
        }
        override fun observeEvents(scope: ConversationScope): Flow<VerifiedConversationEvent> = flow {
            events.forEach { emit(it); cursor = it.eventId }
        }
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
