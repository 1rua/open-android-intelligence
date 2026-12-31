package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.AgentCommandCatalogRepository
import com.openandroidintelligence.conversation.ports.ConversationRepository
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.EventCommitBarrier
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAcpTimelineIdentityTest {
    @Test fun `第十轮重连前滑动历史窗口且同版本实时回复补齐归档位置后不落到末尾`() = runTest {
        val host = WorkbenchGenerationHost()
        val history = HistoryWithRetractions(host)
        val controller = openSurface(history)
        try {
            val client = com.openandroidintelligence.conversation.model.ClientMessageId("third-stream")
            val live = liveReply("request:third", 300).copy(state = "CONFIRMED", clientMessageId = client,
                parts = listOf(MessagePart.Text("答3")), sentAfterSequence = 3)
            host.emit(live.upsert())
            runCurrent()
            fun turn(n: Int): List<TimelineMessage> {
                val seq = n * 6L - 4
                val prompt = archiveReply(n.toString(), 0).copy(id = "antigravity-history:chat:$seq", sender = "user",
                    historySequence = seq, parts = listOf(MessagePart.Text("问$n")))
                val answer = if (n == 3) live.copy(generationId = "3", historySequence = seq + 1)
                    else archiveReply(n.toString(), 0).copy(id = "antigravity-history:chat:${seq + 1}", historySequence = seq + 1,
                        parts = listOf(MessagePart.Text("答$n")))
                return listOf(prompt, answer)
            }
            host.timeline = (1..8).flatMap(::turn)
            controller.retryTimeline()
            runCurrent()
            host.timeline = (2..9).flatMap(::turn)
            history.start = turn(9).first().id
            controller.retryTimeline()
            runCurrent()
            val entries = (controller.state.value.displayedTimeline as Loadable.Ready).value
            assertEquals((1..9).flatMap { listOf("问$it", "答$it") }, entries.map { it.text })
            assertEquals(15L, entries.single { it.key == live.id }.historySequence)
        } finally { controller.close() }
    }

    @Test fun `续发时上一轮已可见的请求改用归档编号仍在第二轮之前`() = runTest {
        val host = WorkbenchGenerationHost()
        val history = HistoryWithRetractions(host)
        val controller = openSurface(history)
        try {
            val id = com.openandroidintelligence.conversation.model.ClientMessageId("first-client")
            val prompt = archiveReply("first-live", 100).copy(id = id.value, sender = "user",
                clientMessageId = id, parts = listOf(MessagePart.Text("上一轮")), localPlaceholder = true)
            val live = liveReply("first-live", 140).copy(state = "CONFIRMED",
                clientMessageId = com.openandroidintelligence.conversation.model.ClientMessageId("stream-first"))
            host.emit(prompt.upsert())
            host.emit(live.upsert())
            runCurrent()
            val saved = prompt.copy(id = "opencode-history:chat:2", generationId = "1", historySequence = 2, localPlaceholder = false)
            val answer = archiveReply("1", 0).copy(historySequence = 3, clientMessageId = live.clientMessageId)
            val next = saved.copy(id = "opencode-history:chat:8", generationId = "2", historySequence = 8, clientMessageId = null,
                parts = listOf(MessagePart.Text("第二轮")))
            val last = archiveReply("2", 0).copy(id = "opencode-history:chat:9", historySequence = 9, parts = listOf(MessagePart.Text("新回复")))
            history.start = next.id
            history.retractions = mapOf(live.id to 100L)
            host.timeline = listOf(saved, answer, next, last)
            controller.retryTimeline()
            runCurrent()
            val rows = (controller.state.value.displayedTimeline as Loadable.Ready).value
            assertEquals(listOf("上一轮", "相同正文", "第二轮", "新回复"), rows.map { it.text })
            assertEquals(saved.id, rows.first().key)
        } finally { controller.close() }
    }

    @Test fun `旧历史读请求在第二次发送后只带新提问时终态不重复显示用户`() = runTest {
        val host = WorkbenchGenerationHost()
        // 真实 ACP 即使完整返回单轮也会标记最近轮次，显示窗口不等于历史缺页。
        val controller = openSurface(HistoryWithRetractions(host).apply { markRecent = true })
        val gate = CompletableDeferred<Unit>()
        try {
            host.onTimelineRead = { gate.await() }
            controller.retryTimeline(); runCurrent()
            controller.editDraft("本轮输入"); controller.sendDraft(); runCurrent()
            val pending = (controller.state.value.timeline as Loadable.Ready).value.single { it.isUser }
            val client = requireNotNull(pending.clientMessageId)
            host.emit(VerifiedConversationEvent.MessageStatus("delivered", 1, generationTestThread,
                client.value, client, AgentMessageStatus.DELIVERED, 1, null, generationId = "host-turn"))
            val user = archiveReply("2", 0).copy(id = "opencode-history:native-session:8", sender = "user",
                parts = listOf(MessagePart.Text("本轮输入")), historySequence = 8)
            host.timeline = listOf(user)
            gate.complete(Unit); runCurrent()
            host.emit(liveReply("host-turn", 4000).copy(state = "CONFIRMED", sentAfterSequence = -1).upsert())
            host.emit(VerifiedConversationEvent.MessageStatus("completed", 2, generationTestThread,
                client.value, client, AgentMessageStatus.COMPLETED, 2, null, generationId = "host-turn"))
            runCurrent()
            val rows = (controller.state.value.timeline as Loadable.Ready).value
            assertEquals(listOf(user.id), rows.filter { it.isUser }.map { it.key })
            assertEquals(1, rows.count { it.sender == "assistant" })
        } finally { gate.complete(Unit); controller.close() }
    }

    @Test fun `旧归档先到时保留正文相同的新轮实时回复`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 1_000L)
        val live = liveReply(turn = "new-host-turn", timestamp = 4_000L)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        withTwoSurfaces(host) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()

            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)
        }
    }

    @Test fun `同轮两条独立正文在实时回复确认后均保留`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 1_000L)
        val live = liveReply(turn = "1", timestamp = 4_000L)
        val completion = live.copy(state = "CONFIRMED", contentRevision = 3)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        withTwoSurfaces(host) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()
            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)

            host.emit(completion.upsert())
            runCurrent()
            assertReplies(main, archive, completion)
            assertReplies(assistant, archive, completion)
        }
    }

    @Test fun `晚到的实时投影收到明确撤回后在两个表面收为一条`() = runTest {
        val archive = archiveReply(turn = "1", timestamp = 0L)
        val live = liveReply(turn = "acp-turn:4d755806-d213-4168-8929-844f706bfe05:1", timestamp = 20_000L)
        val host = WorkbenchGenerationHost().apply { timeline = listOf(archive) }
        val history = HistoryWithRetractions(host)
        withTwoSurfaces(history) { main, assistant ->
            host.emit(live.upsert())
            runCurrent()
            assertReplies(main, archive, live)
            assertReplies(assistant, archive, live)

            history.retractions = mapOf(live.id to 3L)
            main.retryTimeline()
            assistant.retryTimeline()
            runCurrent()
            assertReplies(main, archive)
            assertReplies(assistant, archive)
        }
    }

    private suspend fun TestScope.withTwoSurfaces(
        repository: ConversationRepository,
        verify: suspend (WorkbenchController, WorkbenchController) -> Unit,
    ) {
        val main = openSurface(repository)
        val assistant = openSurface(repository)
        try {
            verify(main, assistant)
        } finally {
            main.close()
            assistant.close()
        }
    }

    private fun TestScope.openSurface(repository: ConversationRepository) = WorkbenchController(
        scope = workbenchTestScope(),
        repository = repository,
        catalogRepository = object : AgentCommandCatalogRepository {
            override suspend fun get(gatewayId: String, languageCode: String) =
                AgentCommandCatalog(CatalogVersion("v1"), emptyList())
        },
        scopeFactory = { ConversationScope("profile", "gateway", "account", "install") },
        authoritativeMessageIds = true,
        replyTimeouts = WorkbenchController.ReplyTimeouts(enabled = false),
    ).also { controller ->
        controller.openThread(generationTestThread.value)
        runCurrent()
    }

    private fun assertReplies(surface: WorkbenchController, vararg expected: TimelineMessage) {
        val replies = (surface.state.value.displayedTimeline as Loadable.Ready).value.filter { it.sender == "assistant" }
        assertEquals(expected.associate { it.id to (it.state == "STREAMING") }, replies.associate { it.key to it.isStreaming })
        assertEquals(expected.map { (it.parts.single() as MessagePart.Text).value }, replies.map { it.text })
    }

    private fun TimelineMessage.upsert() = VerifiedConversationEvent.TimelineUpsert(
        "update-$id-$contentRevision", timestamp, requireNotNull(contentRevision), this,
    )

    private fun archiveReply(turn: String, timestamp: Long) = TimelineMessage(
        id = "opencode-history:native-session:3", sender = "assistant", parts = listOf(MessagePart.Text("相同正文")),
        timestamp = timestamp, conversationId = generationTestThread, generationId = turn,
        contentRevision = 1, bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
    )

    private fun liveReply(turn: String, timestamp: Long) = archiveReply(turn, timestamp).copy(
        id = "remote-acp-stream:4d755806-d213-4168-8929-844f706bfe05:2", state = "STREAMING",
        contentRevision = 2, localPlaceholder = true,
    )

    private class HistoryWithRetractions(private val host: WorkbenchGenerationHost) : ConversationRepository by host,
        GenerationTracker by host, EventCommitBarrier by host {
        var retractions: Map<String, Long> = emptyMap()
        var markRecent = false
        var start: String? = null

        override suspend fun readRecentHistory(conversationId: String) =
            host.readRecentHistory(conversationId).copy(projectionRetractions = retractions,
                recentTurnStartId = start ?: host.timeline.firstOrNull()?.id.takeIf { markRecent })
    }
}
