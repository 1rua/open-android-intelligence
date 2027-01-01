package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpHistoryTurnBoundaryRepositoryTest {
    private val session = RemoteLocalIds.encode(ACP_FIXTURE_SESSION)

    @Test fun `首屏已返回但仍在核对本机历史时不提前派发`() = runTest {
        val checking = CompletableDeferred<Unit>()
        val mirror = CompletableDeferred<Boolean>()
        val host = AcpPromptInteropTest.Host("antigravity")
        val carrier = AcpSessionCarrier(host, host.backend)
        val local = RemoteLocalIds.encode("history")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            hasMirroredHistory = { checking.complete(Unit); mirror.await() })
        try {
            val opening = async { repository.readRecentHistory(local) }
            checking.await()
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("sent"), "续发"))
            runCurrent()
            val duringRead = host.prompts.size
            mirror.complete(false)
            opening.await()
            runCurrent()
            assertEquals(0, duringRead)
            assertEquals(1, host.prompts.size)
        } finally {
            mirror.complete(false)
            repository.close()
        }
    }

    @Test fun `续发等首屏回放后用刚读到的最后一条归档作为派发边界`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = AcpPromptInteropTest.Host("opencode").apply {
            historyReady = gate
            historyRecords = listOf(record(8, "user", "上轮提问"), record(9, "assistant", "上轮回复"))
            promptEchoes = listOf(user("current", "续发"), assistant("本轮回复"))
        }
        val carrier = AcpSessionCarrier(host, host.backend)
        val local = RemoteLocalIds.encode("history")
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            onEvent = { _, event -> events += event })
        try {
            val opening = async { repository.readRecentHistory(local) }
            host.historyStarted.await()
            repository.submitMessage(local, OutgoingMessage(ClientMessageId("sent"), "续发"))
            runCurrent()
            assertTrue(host.prompts.isEmpty())
            gate.complete(Unit)
            val page = opening.await()
            assertEquals(false, page.hasCompleteHistory)
            assertEquals(listOf(8L, 9L), page.messages.map { it.historySequence })
            runCurrent()
            val rows = events.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .map { it.message }.associateBy { it.id }.values
            assertEquals(listOf("续发", "本轮回复"), rows.map { it.body() })
            assertEquals(listOf(9L, 9L), rows.map { it.sentAfterSequence })
        } finally {
            gate.complete(Unit)
            repository.close()
        }
    }

    private fun record(seq: Int, role: String, text: String): JsonValue {
        val source = obj("kind" to if (role == "user") "user" else "model")
        val message = obj("id" to "opencode-history:history:$seq", "role" to role, "source" to source,
            "content" to listOf(obj("type" to "text", "text" to text, "source" to source)))
        return obj("type" to "event", "event" to obj("seq" to seq, "type" to "$role/message",
            "data" to obj("turn" to 2, "message" to message)))
    }

    @Test fun `历史回放的隐藏用户分片划分两轮且保留上一轮的工具结果`() = runTest {
        val boundary = frame(user("u2", "隐藏输入", hidden = true))
        assertHiddenBoundary(boundary)
    }

    @Test fun `历史回放的隐藏通知也可划分两轮`() = runTest {
        assertHiddenBoundary(frame(user("u2", "隐藏输入"), paramsHidden = true))
    }

    @Test fun `历史回放的隐藏原生帧也可划分两轮`() = runTest {
        assertHiddenBoundary(frame(user("u2", "隐藏输入"), hidden = true))
    }

    @Test fun `历史回放的无来源用户分片和无消息编号仍可划分两轮`() = runTest {
        assertHiddenBoundary(frame(user(null, "来源未核验", source = null)))
    }

    @Test fun `隐藏用户通知两侧引用同一显式轮次时仍保留回复的分段边界`() = runTest {
        assertSharedTurnBoundary(user("u2", "隐藏输入", hidden = true))
    }

    @Test fun `可信用户分片净化后为空时仍要隔开同一轮次两侧的执行步骤`() = runTest {
        assertSharedTurnBoundary(user("u2", "   "))
        assertSharedTurnBoundary(user("u2", "<system-reminder>hidden</system-reminder>"))
    }

    private suspend fun TestScope.assertSharedTurnBoundary(separator: JsonValue) {
        val turnId = "shared-turn"
        val records = listOf(
            frame(user("u1", "第一次提问"), turnId = turnId),
            frame(obj("sessionUpdate" to "agent_thought_chunk", "delta" to "第一轮思考"), turnId = turnId),
            frame(assistant("第一轮回答"), turnId = turnId),
            frame(separator, turnId = turnId),
            frame(obj("sessionUpdate" to "agent_thought_chunk", "delta" to "第二轮思考"), turnId = turnId),
            frame(assistant("第二轮回答"), turnId = turnId),
        )
        withRepository(records) { repository, _, _ ->
            val rows = repository.readRecentHistory(session).messages
            assertEquals(listOf("user", "assistant", "assistant"), rows.map { it.sender })
            val replies = rows.drop(1)
            assertEquals(listOf("第一轮回答", "第二轮回答"), replies.map { it.body() })
            assertEquals(listOf("第一轮思考", "第二轮思考"), replies.map { it.reasoning.single().text })
            assertEquals(listOf(turnId, turnId), replies.map { it.generationId })
            assertEquals(listOf(true, false), replies.map { it.endsExecutionSegment })
        }
    }

    @Test fun `相同消息编号的迟到隐藏分片和其他会话的通知不会再分轮`() = runTest {
        val records = listOf(
            frame(user("u1", "第一次提问")), frame(assistant("第一轮回答")),
            frame(user("u2", "隐藏输入", hidden = true)),
            frame(user("u2", "第二次")), frame(user("u2", "提问")),
            frame(assistant("第二轮")), frame(user("u2", "隐去的后缀", hidden = true)),
            frame(user("u1", "上一轮迟到的分片", hidden = true)),
            frame(user("另一个消息", "其他会话输入"), hidden = true, nativeSession = "other-session"),
            frame(assistant("回答")),
        )
        withRepository(records) { repository, _, _ ->
            val rows = repository.readRecentHistory(session).messages
            assertEquals(listOf("第一次提问", "第一轮回答", "第二次提问", "第二轮回答"), rows.map { it.body() })
        }
    }

    @Test fun `实时生成期间过滤隐藏用户通知并重读历史仍连续展示同一条回复`() = runTest {
        val hidden = frame(user("u2", "隐藏输入", hidden = true))
        withRepository(listOf(hidden)) { repository, channel, observed ->
            repository.readRecentHistory(session)
            emitFrame(channel, frame(assistant("第一段")))
            assertTrue(repository.readRecentHistory(session).messages.isEmpty())
            val frames = listOf(
                hidden, frame(user("u3", "隐藏通知"), paramsHidden = true), frame(assistant("第二段")),
                frame(obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn")),
            )
            for (frame in frames) emitFrame(channel, frame)
            val rows = observed.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().map { it.message }
                .associateBy { it.id }.values
            assertEquals("第一段第二段", rows.single().body())
            assertEquals("CONFIRMED", rows.single().state)
        }
    }

    @Test fun `重读旧轮的空白用户分片和回复不会打断或污染实时段`() = runTest {
        val records = listOf(
            frame(user("past", "  ")), frame(assistant("旧轮回答")),
            frame(obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn")),
        )
        withRepository(records) { repository, channel, observed ->
            repository.readRecentHistory(session)
            emitFrame(channel, frame(assistant("实时开头")))
            val replay = repository.readRecentHistory(session)
            assertEquals(listOf("旧轮回答"), replay.messages.map { it.body() })
            emitFrame(channel, frame(assistant("实时结尾")))
            emitFrame(channel, frame(obj("sessionUpdate" to "prompt_completed", "stopReason" to "end_turn")))
            val rows = observed.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>()
                .map { it.message }.associateBy { it.id }.values
            assertEquals("实时开头实时结尾", rows.single().body())
            assertEquals("CONFIRMED", rows.single().state)
            assertEquals(false, rows.single().endsExecutionSegment)
        }
    }

    private suspend fun TestScope.assertHiddenBoundary(hidden: JsonValue) {
        val records = listOf(
            frame(user("u1", "第一次提问")),
            frame(obj("sessionUpdate" to "tool_call", "toolCallId" to "read", "title" to "读取样例", "status" to "in_progress")),
            frame(assistant("第一轮回答")), hidden, frame(assistant("第二轮回答")),
            frame(obj("sessionUpdate" to "tool_call_update", "toolCallId" to "read", "status" to "completed", "output" to "已读取")),
        )
        withRepository(records) { repository, _, _ ->
            val rows = repository.readRecentHistory(session).messages
            assertEquals(listOf("第一次提问", "第一轮回答", "第二轮回答"), rows.map { it.body() })
            assertEquals(listOf("user", "assistant", "assistant"), rows.map { it.sender })
            val firstAnswer = rows[1]
            val secondAnswer = rows[2]
            assertNotEquals(firstAnswer.generationId, secondAnswer.generationId)
            assertEquals(listOf("CONFIRMED", "CONFIRMED"), listOf(firstAnswer.state, secondAnswer.state))
            val tool = firstAnswer.executionSteps.single()
            assertEquals("read", tool.stepId)
            assertEquals(NativeExecutionStatus.COMPLETED, tool.status)
            assertEquals("已读取", tool.output)
            assertTrue(secondAnswer.executionSteps.isEmpty())
        }
    }

    private suspend fun TestScope.withRepository(
        records: List<JsonValue>,
        verify: suspend (RemoteConversationRepository, AcpHistoryTestChannel, List<VerifiedConversationEvent>) -> Unit,
    ) {
        val channel = AcpHistoryTestChannel(obj("events" to records, "running" to false), backend = "opencode")
        val carrier = AcpSessionCarrier(channel, "opencode")
        val events = mutableListOf<VerifiedConversationEvent>()
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { session },
            onEvent = { _, event -> events += event })
        try {
            verify(repository, channel, events)
        } finally {
            repository.close()
        }
    }

    private fun TimelineMessage.body(): String = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

    private suspend fun TestScope.emitFrame(channel: AcpHistoryTestChannel, frame: JsonValue) {
        channel.events.emit(RemoteRpcEvent("agent.acp.frame", obj("streamId" to channel.streamOpenIds.single(), "frame" to frame)))
        runCurrent()
    }

    private fun assistant(text: String) = obj("sessionUpdate" to "agent_message_chunk",
        "content" to obj("type" to "text", "text" to text))

    private fun user(id: String?, text: String, hidden: Boolean = false, source: String? = "user") = obj(
        "sessionUpdate" to "user_message_chunk", "messageId" to id,
        "content" to obj("type" to "text", "text" to text, "hidden" to hidden,
            "source" to source?.let { obj("kind" to it) }),
    )

    private fun frame(
        update: JsonValue, hidden: Boolean = false, paramsHidden: Boolean = false,
        nativeSession: String = ACP_FIXTURE_SESSION, turnId: String? = null,
    ) = obj(
        "method" to "session/update", "hidden" to hidden,
        "params" to obj("sessionId" to nativeSession, "update" to update, "hidden" to paramsHidden, "turnId" to turnId),
    )
}
