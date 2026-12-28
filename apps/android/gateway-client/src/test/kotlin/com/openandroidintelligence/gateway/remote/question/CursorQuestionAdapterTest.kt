package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CursorQuestionAdapterTest {
    @Test fun `原生提问保留字符串选项和多选标记并用原句柄提交`() = runTest {
        val channel = Channel()
        // 真实工具参数包含字符串数组，传输层的请求句柄须由宿主另行提供。
        val questions = listOf(obj("question" to "选哪些？", "is_multi_select" to true, "options" to listOf("甲", "乙")))
        for (backend in listOf("antigravity", "other")) {
            val adapter = AcpQuestionAdapter(backend, SESSION, channel)
            val params = obj("sessionId" to SESSION, "backend" to backend, "questions" to questions)
            assertNull(adapter.acceptLive(obj("method" to "ask_question", "params" to params)))
            val request = obj("sessionId" to SESSION, "backend" to backend, "requestHandle" to HANDLE, "questions" to questions)
            val offer = requireNotNull(adapter.acceptLive(obj("method" to "ask_question", "params" to request)))
            val question = offer.form.questions.single()
            assertTrue(question.multiple)
            assertEquals(listOf("甲", "乙"), question.options.map { it.title })
            val selected = AgentQuestionAnswer(question.id, question.options.map { it.id })
            assertEquals(RemoteQuestionResult.ANSWERED, requireNotNull(offer.respond)(AgentQuestionAction.Answer(listOf(selected))))
            assertEquals("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "allow-once",
                "result" to obj("answers" to listOf(obj("id" to "q-1", "selected" to listOf("甲", "乙"))))), channel.calls.last())
        }
    }

    @Test fun `ACP 不限后端，各提问入口均保留自定义输入与原始选项身份`() = runTest {
        val methods = listOf("cursor/ask_question", "session/ask_question", "ask_question", "user-questions/request",
            "item/tool/requestUserInput")
        val channel = Channel()
        val adapter = AcpQuestionAdapter("antigravity", SESSION, channel)
        for (method in methods) {
            val body = obj("questions" to listOf(
                obj("prompt" to "目标", "options" to listOf(obj("id" to "one", "label" to "第一项")), "isOther" to false),
                obj("id" to "notes", "question" to "备注", "options" to null, "isSecret" to true),
            ))
            val params = obj("sessionId" to SESSION, "requestHandle" to method, "request" to body)
            val card = requireNotNull(adapter.acceptLive(obj("method" to method, "params" to params)))
            assertEquals("acp:antigravity:approval:$method", card.key)
            val (choice, text) = card.form.questions
            assertFalse(choice.allowsCustom || choice.multiple)
            assertFalse(choice.isSecret)
            assertTrue(text.isSecret)
            assertTrue(text.allowsCustom)
            val answer = AgentQuestionAction.Answer(listOf(
                AgentQuestionAnswer(choice.id, listOf("one")), AgentQuestionAnswer(text.id, customText = "补充说明"),
            ))
            assertEquals(RemoteQuestionResult.ANSWERED, requireNotNull(card.respond)(answer))
            assertEquals("allow-once", channel.calls.last().second.text("decision"))
            val remove = obj("event" to "attention.follow.event", "data" to obj("type" to "remove", "itemId" to card.key))
            assertNull(acpQuestionRemoval("other", remove))
            assertEquals(card.key, acpQuestionRemoval("antigravity", remove)?.key)
        }
    }

    @Test fun `ACP 拒绝错后端和冲突会话的请求`() {
        val adapter = AcpQuestionAdapter("pi", SESSION, Channel())
        fun frame(extra: Pair<String, Any>) = obj("method" to "ask_question", "params" to obj(
            "sessionId" to SESSION, "requestHandle" to HANDLE, "question" to "继续？", extra,
        ))
        assertEquals(true, adapter.acceptLive(frame("isSecret" to true))?.form?.questions?.single()?.isSecret)
        assertEquals("turn_a", adapter.acceptLive(frame("turnId" to "turn_a"))?.turnId)
        assertNull(adapter.acceptLive(frame("turnId" to " ")))
        assertNull(adapter.acceptLive(frame("turnId" to 1)))
        assertNull(adapter.acceptLive(frame("backend" to "other")))
        assertNull(adapter.acceptLive(frame("threadId" to "other")))
    }

    @Test fun `首发顶层文本问题显示自由输入并通过 response 回传`() = runTest {
        val channel = Channel()
        val offer = requireNotNull(CursorQuestionAdapter(SESSION, channel).acceptLive(textRequest()))
        val question = offer.form.questions.single()
        assertEquals("是否继续？", question.prompt)
        assertTrue(offer.canSubmit && offer.canCancel && question.allowsCustom)
        assertTrue(question.options.isEmpty())

        val respond = requireNotNull(offer.respond)
        assertEquals(RemoteQuestionResult.UNSUPPORTED_ANSWER,
            respond(AgentQuestionAction.Answer(listOf(AgentQuestionAnswer(question.id, customText = "  ")))))
        assertTrue(channel.calls.isEmpty())

        assertEquals(RemoteQuestionResult.ANSWERED,
            respond(AgentQuestionAction.Answer(listOf(AgentQuestionAnswer(question.id, customText = "继续处理")))))
        assertEquals("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "allow-once",
            "result" to obj("response" to "继续处理")), channel.calls.single())
    }

    @Test fun `断线重发顶层文本问题时沿用卡片身份并经当前连接作答`() = runTest {
        val original = Channel()
        val reconnected = Channel(generation = 2)
        val first = requireNotNull(CursorQuestionAdapter(SESSION, original)
            .acceptLive(obj("streamId" to "s-a", "frame" to textRequest())))
        val replay = requireNotNull(CursorQuestionAdapter(SESSION, reconnected)
            .acceptLive(obj("streamId" to "s-b", "frame" to textRequest())))
        assertEquals(first.key, replay.key)
        assertEquals(first.form, replay.form)

        val question = replay.form.questions.single()
        val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer(question.id, customText = "是")))
        assertEquals(RemoteQuestionResult.ANSWERED, requireNotNull(replay.respond)(answer))
        assertEquals("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "allow-once",
            "result" to obj("response" to "是")), reconnected.calls.single())
        assertTrue(original.calls.isEmpty())
    }

    @Test fun `顶层文本和结构化题目并存时采用结构化答案`() = runTest {
        val channel = Channel()
        val frame = obj("method" to "cursor/ask_question", "params" to obj(
            "sessionId" to SESSION, "requestHandle" to HANDLE, "question" to "需要确认",
            "questions" to listOf(obj("id" to "target", "prompt" to "确认什么？")),
        ))
        val offer = requireNotNull(CursorQuestionAdapter(SESSION, channel).acceptLive(frame))
        val answer = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("target", customText = "执行目标")))
        assertEquals("确认什么？", offer.form.questions.single().prompt)
        assertEquals(RemoteQuestionResult.ANSWERED, requireNotNull(offer.respond)(answer))
        assertEquals("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "allow-once",
            "result" to obj("answers" to listOf(obj("id" to "target", "selected" to emptyList<String>(),
                "custom" to "执行目标")))), channel.calls.single())
    }

    @Test fun `保留表单信息并把选项身份编码成协议标签`() = runTest {
        val channel = Channel()
        val offer = requireNotNull(CursorQuestionAdapter(SESSION, channel).acceptLive(obj("frame" to request())))
        assertTrue(offer.canSubmit && offer.canCancel)
        assertFalse(offer.managedByProjection || offer.nextTurn)
        assertEquals("选择部署方式", offer.form.title)
        val question = offer.form.questions.single()
        assertEquals("目标", question.title)
        assertEquals("可补充解释", question.detail)
        assertTrue(question.multiple)
        assertEquals(listOf("linux", "mac"), question.options.map { it.id })

        val answers = listOf(AgentQuestionAnswer("platforms", listOf("linux", "mac"), "先验证 Linux"))
        assertEquals(RemoteQuestionResult.ANSWERED, requireNotNull(offer.respond)(AgentQuestionAction.Answer(answers)))
        assertEquals(listOf("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "allow-once",
            "result" to obj("answers" to listOf(obj("id" to "platforms", "selected" to listOf("Linux", "macOS"),
                "custom" to "先验证 Linux"))))), channel.calls)
    }

    @Test fun `独立取消使用 cancel 决策并要求 resolved 回执`() = runTest {
        val channel = Channel()
        val adapter = CursorQuestionAdapter(SESSION, channel)
        val offer = requireNotNull(adapter.acceptLive(request()))
        assertEquals(RemoteQuestionResult.CANCELLED, requireNotNull(offer.respond)(AgentQuestionAction.Cancel))
        assertEquals("agent.acp.respond" to obj("requestHandle" to HANDLE, "decision" to "cancel"), channel.calls.single())

        channel.receipt = { obj("resolved" to false) }
        val next = requireNotNull(adapter.acceptLive(request(handle = "另一个请求")))
        assertEquals(RemoteQuestionResult.UNKNOWN, requireNotNull(next.respond)(AgentQuestionAction.Cancel))
    }

    @Test fun `attention remove 与 live key 对齐，仅暂时撤下卡片`() {
        val offer = requireNotNull(CursorQuestionAdapter(SESSION, Channel()).acceptLive(request()))
        val remove = obj("type" to "remove", "revision" to 3, "itemId" to "acp:cursor:approval:$HANDLE")
        val ended = RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.CLOSED, recoverable = true)
        assertEquals(ended, cursorQuestionRemoval(remove))
        assertEquals(ended, cursorQuestionRemoval(obj("event" to "attention.follow.event", "data" to remove)))
        assertNull(cursorQuestionRemoval(obj("type" to "remove", "itemId" to "acp:hermes:approval:$HANDLE")))
        assertNull(cursorQuestionRemoval(obj("type" to "remove", "itemId" to "acp:cursor:approval:")))
    }

    @Test fun `只消费当前会话的 Cursor 问答并拒绝无法编码的选择`() = runTest {
        val channel = Channel()
        val adapter = CursorQuestionAdapter(SESSION, channel)
        assertNull(adapter.acceptLive(request(session = "其他会话")))
        assertNull(adapter.acceptLive(obj("method" to "session/request_permission", "params" to request().field("params"))))
        val offer = requireNotNull(adapter.acceptLive(request()))
        assertEquals(RemoteQuestionResult.UNSUPPORTED_ANSWER,
            requireNotNull(offer.respond)(AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("platforms", listOf("Linux"))))))
        assertTrue(channel.calls.isEmpty())
    }

    @Test fun `区分未发送、未确认拒绝和已失效的句柄`() = runTest {
        val channel = Channel()
        val adapter = CursorQuestionAdapter(SESSION, channel)
        val scenarios = listOf(
            Triple("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT, RemoteQuestionResult.RETRY),
            Triple("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteQuestionResult.UNKNOWN),
            Triple("RPC_FAILED", RemoteDeliveryOutcome.REJECTED, RemoteQuestionResult.UNKNOWN),
            Triple("CURSOR_APPROVAL_NOT_FOUND", RemoteDeliveryOutcome.REJECTED, RemoteQuestionResult.CLOSED),
        )
        for ((code, delivery, expected) in scenarios) {
            channel.receipt = { throw RemoteRpcException(code, delivery) }
            val offer = requireNotNull(adapter.acceptLive(request(handle = code)))
            assertEquals(code, expected, requireNotNull(offer.respond)(AgentQuestionAction.Cancel))
        }
    }

    private class Channel(generation: Long = 1) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection-$generation", generation)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.cursor.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var receipt: () -> JsonValue = { obj("resolved" to true) }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return receipt()
        }

        override suspend fun close() = Unit
    }

    private companion object {
        const val SESSION = "cursor-session"
        const val HANDLE = "req-1"

        fun textRequest() = obj(
            "method" to "cursor/ask_question",
            "params" to obj("sessionId" to SESSION, "requestHandle" to HANDLE, "upstreamMethod" to "cursor/ask_question",
                "question" to "是否继续？"),
        )

        fun request(session: String = SESSION, handle: String = HANDLE) = obj(
            "method" to "cursor/ask_question",
            "params" to obj("sessionId" to session, "requestHandle" to handle, "title" to "选择部署方式",
                "questions" to listOf(obj("id" to "platforms", "prompt" to "支持哪些平台？", "header" to "目标",
                    "detail" to "可补充解释", "allowMultiple" to true,
                    "options" to listOf(obj("id" to "linux", "label" to "Linux"), obj("id" to "mac", "label" to "macOS"))))),
        )
    }
}
