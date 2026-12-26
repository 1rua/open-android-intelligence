package com.openandroidintelligence.mobile

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.state.WorkbenchCheckpoint
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import com.openandroidintelligence.mobile.conversations.HotSwappableConversationRepository
import com.openandroidintelligence.mobile.conversations.MirroredConversationRepository
import com.openandroidintelligence.mobile.conversations.OfflineMirrorRepository
import com.openandroidintelligence.mobile.conversations.SqliteConversationRecords
import java.io.File
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProgressiveHistoryMirrorTest {
    @Test fun `重开后整条汇总归档不能重复决策前播报或把工具移到决策后`() = runBlocking {
        val before = NativeExecutionStep("first", "started", "read", "file")
        val after = NativeExecutionStep("second", "next", "read", "next")
        val notice = row("before", 2).copy(
            generationId = "turn", orderSequence = 2, replyPhase = ReplyPhase.PROGRESS, endsExecutionSegment = true,
            parts = listOf(MessagePart.Text("Checking.")), executionSteps = listOf(before), localPlaceholder = true,
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(before, 9)),
        )
        val answer = row("answer", 3).copy(
            generationId = "turn", orderSequence = 3, parts = listOf(MessagePart.Text("Done.")), executionSteps = listOf(after),
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(after)),
        )
        withMirror("decision") { mirror ->
            mirror.commitNativeEvents(listOf(notice, answer).mapIndexed { i, message ->
                VerifiedConversationEvent.TimelineUpsert(message.id, message.timestamp, i.toLong() + 1, message)
            })
        }
        val archive = answer.copy(contentRevision = 30, historySequence = 6, parts = listOf(MessagePart.Text("Checking.Done.")),
            executionSteps = listOf(before, after), timelineSteps = listOf(
                ExecutionTimelineStep.ToolCallStep(before, 9), ExecutionTimelineStep.ToolCallStep(after, 9, 1),
            ))
        val host = HistoryHost(recent = { TimelinePage(listOf(archive), null, 30) })
        repeat(2) { pass ->
            withMirror("decision") { mirror ->
                val repository = if (pass == 0) MirroredConversationRepository(host, mirror) else OfflineMirrorRepository(mirror)
                val rows = repository.readRecentHistory(SESSION).messages
                assertEquals(listOf(notice.id, answer.id), rows.map { it.id })
                assertEquals(listOf(notice.parts, answer.parts), rows.map { it.parts })
                assertEquals(listOf(true, false), rows.map { it.endsExecutionSegment })
                assertEquals(listOf("first", "second"), rows.map { it.executionSteps.single().stepId })
                assertEquals(0, rows.last().timelineSteps.single().bodyOffset)
            }
        }
    }

    @Test fun recentAndOlderPagesSurviveReopenWithoutReadingTheGenericTimeline() = runBlocking {
        val host = HistoryHost()
        withMirror("reopen") { mirror ->
            val repository = MirroredConversationRepository(host, mirror)
            assertEquals(listOf("recent-question", "recent-reply"), repository.readRecentHistory(SESSION).ids())
            assertEquals(0, host.olderReads)
        }
        withMirror("reopen") { mirror ->
            val cached = mirror.progressiveHistory.loadRecentWindow(SESSION, online = true)!!
            assertTrue(cached.hasRecentHistory)
            assertFalse(cached.hasCompleteHistory)
            assertEquals("recent-question", cached.recentTurnStartId)
            assertNull(OfflineMirrorRepository(mirror).readRecentHistory(SESSION).nextCursor)
            val repository = MirroredConversationRepository(host, mirror)
            val older = repository.readOlderHistory(SESSION, cached.nextCursor!!)
            assertEquals(listOf("older-question", "older-reply"), older.ids())
            assertTrue(older.hasCompleteHistory)
        }
        withMirror("reopen") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val recent = offline.readRecentHistory(SESSION)
            assertEquals(listOf("recent-question", "recent-reply"), recent.ids())
            val older = offline.readOlderHistory(SESSION, recent.nextCursor!!)
            assertEquals(listOf("older-question", "older-reply"), older.ids())
            assertNull(older.nextCursor)
            assertEquals(1, host.recentReads)
            assertEquals(1, host.olderReads)
        }
    }

    @Test fun refreshWithANewRevisionKeepsOfflineRowsAndDoesNotInventCoverage() = runBlocking {
        val initial = HistoryHost()
        withMirror("new-revision") { mirror ->
            val original = MirroredConversationRepository(initial, mirror)
            val cached = original.readRecentHistory(SESSION)
            original.readOlderHistory(SESSION, cached.nextCursor!!)
            assertTrue(mirror.loadTimeline(SESSION)!!.hasCompleteHistory)

            val next = recentPage().copy(messages = recentPage().messages + row("new-reply", 5),
                snapshotRevision = 21, nextCursor = "new-older")
            val refreshed = MirroredConversationRepository(HistoryHost(recent = { next }), mirror).readRecentHistory(SESSION)
            assertEquals("new-older", refreshed.nextCursor)
            assertFalse(refreshed.hasCompleteHistory)
            assertEquals(listOf("older-question", "older-reply", "recent-question", "recent-reply", "new-reply"), mirror.loadTimeline(SESSION)!!.ids())
            val offline = OfflineMirrorRepository(mirror)
            val offlineOlder = offline.readOlderHistory(SESSION, offline.readRecentHistory(SESSION).nextCursor!!)
            assertEquals(listOf("older-question", "older-reply"), offlineOlder.ids())
            assertFalse(offlineOlder.hasCompleteHistory)
        }
    }

    @Test fun disjointRefreshKeepsEarlierHistoryReadableAfterReopen() = runBlocking {
        withMirror("disjoint-refresh") { mirror ->
            cacheHistoryFromStart(mirror)
            val refreshed = MirroredConversationRepository(HistoryHost(recent = { advancedRecentPage() }), mirror)
                .readRecentHistory(SESSION)
            assertEquals(listOf("new-question", "new-reply"), refreshed.ids())
            assertEquals("new-older", refreshed.nextCursor)
            assertFalse(refreshed.hasCompleteHistory)
        }
        withMirror("disjoint-refresh") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val recent = offline.readRecentHistory(SESSION)
            assertEquals(listOf("new-question", "new-reply"), recent.ids())
            assertFalse(recent.hasCompleteHistory)
            assertTrue(mirror.loadTimeline(SESSION)!!.ids().contains("older-question"))
            assertNotNull("离线最近窗口应能续读旧区段", recent.nextCursor)
            val earlier = offline.readOlderHistory(SESSION, requireNotNull(recent.nextCursor))
            assertEquals(listOf("older-question", "older-reply", "recent-question", "recent-reply"), earlier.ids())
            assertFalse(earlier.hasCompleteHistory)
            assertNull(earlier.nextCursor)
        }
    }

    @Test fun onlineContinuationFillsTheGapWithoutOverwritingCachedBody() = runBlocking {
        val host = HistoryHost(recent = { advancedRecentPage() }, older = ::bridgePage)
        withMirror("bridge-gap") { mirror ->
            cacheHistoryFromStart(mirror)
            val online = MirroredConversationRepository(host, mirror)
            val offline = OfflineMirrorRepository(mirror)
            assertEquals("new-older", online.readRecentHistory(SESSION).nextCursor)
            val cached = offline.readRecentHistory(SESSION)
            val middle = online.readOlderHistory(SESSION, requireNotNull(cached.nextCursor))
            assertEquals(listOf("middle-question", "middle-reply"), middle.ids())
            assertFalse(middle.hasCompleteHistory)

            val offlineMiddle = offline.readOlderHistory(SESSION, requireNotNull(offline.readRecentHistory(SESSION).nextCursor))
            assertEquals(middle.ids(), offlineMiddle.ids())
            val offlinePastGap = offline.readOlderHistory(SESSION, requireNotNull(offlineMiddle.nextCursor))
            assertEquals(listOf("older-question", "older-reply", "recent-question", "recent-reply"), offlinePastGap.ids())
            assertFalse(offlinePastGap.hasCompleteHistory)
            assertNull(offlinePastGap.nextCursor)

            val completed = online.readOlderHistory(SESSION, requireNotNull(middle.nextCursor))
            assertTrue(completed.hasCompleteHistory)
            assertEquals(2, host.olderReads)
        }
        withMirror("bridge-gap") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val recent = offline.readRecentHistory(SESSION)
            val earlier = offline.readOlderHistory(SESSION, requireNotNull(recent.nextCursor))
            assertEquals(listOf("older-question", "older-reply", "recent-question", "recent-reply",
                "gap-question", "gap-reply", "middle-question", "middle-reply"), earlier.ids())
            assertEquals(listOf(MessagePart.Text("older-reply")), earlier.messages.single { it.id == "older-reply" }.parts)
            assertTrue(earlier.hasCompleteHistory)
            assertNull(earlier.nextCursor)
        }
    }

    @Test fun recentWindowDoesNotDecryptOlderIndexedBody() = runBlocking {
        withMirror("indexed-read") { mirror ->
            val repository = MirroredConversationRepository(HistoryHost(), mirror)
            val recent = repository.readRecentHistory(SESSION)
            repository.readOlderHistory(SESSION, recent.nextCursor!!)
        }
        damageStoredBody("indexed-read", "older-question")
        withMirror("indexed-read") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val recent = offline.readRecentHistory(SESSION)
            assertEquals(listOf("recent-question", "recent-reply"), recent.ids())
            val error = runCatching { offline.readOlderHistory(SESSION, recent.nextCursor!!) }.exceptionOrNull()
            assertTrue(error is LocalTimelineCorruptionException)
        }
    }

    @Test fun checkpointReopensRecentTurnAndAllowsLoadingPreviouslyExpandedRows() = runBlocking {
        val earlier = earlierPage().messages
        val latest = recentPage().copy(messages = earlier + recentPage().messages, nextCursor = null,
            hasCompleteHistory = true, earlierTurnStartIds = listOf("older-question"))
        withMirror("checkpoint-window") { mirror ->
            val repository = MirroredConversationRepository(HistoryHost(recent = { latest }), mirror)
            repository.readRecentHistory(SESSION)
            mirror.saveCheckpoint(WorkbenchCheckpoint(emptyList(), SESSION, "Cached session", latest.messages,
                latest.messages.associate { it.id to 42L }, "draft", 1L, emptyList(), null, emptySet(), emptySet()))
        }
        withMirror("checkpoint-window") { mirror ->
            val checkpoint = mirror.load()!!
            assertEquals(listOf("recent-question", "recent-reply"), checkpoint.messages.map { it.id })
            assertEquals("draft", checkpoint.draft)
            assertFalse("older-question" in checkpoint.revisions)
            assertEquals(listOf("older-question", "older-reply", "recent-question", "recent-reply"), mirror.loadRecentTimeline(SESSION)!!.ids())
        }
    }

    @Test fun lateReadFromPreviousOnlineAttachmentCannotCommit() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val host = HistoryHost(recent = { entered.complete(Unit); release.await(); recentPage() })
        withMirror("replaced") { mirror ->
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                val repository = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), scope)
                val online = MirroredConversationRepository(host, mirror)
                repository.attachOnline(online)
                val late = async { runCatching { repository.readRecentHistory(SESSION) }.exceptionOrNull() }
                entered.await()
                repository.detachOnline()
                repository.attachOnline(online)
                release.complete(Unit)
                assertTrue(late.await() is CancellationException)
                assertNull(mirror.loadRecentTimeline(SESSION))
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun `Antigravity 空白预取不能覆盖已经保存的对话`() = runBlocking {
        val summary = ConversationSummary(ConversationId(SESSION), "会话", 42)
        withMirror("antigravity-empty") { mirror ->
            val blank = TimelinePage(emptyList(), null)
            assertTrue(mirror.commitPrefetchedRecent(summary, blank, "antigravity") { true })
            assertFalse(mirror.progressiveHistory.hasSavedHistory(SESSION))
            assertTrue(mirror.commitPrefetchedRecent(summary.copy(updatedAt = 43), recentPage()) { true })
            assertTrue(mirror.progressiveHistory.hasSavedHistory(SESSION))
            assertFalse(mirror.commitPrefetchedRecent(summary.copy(updatedAt = 44), blank, "antigravity") { true })
            assertFalse(mirror.isPrefetchCurrent(SESSION, 44))
            assertEquals(listOf("recent-question", "recent-reply"), mirror.loadRecentTimeline(SESSION)!!.ids())
        }
    }

    @Test fun prefetchFreshnessAndSummaryRollBackWithTheWindow() = runBlocking {
        val summary = ConversationSummary(ConversationId(SESSION), "Cached session", 42)
        withMirror("prefetch-atomic") { mirror ->
            var qualificationChecks = 0
            assertFalse(mirror.commitPrefetchedRecent(summary, recentPage()) { ++qualificationChecks == 1 })
            assertFalse(mirror.isPrefetchCurrent(SESSION, summary.updatedAt))
            assertNull(mirror.loadRecentTimeline(SESSION))
            assertNull(mirror.loadConversations())
            assertTrue(mirror.commitPrefetchedRecent(summary, recentPage()) { true })
            assertFalse(mirror.commitPrefetchedRecent(summary.copy(updatedAt = 41), recentPage()) { true })
        }
        withMirror("prefetch-atomic") { mirror ->
            assertTrue(mirror.isPrefetchCurrent(SESSION, summary.updatedAt))
            assertEquals(listOf(summary), mirror.loadConversations()!!.conversations)
            assertEquals(listOf("recent-question", "recent-reply"), mirror.loadRecentTimeline(SESSION)!!.ids())
            mirror.deleteConversationDurably(SESSION)
            assertFalse(mirror.commitPrefetchedRecent(summary.copy(updatedAt = 50), recentPage()) { true })
            assertFalse(mirror.isPrefetchCurrent(SESSION, 42))
            assertNull(mirror.loadRecentTimeline(SESSION))
        }
    }

    @Test fun `更早的归档只替换有效撤回指向的最近回复并保留离线续页`() = runBlocking {
        val partial = row("remote-stream:attempt", 10).copy(state = "STREAMING", localPlaceholder = true)
        val archived = row("archived-reply", 8)
        var olderCursor = ""
        withMirror("archive-replaces-recent") { mirror ->
            cacheHistoryFromStart(mirror)
            val offline = OfflineMirrorRepository(mirror)
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("partial", 10, 30, partial))
            val before = offline.readRecentHistory(SESSION)
            assertEquals(listOf("recent-question", "recent-reply", partial.id), before.ids())
            olderCursor = requireNotNull(before.nextCursor)

            // 过时的撤回与只指向旧页的撤回，都不能让归档进入最近窗口。
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("unrelated", 11, 31, row("unrelated-reply", 7),
                projectionRetractions = mapOf(partial.id to 29L, "older-reply" to 31L)))
            assertEquals(before.ids(), offline.readRecentHistory(SESSION).ids())

            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("archive", 12, 32, archived,
                projectionRetractions = mapOf(partial.id to 32L)))
            // 归档排序更早，不能顺带降低普通实时尾行的纳入门槛。
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("backfill", 13, 33, row("backfill-reply", 9)))
        }
        withMirror("archive-replaces-recent") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val after = offline.readRecentHistory(SESSION)
            assertEquals(listOf("recent-question", "recent-reply", archived.id), after.ids())
            assertEquals(archived.parts, after.messages.last().parts)
            assertEquals(mapOf(partial.id to 32L), after.projectionRetractions)
            assertEquals(olderCursor, after.nextCursor)
            assertFalse(after.hasCompleteHistory)
            val older = offline.readOlderHistory(SESSION, olderCursor)
            assertEquals(listOf("older-question"), older.ids())
            assertTrue(older.hasCompleteHistory)
            assertEquals(partial.parts, mirror.timeline(SESSION)?.messages?.single { it.id == partial.id }?.parts)
        }
    }

    @Test fun olderHistoryKeepsLiveBodyAndHonorsDeletionAndRetraction() = runBlocking {
        val candidate = row("recent-reply", 4).copy(state = "STREAMING", contentRevision = 100)
        val older = earlierPage().copy(messages = earlierPage().messages + candidate + row("hidden-reply", 2))
        withMirror("older-fences") { mirror ->
            val repository = MirroredConversationRepository(HistoryHost(older = { older }), mirror)
            val recent = repository.readRecentHistory(SESSION)
            val final = candidate.copy(parts = listOf(MessagePart.Text("Live reply")), state = "CONFIRMED", contentRevision = 8)
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("live", 4, 8, final))
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned("deleted", 5, "older-reply", 9, ConversationId(SESSION)))
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineTombstoned("withdrawn", 5, "hidden-reply", 10,
                ConversationId(SESSION), projectionOnly = true))

            val result = repository.readOlderHistory(SESSION, recent.nextCursor!!)
            assertEquals(listOf("older-question", "recent-reply"), result.ids())
            assertEquals(final.parts, result.messages.last().parts)
            assertEquals("CONFIRMED", result.messages.last().state)
        }
    }

    @Test fun `时钟偏移的实时消息在联网补页和离线重开后仍保留原窗口`() = runBlocking {
        val recent = recentPage()
        val live = row("live-reply", 0).copy(generationId = "active-turn", orderSequence = 5)
        val older = earlierPage().copy(messages = earlierPage().messages + recent.messages.first())
        withMirror("persistent-live-anchor") { mirror ->
            val repository = MirroredConversationRepository(HistoryHost(older = { older }), mirror)
            val event = VerifiedConversationEvent.TimelineUpsert("live", 15, 25, live, StreamPresentationOrigin.LIVE)
            mirror.commitNativeEvents(listOf(event))
            val initial = repository.readRecentHistory(SESSION)
            assertTrue(initial.ids().contains(live.id))
            assertNull(OfflineMirrorRepository(mirror).readRecentHistory(SESSION).nextCursor)
            mirror.applyAndCommit(event)
            val refreshed = repository.readRecentHistory(SESSION)
            assertTrue(refreshed.ids().contains(live.id))
            repository.readOlderHistory(SESSION, requireNotNull(refreshed.nextCursor))
        }
        withMirror("persistent-live-anchor") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val window = offline.readRecentHistory(SESSION)
            assertEquals(recent.ids() + live.id, window.ids())
            val olderWindow = offline.readOlderHistory(SESSION, requireNotNull(window.nextCursor))
            assertEquals(earlierPage().ids(), olderWindow.ids())
        }
    }

    @Test fun `独立执行步骤跟随所属用户消息进入不同页面`() = runBlocking {
        val recent = executionFor("recent-question", "current-turn")
        val earlier = executionFor("older-question", "earlier-turn")
        val olderPage = earlierPage().copy(executionEvents = listOf(earlier))
        withMirror("execution-window") { mirror ->
            val online = MirroredConversationRepository(HistoryHost(older = { olderPage }), mirror)
            val page = online.readRecentHistory(SESSION)
            mirror.commitNativeEvents(listOf(recent))
            val older = online.readOlderHistory(SESSION, requireNotNull(page.nextCursor))
            assertEquals(listOf(earlier.generationId), older.executionEvents.map { it.generationId })
        }
        withMirror("execution-window") { mirror ->
            val offline = OfflineMirrorRepository(mirror)
            val page = offline.readRecentHistory(SESSION)
            assertEquals(listOf(recent.generationId), page.executionEvents.map { it.generationId })
            val older = offline.readOlderHistory(SESSION, requireNotNull(page.nextCursor))
            assertEquals(listOf(earlier.generationId), older.executionEvents.map { it.generationId })
        }
    }

    private fun executionFor(userMessageId: String, generationId: String) = VerifiedConversationEvent.ExecutionStepsUpdated(
        "event-$generationId", 0, ConversationId(SESSION), generationId, 1,
        listOf(NativeExecutionStep("call-$generationId", "step-$generationId", "read", "file")),
        userMessageId = userMessageId,
    )

    @Test fun prefetchLocalRevisionsCannotOverrideForegroundBodyOrSendOriginal() = runBlocking {
        withMirror("prefetch-versions") { mirror ->
            val question = row("recent-question", 3).copy(clientMessageId = ClientMessageId("client"))
            val attachment = MessagePart.Attachment(AttachmentDraftId("file"), "original.txt", "text/plain")
            val atom = LocalSendAtom(ConversationId(SESSION), question.clientMessageId!!, listOf(attachment), 3,
                bodyOrigin = MessageBodyOrigin.LOCAL_SUBMISSION)
                .identified(question.id, null)
            mirror.saveSendAtomsDurably(SESSION, listOf(atom))
            val durableReply = row("recent-reply", 4).copy(contentRevision = 8, parts = listOf(MessagePart.Text("Verified reply")))
            mirror.applyAndCommit(VerifiedConversationEvent.TimelineUpsert("live", 4, 8, durableReply))
            val backdrop = recentPage().copy(messages = listOf(question.copy(contentRevision = 500),
                durableReply.copy(parts = listOf(MessagePart.Text("Stale copy")), contentRevision = 501)),
                projectionRetractions = mapOf(durableReply.id to 600))
            val summary = ConversationSummary(ConversationId(SESSION), "Cached session", 42)
            assertTrue(mirror.commitPrefetchedRecent(summary, backdrop) { true })
            val original = mirror.loadTimeline(SESSION)!!.messages.associateBy { it.id }
            assertEquals(durableReply.parts, original.getValue(durableReply.id).parts)
            assertEquals(listOf(attachment), original.getValue(question.id).parts)
            assertEquals(atom.messageId, mirror.loadSendAtoms(SESSION).single().messageId)
        }
    }

    private fun damageStoredBody(label: String, messageId: String) {
        val scope = scope(label)
        val partition = "conversation-mirror-v1:" + Json.canonical(Json.of(listOf(scope.profileId, scope.gatewayId, scope.accountId, scope.installId)))
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dbFile = File(app.noBackupFilesDir, "conversation-mirror/${SqliteConversationRecords.digest(partition)}/mirror-v1.db")
        val key = SqliteConversationRecords.digest("message-record:$SESSION:$messageId")
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            // 模拟指定旧记录的密文损坏，首屏仍应正常读取其他记录。
            db.execSQL("UPDATE records SET payload=zeroblob(length(payload)) WHERE lookup_key=?", arrayOf(key))
        }
    }

    private suspend fun cacheHistoryFromStart(mirror: EncryptedConversationMirror) {
        val online = MirroredConversationRepository(HistoryHost(), mirror)
        val recent = online.readRecentHistory(SESSION)
        assertTrue(online.readOlderHistory(SESSION, requireNotNull(recent.nextCursor)).hasCompleteHistory)
    }

    private suspend fun withMirror(label: String, test: suspend (EncryptedConversationMirror) -> Unit) {
        val mirror = EncryptedConversationMirror(ApplicationProvider.getApplicationContext<Application>(), scope(label), key)
        try {
            test(mirror)
        } finally {
            mirror.closeStore()
        }
    }

    private fun scope(label: String) = ConversationScope("progressive-$label", "gateway", "account", "installation")

    private class HistoryHost(
        private val recent: suspend () -> TimelinePage = { recentPage() },
        private val older: suspend (String) -> TimelinePage = {
            assertEquals("older", it)
            earlierPage()
        },
    ) : ConversationRepository, GenerationTracker, StreamHealthSource {
        var recentReads = 0
        var olderReads = 0
        override val generationId = MutableStateFlow<String?>(null)
        override val streamHealth = flowOf(StreamHealth.LIVE)
        override suspend fun readRecentHistory(conversationId: String): TimelinePage {
            recentReads++
            return recent()
        }

        override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage {
            olderReads++
            return older(cursor)
        }

        override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage = error("UNEXPECTED_TIMELINE")
        override suspend fun listConversations(scope: ConversationScope, page: PageRequest) = ConversationPage(emptyList(), null)
        override suspend fun createConversation(scope: ConversationScope, clientConversationId: String): Conversation = error("UNEXPECTED_CREATE")
        override suspend fun submitBatch(batch: MessageBatch): BatchAcceptance = error("UNEXPECTED_SUBMIT")
        override suspend fun submitMessage(message: OutgoingMessage): MessageAcceptance = error("UNEXPECTED_SUBMIT")
        override fun observeEvents(scope: ConversationScope) = emptyFlow<VerifiedConversationEvent>()
        override suspend fun cancelGeneration(generationId: String, requestId: String) = CancelGenerationResult(CancelGenerationOutcome.UNSUPPORTED)
    }

    private companion object {
        const val SESSION = "session"
        val key = object : AesGcmKeyProvider {
            override fun getOrCreate() = SecretKeySpec(ByteArray(32) { 42 }, "AES")
            override fun delete() = Unit
        }

        fun TimelinePage.ids() = messages.map { it.id }

        fun recentPage() = TimelinePage(listOf(row("recent-question", 3), row("recent-reply", 4)), "older", 20,
            hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "recent-question")

        fun advancedRecentPage() = TimelinePage(listOf(row("new-question", 9), row("new-reply", 10)), "new-older", 21,
            hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "new-question")

        fun bridgePage(cursor: String): TimelinePage = when (cursor) {
            "new-older" -> TimelinePage(listOf(row("middle-question", 7), row("middle-reply", 8)), "gap", 21,
                hasCompleteHistory = false)
            "gap" -> {
                val staleReply = row("older-reply", 2).copy(parts = listOf(MessagePart.Text("stale")), contentRevision = 100)
                val rows = listOf(row("older-question", 1), staleReply) + recentPage().messages +
                    listOf(row("gap-question", 5), row("gap-reply", 6))
                TimelinePage(rows, null, 21)
            }
            else -> error("UNEXPECTED_CURSOR")
        }

        fun earlierPage() = TimelinePage(listOf(row("older-question", 1), row("older-reply", 2)), null, 20)

        fun row(id: String, timestamp: Long) = TimelineMessage(
            id, if (id.endsWith("question")) "user" else "assistant", listOf(MessagePart.Text(id)), timestamp,
            conversationId = ConversationId(SESSION), bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        )
    }
}
