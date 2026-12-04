package com.openandroidintelligence.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.CodexSessionCarrier
import com.openandroidintelligence.conversation.data.remote.RemoteConversationRepository
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.SqliteConversationRecords
import com.openandroidintelligence.mobile.plugins.EncryptedDocuments
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.File
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],application=Application::class)
class MirrorSnapshotOrderingTest {
    private val context get()=ApplicationProvider.getApplicationContext<Application>()
    private val key=object:AesGcmKeyProvider {
        override fun getOrCreate()=SecretKeySpec(ByteArray(32) { 41 },"AES")
        override fun delete()=Unit
    }
    private fun scope(name:String)=ConversationScope("snapshot_$name","https://gateway.example","account","install")
    private fun mirror(scope:ConversationScope)=EncryptedConversationMirror(context,scope,key,Dispatchers.Unconfined)
    private fun row(id:String,title:String=id,archived:Boolean=false)=ConversationSummary(ConversationId(id),title,1,archived)
    private fun checkpoint(rows:List<ConversationSummary>,token:Long?,draft:String="")=WorkbenchCheckpoint(
        rows,rows.firstOrNull()?.id?.value,rows.firstOrNull()?.title.orEmpty(),emptyList(),emptyMap(),draft,1,
        emptyList(),null,emptySet(),emptySet(),threadsSnapshotRevision=token)

    @Test fun `重连后 Codex 归档保留磁盘上的实时正文和撤回证据`() = runBlocking {
        val account = scope("codex_retraction")
        val session = "codex-session"
        val local = RemoteLocalIds.encode(session)
        val first = mirror(account)
        first.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned(
            "hidden", 1, "hidden-item", 15, ConversationId(local), projectionOnly = true,
        ))
        first.applyAndCommit(VerifiedConversationEvent.TimelineUpsert(
            "live-final", 2, 16, TimelineMessage("visible-item", "assistant", listOf(MessagePart.Text("已收到的实时回答")), 2,
                conversationId = ConversationId(local), bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE),
        ))
        first.closeStore()
        val reopened = mirror(account)
        val repository = codexRepository(reopened, session, listOf("hidden-item", "visible-item"))
        try {
            val page = MirroredConversationRepository(repository, reopened).timeline(local, PageRequest())
            assertEquals("visible-item", page.messages.single().id)
            assertEquals(listOf(MessagePart.Text("已收到的实时回答")), page.messages.single().parts)
            assertEquals(mapOf("hidden-item" to 15L), reopened.loadTimeline(local)?.projectionRetractions)
        } finally {
            repository.close()
            reopened.wipe()
        }
    }

    @Test fun `损坏的镜像候选不打断其他消息的通知对账`() = runBlocking {
        val account = scope("read_candidate_retractions")
        val store = mirror(account)
        val session = "candidate"
        val conversation = ConversationId(RemoteLocalIds.encode(session))
        val liveBody = listOf(MessagePart.Text("后续可见正文"))
        try {
            for (id in listOf("damaged-hidden", "foreign", "legacy", "still-hidden", "restored", "not-requested")) {
                store.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned(
                    "hide-$id", 1, id, 15, conversation, projectionOnly = true,
                ))
            }
            store.applyAndCommit(VerifiedConversationEvent.TimelineUpsert(
                "visible", 2, 16, TimelineMessage("restored", "assistant", liveBody, 2,
                    conversationId = conversation, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE),
            ))
            withFixtureRecords(account) { records ->
                // 第一行缺少角色和状态，第二行的消息身份与存储键不符。
                records.write("message-record:${conversation.value}:damaged-hidden", """{"id":"damaged-hidden"}""".encodeToByteArray())
                records.write("message-record:${conversation.value}:damaged-unmarked", """{"id":"wrong-id","sender":"assistant","state":"CONFIRMED"}""".encodeToByteArray())
                records.write("message-record:${conversation.value}:foreign",
                    """{"id":"foreign","sender":"assistant","state":"CONFIRMED","bodyOrigin":"REMOTE_VISIBLE","conversationId":"other-session","contentRevision":99}""".encodeToByteArray())
                records.write("message-record:${conversation.value}:legacy",
                    """{"id":"legacy","sender":"assistant","state":"CONFIRMED","bodyOrigin":"REMOTE_VISIBLE","contentRevision":16}""".encodeToByteArray())
            }
            val requested = listOf("damaged-hidden", "damaged-unmarked", "foreign", "legacy", "still-hidden", "restored", "missing")
            val repository = codexRepository(store, session, requested)
            try {
                val snapshot = repository.fetchReconciliationSnapshot(conversation.value)
                val archiveBody = listOf(MessagePart.Text("归档正文"))
                assertEquals(mapOf("restored" to liveBody, "legacy" to archiveBody, "missing" to archiveBody),
                    snapshot.messages.associate { it.id to it.parts })
            } finally {
                repository.close()
            }
            val evidence = store.readCodexArchiveEvidence(conversation.value, requested.toSet())
            assertEquals(setOf("damaged-hidden", "damaged-unmarked", "foreign"), evidence.unavailableRows)
            assertEquals(mapOf("still-hidden" to 15L), evidence.retractions)
            assertEquals(mapOf("restored" to liveBody), evidence.visibleRows.mapValues { it.value.parts })
        } finally {
            store.wipe()
        }
    }

    @Test fun `归档候选的 SQLite 查询失败仍传播为 IO 错误`() = runBlocking {
        val account = scope("candidate_database_failure")
        val store = mirror(account)
        val path = "conversation-mirror/${SqliteConversationRecords.digest(documentScope(account))}/mirror-v1.db"
        try {
            SQLiteDatabase.openDatabase(File(context.noBackupFilesDir, path).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                // 暂时改名以触发真实的候选查询失败，结束时恢复原表。
                db.execSQL("ALTER TABLE records RENAME TO unavailable_records")
                try {
                    val failure = runCatching { store.readCodexArchiveEvidence("candidate", setOf("broken-query")) }.exceptionOrNull()
                    assertTrue(failure is IOException)
                    assertEquals("MIRROR_COMMIT_FAILED", failure?.message)
                } finally {
                    db.execSQL("ALTER TABLE unavailable_records RENAME TO records")
                }
            }
        } finally {
            store.wipe()
        }
    }

    private fun CoroutineScope.codexRepository(store: EncryptedConversationMirror, session: String, ids: List<String>): RemoteConversationRepository {
        val channel = CodexHistoryChannel(session, ids)
        val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin),
            "account", "host", BackendId("codex"), "project")
        val workspace = RemoteWorkspace(AgentEndpoint(endpoint, "测试工作区"), "/fixture")
        return RemoteConversationRepository(CodexSessionCarrier(channel), workspace, this, { RemoteLocalIds.encode(session) },
            allocateProjectionRevision = store.openRemoteProjectionSource(),
        ).apply { bindCodexArchiveEvidence(store::readCodexArchiveEvidence) }
    }

    private class CodexHistoryChannel(private val session: String, private val ids: List<String>) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://gateway.example", "account", "host", "client", "next", 2)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        override suspend fun close() = Unit

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open", "codex.app.stream.close", "codex.app.transfer.open",
                "codex.app.transfer.chunk", "codex.app.transfer.close" -> obj()
                "codex.app.transfer.commit" -> obj("kind" to "inline", "response" to obj(
                    "header" to obj("id" to "codex:$session"), "cursor" to ids.size, "hasMore" to false,
                    "records" to ids.mapIndexed { index, id -> assistant(index + 1, id) },
                ))
                else -> error("意外的 Codex 请求 $method")
            }

        private fun assistant(seq: Int, id: String): JsonValue = obj("type" to "event", "event" to obj(
            "type" to "assistant/message", "seq" to seq, "time" to seq, "surfaceOp" to "append",
            "data" to obj("message" to obj("id" to id, "role" to "assistant",
                "source" to obj("kind" to "model", "provider" to "codex"),
                "content" to listOf(obj("type" to "text", "text" to "归档正文")))),
        ))

        private fun obj(vararg fields: Pair<String, Any?>): JsonValue.JObject = Json.of(fields.toMap()) as JsonValue.JObject
    }

    @Test fun aLowerAuthoritativeDigestUpdatesTheDurableListAndSurvivesReopen()=runBlocking {
        val account=scope("descending")
        val store=mirror(account)
        store.saveThreads(listOf(row("removed")),900)
        val fresh=listOf(row("fresh","New title",true))
        val repository=MirroredConversationRepository(host { ConversationPage(fresh,null,20) },store)
        assertEquals(fresh,repository.listConversations(account,PageRequest()).conversations)
        assertEquals(fresh,store.threads())
        assertEquals(20L,store.threadsSnapshotRevision())
        store.closeStore()
        val reopened=mirror(account)
        assertEquals(fresh,reopened.threads())
        assertEquals(20L,reopened.threadsSnapshotRevision())
        reopened.wipe()
    }

    @Test fun distinctMirrorsReserveDistinctReadFencesAndALateResponseRefetches()=runBlocking {
        val account=scope("parallel")
        val first=mirror(account)
        val second=mirror(account)
        val old=listOf(row("old"))
        val fresh=listOf(row("fresh","Newest title"))
        first.saveThreads(old,900)
        assertEquals(old,second.threads())
        val entered=CompletableDeferred<Unit>()
        val release=CompletableDeferred<Unit>()
        var olderReads=0
        val older=MirroredConversationRepository(host {
            olderReads++
            if (olderReads==1) {
                entered.complete(Unit)
                release.await()
                ConversationPage(old,null,900)
            } else ConversationPage(fresh,null,20)
        },first)
        val late=async { older.listConversations(account,PageRequest()) }
        entered.await()
        val newer=MirroredConversationRepository(host { ConversationPage(fresh,null,20) },second)
        newer.listConversations(account,PageRequest())
        assertEquals(fresh,first.threads())
        release.complete(Unit)
        assertEquals(fresh,late.await().conversations)
        assertEquals(2,olderReads)
        assertEquals(fresh,first.threads())
        assertEquals(fresh,second.threads())
        assertEquals(20L,first.threadsSnapshotRevision())
        first.closeStore()
        second.closeStore()
        val reopened=mirror(account)
        assertEquals(fresh,reopened.threads())
        reopened.wipe()
    }

    @Test fun archiveReceiptRejectsInflightHistoryAndOnlyAFreshReadClearsIt()=runBlocking {
        val account=scope("archive_receipt")
        val store=mirror(account)
        val active=listOf(row("a"))
        store.save(checkpoint(active,900))
        val inflight=store.beginHistoryRead()
        store.archiveConversation("a",true)
        assertFalse(store.saveThreads(active,800,inflight))
        val beforeAnotherArchive=store.beginHistoryRead()
        store.archiveConversation("a",true)
        assertFalse(store.saveThreads(active,700,beforeAnotherArchive))
        store.save(checkpoint(active,900))
        assertTrue(store.threads()!!.single().archived)
        store.closeStore()
        val reopened=mirror(account)
        assertTrue(reopened.load()!!.threads.single().archived)
        // A later native unarchive has a lower digest. It is newer because this
        // complete read began after the receipt, independently of token value.
        assertTrue(reopened.saveThreads(active,20,reopened.beginHistoryRead()))
        assertFalse(reopened.threads()!!.single().archived)
        reopened.save(checkpoint(active.map { it.copy(archived=true) },900))
        assertFalse(reopened.load()!!.threads.single().archived)
        reopened.wipe()
    }

    @Test fun firstPagePendingRecoveryGetsOneFreshReadAfterAdvancingTheMirror()=runBlocking {
        val account=scope("pending_recovery")
        val store=mirror(account)
        store.saveThreads(listOf(row("a")),900)
        val pending=store.reserveManagementOperation(ConversationManagementIntent.Archive("a",true))
        val fresh=listOf(row("a",archived=true),row("new_shared"))
        var reads=0
        val repository=MirroredConversationRepository(host {
            reads++
            if (reads==1) store.finishManagementOperation(pending,confirmed=true)
            ConversationPage(fresh,null,20)
        },store)
        repository.listConversations(account,PageRequest())
        assertEquals(2,reads)
        assertTrue(store.pendingManagementOperations().isEmpty())
        assertEquals(fresh,store.threads())
        assertEquals(20L,store.threadsSnapshotRevision())
        store.wipe()
    }

    @Test fun cachedHistoryCannotReplaceTheAuthoritativeListOrClearAnArchiveReceipt()=runBlocking {
        val account=scope("cached")
        val store=mirror(account)
        val active=listOf(row("a"))
        store.saveThreads(active,900)
        store.archiveConversation("a",true)
        val repository=MirroredConversationRepository(host { ConversationPage(active,null,20,authoritative=false) },store)
        assertFalse(repository.listConversations(account,PageRequest()).authoritative)
        assertTrue(store.threads()!!.single().archived)
        assertEquals(900L,store.threadsSnapshotRevision())
        // Local unfenced writes still respect the receipt left by the cached read.
        store.saveThreads(active)
        assertTrue(store.threads()!!.single().archived)
        store.wipe()
    }

    @Test fun staleCheckpointAfterRefreshAndReopenKeepsCurrentGlobalRowsButSavesTheDraft()=runBlocking {
        val account=scope("checkpoint")
        val store=mirror(account)
        val stale=checkpoint(listOf(row("obsolete")),900)
        store.save(stale)
        val fresh=listOf(row("current","Current title"))
        MirroredConversationRepository(host { ConversationPage(fresh,null,20) },store)
            .listConversations(account,PageRequest())
        store.closeStore()
        val reopened=mirror(account)
        reopened.save(stale.copy(draft="unsent work"))
        assertEquals(fresh,reopened.threads())
        assertEquals(fresh,reopened.load()!!.threads)
        assertEquals(20L,reopened.load()!!.threadsSnapshotRevision)
        assertEquals("unsent work",reopened.load()!!.draft)
        reopened.closeStore()
        val restored=mirror(account)
        assertEquals(fresh,restored.load()!!.threads)
        assertEquals(20L,restored.load()!!.threadsSnapshotRevision)
        restored.wipe()
    }

    @Test fun legacyNullTokensSeedAndSuccessiveAuthoritativeNullSnapshotsStillUpdate()=runBlocking {
        val account=scope("legacy_null")
        val store=mirror(account)
        val legacy=checkpoint(listOf(row("legacy")),null)
        store.save(legacy)
        assertEquals(legacy.threads,store.load()!!.threads)
        var response=ConversationPage(listOf(row("digest")),null,900)
        val repository=MirroredConversationRepository(host { response },store)
        repository.listConversations(account,PageRequest())
        response=ConversationPage(listOf(row("first_null")),null)
        repository.listConversations(account,PageRequest())
        response=ConversationPage(listOf(row("second_null")),null)
        repository.listConversations(account,PageRequest())
        store.save(legacy.copy(draft="legacy draft survives"))
        assertEquals(response.conversations,store.threads())
        assertNull(store.threadsSnapshotRevision())
        store.closeStore()
        val reopened=mirror(account)
        assertEquals(response.conversations,reopened.load()!!.threads)
        assertNull(reopened.load()!!.threadsSnapshotRevision)
        assertEquals("legacy draft survives",reopened.load()!!.draft)
        reopened.wipe()
    }

    @Test fun aStaleBaselineCannotAlterThreadsTimelineDeletionReceiptsOrCursor()=runBlocking {
        val account=scope("baseline_fence")
        val store=mirror(account)
        val current=listOf(row("a","Current"))
        val message=TimelineMessage("message","assistant",listOf(MessagePart.Attachment(
            AttachmentDraftId("file"),"image.png","image/png")),1,conversationId=ConversationId("a"),contentRevision=1)
        store.saveThreads(current,900)
        store.saveTimeline("a",TimelinePage(listOf(message),null,1))
        store.saveCursor(account.accountId,"evt_current")
        val staleEpoch=store.beginHistoryRead()
        assertTrue(store.saveThreads(current,20,store.beginHistoryRead()))
        val stalePages=mapOf("a" to TimelinePage(emptyList(),null,900,deletedMessageIds=setOf(message.id)))
        assertFalse(store.installBaselineAndCommit(listOf(row("obsolete")),stalePages,"evt_stale",staleEpoch,900))
        assertEquals(current,store.threads())
        assertEquals(20L,store.threadsSnapshotRevision())
        assertEquals(listOf(message),store.timeline("a")!!.messages)
        assertTrue(store.deletedMediaIds("a",message.id).isEmpty())
        assertEquals("evt_current",store.loadCursor(account.accountId))
        assertTrue(store.installBaselineAndCommit(current,mapOf("a" to TimelinePage(listOf(message),null,1)),
            "evt_new",store.beginHistoryRead(),10))
        assertEquals(10L,store.threadsSnapshotRevision())
        assertEquals("evt_new",store.loadCursor(account.accountId))
        store.wipe()
    }

    @Test fun localSendsAndLiveEventsStayPartialUntilCompleteHistoryIsCommitted() = runBlocking {
        val account = scope("timeline_completeness")
        val conversation = ConversationId("history")
        val id = conversation.value
        val store = mirror(account)
        val local = LocalSendAtom(conversation, ClientMessageId("client"), listOf(MessagePart.Text("本地发送")), 1,
            bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION).accepted("user_message")
        assertNull(store.loadTimeline(id))
        store.saveSendAtoms(id, listOf(local))
        val sendsOnly = requireNotNull(store.loadTimeline(id))
        assertFalse(sendsOnly.hasCompleteHistory)
        assertEquals("user_message", sendsOnly.messages.single().id)

        val live = TimelineMessage("live_reply", "assistant", listOf(MessagePart.Text("实时回复")), 3,
            conversationId = conversation, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE)
        store.apply(VerifiedConversationEvent.TimelineUpsert("evt_live", 3, 1, live))
        store.closeStore()

        val reopened = mirror(account)
        val offlineHost = object : ConversationRepository by host({ error("测试不读取会话列表") }) {
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
                throw IOException("测试网络不可用")
        }
        val fallback = MirroredConversationRepository(offlineHost, reopened).timeline(id, PageRequest())
        assertFalse(fallback.hasCompleteHistory)
        assertEquals(listOf("user_message", live.id), fallback.messages.map { it.id })
        assertFalse(reopened.commitTimeline(id, fallback.copy(messages = emptyList()), media = null).hasCompleteHistory)

        val older = live.copy(id = "older_reply", timestamp = 2, parts = listOf(MessagePart.Text("历史回复")))
        val complete = reopened.commitTimeline(id, TimelinePage(listOf(older, live), null, hasCompleteHistory = true), media = null)
        assertTrue(complete.hasCompleteHistory)
        val appended = live.copy(id = "new_reply", timestamp = 4)
        reopened.apply(VerifiedConversationEvent.TimelineUpsert("evt_new", 4, 2, appended))
        reopened.closeStore()

        val persisted = mirror(account)
        val page = requireNotNull(persisted.loadTimeline(id))
        assertTrue(page.hasCompleteHistory)
        assertEquals(listOf("user_message", older.id, live.id, appended.id), page.messages.map { it.id })
        persisted.closeStore()
    }

    @Test fun aLegacyStagedBaselineStillRecoversBeforeAnyFreshAuthoritativeList()=runBlocking {
        val account=scope("legacy_stage")
        val store=mirror(account)
        store.save(checkpoint(listOf(row("before")),null))
        store.saveTimeline("before",TimelinePage(emptyList(),null))
        val staged=listOf(row("legacy_recovered"),row("complete_recovered"))
        val reply = mapOf("id" to "old_reply", "sender" to "assistant", "state" to "CONFIRMED", "timestamp" to 2,
            "parts" to listOf(mapOf("type" to "text", "text" to "保留的旧消息")))
        val timelines = listOf(
            mapOf("id" to "legacy_recovered", "messages" to listOf(reply)),
            mapOf("id" to "complete_recovered", "messages" to emptyList<Any>(), "hasCompleteHistory" to true),
        )
        stageLegacyBaseline(account,staged,"evt_legacy",timelines)
        store.closeStore()
        val reopened=mirror(account)
        reopened.finishBaselineRecovery()
        assertEquals(staged,reopened.threads())
        assertNull(reopened.timeline("before"))
        val legacy = requireNotNull(reopened.timeline("legacy_recovered"))
        assertFalse(legacy.hasCompleteHistory)
        assertEquals(listOf(MessagePart.Text("保留的旧消息")), legacy.messages.single().parts)
        assertTrue(requireNotNull(reopened.timeline("complete_recovered")).hasCompleteHistory)
        assertEquals("evt_legacy",reopened.loadCursor(account.accountId))
        reopened.wipe()
    }

    @Test fun aLegacyStagedBaselineCannotReplaceAFreshListOrRewindItsCursorAfterReopen()=runBlocking {
        val account=scope("obsolete_stage")
        val store=mirror(account)
        store.save(checkpoint(listOf(row("before")),900))
        stageLegacyBaseline(account,listOf(row("obsolete")),"evt_legacy")
        val current=listOf(row("current"))
        assertTrue(store.saveThreads(current,20,store.beginHistoryRead()))
        store.saveTimeline("current",TimelinePage(emptyList(),null))
        store.saveCursor(account.accountId,"evt_current")
        store.closeStore()
        val reopened=mirror(account)
        reopened.finishBaselineRecovery()
        assertEquals(current,reopened.threads())
        assertEquals(20L,reopened.threadsSnapshotRevision())
        assertNotNull(reopened.timeline("current"))
        assertEquals("evt_current",reopened.loadCursor(account.accountId))
        reopened.wipe()
    }

    @Test fun aCommittedFreshBaselineRetiresAnOlderStageInTheSameTransaction()=runBlocking {
        val account=scope("replace_stage")
        val store=mirror(account)
        store.save(checkpoint(listOf(row("before")),null))
        stageLegacyBaseline(account,listOf(row("obsolete")),"evt_legacy")
        val current=listOf(row("current"))
        assertTrue(store.installBaselineAndCommit(current,emptyMap(),"evt_current",store.beginHistoryRead(),20))
        store.closeStore()
        val reopened=mirror(account)
        // The referenced legacy stage was pruned by installation; its marker
        // must be gone too, so restart cannot replay or dereference that stage.
        reopened.finishBaselineRecovery()
        assertEquals(current,reopened.threads())
        assertEquals("evt_current",reopened.loadCursor(account.accountId))
        reopened.wipe()
    }

    private fun stageLegacyBaseline(scope:ConversationScope,rows:List<ConversationSummary>,cursor:String,
        timelines: List<Map<String, Any>> = emptyList()) = withFixtureRecords(scope) { records ->
        records.transaction {
            records.write("snapshot:legacy",Json.canonical(Json.of(mapOf("threads" to rows.map { thread ->
                mapOf("id" to thread.id.value,"title" to thread.title,"updatedAt" to thread.updatedAt,"archived" to thread.archived)
            },"timelines" to timelines,"cursor" to cursor))).toByteArray())
            records.write("baseline",Json.canonical(Json.of(mapOf("generation" to "snapshot:legacy"))).toByteArray())
        }
    }

    private fun withFixtureRecords(scope: ConversationScope, test: (SqliteConversationRecords) -> Unit) {
        val documentScope = documentScope(scope)
        val records = SqliteConversationRecords(context, SqliteConversationRecords.digest(documentScope), key,
            EncryptedDocuments(context, documentScope, key))
        try { test(records) } finally { records.close() }
    }

    private fun documentScope(scope: ConversationScope): String =
        "conversation-mirror-v1:" + Json.canonical(Json.of(listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId)))

    private fun host(list:suspend (PageRequest)->ConversationPage)=object:ConversationRepository {
        override suspend fun listConversations(scope:ConversationScope,page:PageRequest)=list(page)
        override suspend fun timeline(conversationId:String,page:PageRequest)=TimelinePage(emptyList(),null)
        override fun observeEvents(scope:ConversationScope)=emptyFlow<VerifiedConversationEvent>()
        override suspend fun createConversation(scope:ConversationScope,clientConversationId:String):Conversation=error("UNUSED")
        override suspend fun submitMessage(message:OutgoingMessage):MessageAcceptance=error("UNUSED")
        override suspend fun submitBatch(batch:MessageBatch):BatchAcceptance=error("UNUSED")
        override suspend fun cancelGeneration(generationId:String,requestId:String)=CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }
}
