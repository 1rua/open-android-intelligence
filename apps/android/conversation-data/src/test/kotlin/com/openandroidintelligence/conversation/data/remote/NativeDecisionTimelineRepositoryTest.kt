package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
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
class NativeDecisionTimelineRepositoryTest {
    @Test fun `Codex 命令审批保留先到的工具位置和迟到的结果`() = runTest {
        withRepository("codex") { repository, host, events ->
            host.codex("turn/started", "turn" to obj("id" to nativeTurn))
            host.codexTool("before")
            runCurrent()
            val first = events.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>().single().steps.single()
            host.codex("item/commandExecution/requestApproval", "requestHandle" to "approval", "itemId" to "before")
            runCurrent()

            val approval = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single()
            assertTrue(approval.request.anchorMessageId != null)
            val boundary = events.toolRow("before")
            assertEquals(boundary.id, approval.request.anchorMessageId)
            assertEquals(first.orderSequence, boundary.orderSequence)
            assertTrue(boundary.endsExecutionSegment)

            assertEquals(ApprovalOutcome.ALLOWED_ONCE,
                repository.submitApprovalDecision(approval.request.approvalId, ApprovalChoice.ONCE).settledOutcome)
            host.codexTool("after")
            host.codexTool("before", completed = true)
            runCurrent()

            val before = events.toolRow("before")
            val after = events.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>()
                .flatMap { it.steps }.last { it.stepId == "after" }
            assertEquals(boundary.id, before.id)
            assertNotEquals(before.id, after.sourceMessageId)
            assertEquals(NativeExecutionStatus.COMPLETED, before.executionSteps.single().status)
            assertTrue(requireNotNull(before.orderSequence) < requireNotNull(after.orderSequence))
        }
    }

    @Test fun `Harness 权限请求后相同调用继续更新原位置`() = runTest {
        withRepository("harness") { _, host, events ->
            host.harnessStart()
            host.harnessTool(2, "before")
            runCurrent()
            host.harness("\$events", obj("type" to "waterfall", "event" to "approval/request", "agentId" to nativeThread,
                "eventId" to "approval", "request" to obj("callId" to "before", "toolName" to "read")))
            runCurrent()

            val approval = events.filterIsInstance<VerifiedConversationEvent.ApprovalRequested>().single()
            val boundary = events.toolRow("before")
            assertEquals(boundary.id, approval.request.anchorMessageId)
            assertTrue(boundary.endsExecutionSegment)

            host.harnessTool(3, "after")
            host.harnessTool(4, "before", completed = true)
            host.harnessArchive(5, "before")
            runCurrent()

            assertTrue(events.none { it is VerifiedConversationEvent.TimelineTombstoned && it.messageId == boundary.id })
            val before = events.toolRow("before")
            val after = events.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>()
                .flatMap { it.steps }.last { it.stepId == "after" }
            assertEquals(boundary.id, before.id)
            assertEquals("完成", before.executionSteps.single().output)
            assertTrue(requireNotNull(before.orderSequence) < requireNotNull(after.orderSequence))
        }
    }

    @Test fun `Harness 本轮提问分隔工具且相同邀请保持原位置`() = runTest {
        withRepository("harness") { repository, host, events ->
            host.harnessStart()
            host.harnessTool(2, "before")
            runCurrent()
            host.harnessQuestion()
            runCurrent()

            val first = repository.observeAgentQuestions(localThread).first().single()
            val boundary = events.toolRow("before")
            assertEquals(boundary.id, first.anchorMessageId)
            assertTrue(boundary.endsExecutionSegment)

            host.harnessTool(3, "after")
            host.harnessQuestion()
            host.harnessTool(4, "before", completed = true)
            runCurrent()

            val repeated = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(first.id, repeated.id)
            assertEquals(first.anchorMessageId, repeated.anchorMessageId)
            assertEquals("完成", events.toolRow("before").executionSteps.single().output)
            val after = events.filterIsInstance<VerifiedConversationEvent.ExecutionStepsUpdated>()
                .flatMap { it.steps }.last { it.stepId == "after" }
            assertTrue(requireNotNull(boundary.orderSequence) < requireNotNull(after.orderSequence))
            val reply = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("continue", listOf("继续"))))
            assertTrue(repository.submitQuestionAction(localThread, first.id, reply))
        }
    }

    private fun List<VerifiedConversationEvent>.toolRow(callId: String): TimelineMessage =
        filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last { event ->
            event.message.executionSteps.any { it.stepId == callId }
        }.message

    private suspend fun TestScope.withRepository(
        backend: String,
        test: suspend (RemoteConversationRepository, Host, List<VerifiedConversationEvent>) -> Unit,
    ) {
        val host = Host()
        val carrier = if (backend == "codex") {
            val codex = CodexSessionCarrier(host)
            object : RemoteSessionCarrier by codex {
                override suspend fun history(sessionId: String, page: PageRequest) = RemoteHistoryPage(emptyList())
            }
        } else HarnessSessionCarrier(host)
        val scope = host.scope
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(scope.origin), scope.accountId,
            scope.hostDeviceId, BackendId(backend), "workspace")
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(carrier, RemoteWorkspace(AgentEndpoint(key, "工作区"), "/fixture"),
            backgroundScope, { localThread }, onEvent = { _, event -> events += event })
        try {
            repository.timeline(localThread, PageRequest())
            runCurrent()
            test(repository, host, events)
        } finally {
            repository.close()
        }
    }

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1", "harness.remote.v3")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        private val streams = mutableMapOf<String, String>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open" -> obj().also { streams["codex"] = params.requiredText("streamId") }
                "harness.remote.stream.open" -> obj().also {
                    streams[params.requiredText("endpoint")] = params.requiredText("streamId")
                }
                "harness.remote.call" -> if (params.text("endpoint") == "session/page") {
                    obj("ok" to true, "value" to obj("cursor" to 0, "records" to emptyList<JsonValue>()))
                } else JsonValue.JNull
                "codex.app.respond" -> obj("resolved" to true)
                else -> obj()
            }

        suspend fun codex(method: String, vararg params: Pair<String, Any?>) {
            val frame = obj("method" to method, "params" to obj("threadId" to nativeThread, "turnId" to nativeTurn, *params))
            events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streams.getValue("codex"), "frame" to frame)))
        }

        suspend fun harness(endpoint: String, frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streams.getValue(endpoint), "value" to frame)))
        }

        suspend fun harnessStart() {
            harness("\$events", obj("type" to "ready", "clientId" to "events"))
            harnessDurable(1, "turn/start", "turn" to 1)
        }

        suspend fun harnessTool(sequence: Int, id: String, completed: Boolean = false) =
            harnessDurable(sequence, if (completed) "tool/result" else "tool/call",
                "turn" to 1, "callId" to id, "name" to "read", "output" to "完成".takeIf { completed })

        suspend fun harnessArchive(sequence: Int, id: String) =
            harnessDurable(sequence, "assistant/message", "turn" to 1, "message" to obj(
                "id" to "archived-reply", "role" to "assistant",
                "content" to listOf(obj("type" to "tool_use", "id" to id, "name" to "read"),
                    obj("type" to "text", "text" to "后续正文")),
            ))

        suspend fun harnessQuestion() = harness("\$events", obj(
            "type" to "waterfall", "event" to "user-questions/request", "agentId" to nativeThread, "eventId" to "question",
            "request" to obj("questions" to listOf(obj("id" to "continue", "question" to "继续执行吗？",
                "options" to listOf(obj("label" to "继续")))))))

        private suspend fun harnessDurable(sequence: Int, kind: String, vararg data: Pair<String, Any?>) =
            harness("session/follow", obj("type" to "event", "event" to obj(
                "seq" to sequence, "time" to 10, "type" to kind, "data" to obj(*data),
            )))

        suspend fun codexTool(id: String, completed: Boolean = false) {
            val status = if (completed) "completed" else "inProgress"
            val method = if (completed) "item/completed" else "item/started"
            codex(method, "item" to obj("type" to "commandExecution", "id" to id, "command" to "pwd", "status" to status))
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val nativeThread = "decision-thread"
        const val nativeTurn = "decision-turn"
        val localThread = RemoteLocalIds.encode(nativeThread)
    }
}
