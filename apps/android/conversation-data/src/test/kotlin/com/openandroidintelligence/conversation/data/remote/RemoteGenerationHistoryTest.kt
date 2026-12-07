package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteGenerationHistoryTest {
    @Test fun `真实仓储等待宿主历史以及宿主仍在运行时都不确认空闲`() = runTest {
        val firstReply = CompletableDeferred<JsonValue>()
        val requested = CompletableDeferred<Unit>()
        val channel = CodexHistoryChannel { requested.complete(Unit); firstReply.await() }
        withCodexRepository(channel) { repository ->
            repository.openSurface { local }.use { surface ->
                repository.activeConversationChanged()
                assertEquals(local, surface.generationSnapshot.value.conversationId)
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                val reading = async { repository.timeline(local, PageRequest()) }
                runCurrent()
                assertTrue(requested.isCompleted)
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                firstReply.complete(history("running-turn"))
                reading.await()
                assertFalse(surface.generationSnapshot.value.idleConfirmed)

                channel.emitTurnStarted("running-turn")
                runCurrent()
                val running = surface.generationSnapshot.value
                assertEquals("running-turn", running.generationId)
                assertEquals(GenerationState.RUNNING, running.state)
                assertFalse(running.idleConfirmed)
            }
        }
    }

    @Test fun `Codex 数字结束记录无法关联原生轮次时首屏空闲仍撤销停止目标`() = runTest {
        var page = history("native-turn")
        val events = mutableListOf<VerifiedConversationEvent>()
        val channel = CodexHistoryChannel { page }
        withCodexRepository(channel, onEvent = { events += it }) { repository ->
            repository.timeline(local, PageRequest())
            channel.emitTurnStarted("native-turn")
            runCurrent()
            assertEquals("native-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)

            // 固定 Host 的空闲页省略 activeTurnId，历史结束只带数字轮次。
            page = endedNumberedHistory()
            repository.timeline(local, PageRequest())

            val idle = repository.generationSnapshot.value
            assertNull(idle.generationId)
            assertEquals(GenerationState.IDLE, idle.state)
            assertTrue(idle.idleConfirmed)
            assertTrue(events.none { it is VerifiedConversationEvent.MessageStatus || it is VerifiedConversationEvent.GenerationCancelled })
            val refused = assertFailsWith<RemoteSessionException> {
                repository.cancelGeneration(local, "native-turn", "stale-stop")
            }
            assertEquals("STALE_GENERATION", refused.code)
        }
    }

    @Test fun `Codex 已建立数字和原生轮次映射时仍恢复匹配的历史终态`() = runTest {
        var page = obj("cursor" to 1, "nextTurn" to 1, "hasMore" to false, "activeTurnId" to "native-turn",
            "records" to listOf(numberedEvent(0, "turn/start"), numberedEvent(1, "step/start")))
        val channel = CodexHistoryChannel { page }
        withCodexRepository(channel) { repository ->
            repository.timeline(local, PageRequest())
            assertEquals("native-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)

            page = endedNumberedHistory()
            repository.timeline(local, PageRequest())
            val terminal = repository.generationSnapshot.value
            assertEquals("native-turn", terminal.generationId)
            assertEquals(GenerationState.CANCELLED, terminal.state)
            assertFalse(terminal.idleConfirmed)
        }
    }

    @Test fun `Codex 空闲历史保留本机请求的原生身份等待`() = runTest {
        val prompt = CompletableDeferred<JsonValue>()
        val requested = CompletableDeferred<Unit>()
        val interrupts = mutableListOf<String>()
        val history = CodexHistoryChannel { history(null) }
        val channel = object : RemoteRpcChannel by history {
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
                when (params.text("method").takeIf { method == "codex.app.call" }) {
                    "thread/resume" -> obj()
                    "turn/start" -> { requested.complete(Unit); prompt.await() }
                    "turn/interrupt" -> obj().also { interrupts += checkNotNull(params.at("params")).requiredText("turnId") }
                    else -> history.invoke(method, params, requestId, timeoutMs)
                }
        }
        val repository = codexRepository(channel)
        try {
            val localRequest = checkNotNull(repository.submitMessage(local, OutgoingMessage(ClientMessageId("local-request"), "继续")).generationId)
            requested.await()
            val stopping = async { repository.cancelGeneration(local, localRequest, "stop-local-request") }
            runCurrent()
            repository.timeline(local, PageRequest())

            val queued = repository.generationSnapshot.value
            assertEquals(localRequest, queued.generationId)
            assertEquals(GenerationState.QUEUED, queued.state)
            assertFalse(queued.idleConfirmed)
            assertFalse(stopping.isCompleted)
            assertTrue(interrupts.isEmpty())

            prompt.complete(obj("turn" to obj("id" to "actual-turn")))
            assertEquals(CancelGenerationOutcome.REQUESTED, stopping.await().outcome)
            assertEquals("actual-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.CANCEL_REQUESTED, repository.generationSnapshot.value.state)
            assertEquals(listOf("actual-turn"), interrupts)
        } finally {
            repository.close()
        }
    }

    @Test fun `历史读取期间收到的实时轮次优先于较旧的空闲结果`() = runTest {
        val stale = CompletableDeferred<JsonValue>()
        val channel = CodexHistoryChannel { stale.await() }
        withCodexRepository(channel) { repository ->
            val reading = async { repository.timeline(local, PageRequest()) }
            runCurrent()
            channel.emitTurnStarted("new-turn")
            runCurrent()
            stale.complete(history(null))
            reading.await()
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
        }
    }

    @Test fun `真实仓储在有效的首屏宿主历史返回后才确认空闲`() = runTest {
        withCodexRepository({ history(null) }) { repository ->
            repository.activeConversationChanged()
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
            repository.timeline(local, PageRequest())
            val idle = repository.generationSnapshot.value
            assertEquals(local, idle.conversationId)
            assertEquals(GenerationState.IDLE, idle.state)
            assertTrue(idle.idleConfirmed)
        }
    }

    @Test fun `较旧的空闲历史迟到时不能覆盖新读到的活跃轮次`() = runTest {
        val firstReply = CompletableDeferred<JsonValue>()
        var reads = 0
        val channel = CodexHistoryChannel { if (++reads == 1) firstReply.await() else history("running-turn") }
        withCodexRepository(channel) { repository ->
            val reading = async { repository.timeline(local, PageRequest()) }
            runCurrent()
            assertEquals(1, reads)
            repository.timeline(local, PageRequest())
            assertEquals(2, reads)
            firstReply.complete(history(null))
            reading.await()
            assertFalse(repository.generationSnapshot.value.idleConfirmed)
        }
    }

    private fun TestScope.codexRepository(channel: RemoteRpcChannel): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId("codex"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(CODEX_HISTORY_TEST_THREAD))
        return RemoteConversationRepository(CodexSessionCarrier(channel), workspace, backgroundScope, { local })
    }

    private fun endedNumberedHistory() = obj(
        "cursor" to 3, "nextTurn" to 1, "hasMore" to false, "records" to listOf(
            numberedEvent(0, "turn/start"), numberedEvent(1, "step/start"),
            numberedEvent(2, "step/end"), numberedEvent(3, "turn/end", obj("kind" to "aborted")),
        ),
    )

    private fun numberedEvent(seq: Int, type: String, reason: JsonValue? = null) = obj(
        "type" to "event", "event" to obj("seq" to seq, "type" to type, "time" to (1000 + seq),
            "data" to obj("turn" to 1, "reason" to reason)),
    )

    private fun history(activeTurnId: String?) = obj(
        "cursor" to 1, "hasMore" to false, "records" to emptyList<Any>(), "activeTurnId" to activeTurnId,
    )

    private companion object {
        val local = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)
    }
}
