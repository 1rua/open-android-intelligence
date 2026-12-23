package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessReplyIdentityTest {
    @Test fun `首屏裁掉无归档的旧轮时仍补回同轮取消回执`() = runTest {
        withRepository { repository, host, events ->
            host.startReply()
            runCurrent()
            assertEquals("1", repository.generationSnapshot.value.generationId)
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            assertEquals("STREAMING", partial.state)
            val before = events.size

            host.activeTurnId = "2"
            host.records = listOf(
                durable(1, "turn/start", obj("turn" to 1)), userMessage(3, 1, "old-user"),
                durable(4, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "aborted"))),
                durable(5, "turn/start", obj("turn" to 2)), userMessage(6, 2, "new-user"),
            )
            val recent = repository.readRecentHistory(conversationId)

            assertEquals(listOf("new-user"), recent.messages.map { it.id })
            assertEquals("new-user", recent.recentTurnStartId)
            assertTrue(recent.nextCursor != null)
            assertEquals("2", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            assertEquals("1", events.filterIsInstance<VerifiedConversationEvent.GenerationCancelled>().single().generationId)
            val finished = events.drop(before).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            assertEquals(partial.id, finished.id)
            assertEquals("CONFIRMED", finished.state)
            assertEquals(partial.parts, finished.parts)
        }
    }

    @Test fun `首屏隐藏旧轮归档时仍按提交回执替换临时回复`() = runTest {
        withRepository { repository, host, events ->
            host.startReply()
            host.emit(end("attempt-1", 3))
            runCurrent()
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            val before = events.size
            host.records = listOf(
                answer(3, "old-archive", turn = 1, step = 1), answer(4, "unrelated", turn = 1, step = 1),
                durable(5, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "aborted"))),
                durable(6, "turn/start", obj("turn" to 2)), userMessage(7, 2, "new-user"),
                answer(8, "new-reply", turn = 2, step = 1),
                durable(9, "turn/end", obj("turn" to 2, "reason" to obj("kind" to "completed"))),
            )
            val recent = repository.readRecentHistory(conversationId)

            assertEquals(listOf("new-user", "new-reply"), recent.messages.map { it.id })
            assertTrue(recent.nextCursor != null)
            val replaced = events.drop(before).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
            assertEquals("old-archive", replaced.message.id)
            assertEquals(setOf(partial.id), replaced.projectionRetractions.keys)
        }
    }

    @Test fun `取消终态后补读归档只保留原生回复`() = runTest {
        withRepository { repository, host, events ->
            val main = observe(repository)
            val assistant = observe(repository)
            host.startReply()
            runCurrent()
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last().message
            assertEquals("STREAMING", partial.state)
            val firstBatch = events.size
            host.emit(end("attempt-1", 3))
            runCurrent()
            assertEquals("持久回复未到时仍须保留旧行", firstBatch, events.size)

            // 首屏先确认旧轮已停止，重读时补回未读到的持久回复。
            val ended = durable(4, "turn/end", obj("turn" to 1, "reason" to obj("kind" to "aborted")))
            host.records = listOf(ended)
            repository.timeline(conversationId, PageRequest())
            assertEquals(GenerationState.CANCELLED, repository.generationSnapshot.value.state)
            host.records = listOf(answer(3, "host-reply", turn = 1, step = 1), ended)
            val page = repository.timeline(conversationId, PageRequest())

            assertTrue("应撤下停止前保留的流式行", partial.id in page.projectionRetractions)
            assertEquals(listOf("host-reply"), page.messages.filter { it.sender == "assistant" }.map { it.id })
            assertEquals(listOf(MessagePart.Text("最终正文")), page.messages.single().parts)
            runCurrent()
            val update = main.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single { it.message.id == "host-reply" }
            assertEquals(page.projectionRetractions, update.projectionRetractions)
            assertEquals(main, assistant)
        }
    }

    @Test fun `实时归档替换分片后后续工具结果更新原生回复`() = runTest {
        withRepository { _, host, events ->
            host.startReply()
            host.emit(chunk(1, obj("type" to "block-start", "index" to 1, "blockType" to "tool_use",
                "id" to "read-call", "name" to "read_file")))
            runCurrent()
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last().message
            assertEquals("read-call", partial.executionSteps.single().stepId)
            val beforeCommit = events.size

            host.emit(answer(3, "host-reply", turn = 1, step = 1))
            runCurrent()
            assertEquals("持久事件和回执应一起结算", beforeCommit, events.size)
            host.emit(end("attempt-1", 3))
            runCurrent()
            val commit = events.drop(beforeCommit)
            val replacement = commit.single() as VerifiedConversationEvent.TimelineUpsert
            assertEquals("host-reply", replacement.message.id)
            assertEquals(setOf(partial.id), replacement.projectionRetractions.keys)
            assertEquals("host-reply", replacement.message.executionSteps.single().sourceMessageId)

            host.emit(chunk(2, obj("type" to "text-delta", "index" to 0, "text" to "迟到分片")))
            host.emit(durable(4, "tool/result", obj("turn" to 1, "callId" to "read-call", "output" to "read ok")))
            runCurrent()
            val updates = events.drop(beforeCommit + commit.size).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("host-reply"), updates.map { it.message.id })
            assertEquals("read ok", updates.single().message.executionSteps.single().output)
        }
    }

    @Test fun `同轮同一步的另一条归档无法提前撤掉当前尝试`() = runTest {
        withRepository { _, host, events ->
            host.startReply()
            runCurrent()
            val afterStart = events.size
            host.emit(answer(3, "independent", turn = 1, step = 1))
            host.emit(chunk(1, obj("type" to "text-delta", "index" to 0, "text" to "继续")))
            runCurrent()
            val updates = events.drop(afterStart)
            assertTrue(updates.none { it is VerifiedConversationEvent.TimelineTombstoned })
            assertTrue(updates.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .any { it.message.id == "remote-stream:attempt-1" && it.message.state == "STREAMING" })

            host.emit(answer(4, "actual-reply", turn = 1, step = 1))
            host.emit(end("attempt-1", 4))
            runCurrent()
            val archives = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().filter { !it.message.localPlaceholder }
            assertEquals(setOf("independent", "actual-reply"), archives.map { it.message.id }.toSet())
        }
    }

    @Test fun `已观察持久游标后旧快照无法复活尝试`() = runTest {
        withRepository { _, host, events ->
            host.emit(answer(3, "host-reply", turn = 1, step = 1))
            runCurrent()
            host.emit(snapshot(2, activeAttempt("attempt-1", 2)))
            runCurrent()
            assertEquals(listOf("host-reply"), events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message.id })
        }
    }

    @Test fun `重连快照恢复新尝试并撤下漏收结束帧的旧尝试`() = runTest {
        withRepository { _, host, events ->
            host.startReply()
            runCurrent()
            val afterStart = events.size
            host.emit(snapshot(3, activeAttempt("attempt-2", 3), answer(3, "first-reply", turn = 1, step = 1)))
            runCurrent()
            val restored = events.drop(afterStart).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("first-reply", "remote-stream:attempt-2"), restored.map { it.message.id })
            assertEquals(setOf("remote-stream:attempt-1"), restored.first().projectionRetractions.keys)
            assertTrue(restored.last().projectionRetractions.isEmpty())
            val afterRestore = events.size
            host.emit(snapshot(2, activeAttempt("attempt-1", 2)))
            runCurrent()
            assertTrue(events.drop(afterRestore).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .none { it.message.id == "remote-stream:attempt-1" })
        }
    }

    @Test fun `断线重建仓储后以较新完整快照撤下旧连接已保存的临时回复`() = runTest {
        val prior = mutableListOf<TimelineMessage>()
        withRepository { _, host, events ->
            host.startReply()
            runCurrent()
            prior += events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
        }
        withRepository(prior) { _, host, events ->
            host.emit(snapshot(2, null))
            runCurrent()
            assertTrue(events.none { it is VerifiedConversationEvent.TimelineTombstoned })
            host.emit(snapshot(3, null, answer(3, "durable", turn = 1, step = 1)))
            runCurrent()
            val archive = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single { it.message.id == "durable" }
            assertEquals(setOf("remote-stream:attempt-1"), archive.projectionRetractions.keys)
        }
    }

    @Test fun `读到同一步的新归档时先保留流式回复直到收到归档回执`() = runTest {
        withRepository { repository, host, events ->
            host.startReply()
            runCurrent()
            val before = events.size
            host.records = listOf(answer(3, "host-reply", turn = 1, step = 1))
            val beforeReceipt = repository.timeline(conversationId, PageRequest())
            assertFalse(beforeReceipt.messages.any { it.id == "host-reply" })
            assertEquals(before, events.size)

            host.emit(end("attempt-1", 3))
            runCurrent()
            val replacement = events.drop(before).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
            assertEquals("host-reply", replacement.message.id)
            assertEquals(setOf("remote-stream:attempt-1"), replacement.projectionRetractions.keys)
        }
    }

    @Test fun `无可见归档的已提交尝试在较新完整快照后撤下且不会复活`() = runTest {
        withRepository { _, host, events ->
            host.startReply()
            runCurrent()
            val before = events.size
            host.emit(end("attempt-1", 3))
            host.emit(snapshot(2, null))
            runCurrent()
            assertEquals(before, events.size)

            host.emit(snapshot(3, null))
            host.emit(chunk(1, obj("type" to "text-delta", "index" to 0, "text" to "迟到片段")))
            runCurrent()
            val removed = events.drop(before).single() as VerifiedConversationEvent.TimelineTombstoned
            assertEquals("remote-stream:attempt-1", removed.messageId)
        }
    }

    @Test fun `重连同游标的早期空快照保留之后启动的尝试`() = runTest {
        withRepository { _, host, events ->
            host.startReply()
            runCurrent()
            val afterStart = events.size
            host.emit(snapshot(2, null))
            host.emit(chunk(1, obj("type" to "text-delta", "index" to 0, "text" to "续传")))
            runCurrent()
            val updates = events.drop(afterStart).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("remote-stream:attempt-1"), updates.map { it.message.id })
            assertEquals(listOf(MessagePart.Text("临时正文续传")), updates.single().message.parts)
        }
    }

    private fun TestScope.observe(repository: RemoteConversationRepository): List<VerifiedConversationEvent> {
        val events = mutableListOf<VerifiedConversationEvent>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            repository.observeEvents(ConversationScope("profile", "host", "account", "install")).collect { events += it }
        }
        return events
    }

    @Test fun `同文归档在不同轮次步骤和更早游标上互不替换`() = runTest {
        withRepository { repository, host, events ->
            host.startReply()
            runCurrent()
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message
            host.records = listOf(
                answer(1, "earlier-reply", turn = 1, step = 1),
                answer(3, "other-step", turn = 1, step = 2),
                answer(4, "other-turn", turn = 2, step = 1),
            )
            val page = repository.timeline(conversationId, PageRequest())

            assertFalse(partial.id in page.projectionRetractions)
            assertEquals(setOf("earlier-reply", "other-step", "other-turn"), page.messages.map { it.id }.toSet())
            assertTrue(page.messages.all { it.parts == listOf(MessagePart.Text("最终正文")) })
        }
    }

    private suspend fun TestScope.withRepository(
        prior: List<TimelineMessage> = emptyList(),
        test: suspend (RemoteConversationRepository, Host, List<VerifiedConversationEvent>) -> Unit,
    ) {
        val host = Host()
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host",
            BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(sessionId))
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope,
            { conversationId }, onEvent = { _, event -> events += event }, readPriorStreams = { prior })
        try {
            repository.timeline(conversationId, PageRequest())
            test(repository, host, events)
        } finally {
            repository.close()
        }
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 1L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var followId: String
        var records = emptyList<JsonValue>()
        var activeTurnId: String? = null

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "harness.remote.stream.open" -> obj("ok" to true).also {
                    if (params.text("endpoint") == "session/follow") followId = params.requiredText("streamId")
                }
                "harness.remote.stream.close" -> obj("ok" to true)
                "harness.remote.call" -> {
                    assertEquals("session/page", params.text("endpoint"))
                    val cursor = records.mapNotNull { it.at("event")?.number("seq") }.maxOrNull() ?: 0L
                    val fields = mutableListOf<Pair<String, Any?>>("cursor" to cursor, "records" to records)
                    activeTurnId?.let { fields += "activeTurnId" to it }
                    obj("ok" to true, "value" to obj(*fields.toTypedArray()))
                }
                else -> error("UNEXPECTED_HARNESS_RPC:$method")
            }

        suspend fun emit(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "hasValue" to true, "value" to frame)))
        }

        suspend fun startReply() {
            emit(durable(1, "turn/start", obj("turn" to 1)))
            emit(durable(2, "step/start", obj("turn" to 1, "step" to 1)))
            emit(stream(obj("type" to "start", "attemptId" to "attempt-1", "turn" to 1, "step" to 1, "startedAfterSeq" to 2)))
            emit(chunk(0, obj("type" to "text-delta", "index" to 0, "text" to "临时正文")))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val sessionId = "harness-reply-identity"
        val conversationId = RemoteLocalIds.encode(sessionId)

        fun durable(seq: Long, type: String, data: JsonValue) = obj("type" to "event", "event" to
            obj("seq" to seq, "time" to 1000 + seq, "type" to type, "data" to data))

        fun stream(frame: JsonValue) = obj("type" to "assistant-stream", "frame" to frame)

        fun end(attempt: String, seq: Long) = stream(obj("type" to "end", "attemptId" to attempt, "revision" to 6,
            "index" to 2, "outcome" to obj("kind" to "committed", "eventType" to "assistant/message", "seq" to seq)))

        fun snapshot(cursor: Long, active: JsonValue?, vararg history: JsonValue) = obj(
            "type" to "snapshot", "cursor" to cursor, "records" to history.toList(),
            "assistantStream" to if (active == null) obj("revision" to 2) else obj("revision" to 2, "activeAttempt" to active),
        )

        fun activeAttempt(id: String, startedAfterSeq: Long) = obj(
            "attemptId" to id, "turn" to 1, "step" to 1, "startedAfterSeq" to startedAfterSeq, "nextIndex" to 1,
            "stream" to listOf(obj("type" to "text-chunks", "index" to 0, "texts" to listOf("快照正文"))),
        )

        fun chunk(index: Long, value: JsonValue) = stream(obj("type" to "chunk", "attemptId" to "attempt-1",
            "index" to index, "chunk" to value))

        fun userMessage(seq: Long, turn: Long, id: String) = durable(seq, "user/message", obj(
            "turn" to turn, "id" to id, "role" to "user", "source" to obj("kind" to "user"),
            "content" to listOf(obj("type" to "text", "text" to id)),
        ))

        fun answer(seq: Long, id: String, turn: Long, step: Long) = durable(seq, "assistant/message", obj(
            "turn" to turn, "step" to step, "stream" to listOf(obj("type" to "text-chunks", "texts" to listOf("最终正文"))),
            "message" to obj("id" to id, "role" to "assistant", "source" to obj("kind" to "model"),
                "content" to listOf(obj("type" to "text", "text" to "最终正文"))),
        ))
    }
}
