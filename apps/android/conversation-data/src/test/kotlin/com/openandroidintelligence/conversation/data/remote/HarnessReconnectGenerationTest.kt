package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessReconnectGenerationTest {
    @Test fun `重连后只有首屏提供的活动身份也恢复运行和停止入口`() = runTest {
        val host = Host { page(5, "host-turn") }
        withRepository(host) { repository ->
            assertNull(repository.generationSnapshot.value.generationId)
            repository.timeline(conversationId, PageRequest())

            val running = repository.generationSnapshot.value
            assertEquals(conversationId, running.conversationId)
            assertEquals("host-turn", running.generationId)
            assertEquals(GenerationState.RUNNING, running.state)
            assertFalse(running.idleConfirmed)
            val receipt = repository.cancelGeneration(conversationId, "host-turn", "stop-host-turn")
            assertEquals(CancelGenerationOutcome.REQUESTED, receipt.outcome)
            assertEquals(GenerationState.CANCEL_REQUESTED, repository.generationSnapshot.value.state)
            assertEquals(listOf(sessionId), host.cancelledSessions)
        }
    }

    @Test fun `过期的停止对账不能提前解除同轮的等待`() = runTest {
        val staleRequested = CompletableDeferred<Unit>()
        val stalePage = CompletableDeferred<JsonValue>()
        var history: suspend () -> JsonValue = { page(5, "host-turn") }
        val host = Host { history() }
        withRepository(host) { repository ->
            repository.timeline(conversationId, PageRequest())
            val receipt = repository.cancelGeneration(conversationId, "host-turn", "stop-host-turn")
            assertEquals(CancelGenerationOutcome.REQUESTED, receipt.outcome)

            history = {
                staleRequested.complete(Unit)
                stalePage.await()
            }
            advanceTimeBy(30_000L)
            runCurrent()
            assertTrue(staleRequested.isCompleted)
            history = { page(7, "host-turn") }
            repository.timeline(conversationId, PageRequest())
            stalePage.complete(page(6, "host-turn"))
            runCurrent()

            assertEquals(GenerationState.OUTCOME_UNKNOWN, repository.generationSnapshot.value.state)
            repository.cancelGeneration(conversationId, "host-turn", "duplicate-stop")
            assertEquals(listOf(sessionId), host.cancelledSessions)
            host.emit(8, "turn/end", obj("turnId" to "host-turn", "reason" to obj("kind" to "aborted")))
            runCurrent()
            assertEquals(GenerationState.CANCELLED, repository.generationSnapshot.value.state)
        }
    }

    @Test fun `首屏前收到的待答问卷随确认轮次的历史取消关闭`() = runTest {
        val firstPage = CompletableDeferred<JsonValue>()
        var history: suspend () -> JsonValue = { firstPage.await() }
        val host = Host { history() }
        withRepository(host) { repository ->
            val reading = async { repository.timeline(conversationId, PageRequest()) }
            host.pageRequested.await()
            host.ask("first-question")
            runCurrent()
            val cards = repository.observeAgentQuestions(conversationId)
            val question = cards.first().single()
            assertTrue(question.canSubmit)
            assertNull(repository.generationSnapshot.value.generationId)

            firstPage.complete(page(5, "host-turn"))
            reading.await()
            assertEquals("host-turn", repository.generationSnapshot.value.generationId)
            assertTrue(cards.first().single().canSubmit)

            history = { page(6, null, turnEnd(6, "host-turn")) }
            repository.timeline(conversationId, PageRequest())
            assertEquals(GenerationState.CANCELLED, repository.generationSnapshot.value.state)
            val closed = cards.first().single()
            assertEquals(AgentQuestionState.CANCELLED, closed.state)
            assertFalse(closed.canSubmit)
            assertFalse(repository.submitQuestionAction(conversationId, question.id, AgentQuestionAction.Cancel))
        }
    }

    @Test fun `已结束的旧轮不阻止首屏采纳明确的新轮`() = runTest {
        var history = page(5, "old-turn")
        val host = Host { history }
        withRepository(host) { repository ->
            repository.timeline(conversationId, PageRequest())
            host.emit(6, "turn/end", obj("turnId" to "old-turn", "reason" to obj("kind" to "aborted")))
            runCurrent()
            assertEquals(GenerationState.CANCELLED, repository.generationSnapshot.value.state)

            history = page(7, "new-turn")
            repository.timeline(conversationId, PageRequest())
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
        }
    }

    @Test fun `重连先到的问卷不被旧轮历史终态关闭且随新轮结束`() = runTest {
        val firstNewPage = CompletableDeferred<JsonValue>()
        var history: suspend () -> JsonValue = { page(5, "old-turn") }
        val host = Host { history() }
        withRepository(host) { repository ->
            repository.timeline(conversationId, PageRequest())
            host.endFollow()
            runCurrent()
            history = { firstNewPage.await() }
            val reading = async { repository.timeline(conversationId, PageRequest()) }
            runCurrent()
            assertFalse(reading.isCompleted)
            assertEquals("old-turn", repository.generationSnapshot.value.generationId)
            host.ask("new-question")
            runCurrent()
            val cards = repository.observeAgentQuestions(conversationId)
            assertTrue(cards.first().single().canSubmit)

            firstNewPage.complete(page(6, "new-turn", turnEnd(6, "old-turn")))
            reading.await()
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertTrue(cards.first().single().canSubmit)

            history = { page(7, null, turnEnd(7, "new-turn")) }
            repository.timeline(conversationId, PageRequest())
            assertEquals(AgentQuestionState.CANCELLED, cards.first().single().state)
            assertFalse(cards.first().single().canSubmit)
        }
    }

    @Test fun `重连期间旧轮实时终态只关闭已知旧问卷`() = runTest {
        val firstNewPage = CompletableDeferred<JsonValue>()
        var history: suspend () -> JsonValue = { page(5, "old-turn") }
        val host = Host { history() }
        withRepository(host) { repository ->
            repository.timeline(conversationId, PageRequest())
            val cards = repository.observeAgentQuestions(conversationId)
            host.ask("old-question")
            runCurrent()
            assertTrue(cards.first().single().canSubmit)

            host.endFollow()
            runCurrent()
            history = { firstNewPage.await() }
            val reading = async { repository.timeline(conversationId, PageRequest()) }
            runCurrent()
            assertFalse(reading.isCompleted)
            host.ask("new-question")
            runCurrent()
            val newQuestion = cards.first().single { it.form.questions.single().id == "new-question" }
            assertTrue(newQuestion.canSubmit)

            host.emit(6, "turn/end", obj("turnId" to "old-turn", "reason" to obj("kind" to "aborted")))
            runCurrent()
            val afterOldEnd = cards.first().associateBy { it.form.questions.single().id }
            assertEquals(AgentQuestionState.CANCELLED, afterOldEnd["old-question"]?.state)
            assertTrue(requireNotNull(afterOldEnd["new-question"]).canSubmit)

            firstNewPage.complete(page(6, "new-turn"))
            reading.await()
            history = { page(7, "new-turn") }
            repository.timeline(conversationId, PageRequest())
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertTrue(cards.first().single { it.id == newQuestion.id }.canSubmit)
            history = { page(8, null, turnEnd(8, "new-turn")) }
            repository.timeline(conversationId, PageRequest())
            assertEquals(AgentQuestionState.CANCELLED, cards.first().single { it.id == newQuestion.id }.state)
        }
    }

    @Test fun `读取时尚无轮次的迟到首屏保留其间收到的实时身份`() = runTest {
        val reply = CompletableDeferred<JsonValue>()
        val host = Host { reply.await() }
        withRepository(host) { repository ->
            val reading = async { repository.timeline(conversationId, PageRequest()) }
            host.pageRequested.await()
            host.emit(6, "turn/start", obj("turnId" to "live-turn"))
            runCurrent()

            // 即使分页游标相同，读取前后的轮次已有变化。
            reply.complete(page(6, "older-turn"))
            reading.await()
            val running = repository.generationSnapshot.value
            assertEquals("live-turn", running.generationId)
            assertEquals(GenerationState.RUNNING, running.state)
            assertFalse(running.idleConfirmed)
        }
    }

    @Test fun `低于实时游标的首屏既不能提供活动身份也不能确认空闲`() = runTest {
        var reply = obj("cursor" to 6, "records" to emptyList<JsonValue>())
        val host = Host { reply }
        withRepository(host) { repository ->
            repository.timeline(conversationId, PageRequest())
            // 非轮次事件也推进实时游标，投影仍没有活动轮次。
            host.emit(8, "step/end", obj("turnId" to "prior-turn"))
            runCurrent()
            reply = page(7, "stale-turn")
            repository.timeline(conversationId, PageRequest())
            assertNull(repository.generationSnapshot.value.generationId)

            reply = page(7, null)
            repository.timeline(conversationId, PageRequest())
            assertFalse(repository.generationSnapshot.value.idleConfirmed)

            reply = page(8, null)
            repository.timeline(conversationId, PageRequest())
            assertTrue(repository.generationSnapshot.value.idleConfirmed)
        }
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

    private class Host(private val history: suspend () -> JsonValue) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "channel", 2L)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val pageRequested = CompletableDeferred<Unit>()
        val cancelledSessions = mutableListOf<String>()
        private lateinit var followId: String
        private lateinit var eventsId: String

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> obj("ok" to true).also {
                when (params.text("endpoint")) {
                    "session/follow" -> followId = params.requiredText("streamId")
                    "\$events" -> eventsId = params.requiredText("streamId")
                }
            }
            "harness.remote.stream.close" -> obj("ok" to true)
            "harness.remote.call" -> obj("ok" to true, "value" to call(params))
            else -> error("未预期的 Harness 请求 $method")
        }

        private suspend fun call(params: JsonValue): JsonValue {
            val request = checkNotNull(params.at("payload")?.at("args")?.at("request"))
            return when (val endpoint = params.text("endpoint")) {
                "session/page" -> {
                    assertEquals(sessionId, request.at("address")?.text("sessionId"))
                    pageRequested.complete(Unit)
                    history()
                }
                "session/cancel" -> obj("accepted" to true).also { cancelledSessions += request.requiredText("sessionId") }
                else -> error("未预期的 Harness 入口 $endpoint")
            }
        }

        suspend fun emit(seq: Long, type: String, data: JsonValue) {
            val frame = obj("type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to (1000 + seq), "data" to data))
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to followId, "hasValue" to true, "value" to frame)))
        }

        suspend fun endFollow() {
            events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to followId, "reason" to "completed")))
        }

        suspend fun ask(id: String) {
            emitQuestionEvent(obj("type" to "ready", "clientId" to "fixture-client"))
            emitQuestionEvent(obj("type" to "waterfall", "event" to "user-questions/request", "agentId" to sessionId,
                "eventId" to id, "request" to obj("questions" to listOf(obj("id" to id, "question" to "请选择一项")))))
        }

        private suspend fun emitQuestionEvent(frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to eventsId, "hasValue" to true, "value" to frame)))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val sessionId = "harness-reconnect-generation"
        val conversationId = RemoteLocalIds.encode(sessionId)
        fun page(cursor: Long, activeTurnId: String?, vararg records: JsonValue) = obj(
            "cursor" to cursor, "activeTurnId" to activeTurnId, "records" to records.toList(),
        )

        fun turnEnd(seq: Long, turnId: String) = obj("type" to "event", "event" to obj(
            "seq" to seq, "type" to "turn/end", "time" to (1000 + seq),
            "data" to obj("turnId" to turnId, "reason" to obj("kind" to "aborted")),
        ))
    }
}
