package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.ReplyPhase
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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpDecisionTimelineRepositoryTest {
    @Test fun `重复送达已结束轮次的补帧不会新建助手气泡或污染下一轮`() = runTest {
        withRepository("antigravity") { repo, host, events ->
            val oldReply = obj("method" to "session/update", "params" to obj(
                "sessionId" to nativeThread, "update" to obj("sessionUpdate" to "agent_message_chunk",
                    "content" to obj("type" to "text", "text" to "同一段回答"))))
            host.text("同一段回答")
            host.complete("old", listOf(oldReply))
            runCurrent()
            host.complete("old", listOf(oldReply))
            runCurrent()
            assertEquals(GenerationState.COMPLETED, repo.generationState.value)
            assertEquals(1, events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message.id }.distinct().size)
            host.text("同一段回答")
            host.complete("next", listOf(oldReply))
            runCurrent()
            val replies = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .associate { it.message.id to it.message.parts }
            assertEquals(listOf(listOf(MessagePart.Text("同一段回答")), listOf(MessagePart.Text("同一段回答"))), replies.values.toList())
        }
    }

    @Test fun `Hermes 首帧问答建立的临时轮次由首次有效的显式终态结算`() = runTest {
        withRepository("hermes") { repository, host, events ->
            host.complete("previous")
            runCurrent()
            host.request("session/ask_question", "pending", "question" to "继续吗？")
            runCurrent()
            val card = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(AgentQuestionState.PENDING, card.state)
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            // 旧终态重放不能关闭新题，当前宿主轮次没有客户端请求编号。
            host.complete("previous", listOf(obj("method" to "session/update", "params" to obj(
                "sessionId" to nativeThread, "update" to obj("sessionUpdate" to "agent_message_chunk",
                    "content" to obj("type" to "text", "text" to "previous"))))))
            runCurrent()
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            assertEquals(card, repository.observeAgentQuestions(localThread).first().single())
            assertTrue(events.none { it is VerifiedConversationEvent.TimelineUpsert })
            host.complete("host-turn")
            runCurrent()
            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
            val closed = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(card.id, closed.id)
            assertEquals(AgentQuestionState.CLOSED, closed.state)
            assertTrue(!closed.canSubmit && !closed.canCancel)
        }
    }

    @Test fun `动态 ACP 在首帧提问时接管轮次且不会生成二元审批`() = runTest {
        withRepository("custom-acp") { repository, host, events ->
            host.request("session/ask_question", "choice", "questions" to listOf(
                obj("id" to "target", "question" to "选择目标", "multiSelect" to true,
                    "options" to listOf(obj("id" to "a", "label" to "A"), obj("id" to "b", "label" to "B"))),
            ))
            runCurrent()
            val card = repository.observeAgentQuestions(localThread).first().single()
            assertTrue(events.none { it is VerifiedConversationEvent.ApprovalRequested })
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("target", listOf("b", "a"))))
            assertTrue(repository.submitQuestionAction(localThread, card.id, answer))
            assertEquals(obj("requestHandle" to "choice", "decision" to "allow-once",
                "result" to obj("answers" to listOf(obj("id" to "target", "selected" to listOf("B", "A"))))),
                host.response)
        }
    }

    @Test fun `Cursor 问题位于同一轮次的两次工具调用之间且保留迟到的结果`() = runTest {
        withRepository("cursor") { repository, host, events ->
            host.toolCall("before")
            runCurrent()
            val earlier = events.toolRow("before")
            host.request("cursor/ask_question", "question", "question" to "继续吗？")
            runCurrent()
            val card = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(earlier.id, card.anchorMessageId)

            host.toolCall("after")
            host.finishTool("before")
            runCurrent()
            val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("q-1", emptyList(), customText = "继续")))
            assertTrue(repository.submitQuestionAction(localThread, card.id, answer))
            assertSeparatedTools(events, earlier)
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
        }
    }

    @Test fun `ACP 权限审批在同轮工具之间发布且通过原权限入口结算`() = runTest {
        withRepository("hermes") { repository, host, events ->
            host.toolCall("before")
            runCurrent()
            val earlier = events.toolRow("before")
            host.request("session/request_permission", "approval",
                "toolCall" to obj("toolCallId" to "before", "title" to "读取样例"),
                "options" to listOf(obj("kind" to "allow_once", "optionId" to "permit", "name" to "允许此次")))
            runCurrent()
            val approval = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single()
            assertEquals(earlier.id, approval.request.anchorMessageId)

            host.toolCall("after")
            host.finishTool("before")
            runCurrent()
            assertEquals(ApprovalOutcome.ALLOWED_ONCE,
                repository.submitApprovalDecision(approval.request.approvalId, ApprovalChoice.ONCE).settledOutcome)
            assertTrue(events.indexOf(approval) < events.indexOfFirst { event ->
                event is VerifiedConversationEvent.TimelineUpsert && event.message.executionSteps.any { it.stepId == "after" }
            })
            assertSeparatedTools(events, earlier)
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
        }
    }

    @Test fun `Cursor 纯正文遇到提问时立即发布可持久化边界并保留原消息`() = runTest {
        withRepository("cursor") { repository, host, events ->
            host.text("Checking preferences.")
            runCurrent()
            val before = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single()
            host.request("cursor/ask_question", "question", "question" to "Continue?")
            runCurrent()
            val boundary = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last()
            assertTrue(boundary.message.endsExecutionSegment)
            assertTrue(boundary.revision > before.revision)
            assertEquals(before.message.id, boundary.message.id)
            assertEquals(before.message.timestamp, boundary.message.timestamp)
            assertEquals(before.message.orderSequence, boundary.message.orderSequence)
            assertEquals(before.message.parts, boundary.message.parts)
            assertEquals(ReplyPhase.PROGRESS, boundary.message.replyPhase)
            assertEquals("STREAMING", boundary.message.state)
            assertEquals(GenerationState.RUNNING, repository.generationState.value)
            val card = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(before.message.id, card.anchorMessageId)

            host.text("The preferences are saved.")
            host.complete()
            runCurrent()

            assertEquals(GenerationState.COMPLETED, repository.generationState.value)
            val rows = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .map { it.message }.associateBy { it.id }.values.toList()
            assertEquals(listOf("CONFIRMED", "CONFIRMED"), rows.map { it.state })
            assertEquals(listOf(true, false), rows.map { it.endsExecutionSegment })
            assertEquals(before.message.orderSequence, rows.first().orderSequence)
            assertEquals(ReplyPhase.PROGRESS, rows.first().replyPhase)
            assertEquals(listOf(MessagePart.Text("The preferences are saved.")), rows.last().parts)
        }
    }

    private fun assertSeparatedTools(events: List<VerifiedConversationEvent>, earlier: TimelineMessage) {
        val before = events.toolRow("before")
        val after = events.toolRow("after")
        assertEquals(earlier.id, before.id)
        assertEquals(earlier.orderSequence, before.orderSequence)
        assertNotEquals(before.id, after.id)
        assertEquals(before.generationId, after.generationId)
        assertTrue(requireNotNull(before.orderSequence) < requireNotNull(after.orderSequence))
        assertEquals(listOf("before"), before.executionSteps.map { it.stepId })
        assertEquals(listOf(true, false), listOf(before, after).map { it.endsExecutionSegment })
        assertEquals(NativeExecutionStatus.COMPLETED, before.executionSteps.single().status)
        assertEquals(NativeExecutionStatus.RUNNING, after.executionSteps.single().status)
    }

    private fun List<VerifiedConversationEvent>.toolRow(callId: String): TimelineMessage =
        filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last { event ->
            event.message.executionSteps.any { it.stepId == callId }
        }.message

    private suspend fun TestScope.withRepository(
        backend: String,
        test: suspend (RemoteConversationRepository, Host, List<VerifiedConversationEvent>) -> Unit,
    ) {
        val host = Host(backend)
        val carrier = AcpSessionCarrier(host, backend)
        val scope = host.scope
        val endpoint = AgentEndpoint(EndpointKey(
            RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId, scope.hostDeviceId,
            BackendId(backend), "workspace",
        ), "工作区")
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(carrier, RemoteWorkspace(endpoint, "/fixture"),
            backgroundScope, { localThread }, onEvent = { _, event -> events += event })
        try {
            repository.timeline(localThread, PageRequest())
            runCurrent()
            test(repository, host, events)
        } finally {
            repository.close()
        }
    }

    private class Host(backend: String) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.$backend.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private lateinit var streamId: String
        var response: JsonValue? = null

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "agent.acp.stream.open" -> obj().also { streamId = params.requiredText("streamId") }
                "agent.acp.transfer.commit" -> obj("kind" to "inline", "response" to obj("events" to emptyList<JsonValue>()))
                "agent.acp.respond" -> obj("resolved" to true).also { response = params }
                else -> obj()
            }

        suspend fun request(method: String, handle: String, vararg fields: Pair<String, Any?>) =
            frame(method, "requestHandle" to handle, *fields)

        suspend fun toolCall(id: String) = update("tool_call", id, "in_progress", "title" to "读取样例")

        suspend fun text(text: String) =
            frame("session/update", "update" to obj("sessionUpdate" to "agent_message_chunk",
                "content" to obj("type" to "text", "text" to text)))

        suspend fun complete() =
            frame("session/update", "update" to obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn"))

        suspend fun complete(turn: String, catchUp: List<JsonValue> = emptyList()) =
            frame("session/update", "update" to obj("sessionUpdate" to "prompt_completed",
                "turnId" to turn, "stopReason" to "end_turn", "catchUp" to catchUp))

        suspend fun finishTool(id: String) = update("tool_call_update", id, "completed",
            "content" to listOf(obj("type" to "content", "content" to obj("type" to "text", "text" to "已读取"))))

        private suspend fun update(kind: String, id: String, status: String, vararg fields: Pair<String, Any?>) =
            frame("session/update", "update" to obj("sessionUpdate" to kind, "toolCallId" to id, "status" to status, *fields))

        private suspend fun frame(method: String, vararg fields: Pair<String, Any?>) {
            val frame = obj("method" to method, "params" to obj("sessionId" to nativeThread, *fields))
            events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to streamId, "frame" to frame)))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val nativeThread = "decision-thread"
        val localThread = RemoteLocalIds.encode(nativeThread)
    }
}
