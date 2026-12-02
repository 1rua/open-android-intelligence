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

    @Test fun `attention remove 与 live key 对齐，仅报告关闭`() {
        val offer = requireNotNull(CursorQuestionAdapter(SESSION, Channel()).acceptLive(request()))
        val remove = obj("type" to "remove", "revision" to 3, "itemId" to "acp:cursor:approval:$HANDLE")
        val ended = RemoteQuestionUpdate.Ended(offer.key, AgentQuestionState.CLOSED)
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

    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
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

        fun request(session: String = SESSION, handle: String = HANDLE) = obj(
            "method" to "cursor/ask_question",
            "params" to obj("sessionId" to session, "requestHandle" to handle, "title" to "选择部署方式",
                "questions" to listOf(obj("id" to "platforms", "prompt" to "支持哪些平台？", "header" to "目标",
                    "detail" to "可补充解释", "allowMultiple" to true,
                    "options" to listOf(obj("id" to "linux", "label" to "Linux"), obj("id" to "mac", "label" to "macOS"))))),
        )
    }
}
