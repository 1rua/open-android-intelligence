package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HarnessSharedEventsTest {
    @Test fun `打开八个 DSH 会话只占用十条订阅并在仓储关闭时释放`() = runTest {
        val channel = FakeHost()
        val repository = repository(channel)
        try {
            for (number in 1..8) {
                repository.timeline(thread("session-$number"), PageRequest())
                runCurrent()
            }
            assertEquals(mapOf("session/follow" to 8, "session/control" to 1, EVENTS to 1),
                channel.activeStreams.values.groupingBy { it }.eachCount())
            assertEquals(0, channel.rejectedOpens)
        } finally {
            repository.close()
        }
        assertTrue(channel.activeStreams.isEmpty())
    }

    @Test fun `用共享事件身份重放普通和计时问题并只处理当前会话的取消`() = runTest {
        val channel = FakeHost()
        val late = thread("session-2")
        val repository = repository(channel, active = { late })
        try {
            repository.timeline(thread("session-1"), PageRequest())
            runCurrent()
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "共有客户端"))
            channel.asked("session-2", "已取消")
            channel.frame(EVENTS, obj("type" to "cancel", "eventId" to "已取消"))
            channel.asked("session-2", "普通")
            channel.asked("session-2", "计时", callId = "原工具调用")
            repository.timeline(late, PageRequest())
            runCurrent()
            channel.frame("userQuestions/attachWait", obj("remainingMs" to 30_000))
            runCurrent()

            assertTrue(repository.cards(thread("session-1")).isEmpty())
            val (ordinary, timed) = repository.cards(late)
            assertTrue(ordinary.canSubmit)
            assertFalse(ordinary.nextTurn)
            assertEquals(null, ordinary.deadlineAtMillis)
            assertTrue(timed.canSubmit && timed.deadlineAtMillis != null)
            val attach = channel.opens.single { it.text("endpoint") == "userQuestions/attachWait" }
            assertEquals(obj("agentId" to "session-2", "callId" to "原工具调用"), attach.at("payload")?.at("args"))
            val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q1", customText = "继续")))
            for (card in listOf(ordinary, timed)) assertTrue(repository.submitQuestionAction(late, card.id, answer))
            assertEquals(listOf("普通", "计时"), channel.replies.map { it.text("eventId") })
            assertTrue(channel.replies.all { it.text("clientId") == "共有客户端" })

            channel.frame(EVENTS, obj("type" to "cancel", "eventId" to "普通"))
            runCurrent()
            assertEquals(AgentQuestionState.CLOSED, repository.cards(late).first().state)
        } finally {
            repository.close()
        }
    }

    @Test fun `重开会话时只重放还未收到回执的审批`() = runTest {
        val channel = FakeHost()
        val approvals = mutableListOf<VerifiedConversationEvent.ApprovalRequested>()
        val repository = repository(channel) { if (it is VerifiedConversationEvent.ApprovalRequested) approvals += it }
        val conversationId = thread("session-1")
        try {
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            channel.frame(EVENTS, obj("type" to "ready", "clientId" to "共有客户端"))
            for (id in listOf("空回执", "已接收", "待处理")) {
                channel.frame(EVENTS, obj("type" to "waterfall", "event" to "approval/request", "agentId" to "session-1",
                    "eventId" to id, "request" to obj("toolName" to id)))
            }
            runCurrent()
            assertEquals(3, approvals.size)
            channel.receipt = JsonValue.JNull
            repository.submitApprovalDecision(approvals[0].request.approvalId, ApprovalChoice.ONCE)
            channel.receipt = obj("ok" to true, "value" to obj("accepted" to true))
            repository.submitApprovalDecision(approvals[1].request.approvalId, ApprovalChoice.ONCE)

            channel.end("session/follow")
            runCurrent()
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            assertEquals(4, approvals.size)
            assertEquals(approvals[2].request.command, approvals.last().request.command)
            assertEquals(1, channel.opens.count { it.text("endpoint") == EVENTS })
            assertEquals(listOf("空回执", "已接收"), channel.replies.map { it.text("eventId") })
        } finally {
            repository.close()
        }
    }

    @Test fun `直接跟随会话正常结束时释放临时事件订阅`() = runTest {
        val channel = FakeHost()
        val follow = async { HarnessSessionCarrier(channel).followWithApprovalSource("session-1").toList() }
        runCurrent()
        assertEquals(setOf(EVENTS, "session/follow"), channel.activeStreams.values.toSet())
        channel.end("session/follow")
        runCurrent()
        assertTrue(follow.isCompleted)
        follow.await()
        assertTrue(channel.activeStreams.isEmpty())
    }

    private class FakeHost : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val activeStreams = linkedMapOf<String, String>()
        val opens = mutableListOf<JsonValue.JObject>()
        val replies = mutableListOf<JsonValue>()
        var receipt: JsonValue = obj("ok" to true, "value" to obj("ok" to true))
        var rejectedOpens = 0

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue = when (method) {
            "harness.remote.stream.open" -> {
                if (activeStreams.size >= 16) {
                    rejectedOpens++
                    throw RemoteRpcException("RATE_LIMITED")
                }
                activeStreams[params.requiredText("streamId")] = params.requiredText("endpoint")
                opens += params
                obj("ok" to true)
            }
            "harness.remote.stream.close" -> {
                activeStreams.remove(params.requiredText("streamId"))
                obj("ok" to true)
            }
            "harness.remote.call" -> when (params.text("endpoint")) {
                "session/page" -> obj("ok" to true, "value" to obj("cursor" to 0, "records" to emptyList<JsonValue>()))
                "\$events/result" -> {
                    replies += checkNotNull(params.at("payload")?.at("args"))
                    receipt
                }
                else -> error("未预期的 Harness 调用")
            }
            else -> error("未预期的远端调用")
        }

        suspend fun frame(endpoint: String, value: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streamId(endpoint), "value" to value)))
        }

        suspend fun asked(sessionId: String, id: String, callId: String? = null) {
            val fields = listOf("questions" to listOf(obj("id" to "q1", "question" to "是否继续？")))
            val request = if (callId == null) obj(*fields.toTypedArray())
                else obj(*(fields + ("wait" to obj("timed" to true, "callId" to callId))).toTypedArray())
            frame(EVENTS, obj("type" to "waterfall", "event" to "user-questions/request", "agentId" to sessionId,
                "eventId" to id, "request" to request))
        }

        suspend fun end(endpoint: String) {
            val id = streamId(endpoint)
            activeStreams.remove(id)
            events.emit(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to id, "reason" to "completed")))
        }

        private fun streamId(endpoint: String) = activeStreams.entries.single { it.value == endpoint }.key

        override suspend fun close() = Unit
    }

    private fun RemoteConversationRepository.cards(id: String): List<AgentQuestionCard> =
        (observeAgentQuestions(id) as StateFlow<List<AgentQuestionCard>>).value

    private fun TestScope.repository(
        channel: FakeHost,
        active: () -> String? = { thread("session-1") },
        onEvent: (VerifiedConversationEvent) -> Unit = {},
    ): RemoteConversationRepository {
        val scope = channel.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId("harness"), "workspace")
        return RemoteConversationRepository(HarnessSessionCarrier(channel),
            RemoteWorkspace(AgentEndpoint(key, "工作区"), "/workspace"), backgroundScope, active,
            onEvent = { _, event -> onEvent(event) })
    }

    private companion object {
        const val EVENTS = "\$events"
        fun thread(sessionId: String) = RemoteLocalIds.encode(sessionId)
    }
}
