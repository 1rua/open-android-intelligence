package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexHistoryRequestSettlementTest {
    @Test fun `匹配的历史终态只向已受理的本机请求补发一次完成回执`() = runTest {
        var history = activePage()
        val host = Host(CodexHistoryChannel { history })
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        val request = ClientMessageId("local-request")
        try {
            repository.submitMessage(local, OutgoingMessage(request, "继续"))
            runCurrent()
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)

            history = completedPage()
            repository.timeline(local, PageRequest())
            assertEquals(GenerationState.COMPLETED, repository.generationSnapshot.value.state)
            assertCompletedOnce(statuses, request)

            repository.timeline(local, PageRequest())
            host.emitCompleted()
            runCurrent()
            assertCompletedOnce(statuses, request)
        } finally {
            repository.close()
        }
    }

    @Test fun `运行中的旧轮只由通过数字尾部校验的原生新轮替换`() = runTest {
        var history = activePage()
        val host = Host(CodexHistoryChannel { history })
        val repository = repository(host, mutableListOf())
        try {
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            history = activePage("new-turn")
            repository.timeline(local, PageRequest())
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)

            history = nextActivePage()
            repository.timeline(local, PageRequest())
            assertEquals("new-turn", repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.RUNNING, repository.generationSnapshot.value.state)
        } finally {
            repository.close()
        }
    }

    @Test fun `已校验的新轮与同数字结束记录都不接管等待受理的本机请求`() = runTest {
        val accepted = CompletableDeferred<JsonValue>()
        var history = completedPage()
        val host = Host(CodexHistoryChannel { history }) { accepted.await() }
        val statuses = mutableListOf<VerifiedConversationEvent.MessageStatus>()
        val repository = repository(host, statuses)
        try {
            val request = repository.submitMessage(local, OutgoingMessage(ClientMessageId("1"), "继续"))
            host.promptRequested.await()
            repository.timeline(local, PageRequest())
            assertEquals(GenerationState.QUEUED, repository.generationSnapshot.value.state)

            history = nextActivePage()
            repository.timeline(local, PageRequest())
            assertEquals(request.generationId, repository.generationSnapshot.value.generationId)
            assertEquals(GenerationState.QUEUED, repository.generationSnapshot.value.state)
            assertEquals(emptyList<AgentMessageStatus>(), statuses.map { it.status })

            accepted.complete(promptReceipt())
            runCurrent()
            assertEquals(nativeTurn, repository.generationSnapshot.value.generationId)
            assertEquals(listOf(AgentMessageStatus.DELIVERED), statuses.map { it.status })
        } finally {
            repository.close()
        }
    }

    private fun assertCompletedOnce(statuses: List<VerifiedConversationEvent.MessageStatus>, request: ClientMessageId) {
        val completed = statuses.filter { it.status == AgentMessageStatus.COMPLETED }
        assertEquals(listOf(request), completed.map { it.clientMessageId })
        assertEquals(nativeTurn, completed.single().generationId)
    }

    private fun TestScope.repository(host: Host, statuses: MutableList<VerifiedConversationEvent.MessageStatus>): RemoteConversationRepository {
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(host.scope.origin), "account", "host", BackendId("codex"), "workspace")
        val workspace = RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture", setOf(CODEX_HISTORY_TEST_THREAD))
        return RemoteConversationRepository(CodexSessionCarrier(host), workspace, backgroundScope, { local }, onEvent = { _, event ->
            if (event is VerifiedConversationEvent.MessageStatus) statuses += event
        })
    }

    private class Host(
        private val history: CodexHistoryChannel, private val prompt: suspend () -> JsonValue = { promptReceipt() },
    ) : RemoteRpcChannel by history {
        val promptRequested = CompletableDeferred<Unit>()
        private lateinit var streamId: String

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "codex.app.stream.open") streamId = params.requiredText("streamId")
            if (method != "codex.app.call") return history.invoke(method, params, requestId, timeoutMs)
            assertEquals(CODEX_HISTORY_TEST_THREAD, params.at("params")?.text("threadId"))
            return when (val entry = params.text("method")) {
                "thread/resume" -> obj()
                "turn/start" -> { promptRequested.complete(Unit); prompt() }
                else -> error("未预期的 Codex 入口 $entry")
            }
        }

        suspend fun emitCompleted() {
            val frame = obj("method" to "turn/completed", "params" to obj("threadId" to CODEX_HISTORY_TEST_THREAD,
                "turn" to obj("id" to nativeTurn, "status" to "completed")))
            history.events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streamId, "frame" to frame)))
        }
    }

    private companion object {
        const val nativeTurn = "native-turn"
        val local = RemoteLocalIds.encode(CODEX_HISTORY_TEST_THREAD)

        fun promptReceipt() = obj("turn" to obj("id" to nativeTurn))

        fun activePage(activeId: String = nativeTurn) = obj("cursor" to 1, "nextTurn" to 1, "activeTurnId" to activeId, "records" to listOf(
            numberedEvent(0, "turn/start"), numberedEvent(1, "step/start", "step" to 1),
        ))

        fun completedPage() = obj("cursor" to 3, "nextTurn" to 1, "records" to listOf(
            numberedEvent(0, "turn/start"), numberedEvent(1, "step/start", "step" to 1),
            numberedEvent(2, "step/end", "step" to 1), numberedEvent(3, "turn/end", "reason" to obj("kind" to "completed")),
        ))

        fun nextActivePage() = obj("cursor" to 5, "nextTurn" to 2, "activeTurnId" to "new-turn", "records" to listOf(
            numberedEvent(4, "turn/start", turn = 2), numberedEvent(5, "step/start", "step" to 1, turn = 2),
        ))

        fun numberedEvent(seq: Int, type: String, vararg details: Pair<String, Any?>, turn: Int = 1) = obj("type" to "event", "event" to obj(
            "seq" to seq, "type" to type, "time" to (1000 + seq), "data" to obj("turn" to turn, *details),
        ))
    }
}
