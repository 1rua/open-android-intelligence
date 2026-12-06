package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessGenerationHistoryTest {
    @Test fun `首屏缺少活动信息时保留运行态而宿主确认空闲后清除旧身份`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            host.history = { obj("cursor" to 2, "records" to emptyList<JsonValue>()) }
            repository.timeline(conversationId, PageRequest())
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            assertFalse(repository.generationSnapshot.value.idleConfirmed)

            host.history = { idlePage(2) }
            repository.timeline(conversationId, PageRequest())
            val settled = repository.generationSnapshot.value
            assertEquals(GenerationState.IDLE, settled.state)
            assertNull(settled.generationId)
            assertTrue(settled.idleConfirmed)
        }
    }

    @Test fun `宿主历史补回匹配轮次的取消终态`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            host.history = {
                obj("cursor" to 2, "records" to listOf(turnRecord(2, "end", "old-turn", "interrupted")))
            }
            repository.timeline(conversationId, PageRequest())

            val settled = repository.generationSnapshot.value
            assertEquals(GenerationState.CANCELLED, settled.state)
            assertEquals("old-turn", settled.generationId)
            assertFalse(settled.idleConfirmed)
        }
    }

    @Test fun `在途旧空闲历史不能清除后来收到的活跃轮次`() = runTest {
        val host = Host()
        withRepository(host) { repository ->
            startLiveTurn(repository, host)
            val pending = CompletableDeferred<JsonValue>()
            host.history = { pending.await() }
            val read = async { repository.timeline(conversationId, PageRequest()) }
            runCurrent()
            assertFalse(read.isCompleted)
            host.emit(turnRecord(2, "end", "old-turn", "done"))
            host.emit(turnRecord(3, "start", "new-turn"))
            runCurrent()
            pending.complete(idlePage(2, turnRecord(2, "end", "old-turn", "done")))
            read.await()

            val running = repository.generationSnapshot.value
            assertEquals(GenerationState.RUNNING, running.state)
            assertEquals("new-turn", running.generationId)
            assertFalse(running.idleConfirmed)
        }
    }

    private suspend fun TestScope.startLiveTurn(repository: RemoteConversationRepository, host: Host) {
        repository.timeline(conversationId, PageRequest())
        host.emit(turnRecord(1, "start", "old-turn"))
        runCurrent()
        assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
        assertEquals("old-turn", repository.generationSnapshot.value.generationId)
    }

    private suspend fun TestScope.withRepository(host: Host, test: suspend (RemoteConversationRepository) -> Unit) {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("harness"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(sessionId))
        val repository = RemoteConversationRepository(HarnessSessionCarrier(host), workspace, backgroundScope, { conversationId })
        try {
            test(repository)
        } finally {
            repository.close()
        }
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 1L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var followId: String
        var history: suspend () -> JsonValue = { idlePage(0) }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> obj("ok" to true).also {
                if (params.text("endpoint") == "session/follow") followId = params.requiredText("streamId")
            }
            "harness.remote.stream.close" -> obj("ok" to true)
            "harness.remote.call" -> {
                assertEquals("session/page", params.text("endpoint"))
                assertEquals(sessionId, params.at("payload")?.at("args")?.at("request")?.at("address")?.text("sessionId"))
                obj("ok" to true, "value" to history())
            }
            else -> error("UNEXPECTED_HARNESS_RPC:$method")
        }

        suspend fun emit(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "value" to frame)))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val sessionId = "harness-generation-history"
        val conversationId = RemoteLocalIds.encode(sessionId)

        fun idlePage(cursor: Long, vararg records: JsonValue) =
            obj("cursor" to cursor, "records" to records.toList(), "activeTurnId" to null)

        fun turnRecord(seq: Long, phase: String, id: String, reason: String? = null) = obj(
            "type" to "event", "event" to obj("seq" to seq, "type" to "turn/$phase", "time" to (1000 + seq),
                "data" to obj("turnId" to id, "reason" to reason?.let { obj("kind" to it) })),
        )
    }
}
