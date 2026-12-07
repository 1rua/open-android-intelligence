package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.PageRequest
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessReplyIdentityTest {
    @Test fun `取消终态后补读归档只保留原生回复`() = runTest {
        withRepository { repository, host, events ->
            host.startReply()
            runCurrent()
            val partial = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last().message
            assertEquals("STREAMING", partial.state)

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
            assertTrue(partial.id in repository.timeline(conversationId, PageRequest()).projectionRetractions)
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

            host.emit(answer(3, "host-reply", turn = 1, step = 1, blocks = listOf(toolBlock)))
            runCurrent()
            val commit = events.drop(beforeCommit)
            assertEquals(partial.id, commit.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>().single().messageId)
            assertEquals(listOf("host-reply"), commit.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message.id })
            assertTrue(commit.first() is VerifiedConversationEvent.TimelineTombstoned)

            host.emit(chunk(2, obj("type" to "text-delta", "index" to 0, "text" to "迟到分片")))
            host.emit(durable(4, "tool/result", obj("turn" to 1, "callId" to "read-call", "output" to "read ok")))
            runCurrent()
            val updates = events.drop(beforeCommit + commit.size).filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
            assertEquals(listOf("host-reply"), updates.map { it.message.id })
            assertEquals("read ok", updates.single().message.executionSteps.single().output)
        }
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
        test: suspend (RemoteConversationRepository, Host, List<VerifiedConversationEvent>) -> Unit,
    ) {
        val host = Host()
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host",
            BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(sessionId))
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope,
            { conversationId }, onEvent = { _, event -> events += event })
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

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "harness.remote.stream.open" -> obj("ok" to true).also {
                    if (params.text("endpoint") == "session/follow") followId = params.requiredText("streamId")
                }
                "harness.remote.stream.close" -> obj("ok" to true)
                "harness.remote.call" -> {
                    assertEquals("session/page", params.text("endpoint"))
                    obj("ok" to true, "value" to obj("cursor" to 4, "records" to records))
                }
                else -> error("UNEXPECTED_HARNESS_RPC:$method")
            }

        suspend fun emit(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "value" to frame)))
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

        fun chunk(index: Long, value: JsonValue) = stream(obj("type" to "chunk", "attemptId" to "attempt-1",
            "index" to index, "chunk" to value))

        val toolBlock = obj("type" to "tool_use", "id" to "read-call", "name" to "read_file", "input" to obj())

        fun answer(seq: Long, id: String, turn: Long, step: Long, blocks: List<JsonValue> = emptyList()) = durable(seq, "assistant/message", obj(
            "turn" to turn, "step" to step, "stream" to listOf(obj("type" to "text-chunks", "texts" to listOf("最终正文"))),
            "message" to obj("id" to id, "role" to "assistant", "source" to obj("kind" to "model"),
                "content" to listOf(obj("type" to "text", "text" to "最终正文")) + blocks),
        ))
    }
}
