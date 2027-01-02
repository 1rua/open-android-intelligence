package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.state.WorkbenchLocalFirstTest.Host
import com.openandroidintelligence.conversation.state.WorkbenchLocalFirstTest.MemoryStore
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchProgressiveHistoryTest {
    // 为同一请求同时加入外部会话和冲突归档，验证无关候选不挤掉有效记录。
    @Test fun 折叠页同号的其他会话与冲突归档不能干扰原请求定位() = runTest {
        val client = ClientMessageId("first-request")
        val saved = message("archived", 1).copy(clientMessageId = client, historySequence = 1)
        val disk = MemoryStore(null)
        disk.saveSendAtoms(thread.value, listOf(LocalSendAtom(thread, client, saved.parts, 1).accepted(client.value)))
        val repo = ProgressiveRepository().apply {
            recentPage = {
                val foreign = saved.copy(id = "foreign", conversationId = ConversationId("other"))
                val conflict = saved.copy(id = "unrelated", archiveRequestIds = setOf("different-request"))
                TimelinePage(listOf(foreign, conflict, saved, message("recent", 10)), null,
                    recentTurnStartId = "recent", earlierTurnStartIds = listOf(foreign.id, conflict.id, saved.id))
            }
        }
        val workbench = controller(repo, disk)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            assertEquals(listOf("recent"), workbench.keys())
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("archived", "recent"), workbench.keys())
        } finally { workbench.close() }
    }

    @Test fun `多轮完成后切回会话不会把折叠轮次的本机提问追加到终答下方`() = runTest {
        val rows = (1..3).flatMap { turn ->
            val seq = 2L * turn
            listOf(
                message("user-$turn", seq, text = "继续").copy(clientMessageId = ClientMessageId("request-$turn"),
                    generationId = "turn-$turn", historySequence = seq),
                message("reply-$turn", seq + 1, "assistant").copy(generationId = "turn-$turn", historySequence = seq + 1),
            )
        }
        val disk = MemoryStore(null)
        disk.saveSendAtoms(thread.value, rows.filter { it.sender == "user" }.map { row ->
            val status = if (row.id == "user-1") AgentMessageStatus.COMPLETED else AgentMessageStatus.DELIVERED
            LocalSendAtom(thread, requireNotNull(row.clientMessageId), row.parts, row.timestamp, generationId = row.generationId)
                .accepted(row.id).copy(status = status)
        })
        val repo = ProgressiveRepository().apply {
            recentPage = { id ->
                if (id == thread) TimelinePage(rows, null, recentTurnStartId = "user-3",
                    earlierTurnStartIds = listOf("user-1", "user-2"))
                else TimelinePage(emptyList(), null)
            }
        }
        val workbench = controller(repo, disk)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            workbench.openThread("other")
            runCurrent()
            workbench.openThread(thread.value)
            runCurrent()
            assertEquals(listOf("user-3", "reply-3"), workbench.keys())
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("user-2", "reply-2", "user-3", "reply-3"), workbench.keys())
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("user-1", "reply-1", "user-2", "reply-2", "user-3", "reply-3"), workbench.keys())
        } finally { workbench.close() }
    }

    @Test fun `只有思考进度时重开沿用正常历史窗口`() = runTest {
        val repo = ProgressiveRepository().apply {
            recentPage = {
                TimelinePage(listOf(
                    message("earlier-user", 1), message("earlier-reply", 2, "assistant"),
                    message("latest-user", 3), message("latest-reply", 4, "assistant"),
                ), "older", recentTurnStartId = "latest-user", earlierTurnStartIds = listOf("earlier-user"))
            }
        }
        val workbench = controller(repo)
        try {
            // 旧历史只展开过思考卡，尚未读到对话正文的尾行。
            workbench.recordReadingProgress(thread.value, ConversationReadingProgress(emptyList(), listOf(
                ReplyReadingMark("latest-reply:thought:0", null, null, 4, "test-digest"),
            )))
            workbench.openThread(thread.value)
            runCurrent()

            assertEquals(listOf("latest-user", "latest-reply"), workbench.keys())
            assertEquals("earlier-user", workbench.state.value.historyWindow.samePageTurnStartId)
        } finally { workbench.close() }
    }

    @Test fun `离线先展示部分镜像并从镜像边界继续向前读`() = runTest {
        val repo = ProgressiveRepository()
        val disk = object : AwaitableWorkbenchPersistence by MemoryStore(null) {
            override suspend fun loadTimeline(conversationId: String): TimelinePage? = error("应走最近窗口的镜像入口")
            override suspend fun loadRecentTimeline(conversationId: String) = recent(thread, "cached-boundary")
        }
        repo.older = { _, _ -> TimelinePage(listOf(message("old", 10)), null) }
        val workbench = controller(repo, disk)
        try {
            workbench.setRemoteConversationOnline(false)
            workbench.openThread(thread.value)
            runCurrent()
            assertEquals("local", workbench.state.value.timelineDataSource)
            assertEquals(listOf("recent"), workbench.keys())
            assertEquals(0, repo.recentReads)
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("cached-boundary"), repo.cursors)
            assertEquals(listOf("old", "recent"), workbench.keys())
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)
        } finally { workbench.close() }
    }

    @Test fun `离线读完部分缓存后重连可经相同镜像边界继续读取远端`() = runTest {
        val repo = ProgressiveRepository()
        val disk = cachedRecent("cached-boundary")
        var connected = false
        repo.recentPage = { recent(it, "cached-boundary") }
        repo.older = { _, cursor ->
            when (cursor) {
                "cached-boundary" -> TimelinePage(listOf(message("cached-old", 10)),
                    "remote-boundary".takeIf { connected }, hasCompleteHistory = false)
                "remote-boundary" -> TimelinePage(listOf(message("first", 5)), null)
                else -> error("未安排旧页读取")
            }
        }
        val workbench = controller(repo, disk)
        try {
            workbench.setRemoteConversationOnline(false)
            workbench.openThread(thread.value)
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("cached-old", "recent"), workbench.keys())
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)

            connected = true
            workbench.reconnect()
            runCurrent()
            assertEquals(1, repo.recentReads)
            assertEquals(listOf("cached-boundary"), repo.cursors)
            assertEquals(listOf("cached-old", "recent"), workbench.keys())
            assertTrue(workbench.state.value.historyWindow.canLoadOlder)
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("cached-old", "recent"), workbench.keys())
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("cached-boundary", "cached-boundary", "remote-boundary"), repo.cursors)
            assertEquals(listOf("first", "cached-old", "recent"), workbench.keys())
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)
        } finally { workbench.close() }
    }

    @Test fun `停止等待中断线后改从离线边界读取且不弹横幅`() = runTest {
        val history = ProgressiveRepository().apply {
            older = { _, cursor ->
                assertEquals("cached-boundary", cursor)
                TimelinePage(listOf(message("cached-old", 10)), null)
            }
        }
        val host = WorkbenchGenerationHost().apply {
            cancelReply = CompletableDeferred(CancelGenerationResult(CancelGenerationOutcome.REQUESTED))
        }
        val repository = object : ConversationRepository by history, GenerationTracker by host {
            override suspend fun cancelGeneration(conversationId: String, generationId: String, requestId: String) =
                host.cancelGeneration(generationId, requestId)
        }
        val workbench = controller(repository, cachedRecent("cached-boundary"))
        try {
            workbench.openThread(thread.value)
            runCurrent()
            assertEquals(1, history.recentReads)
            host.setGeneration("live-turn", GenerationState.RUNNING, thread.value)
            runCurrent()
            workbench.stopGeneration()
            runCurrent()
            assertEquals(GenerationState.CANCEL_REQUESTED, workbench.state.value.generation)

            workbench.setRemoteConversationOnline(false)
            runCurrent()
            assertEquals(GenerationState.OUTCOME_UNKNOWN, workbench.state.value.generation)
            assertNull(workbench.state.value.notice)
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("cached-boundary"), history.cursors)
            assertEquals(listOf("cached-old", "recent"), workbench.keys())
            assertEquals(listOf("live-turn"), host.cancellations)
        } finally { workbench.close() }
    }

    @Test fun `刷新相交首屏保留已推进的游标且到达历史起点后停止`() = runTest {
        val repo = ProgressiveRepository()
        repo.older = { _, cursor ->
            when (cursor) {
                "boundary" -> TimelinePage(listOf(message("old", 10)), "earlier", hasCompleteHistory = false)
                "earlier" -> TimelinePage(listOf(message("first", 5)), null)
                else -> error("未安排旧页读取")
            }
        }
        val workbench = controller(repo)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            workbench.retryTimeline()
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            workbench.retryTimeline()
            runCurrent()
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("boundary", "earlier"), repo.cursors)
            assertEquals(listOf("first", "old", "recent"), workbench.keys())
        } finally { workbench.close() }
    }

    @Test fun `在线部分旧页读尽后重获相同远端游标不会回退重读`() = runTest {
        val repo = ProgressiveRepository()
        repo.older = { _, _ -> TimelinePage(listOf(message("old", 10)), null, hasCompleteHistory = false) }
        val workbench = controller(repo)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            workbench.retryTimeline()
            runCurrent()
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("boundary"), repo.cursors)
            assertEquals(listOf("old", "recent"), workbench.keys())
        } finally { workbench.close() }
    }

    @Test fun `部分首屏继续实时流式输出且迟到旧页不改写本轮`() = runTest {
        val repo = ProgressiveRepository()
        val returnOlder = CompletableDeferred<TimelinePage>()
        repo.older = { _, _ -> returnOlder.await() }
        val workbench = controller(repo)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            assertEquals(listOf("recent"), workbench.keys())
            assertTrue(repo.cursors.isEmpty())
            workbench.loadOlderHistory()
            val live = message("live", 30, sender = "assistant", state = "STREAMING", text = "实时正文")
            repo.host.events.emit(VerifiedConversationEvent.TimelineUpsert("live", 30, 3, live, StreamPresentationOrigin.LIVE))
            runCurrent()
            val overlap = live.copy(parts = listOf(MessagePart.Text("旧快照")), state = "CONFIRMED", contentRevision = 4)
            returnOlder.complete(TimelinePage(listOf(message("old", 10), overlap), null))
            runCurrent()
            assertEquals(GenerationState.RUNNING, workbench.state.value.generation)
            val reply = workbench.entries().single { it.key == "live" }
            assertEquals("实时正文", reply.text)
            assertEquals(StreamPresentationOrigin.LIVE, reply.presentation?.origin)
            assertTrue(reply.isStreaming)
            repo.host.events.emit(VerifiedConversationEvent.GenerationCancelled("cancel", 31, "live-turn", thread))
            runCurrent()
            assertEquals(GenerationState.CANCELLED, workbench.state.value.generation)
            assertFalse(workbench.entries().single { it.key == "live" }.isStreaming)
        } finally { workbench.close() }
    }

    @Test fun `过期游标仅结束旧页加载且再次下拉仍可重试同一边界`() = runTest {
        val repo = ProgressiveRepository()
        repo.older = { _, _ -> error("CURSOR_EXPIRED") }
        val workbench = controller(repo)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            val failed = workbench.state.value.historyWindow
            assertFalse(failed.loadingOlder)
            assertTrue(failed.canLoadOlder && failed.olderFailureId != null)
            assertEquals(listOf("recent"), workbench.keys())
            assertNull(workbench.state.value.notice)
            repo.older = { _, _ -> TimelinePage(emptyList(), null) }
            workbench.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("boundary", "boundary"), repo.cursors)
            assertNull(workbench.state.value.historyWindow.olderFailureId)
            assertFalse(workbench.state.value.historyWindow.canLoadOlder)
        } finally { workbench.close() }
    }

    @Test fun `切到另一个会话再切回时丢弃上次打开的旧页`() = runTest {
        val repo = ProgressiveRepository()
        var firstRead: Continuation<TimelinePage>? = null
        repo.older = { _, _ -> suspendCoroutine { firstRead = it } }
        val workbench = controller(repo)
        try {
            workbench.openThread(thread.value)
            runCurrent()
            workbench.loadOlderHistory()
            runCurrent()
            workbench.openThread("other")
            runCurrent()
            workbench.openThread(thread.value)
            runCurrent()
            requireNotNull(firstRead).resume(TimelinePage(listOf(message("stale", 1)), null))
            runCurrent()
            assertEquals(listOf("recent"), workbench.keys())
            assertTrue(workbench.state.value.historyWindow.canLoadOlder)
            assertFalse(workbench.state.value.historyWindow.loadingOlder)
        } finally { workbench.close() }
    }

    private fun TestScope.controller(repo: ConversationRepository, disk: AwaitableWorkbenchPersistence? = null) =
        WorkbenchController(backgroundScope, repo, Catalog, { ConversationScope("profile", "host", "account", "device") },
            persistence = disk, persistenceDispatcher = StandardTestDispatcher(testScheduler), restoreLastThread = false)

    private fun cachedRecent(cursor: String) = object : AwaitableWorkbenchPersistence by MemoryStore(null) {
        override suspend fun loadRecentTimeline(conversationId: String) = recent(ConversationId(conversationId), cursor)
    }

    private fun WorkbenchController.reconnect() = updateRemoteCapabilities(
        online = true, send = true, delete = false, archive = false, rename = false, approvals = false,
    )

    private fun WorkbenchController.entries() = (state.value.displayedTimeline as Loadable.Ready).value
    private fun WorkbenchController.keys() = entries().map { it.key }

    private class ProgressiveRepository(val host: Host = Host()) : ConversationRepository by host {
        var recentReads = 0
        var recentPage: (ConversationId) -> TimelinePage = { recent(it, "boundary") }
        val cursors = mutableListOf<String>()
        var older: suspend (String, String) -> TimelinePage = { _, _ -> error("未安排旧页读取") }
        override suspend fun readRecentHistory(conversationId: String): TimelinePage {
            recentReads++
            return recentPage(ConversationId(conversationId))
        }
        override suspend fun readOlderHistory(conversationId: String, cursor: String): TimelinePage {
            cursors += cursor
            return older(conversationId, cursor)
        }
    }

    private companion object {
        val thread = ConversationId("target")
        val Catalog = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("test"), emptyList())
        }

        fun recent(conversation: ConversationId, cursor: String) = TimelinePage(
            listOf(message("recent", 20).copy(conversationId = conversation)), cursor,
            hasCompleteHistory = false, hasRecentHistory = true, recentTurnStartId = "recent",
        )

        fun message(key: String, timestamp: Long, sender: String = "user", state: String = "CONFIRMED", text: String = key) =
            TimelineMessage(key, sender, listOf(MessagePart.Text(text)), timestamp, state, thread,
                generationId = "live-turn".takeIf { key == "live" })
    }
}
