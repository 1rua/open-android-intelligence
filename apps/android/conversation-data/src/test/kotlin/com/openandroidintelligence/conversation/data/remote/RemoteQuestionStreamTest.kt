package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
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
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteQuestionStreamTest {
    private val local = RemoteLocalIds.encode("thread")

    @Test fun `首帧明确绑定轮次的 ACP 问答只能由同轮结束帧关闭`() = checkAcpTurn(withText = false)

    @Test fun `ACP 正文先到后提问仍只按显式绑定的轮次关闭`() = checkAcpTurn(withText = true)

    private fun checkAcpTurn(withText: Boolean) = runTest {
        val host = Host()
        val repo = repository(AcpSessionCarrier(host, "antigravity"))
        try {
            repo.timeline(local, PageRequest())
            if (withText) {
                host.frame("agent.acp", "session/update", obj("sessionId" to "thread", "update" to obj(
                    "sessionUpdate" to "agent_message_chunk", "turnId" to "turn_a",
                    "content" to obj("type" to "text", "text" to "first"))))
                runCurrent()
            }
            host.ask("agent.acp", turn = "turn_a")
            runCurrent()
            val cards = repo.observeAgentQuestions(local)
            assertEquals(AgentQuestionState.PENDING, cards.first().single().state)
            for (turn in listOf("turn_b", "turn_a")) {
                host.frame("agent.acp", "session/update", obj("sessionId" to "thread", "update" to obj(
                    "sessionUpdate" to "prompt_completed", "turnId" to turn, "stopReason" to "end_turn")))
                runCurrent()
                val expected = if (turn == "turn_a") AgentQuestionState.CLOSED else AgentQuestionState.PENDING
                assertEquals(turn, expected, cards.first().single().state)
            }
        } finally {
            repo.close()
        }
    }

    @Test fun `同连接的两个 Antigravity 工作区互不阻塞`() = runTest {
        val host = Host()
        val carrier = AcpSessionCarrier(host, "antigravity")
        val first = repository(carrier)
        val second = repository(carrier, workspace = "other")
        try {
            first.timeline(local, PageRequest())
            val opening = async { second.timeline(RemoteLocalIds.encode("thread-b"), PageRequest()) }
            runCurrent()
            assertTrue(opening.isCompleted)
            opening.await()
            assertEquals(1, host.calls.count { it == "attention.follow" })
        } finally {
            first.close()
            second.close()
        }
        assertEquals(1, host.calls.count { it == "attention.unfollow" })
    }

    @Test fun `移除通知的事件队列发生缺口时只结束辅助订阅`() = runTest {
        val host = Host()
        val closed = kotlinx.coroutines.CompletableDeferred<Unit>()
        val channel = object : RemoteRpcChannel by host {
            override val events = flow<RemoteRpcEvent> {
                closed.await()
                throw RemoteRpcException("EVENT_DELIVERY_FAILED")
            }
        }
        val repo = repository(AcpSessionCarrier(channel, "antigravity"))
        try {
            runCurrent()
            closed.complete(Unit)
            runCurrent()
            assertEquals(1, host.calls.count { it == "attention.unfollow" })
        } finally {
            repo.close()
        }
    }

    @Test fun `同连接多个 ACP 后端共用移除订阅且按后端隔离同名句柄`() = runTest {
        val host = Host()
        val cursor = repository(AcpSessionCarrier(host, "cursor"))
        val other = repository(AcpSessionCarrier(host, "antigravity"))
        try {
            cursor.timeline(local, PageRequest())
            host.ask("agent.acp")
            val opening = async { other.timeline(local, PageRequest()) }
            runCurrent()
            assertTrue(opening.isCompleted)
            opening.await()
            host.ask("agent.acp")
            runCurrent()
            assertEquals(1, host.calls.count { it == "attention.follow" })
            host.remove("cursor", 2)
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, cursor.observeAgentQuestions(local).first().single().state)
            assertEquals(AgentQuestionState.PENDING, other.observeAgentQuestions(local).first().single().state)
            cursor.close()
            assertTrue("attention.unfollow" !in host.calls)
            host.remove("antigravity", 3)
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, other.observeAgentQuestions(local).first().single().state)
        } finally {
            cursor.close()
            other.close()
        }
        assertEquals(1, host.calls.count { it == "attention.unfollow" })
    }

    @Test fun `ACP 与 Codex 仅在尚有待答题时提示断流重试，Cursor 保留原有重试入口`() = runTest {
        for (backend in listOf("antigravity", "codex", "cursor")) {
            checkClose(backend, pending = false)
            checkClose(backend, pending = true)
        }
    }

    private suspend fun TestScope.checkClose(backend: String, pending: Boolean) {
        val host = Host()
        val prefix = if (backend == "codex") "codex.app" else "agent.acp"
        val repo = repository(if (backend == "codex") CodexSessionCarrier(host) else AcpSessionCarrier(host, backend))
        try {
            repo.timeline(local, PageRequest())
            if (pending) host.ask(prefix)
            host.end(prefix)
            runCurrent()
            val failure = repo.streamFailureDetail.first()
            if (pending || backend == "cursor") {
                assertEquals(backend, "REMOTE_STREAM_CLOSED", failure?.failure?.code)
                assertTrue(failure?.canRetry == true)
            } else {
                assertNull(backend, failure)
            }
            if (pending) assertEquals(AgentQuestionState.CLOSED, repo.observeAgentQuestions(local).first().single().state)
        } finally {
            repo.close()
        }
    }

    @Test fun `首帧为 Codex 邀请时只在对应轮次结束后关闭提交入口`() = runTest {
        val host = Host()
        val repo = repository(CodexSessionCarrier(host))
        try {
            repo.timeline(local, PageRequest())
            host.ask("codex.app", turn = "turn_a")
            runCurrent()
            suspend fun complete(turn: String) {
                host.frame("codex.app", "turn/completed", obj("threadId" to "thread",
                    "turn" to obj("id" to turn, "status" to "completed")))
                runCurrent()
            }
            complete("turn_b")
            val pending = repo.observeAgentQuestions(local).first().single()
            assertTrue(pending.canSubmit)
            complete("turn_a")
            val closed = repo.observeAgentQuestions(local).first().single()
            assertEquals(AgentQuestionState.CLOSED, closed.state)
            assertTrue(!closed.canSubmit && !closed.canCancel)
            assertTrue(!repo.submitQuestionAction(local, pending.id, AgentQuestionAction.Cancel))
            assertTrue(host.responses.isEmpty())
        } finally {
            repo.close()
        }
    }

    @Test fun `Codex 切换到新轮后仍能按迟到的上一轮终态关闭原邀请`() = runTest {
        val host = Host()
        val repo = repository(CodexSessionCarrier(host))
        try {
            repo.timeline(local, PageRequest())
            host.ask("codex.app", turn = "previous")
            host.frame("codex.app", "turn/started", obj("threadId" to "thread", "turn" to obj("id" to "next")))
            runCurrent()
            assertTrue(repo.observeAgentQuestions(local).first().single().canSubmit)
            host.frame("codex.app", "turn/completed", obj("threadId" to "thread",
                "turn" to obj("id" to "previous", "status" to "completed")))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repo.observeAgentQuestions(local).first().single().state)
            assertEquals("next", repo.generationSnapshot.value.generationId)
        } finally {
            repo.close()
        }
    }

    @Test fun `敏感答案只随回执请求发送且不进入已答卡片或调试文本`() = runTest {
        val host = Host()
        val repo = repository(CodexSessionCarrier(host))
        try {
            repo.timeline(local, PageRequest())
            host.frame("codex.app", "item/tool/requestUserInput", obj("threadId" to "thread", "requestHandle" to "secret",
                "questions" to listOf(obj("id" to "key", "question" to "Key?", "isSecret" to true),
                    obj("id" to "name", "question" to "Name?"))))
            runCurrent()
            val cards = repo.observeAgentQuestions(local)
            val name = AgentQuestionAnswer("name", customText = "guest")
            val action = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("key", customText = "private-value"), name))
            assertTrue(repo.submitQuestionAction(local, cards.first().single().id, action))
            val result = cards.first().single()
            assertEquals(AgentQuestionState.ANSWERED, result.state)
            assertTrue(host.responses.single().second.toString().contains("private-value"))
            assertEquals(listOf(name), result.answers)
            assertTrue("private-value" !in result.toString())
        } finally {
            repo.close()
        }
    }

    @Test fun `Codex 仅向当前线程交付问答并按题号回传，普通审批独立显示`() = runTest {
        val host = Host()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repo = repository(CodexSessionCarrier(host), events)
        try {
            repo.timeline(local, PageRequest())
            host.ask("codex.app", "other")
            host.ask("codex.app")
            host.frame("codex.app", "item/commandExecution/requestApproval",
                obj("threadId" to "thread", "requestHandle" to "approval", "command" to "pwd"))
            runCurrent()
            val card = repo.observeAgentQuestions(local).first().single()
            assertEquals("pwd", events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single().request.command)
            val reply = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("path", customText = "sample")))
            assertTrue(repo.submitQuestionAction(local, card.id, reply))
            assertEquals(AgentQuestionState.ANSWERED, repo.observeAgentQuestions(local).first().single().state)
            assertEquals("codex.app.respond" to obj("requestHandle" to "q-thread", "decision" to "accept",
                "result" to obj("answers" to obj("path" to obj("answers" to listOf("sample"))))), host.responses.single())
            host.end("codex.app")
            runCurrent()
            assertNull(repo.streamFailureDetail.first())
        } finally {
            repo.close()
        }
    }

    private fun TestScope.repository(
        carrier: RemoteSessionCarrier, events: MutableList<VerifiedConversationEvent> = mutableListOf(), workspace: String = "workspace",
    ): RemoteConversationRepository {
        val scope = carrier.channel.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId(carrier.backend), workspace)
        return RemoteConversationRepository(carrier, RemoteWorkspace(AgentEndpoint(key, workspace), "/$workspace"),
            backgroundScope, { local }, onEvent = { _, event -> events.add(event) })
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "link", 1)
        override val capabilities = setOf("codex.appserver.v1", "agent.acp.v1", "agent.acp.antigravity.v1",
            "agent.acp.cursor.v1", "attention.inbox.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val responses = mutableListOf<Pair<String, JsonValue>>()
        val calls = mutableListOf<String>()
        private lateinit var stream: String

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls.add(method)
            return when (method) {
                "attention.follow" -> obj("revision" to 1)
                "codex.app.stream.open", "agent.acp.stream.open" -> obj().also { stream = params.requiredText("streamId") }
                "codex.app.transfer.commit" -> obj("kind" to "inline",
                    "response" to obj("records" to emptyList<JsonValue>(), "cursor" to 0))
                "agent.acp.transfer.commit" -> obj("kind" to "inline", "response" to obj("events" to emptyList<JsonValue>()))
                "codex.app.respond", "agent.acp.respond" -> obj("resolved" to true).also { responses += method to params }
                else -> obj()
            }
        }

        suspend fun ask(prefix: String, id: String = "thread", turn: String? = null) {
            val codex = prefix == "codex.app"
            frame(prefix, if (codex) "item/tool/requestUserInput" else "ask_question",
                obj((if (codex) "threadId" else "sessionId") to id, "requestHandle" to "q-$id",
                    *listOfNotNull(turn?.let { "turnId" to it }).toTypedArray(),
                    "questions" to listOf(obj("id" to "path", "header" to "Path", "question" to "Which path?",
                        "isOther" to false, "options" to null))))
        }

        suspend fun frame(prefix: String, method: String, params: JsonValue) {
            val frame = obj("method" to method, "params" to params)
            events.emit(RemoteRpcEvent("$prefix.frame", obj("streamId" to stream, "frame" to frame)))
        }

        suspend fun end(prefix: String) {
            events.emit(RemoteRpcEvent("$prefix.stream.closed", obj("streamId" to stream, "reason" to "completed")))
        }

        suspend fun remove(backend: String, revision: Int) {
            events.emit(RemoteRpcEvent("attention.follow.event", obj("type" to "remove",
                "itemId" to "acp:$backend:approval:q-thread", "revision" to revision)))
        }

        override suspend fun close() = Unit
    }
}
