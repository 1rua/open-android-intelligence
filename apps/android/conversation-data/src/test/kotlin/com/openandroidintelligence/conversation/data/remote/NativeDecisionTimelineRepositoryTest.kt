package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.MessagePart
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

    @Test fun `Harness 同一次尝试的决策分隔工具且归档确认后每个调用只出现一次`() = runTest {
        withRepository("harness") { repository, host, events ->
            host.harnessStart()
            host.harnessAttemptStart()
            host.harnessAttemptText(0, 0, "先核对。")
            host.harnessAttemptTool(1, 1, "before", """{"path":""")
            runCurrent()
            val original = events.toolRow("before")
            host.harnessQuestion()
            runCurrent()
            val question = repository.observeAgentQuestions(localThread).first().single()
            assertEquals(original.id, question.anchorMessageId)

            host.harnessAttemptTool(2, 2, "after")
            host.harnessAttemptTool(3, 1, "before", """"a.txt"}""")
            host.harnessTool(2, "before", completed = true)
            runCurrent()
            assertAttemptDecisionRows(events.currentTimelineRows(), original)
            val updated = events.toolRow("before").executionSteps.single()
            assertEquals("""{"path":"a.txt"}""", updated.arguments)
            assertEquals("完成", updated.output)

            host.harnessAttemptArchive(3)
            host.harnessAttemptEnd(3)
            host.harnessTurnEnd(4)
            runCurrent()

            val rows = events.currentTimelineRows()
            assertAttemptDecisionRows(rows, original)
            val retained = rows.single { it.id == original.id }
            assertEquals("完成", retained.executionSteps.single().output)
            assertEquals(listOf(MessagePart.Text("先核对。")), retained.parts)
            assertEquals(listOf(MessagePart.Text("最终答复")), rows.single { it.id == "joined-reply" }.parts)
            assertTrue(rows.none { it.state == "STREAMING" })

            host.history = listOf(attemptArchive(3))
            val replayed = repository.timeline(localThread, PageRequest()).messages.single { it.id == "joined-reply" }
            assertEquals(listOf(MessagePart.Text("最终答复")), replayed.parts)
            assertEquals(listOf("after"), replayed.executionSteps.map { it.stepId })
        }
    }

    @Test fun `Harness 先收到尝试结束回执时归档仍发布旧段的工具结果`() = runTest {
        withRepository("harness") { _, host, events ->
            host.harnessStart()
            host.harnessAttemptStart()
            host.harnessAttemptText(0, 0, "先核对。")
            host.harnessAttemptTool(1, 1, "before")
            runCurrent()
            val original = events.toolRow("before")
            host.harnessQuestion()
            runCurrent()
            host.harnessAttemptTool(2, 2, "after")
            host.harnessAttemptEnd(2, index = 3)
            host.harnessAttemptArchive(2)
            runCurrent()

            assertAttemptDecisionRows(events.currentTimelineRows(), original)
            assertEquals("完成", events.toolRow("before").executionSteps.single().output)
        }
    }

    @Test fun `Harness 分段回复在仓储重建后以新归档替换决策后的旧尾段`() = runTest {
        val before = savedAttemptAcrossDecision()
        val prefix = before.single { it.endsExecutionSegment }
        val tail = before.single { !it.endsExecutionSegment }
        withRepository("harness", before) { repository, host, events ->
            host.harnessSnapshot(3, null, textArchive(3))
            runCurrent()
            val replacement = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .single { it.message.id == "final-after-decision" }
            assertEquals(setOf(tail.id), replacement.projectionRetractions.keys)
            assertEquals(listOf(MessagePart.Text("新答复")), replacement.message.parts)
            val retained = (before.map { savedRow(it) } + events).currentTimelineRows()
            assertEquals(listOf(prefix.id, "final-after-decision"), retained.map { it.id })
            assertEquals(prefix.parts, retained.first().parts)

            host.history = listOf(textArchive(3))
            val replayed = repository.timeline(localThread, PageRequest())
            assertEquals(listOf(MessagePart.Text("新答复")), replayed.messages.single { it.id == "final-after-decision" }.parts)
            assertEquals(setOf(tail.id), replayed.projectionRetractions.keys)

            // 再次冷重开时，已替换的归档仍只显示提问后的内容。
            val archived = replayed.messages.single { it.id == "final-after-decision" }
            withRepository("harness", listOf(prefix, archived)) { next, restored, _ ->
                restored.history = listOf(textArchive(3))
                val rows = next.timeline(localThread, PageRequest()).messages
                assertEquals(listOf(MessagePart.Text("新答复")), rows.single { it.id == archived.id }.parts)
            }
        }
    }

    @Test fun `Harness 重建后同一次活跃尝试继续从原尾段接受完整快照`() = runTest {
        val before = savedAttemptAcrossDecision()
        val prefix = before.single { it.endsExecutionSegment }
        val tail = before.single { !it.endsExecutionSegment }
        withRepository("harness", before) { _, host, events ->
            host.harnessSnapshot(2, obj(
                "attemptId" to "decision-attempt", "turn" to 1, "step" to 1,
                "startedAfterSeq" to 1, "nextIndex" to 2,
                "stream" to listOf(
                    obj("type" to "text-chunks", "index" to 0, "texts" to listOf("请确认")),
                    obj("type" to "text-chunks", "index" to 1, "texts" to listOf("新答复")),
                ),
            ))
            runCurrent()
            val retained = (before.map { savedRow(it) } + events).currentTimelineRows()
            assertEquals(listOf(prefix.id, tail.id), retained.map { it.id })
            assertEquals(prefix.parts, retained.first().parts)
            assertTrue(retained.first().endsExecutionSegment)
            assertEquals(listOf(MessagePart.Text("新答复")), retained.last().parts)
        }
    }

    private suspend fun TestScope.savedAttemptAcrossDecision(): List<TimelineMessage> {
        var saved = emptyList<TimelineMessage>()
        withRepository("harness") { repository, host, events ->
            host.harnessStart()
            host.harnessAttemptStart()
            host.harnessAttemptText(0, 0, "请确认")
            runCurrent()
            host.harnessQuestion()
            runCurrent()
            val question = repository.observeAgentQuestions(localThread).first().single()
            val reply = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("continue", listOf("继续"))))
            assertTrue(repository.submitQuestionAction(localThread, question.id, reply))
            host.harnessAttemptText(1, 1, "旧答复")
            runCurrent()
            saved = events.currentTimelineRows()
            assertEquals(listOf("请确认", "旧答复"), saved.flatMap { it.parts }.filterIsInstance<MessagePart.Text>().map { it.value })
        }
        return saved
    }

    private fun savedRow(message: TimelineMessage) = VerifiedConversationEvent.TimelineUpsert(
        "saved:${message.id}", message.timestamp, requireNotNull(message.contentRevision), message,
    )

    @Test fun `Harness 冷重开保留被后续独立调用隔开的原工具位置`() = runTest {
        withRepository("harness") { repository, host, events ->
            host.history = listOf(
                durableFrame(1, "turn/start", "turn" to 1),
                durableFrame(2, "tool/call", "turn" to 1, "callId" to "before", "name" to "read"),
                durableFrame(3, "tool/call", "turn" to 1, "callId" to "after", "name" to "read"),
                durableFrame(4, "tool/result", "turn" to 1, "callId" to "before", "output" to "完成"),
                durableFrame(5, "assistant/message", "turn" to 1, "message" to obj(
                    "id" to "reopened-reply", "role" to "assistant", "content" to listOf(
                        obj("type" to "tool_use", "id" to "before", "name" to "read"),
                        obj("type" to "text", "text" to "最终答复"),
                    ),
                )),
                durableFrame(6, "turn/end", "turn" to 1),
            )
            val rows = repository.timeline(localThread, PageRequest()).messages
            val before = rows.single { it.id == "history-tool:before" }
            val after = rows.single { it.id == "history-tool:after" }
            assertTrue(requireNotNull(before.orderSequence) < requireNotNull(after.orderSequence))
            assertEquals("完成", before.executionSteps.single().output)
            assertEquals(listOf("before", "after"), rows.flatMap { it.executionSteps }.map { it.stepId })
            assertTrue(events.none { it is VerifiedConversationEvent.TimelineTombstoned && it.messageId == before.id })
        }
    }

    @Test fun `独立旧调用在聚合消息中遇到后续内嵌工具时不撤回旧锚点`() = runTest {
        withRepository("harness") { repository, host, _ ->
            host.history = listOf(
                durableFrame(1, "turn/start", "turn" to 1),
                durableFrame(2, "tool/call", "turn" to 1, "callId" to "before", "name" to "read"),
                durableFrame(3, "assistant/message", "turn" to 1, "message" to obj(
                    "id" to "joined", "role" to "assistant", "content" to listOf(
                        obj("type" to "tool_use", "id" to "before", "name" to "read"),
                        obj("type" to "tool_use", "id" to "after", "name" to "read"),
                        obj("type" to "text", "text" to "Done."),
                    ),
                )),
                durableFrame(4, "turn/end", "turn" to 1),
            )
            val page = repository.timeline(localThread, PageRequest())
            assertEquals(listOf("history-tool:before", "joined"), page.messages.map { it.id })
            assertEquals(listOf("before", "after"), page.messages.map { it.executionSteps.single().stepId })
            assertTrue("history-tool:before" !in page.projectionRetractions)
        }
    }

    private fun assertAttemptDecisionRows(rows: List<TimelineMessage>, original: TimelineMessage) {
        val before = rows.single { row -> row.executionSteps.any { it.stepId == "before" } }
        val after = rows.single { row -> row.executionSteps.any { it.stepId == "after" } }
        assertEquals(listOf("before"), before.executionSteps.map { it.stepId })
        assertEquals(listOf("after"), after.executionSteps.map { it.stepId })
        assertEquals(original.id, before.id)
        assertNotEquals(before.id, after.id)
        assertEquals(before.generationId, after.generationId)
        assertTrue(before.endsExecutionSegment)
        assertTrue(requireNotNull(before.orderSequence) < requireNotNull(after.orderSequence))
    }

    private fun List<VerifiedConversationEvent>.currentTimelineRows(): List<TimelineMessage> {
        val rows = linkedMapOf<String, TimelineMessage>()
        forEach { event ->
            when (event) {
                is VerifiedConversationEvent.TimelineUpsert -> {
                    event.projectionRetractions.keys.forEach(rows::remove)
                    rows[event.message.id] = event.message
                }
                is VerifiedConversationEvent.TimelineTombstoned -> rows.remove(event.messageId)
                else -> Unit
            }
        }
        return rows.values.toList()
    }

    private fun List<VerifiedConversationEvent>.toolRow(callId: String): TimelineMessage =
        filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().last { event ->
            event.message.executionSteps.any { it.stepId == callId }
        }.message

    private suspend fun TestScope.withRepository(
        backend: String,
        prior: List<TimelineMessage> = emptyList(),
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
            backgroundScope, { localThread }, onEvent = { _, event -> events += event }, readPriorStreams = { prior })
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
        var history = emptyList<JsonValue>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue =
            when (method) {
                "codex.app.stream.open" -> obj().also { streams["codex"] = params.requiredText("streamId") }
                "harness.remote.stream.open" -> obj().also {
                    streams[params.requiredText("endpoint")] = params.requiredText("streamId")
                }
                "harness.remote.call" -> if (params.text("endpoint") == "session/page") {
                    val cursor = history.lastOrNull()?.at("event")?.number("seq") ?: 0L
                    obj("ok" to true, "value" to obj("cursor" to cursor, "records" to history))
                } else JsonValue.JNull
                "codex.app.respond" -> obj("resolved" to true)
                else -> obj()
            }

        suspend fun codex(method: String, vararg params: Pair<String, Any?>) {
            val frame = obj("method" to method, "params" to obj("threadId" to nativeThread, "turnId" to nativeTurn, *params))
            events.emit(RemoteRpcEvent("codex.app.frame", obj("streamId" to streams.getValue("codex"), "frame" to frame)))
        }

        suspend fun harness(endpoint: String, frame: JsonValue) {
            events.emit(RemoteRpcEvent("harness.remote.frame", obj("streamId" to streams.getValue(endpoint), "hasValue" to true, "value" to frame)))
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

        suspend fun harnessAttemptStart() = harnessStream("type" to "start", "startedAfterSeq" to 1)

        suspend fun harnessAttemptTool(frameIndex: Int, blockIndex: Int, id: String, delta: String = "{}") = harnessStream(
            "type" to "chunk", "index" to frameIndex,
            "chunk" to obj("type" to "tool-call-delta", "index" to blockIndex, "id" to id, "name" to "read", "delta" to delta),
        )

        suspend fun harnessAttemptText(frameIndex: Int, blockIndex: Int, text: String) = harnessStream(
            "type" to "chunk", "index" to frameIndex,
            "chunk" to obj("type" to "text-delta", "index" to blockIndex, "text" to text),
        )

        suspend fun harnessAttemptArchive(sequence: Int) = harness("session/follow", attemptArchive(sequence))

        suspend fun harnessSnapshot(cursor: Int, active: JsonValue?, vararg records: JsonValue) = harness("session/follow", obj(
            "type" to "snapshot", "cursor" to cursor, "records" to records.toList(),
            "assistantStream" to if (active == null) obj("revision" to 2) else obj("revision" to 2, "activeAttempt" to active),
        ))

        suspend fun harnessAttemptEnd(sequence: Int, index: Int = 4) = harnessStream(
            "type" to "end", "index" to index,
            "outcome" to obj("kind" to "committed", "eventType" to "assistant/message", "seq" to sequence),
        )

        suspend fun harnessTurnEnd(sequence: Int) = harnessDurable(sequence, "turn/end", "turn" to 1)

        private suspend fun harnessStream(vararg fields: Pair<String, Any?>) = harness("session/follow", obj(
            "type" to "assistant-stream", "frame" to obj("attemptId" to "decision-attempt", "turn" to 1, "step" to 1, *fields),
        ))

        suspend fun harnessQuestion() = harness("\$events", obj(
            "type" to "waterfall", "event" to "user-questions/request", "agentId" to nativeThread, "eventId" to "question",
            "request" to obj("questions" to listOf(obj("id" to "continue", "question" to "继续执行吗？",
                "options" to listOf(obj("label" to "继续")))))))

        private suspend fun harnessDurable(sequence: Int, kind: String, vararg data: Pair<String, Any?>) =
            harness("session/follow", durableFrame(sequence, kind, *data))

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

        fun textArchive(sequence: Int) = durableFrame(
            sequence, "assistant/message", "turn" to 1, "step" to 1, "message" to obj(
                "id" to "final-after-decision", "role" to "assistant", "content" to listOf(
                    obj("type" to "text", "text" to "请确认"),
                    obj("type" to "text", "text" to "新答复"),
                ),
            ),
        )

        fun attemptArchive(sequence: Int) = durableFrame(
            sequence, "assistant/message", "turn" to 1, "step" to 1, "message" to obj(
                "id" to "joined-reply", "role" to "assistant", "content" to listOf(
                    obj("type" to "text", "text" to "先核对。"),
                    obj("type" to "tool_use", "id" to "before", "name" to "read"),
                    obj("type" to "tool_result", "callId" to "before", "output" to "完成"),
                    obj("type" to "tool_use", "id" to "after", "name" to "read"),
                    obj("type" to "text", "text" to "最终答复"),
                ),
            ),
        )

        fun durableFrame(sequence: Int, kind: String, vararg data: Pair<String, Any?>) =
            obj("type" to "event", "event" to obj(
                "seq" to sequence, "time" to 10, "type" to kind, "data" to obj(*data),
            ))
    }
}
