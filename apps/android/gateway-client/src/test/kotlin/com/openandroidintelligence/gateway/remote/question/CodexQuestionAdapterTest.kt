package com.openandroidintelligence.gateway.remote.question

import com.openandroidintelligence.conversation.model.AgentQuestionAction
import com.openandroidintelligence.conversation.model.AgentQuestionAnswer
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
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

class CodexQuestionAdapterTest {
    private val host = Host()
    private val adapter = CodexQuestionAdapter("thread", host)
    private val answer = AgentQuestionAction.Answer(listOf(
        AgentQuestionAnswer("notes", listOf("A", "B"), "C"), AgentQuestionAnswer("target", listOf("Linux")),
    ))

    @Test fun `按题号提交答案，保留描述且不把选项外的值交给单选题`() = runTest {
        val offer = requireNotNull(adapter.acceptLive(obj("frame" to request())))
        assertEquals("turn", offer.turnId)
        val (target, notes) = offer.form.questions
        assertFalse(target.isSecret)
        assertTrue(notes.isSecret)
        assertEquals("Platform", target.title)
        assertEquals("Local", target.options.single().description)
        assertFalse(target.allowsCustom || target.multiple)
        assertTrue(notes.allowsCustom && notes.multiple)
        assertEquals("Notes", notes.title)
        val respond = requireNotNull(offer.respond)
        val invalid = AgentQuestionAction.Answer(listOf(AgentQuestionAnswer("target", customText = "Other"), answer.answers.first()))
        assertEquals(RemoteQuestionResult.UNSUPPORTED_ANSWER, respond(invalid))
        assertTrue(host.calls.isEmpty())
        assertEquals(RemoteQuestionResult.ANSWERED, respond(answer))
        assertEquals("codex.app.respond" to obj("requestHandle" to "handle", "decision" to "accept",
            "result" to obj("answers" to obj("target" to obj("answers" to listOf("Linux")),
                "notes" to obj("answers" to listOf("A", "B", "C"))))), host.calls.single())
    }

    @Test fun `拒绝缺失或冲突的会话身份，兼容仅带 sessionId 的请求与取消`() = runTest {
        assertNull(adapter.acceptLive(request("threadId" to "another")))
        assertNull(adapter.acceptLive(request("sessionId" to "thread", "threadId" to "another")))
        assertNull(adapter.acceptLive(request("threadId" to null)))
        val offer = requireNotNull(adapter.acceptLive(request("sessionId" to "thread")))
        assertEquals(RemoteQuestionResult.CANCELLED, requireNotNull(offer.respond)(AgentQuestionAction.Cancel))
        assertEquals("codex.app.respond" to obj("requestHandle" to "handle", "decision" to "decline"), host.calls.single())
    }

    @Test fun `区分旧宿主明确拒收与回执未知，绝不降级成二元批准`() = runTest {
        val respond = requireNotNull(adapter.acceptLive(request())?.respond)
        val errors = mapOf(
            "INVALID_MESSAGE" to RemoteQuestionResult.UNSUPPORTED_ANSWER,
            "BAD_ANSWER" to RemoteQuestionResult.UNSUPPORTED_ANSWER,
            "METHOD_NOT_ALLOWED" to RemoteQuestionResult.CLOSED,
            "APPROVAL_UNSUPPORTED" to RemoteQuestionResult.UNSUPPORTED_ANSWER,
            "NOT_IMPLEMENTED" to RemoteQuestionResult.UNSUPPORTED_ANSWER,
            "CODEX_APPROVAL_NOT_FOUND" to RemoteQuestionResult.CLOSED,
            "CODEX_CONNECTION_CLOSED" to RemoteQuestionResult.CLOSED,
        )
        errors.forEach { (code, expected) ->
            host.result = { throw RemoteRpcException("RPC_FAILED", diagnostic = RemoteRpcDiagnostic(code, obj())) }
            assertEquals(code, expected, respond(answer))
            host.result = { obj("ok" to false, "error" to obj("code" to code)) }
            assertEquals(code, expected, respond(answer))
        }
        host.result = { throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN) }
        assertEquals(RemoteQuestionResult.UNKNOWN, respond(answer))
        host.result = { obj("resolved" to false) }
        assertEquals(RemoteQuestionResult.UNKNOWN, respond(answer))
        assertEquals(16, host.calls.size)
        assertTrue(host.calls.all { it.second.field("result") != null })
    }

    private fun request(vararg ids: Pair<String, String?>) = obj("method" to "item/tool/requestUserInput",
        "params" to obj(*(if (ids.isEmpty()) arrayOf("threadId" to "thread") else ids),
            "requestHandle" to "handle", "itemId" to "item", "turnId" to "turn", "questions" to listOf(
                obj("id" to "target", "header" to "Platform", "question" to "Target?", "isOther" to false, "isSecret" to false,
                    "options" to listOf(obj("label" to "Linux", "description" to "Local"))),
                obj("id" to "notes", "title" to "Notes", "prompt" to "More?", "isOther" to true, "isSecret" to true,
                    "multiSelect" to true, "options" to listOf(obj("label" to "A"), obj("label" to "B"))),
            )))

    private class Host : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "link", 1)
        override val capabilities = setOf("codex.appserver.v1")
        override val events = emptyFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var result: () -> JsonValue = { obj("resolved" to true) }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return result()
        }

        override suspend fun close() = Unit
    }
}
