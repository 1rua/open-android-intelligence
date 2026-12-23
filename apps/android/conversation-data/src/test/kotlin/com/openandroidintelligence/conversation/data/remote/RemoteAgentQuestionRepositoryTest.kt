package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.OutgoingMessage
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteAgentQuestionRepositoryTest {
    private class Channel(private val generation: Long = 1) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "账号", "host", "client", "conn-$generation", generation)
        override val capabilities = setOf("harness.remote.v3", "agent.acp.v1", "agent.acp.cursor.v1", "attention.inbox.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var promptReceipt: CompletableDeferred<JsonValue>? = null

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return respond(params.text("endpoint") ?: params.text("method") ?: method)
        }

        private suspend fun respond(endpoint: String): JsonValue =
            when (endpoint) {
                "session/page" -> obj("ok" to true, "value" to obj("cursor" to 0, "records" to emptyList<JsonValue>()))
                "agent.acp.transfer.commit" -> obj("kind" to "inline", "response" to obj(
                    "events" to emptyList<JsonValue>(),
                ))
                "attention.follow" -> obj("revision" to 1, "items" to emptyList<JsonValue>())
                "userQuestions/answer" -> obj("ok" to true, "value" to true)
                "agent.acp.respond" -> obj("resolved" to true)
                "session/prompt" -> promptReceipt?.await() ?: obj("ok" to true)
                else -> obj("ok" to true)
            }

        suspend fun frame(value: JsonValue, prefix: String = "harness.remote", endpoint: String? = "session/follow") {
            val stream = streamId(prefix, endpoint)
            val data = if (prefix == "harness.remote") obj("streamId" to stream, "hasValue" to true, "value" to value)
                else obj("streamId" to stream, "frame" to value)
            events.emit(RemoteRpcEvent("$prefix.frame", data))
        }

        fun streamId(prefix: String, endpoint: String? = null) = calls.last { (method, params) ->
            method == "$prefix.stream.open" && params.text("endpoint") == endpoint
        }.second.requiredText("streamId")

        override suspend fun close() = Unit
    }

    private val sessionId = "session-1"
    private val threadId = RemoteLocalIds.encode(sessionId)
    private val question = obj("id" to "food", "question" to "今天吃什么？", "options" to listOf(obj("label" to "面条", "description" to "热汤")))
    private val answers = listOf(AgentQuestionAnswer("food", listOf("面条")))
    private val answer = AgentQuestionAction.Answer(answers)

    private fun TestScope.repository(
        carrier: RemoteSessionCarrier,
        active: () -> String? = { threadId },
        workspace: String = "workspace",
        onEvent: suspend (EndpointKey, VerifiedConversationEvent) -> Unit = { _, _ -> },
    ): RemoteConversationRepository {
        val scope = carrier.channel.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId(carrier.backend), workspace)
        return RemoteConversationRepository(carrier, RemoteWorkspace(AgentEndpoint(key, "工作区"), "/workspace"), backgroundScope, active,
            onEvent = onEvent)
    }

    private fun RemoteConversationRepository.cards() = observeAgentQuestions(threadId) as StateFlow<List<AgentQuestionCard>>

    private fun harnessSnapshot(seq: Long, active: List<JsonValue>, settled: List<JsonValue> = emptyList()) =
        obj("type" to "snapshot", "cursor" to seq, "records" to emptyList<JsonValue>(), "projections" to obj("asOfSeq" to seq,
            "values" to obj("userQuestions" to obj("active" to active, "settled" to settled))))

    private fun continuedQuestion(callId: String) = obj("callId" to callId, "state" to "continued", "questions" to listOf(question))

    private fun settledQuestion(callId: String) = obj("callId" to callId,
        "answers" to listOf(obj("id" to "food", "selected" to listOf("面条"))))

    private suspend fun Channel.closeHarnessStream(endpoint: String) {
        events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj(
            "streamId" to streamId("harness.remote", endpoint), "reason" to "cancelled",
        )))
    }

    @Test fun `DSH 重连按快照恢复迟答且新连接无法使用旧卡片`() = runTest {
        val pending = obj("callId" to "工具调用", "state" to "continued", "questions" to listOf(question))
        val original = Channel()
        val oldRepository = repository(HarnessSessionCarrier(original))
        oldRepository.timeline(threadId, PageRequest())
        original.frame(harnessSnapshot(9, listOf(pending)))
        runCurrent()
        val oldCard = oldRepository.cards().value.single()
        oldRepository.close()
        val next = Channel(generation = 2)
        val repository = repository(HarnessSessionCarrier(next))
        try {
            val cards = repository.cards()
            repository.timeline(threadId, PageRequest())
            next.frame(harnessSnapshot(10, listOf(pending)))
            runCurrent()
            val restored = cards.value.single()
            assertNotEquals(oldCard.id, restored.id)
            assertTrue(restored.nextTurn)
            assertFalse(repository.submitQuestionAction(threadId, oldCard.id, answer))
            assertTrue(repository.submitQuestionAction(threadId, restored.id, answer))
            assertEquals(AgentQuestionState.QUEUED, cards.value.single().state)
            val result = next.calls.single { it.second.text("endpoint") == "userQuestions/answer" }.second
            assertEquals(sessionId, result.at("payload")?.at("args")?.text("agentId"))
            assertEquals("工具调用", result.at("payload")?.at("args")?.text("callId"))

            next.frame(obj("type" to "projection", "sessionId" to sessionId, "key" to "userQuestions", "seq" to 11,
                "value" to obj("active" to emptyList<JsonValue>(), "settled" to listOf(obj("callId" to "工具调用",
                    "answers" to listOf(obj("id" to "food", "selected" to listOf("面条"))))))), endpoint = "session/control")
            runCurrent()
            assertEquals(AgentQuestionState.ANSWERED, cards.value.single().state)
            assertEquals(answers, cards.value.single().answers)
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 通过原问答 RPC 回填且移除事件停止其他待答操作`() = runTest {
        val channel = Channel()
        val repository = repository(AcpSessionCarrier(channel, "cursor"))
        fun asked(handle: String, session: String = sessionId) = obj("method" to "cursor/ask_question",
            "params" to obj("sessionId" to session, "requestHandle" to handle, "questions" to listOf(question)))
        try {
            repository.timeline(threadId, PageRequest())
            channel.frame(asked("其他会话的题", "session-2"), "agent.acp", null)
            channel.frame(asked("回答的题"), "agent.acp", null)
            channel.frame(asked("另一端处理的题"), "agent.acp", null)
            runCurrent()
            val (first, other) = repository.cards().value
            assertTrue(repository.submitQuestionAction(threadId, first.id, answer))
            assertEquals("allow-once", channel.calls.single { it.first == "agent.acp.respond" }.second.text("decision"))
            assertEquals(AgentQuestionState.ANSWERED, repository.cards().value[0].state)
            channel.events.emit(RemoteRpcEvent("attention.follow.event", obj("type" to "remove", "revision" to 2,
                "itemId" to "acp:cursor:approval:另一端处理的题")))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value[1].state)
            assertFalse(repository.submitQuestionAction(threadId, other.id, AgentQuestionAction.Cancel))
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 接管后的本地流式轮次可接收 Host 的同轮取消`() = runTest {
        val channel = Channel()
        val repository = repository(AcpSessionCarrier(channel, "cursor"))
        try {
            repository.timeline(threadId, PageRequest())
            channel.cursorUpdate("prompt_completed", "turnId" to "older-turn", "stopReason" to "end_turn")
            runCurrent()
            channel.cursorUpdate("agent_message_chunk", "content" to obj("type" to "text", "text" to "已接管的回复"))
            runCurrent()
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            channel.frame(obj("method" to "cursor/ask_question", "params" to obj(
                "sessionId" to sessionId, "requestHandle" to "取消的题", "questions" to listOf(question),
            )), "agent.acp", null)
            runCurrent()
            channel.events.emit(RemoteRpcEvent("attention.follow.event", obj("type" to "remove", "revision" to 2,
                "itemId" to "acp:cursor:approval:取消的题")))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value.single().state)

            channel.cursorUpdate("prompt_completed", "turnId" to "older-turn", "stopReason" to "end_turn")
            runCurrent()
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value.single().state)

            channel.cursorUpdate("prompt_completed", "turnId" to "host-turn", "stopReason" to "cancelled")
            runCurrent()
            assertEquals(AgentQuestionState.CANCELLED, repository.cards().value.single().state)
            assertEquals(GenerationState.CANCELLED, repository.generationState.value)
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 重放已确认的取消帧不会关闭尚未绑定的新题`() = runTest {
        val channel = Channel()
        val repository = repository(AcpSessionCarrier(channel, "cursor"))
        try {
            repository.timeline(threadId, PageRequest())
            repeat(2) { index ->
                if (index == 1) {
                    channel.frame(obj("method" to "cursor/ask_question", "params" to obj(
                        "sessionId" to sessionId, "requestHandle" to "新的待答题", "questions" to listOf(question),
                    )), "agent.acp", null)
                    runCurrent()
                    assertEquals(AgentQuestionState.PENDING, repository.cards().value.single().state)
                }
                channel.cursorUpdate("prompt_completed", "turnId" to "already-cancelled", "stopReason" to "cancelled")
                runCurrent()
            }
            assertEquals(AgentQuestionState.PENDING, repository.cards().value.single().state)
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 本机问卷使用已受理轮次处理随后到达的取消`() = runTest {
        verifyCursorCancelledSubmission(terminalBeforeReceipt = false)
    }

    @Test fun `Cursor 本机问卷的取消早于受理回执也可在关联后结算`() = runTest {
        verifyCursorCancelledSubmission(terminalBeforeReceipt = true)
    }

    private suspend fun TestScope.verifyCursorCancelledSubmission(terminalBeforeReceipt: Boolean) {
        val receipt = CompletableDeferred<JsonValue>()
        val channel = Channel().apply { promptReceipt = receipt }
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(AcpSessionCarrier(channel, "cursor"), onEvent = { _, event -> events += event })
        val hostTurn = "cursor-host-turn"
        val request = ClientMessageId("cursor-local-request")
        try {
            repository.timeline(threadId, PageRequest())
            val acceptance = repository.submitMessage(threadId, OutgoingMessage(request, "先询问我的偏好"))
            val provisionalTurn = requireNotNull(acceptance.generationId)
            runCurrent()
            channel.cursorUpdate("agent_message_chunk", "content" to obj("type" to "text", "text" to "正在整理选项"))
            runCurrent()
            val streamed = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .single { it.message.sender == "assistant" }.message
            assertEquals("STREAMING", streamed.state)
            channel.cursorQuestion("本机发起的题")
            runCurrent()
            assertEquals(AgentQuestionState.PENDING, repository.cards().value.single().state)
            val assistantRows = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .map { it.message }.filter { it.sender == "assistant" }
            assertEquals(setOf(streamed.id), assistantRows.map { it.id }.toSet())
            assertTrue(assistantRows.last().endsExecutionSegment)
            assertEquals("STREAMING", assistantRows.last().state)

            val acceptedFrame = obj("accepted" to true, "stopReason" to "in_progress", "turnId" to hostTurn)
            if (!terminalBeforeReceipt) {
                receipt.complete(acceptedFrame)
                runCurrent()
            }
            repository.cancelGeneration(threadId, provisionalTurn, "取消当前轮次")
            assertTrue(channel.calls.any { it.second.text("method") == "session/cancel" })
            channel.removeCursorQuestion("本机发起的题", revision = 2)
            channel.cursorUpdate("prompt_completed", "turnId" to hostTurn, "stopReason" to "cancelled")
            runCurrent()
            if (terminalBeforeReceipt) {
                receipt.complete(acceptedFrame)
                runCurrent()
            }
            assertEquals(GenerationState.CANCELLED, repository.generationState.value)
            assertEquals(hostTurn, repository.generationId.value)
            assertEquals(AgentQuestionState.CANCELLED, repository.cards().value.single().state)
            val terminalRow = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .last { it.message.id == streamed.id }.message
            assertNotEquals("STREAMING", terminalRow.state)
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 接管后新轮仅有问卷也能结算并忽略旧终态重放`() = runTest {
        val channel = Channel()
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = repository(AcpSessionCarrier(channel, "cursor"), onEvent = { _, event -> events += event })
        try {
            repository.timeline(threadId, PageRequest())
            channel.cursorUpdate("prompt_completed", "turnId" to "previous-turn", "stopReason" to "end_turn")
            runCurrent()
            channel.cursorQuestion("无正文的新题")
            runCurrent()
            assertEquals(AgentQuestionState.PENDING, repository.cards().value.single().state)
            channel.removeCursorQuestion("无正文的新题", revision = 2)
            runCurrent()
            channel.cursorUpdate("prompt_completed", "turnId" to "previous-turn", "stopReason" to "end_turn",
                "catchUp" to listOf(cursorFrame("agent_message_chunk", "content" to obj("type" to "text", "text" to "上一轮补帧"))))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value.single().state)
            assertTrue(events.none { it is VerifiedConversationEvent.TimelineUpsert })
            channel.cursorUpdate("prompt_completed", "turnId" to "new-turn", "stopReason" to "cancelled")
            runCurrent()
            assertEquals(AgentQuestionState.CANCELLED, repository.cards().value.single().state)
            assertEquals(GenerationState.CANCELLED, repository.generationState.value)
        } finally {
            repository.close()
        }
    }

    private suspend fun Channel.cursorQuestion(handle: String) {
        frame(obj("method" to "cursor/ask_question", "params" to obj(
            "sessionId" to sessionId, "requestHandle" to handle, "questions" to listOf(question),
        )), "agent.acp", null)
    }

    private suspend fun Channel.removeCursorQuestion(handle: String, revision: Int) {
        events.emit(RemoteRpcEvent("attention.follow.event", obj("type" to "remove", "revision" to revision,
            "itemId" to "acp:cursor:approval:$handle")))
    }

    private suspend fun Channel.cursorUpdate(type: String, vararg fields: Pair<String, Any?>) {
        frame(cursorFrame(type, *fields), "agent.acp", null)
    }

    private fun cursorFrame(type: String, vararg fields: Pair<String, Any?>) =
        obj("method" to "session/update", "params" to obj(
            "sessionId" to sessionId, "update" to obj("sessionUpdate" to type, *fields),
        ))

    @Test fun `多个 DSH 会话共用一个全局控制订阅`() = runTest {
        val channel = Channel()
        val repository = repository(HarnessSessionCarrier(channel))
        try {
            for (number in 1..6) repository.timeline(RemoteLocalIds.encode("session-$number"), PageRequest())
            runCurrent()
            assertEquals(1, channel.calls.count { (method, params) ->
                method == "harness.remote.stream.open" && params.text("endpoint") == "session/control"
            })
            assertEquals(6, channel.calls.count { (method, params) ->
                method == "harness.remote.stream.open" && params.text("endpoint") == "session/follow"
            })
        } finally {
            repository.close()
        }
    }

    @Test fun `DSH 控制流独立中断后重试以新基线结算已入队的迟答`() = runTest {
        val channel = Channel()
        val repository = repository(HarnessSessionCarrier(channel))
        val callId = "断流前入队的题"
        try {
            repository.timeline(threadId, PageRequest())
            channel.frame(harnessSnapshot(15, listOf(continuedQuestion(callId))))
            runCurrent()
            val original = repository.cards().value.single()
            assertTrue(repository.submitQuestionAction(threadId, original.id, answer))
            assertEquals(AgentQuestionState.QUEUED, repository.cards().value.single().state)
            repository.timeline(RemoteLocalIds.encode("session-2"), PageRequest())
            runCurrent()
            val oldControl = channel.streamId("harness.remote", "session/control")
            val sameFollow = channel.streamId("harness.remote", "session/follow")
            val sameEvents = channel.streamId("harness.remote", "\$events")

            channel.closeHarnessStream("session/control")
            runCurrent()
            assertTrue(repository.streamFailureDetail.first()?.canRetry == true)
            repository.timeline(threadId, PageRequest())
            runCurrent()
            assertNotEquals(oldControl, channel.streamId("harness.remote", "session/control"))
            assertEquals(sameFollow, channel.streamId("harness.remote", "session/follow"))
            assertEquals(sameEvents, channel.streamId("harness.remote", "\$events"))
            assertEquals(2, channel.calls.count { (method, params) ->
                method == "harness.remote.stream.open" && params.text("endpoint") == "session/control"
            })

            val projection = harnessSnapshot(16, emptyList(), listOf(settledQuestion(callId))).at("projections")
            channel.frame(obj("type" to "baseline", "value" to obj("projections" to obj(sessionId to projection))),
                endpoint = "session/control")
            runCurrent()
            val settled = repository.cards().value.single()
            assertEquals(original.id, settled.id)
            assertEquals(AgentQuestionState.ANSWERED, settled.state)
            assertEquals(answers, settled.answers)
            assertEquals(null, repository.streamFailureDetail.first())
        } finally {
            repository.close()
        }
    }

    @Test fun `DSH 重开会话流时权威快照的跨端答案回填关闭的原卡`() = runTest {
        val channel = Channel()
        val repository = repository(HarnessSessionCarrier(channel))
        val callId = "另一端回答的题"
        try {
            repository.timeline(threadId, PageRequest())
            channel.frame(harnessSnapshot(20, listOf(continuedQuestion(callId))))
            runCurrent()
            val original = repository.cards().value.single()
            val oldFollow = channel.streamId("harness.remote", "session/follow")
            channel.closeHarnessStream("session/follow")
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value.single().state)
            assertTrue(repository.streamFailureDetail.first()?.canRetry == true)

            repository.timeline(threadId, PageRequest())
            assertNotEquals(oldFollow, channel.streamId("harness.remote", "session/follow"))
            assertEquals(null, repository.streamFailureDetail.first())
            channel.frame(harnessSnapshot(21, emptyList(), listOf(settledQuestion(callId), settledQuestion("未见过的历史题"))))
            runCurrent()
            val settled = repository.cards().value.single()
            assertEquals(original.id, settled.id)
            assertEquals(AgentQuestionState.ANSWERED, settled.state)
            assertEquals(answers, settled.answers)
        } finally {
            repository.close()
        }
    }

    @Test fun `Cursor 同连接切换工作区时先退出旧订阅再开启新订阅`() = runTest {
        val channel = Channel()
        val old = repository(AcpSessionCarrier(channel, "cursor"))
        val next = repository(AcpSessionCarrier(channel, "cursor"), workspace = "workspace-2")
        try {
            runCurrent()
            assertEquals(listOf("attention.follow"), channel.calls.map { it.first }.filter { it.startsWith("attention.") })
            old.close()
            runCurrent()
            assertEquals(listOf("attention.follow", "attention.unfollow", "attention.follow"),
                channel.calls.map { it.first }.filter { it.startsWith("attention.") })
        } finally {
            old.close()
            next.close()
        }
    }

    @Test fun `关闭逻辑流后读历史重开订阅并重新校验原问题`() = runTest {
        val channel = Channel()
        val repository = repository(AcpSessionCarrier(channel, "cursor"))
        val frame = obj("method" to "cursor/ask_question", "params" to obj(
            "sessionId" to sessionId, "requestHandle" to "重发的问题", "questions" to listOf(question),
        ))
        try {
            repository.timeline(threadId, PageRequest())
            channel.frame(frame, "agent.acp", null)
            runCurrent()
            val previous = repository.cards().value.single()
            val previousStream = channel.streamId("agent.acp")
            channel.events.emit(RemoteRpcEvent("agent.acp.stream.closed", obj("streamId" to previousStream, "reason" to "cancelled")))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards().value.single().state)

            repository.timeline(threadId, PageRequest())
            assertNotEquals(previousStream, channel.streamId("agent.acp"))
            channel.frame(frame, "agent.acp", null)
            runCurrent()
            val restored = repository.cards().value.single()
            assertNotEquals(previous.id, restored.id)
            assertTrue(restored.canSubmit)
            assertFalse(repository.submitQuestionAction(threadId, previous.id, answer))
        } finally {
            repository.close()
        }
    }
}
