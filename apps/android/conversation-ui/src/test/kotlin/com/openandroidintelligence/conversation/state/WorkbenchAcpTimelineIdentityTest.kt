package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.CatalogVersion
import com.openandroidintelligence.conversation.model.ConversationId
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
    // 单个本地占位没有足够证据同时认领两个原生轮次，旧轮应等用户上翻。
    @Test fun `同号占位不能让不同原生轮次一起展开`() = runTest {
        val host = WorkbenchGenerationHost()
        val history = HistoryWithRetractions(host)
        val controller = openSurface(history)
        try {
            val client = com.openandroidintelligence.conversation.model.ClientMessageId("shared")
            val prompt = archiveReply("live", 1).copy(id = client.value, sender = "user",
                clientMessageId = client, localPlaceholder = true)
            host.emit(prompt.upsert())
            runCurrent()
            val first = prompt.copy(id = "archive-1", generationId = "1", historySequence = 1, localPlaceholder = false)
            val second = first.copy(id = "archive-2", generationId = "2", historySequence = 2)
            val recent = first.copy(id = "recent", generationId = "3", historySequence = 3, clientMessageId = null,
                parts = listOf(MessagePart.Text("当前提问")))
            history.start = recent.id
            host.timeline = listOf(first, second, recent)
            controller.retryTimeline()
            runCurrent()
            fun archived() = (controller.state.value.displayedTimeline as Loadable.Ready).value
                .filter { it.historySequence != null }.map { it.key }
            assertEquals(listOf(recent.id), archived())
            controller.loadOlderHistory()
            runCurrent()
            assertEquals(listOf(first.id, second.id, recent.id), archived())
        } finally { controller.close() }
    }

    @Test fun `首轮归档只更新临时轮次且不采用冲突的附件或正文位置`() = runTest {
        val host = WorkbenchGenerationHost()
        val controller = openSurface(host)
        try {
            val image = MessagePart.Attachment(AttachmentDraftId("image-a"), "图片.png", "image/png")
            val current = listOf("acp-turn:local:1", "native", "request:image", "request:text").mapIndexed { index, turn ->
                liveReply(turn, index.toLong()).copy(id = "remote-acp-stream:$index", state = "CONFIRMED",
                    parts = listOf(MessagePart.Text("答$index"), image))
            }
            current.forEach { host.emit(it.upsert()) }
            runCurrent()
            host.timeline = current.mapIndexed { index, message ->
                val parts = when (index) {
                    2 -> message.parts.take(1)
                    3 -> listOf(MessagePart.Text("另一条回复"), image)
                    else -> message.parts
                }
                message.copy(generationId = "${index + 1}", historySequence = index + 1L, parts = parts)
            }
            controller.retryTimeline()
            runCurrent()
            val rows = (controller.state.value.displayedTimeline as Loadable.Ready).value.associateBy { it.key }
            assertEquals(listOf("1", "native", "request:image", "request:text"), current.map { rows.getValue(it.id).generationId })
            assertEquals(listOf(1L, 2L, null, null), current.map { rows.getValue(it.id).historySequence })
        } finally { controller.close() }
    }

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
                // 同一次历史返回同时确认轮次、归档位置，并补齐原先尚未就绪的附件。
                val answer = if (n == 3) live.copy(generationId = "3", historySequence = seq + 1,
                    parts = live.parts + MessagePart.Attachment(AttachmentDraftId("archive-image"), "答图.png", "image/png"))
                    else archiveReply(n.toString(), 0).copy(id = "antigravity-history:chat:${seq + 1}", historySequence = seq + 1,
                        parts = listOf(MessagePart.Text("答$n")))
                return listOf(prompt, answer)
            }
            host.timeline = (1..8).flatMap(::turn)
            controller.retryTimeline()
            runCurrent()
            val firstRead = (controller.state.value.displayedTimeline as Loadable.Ready).value
            assertEquals(15L, firstRead.single { it.key == live.id }.historySequence)
            host.timeline = (2..9).flatMap(::turn)
            history.start = turn(9).first().id
            controller.retryTimeline()
            runCurrent()
            val entries = (controller.state.value.displayedTimeline as Loadable.Ready).value
            assertEquals((1..9).flatMap { listOf("问$it", "答$it") }, entries.map { it.text })
            val confirmed = entries.single { it.key == live.id }
            assertEquals(15L, confirmed.historySequence)
            assertEquals("3", confirmed.generationId)
            assertEquals(1, confirmed.attachments.size)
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
            // 同一次请求的提问和回复会共享客户端编号，按各自的发送方找回原位置。
            val live = liveReply("first-live", 140).copy(state = "CONFIRMED", clientMessageId = id)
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
            // 同名轮次的其他会话、隐藏块及未核实正文不能被上一轮带进新窗口。
            val unrelated = answer.copy(clientMessageId = null, parts = listOf(MessagePart.Text("不得展开")))
            host.timeline = listOf(saved, answer,
                unrelated.copy(id = "foreign", conversationId = ConversationId("other")),
                unrelated.copy(id = "hidden", hasHiddenBodyBlocks = true),
                unrelated.copy(id = "unverified", hasUnverifiedBody = true), next, last)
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
