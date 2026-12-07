package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteInterruptWireTest {
    @Test fun acpSendsOnlyTheNativeSessionIdForEachBackend() = runTest {
        for (backend in listOf("cursor", "opencode", "pi", "claude", "hermes", "antigravity")) {
            val channel = InterruptChannel(setOf("agent.acp.v1", "agent.acp.$backend.v1")) { obj() }
            val sessionId = "$backend-native-session"
            assertEquals(obj(), AcpSessionCarrier(channel, backend).interrupt(sessionId, "local-generation"))
            assertEquals(Call("agent.acp.call", obj(
                "method" to "session/cancel", "params" to obj("sessionId" to sessionId),
            ), 30_000), channel.calls.single())
        }
    }

    @Test fun harnessSendsSessionCancelAndReturnsItsAcceptanceReceipt() = runTest {
        val receipt = obj("accepted" to true)
        val channel = InterruptChannel { typertSuccess(typertSuccess(receipt)) }
        assertEquals(receipt, HarnessSessionCarrier(channel).interrupt("session-on-host", "local-generation"))
        assertEquals(Call("harness.remote.call", obj(
            "endpoint" to "session/cancel",
            "payload" to obj("args" to obj("request" to obj("sessionId" to "session-on-host"))),
        ), 30_000), channel.calls.single())
    }

    @Test fun harnessRequiresAnExplicitBooleanAcceptance() = runTest {
        val invalidReceipts = listOf(obj(), obj("accepted" to false), obj("accepted" to "true"))
        for (receipt in invalidReceipts) {
            val channel = InterruptChannel { typertSuccess(typertSuccess(receipt)) }
            val failure = assertFailsWith<RemoteSessionException> {
                HarnessSessionCarrier(channel).interrupt("session-on-host", "local-generation")
            }
            assertEquals("REMOTE_INVALID_RESPONSE", failure.code)
            assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
            assertEquals(1, channel.calls.size)
        }
    }

    @Test fun harnessPreservesAnExplicitHostRejection() = runTest {
        val channel = InterruptChannel {
            typertSuccess(obj("ok" to false, "error" to obj("code" to "session/not-found")))
        }
        val failure = assertFailsWith<RemoteSessionException> {
            HarnessSessionCarrier(channel).interrupt("session-on-host", "local-generation")
        }
        assertEquals("session/not-found", failure.code)
        assertEquals(RemoteDeliveryOutcome.REJECTED, failure.deliveryOutcome)
        assertEquals(1, channel.calls.size)
    }

    @Test fun codexInterruptUsesTheThreadIdAndTheTurnIdReturnedByStart() = runTest {
        val threadId = "01943210-4321-7000-8123-123456789abc"
        val channel = InterruptChannel { call ->
            when (call.params.text("method")) {
                "thread/resume" -> obj("thread" to obj("id" to threadId))
                "turn/start" -> obj("turn" to obj("id" to "01943210-4321-7000-8123-123456789def"))
                "turn/interrupt" -> obj()
                else -> error("收到未预期的 Codex 方法")
            }
        }
        val carrier = CodexSessionCarrier(channel)
        val result = carrier.prompt(threadId, "local-request", listOf(obj("type" to "text", "text" to "prompt")))
        val nativeTurnId = requireNotNull(result.at("turn")?.text("id"))
        assertEquals(obj(), carrier.interrupt(threadId, nativeTurnId))
        assertEquals(listOf("thread/resume", "turn/start", "turn/interrupt"), channel.calls.map { it.params.text("method") })
        assertEquals(Call("codex.app.call", obj(
            "method" to "turn/interrupt", "params" to obj(
                "threadId" to "01943210-4321-7000-8123-123456789abc",
                "turnId" to "01943210-4321-7000-8123-123456789def",
            ),
        ), 30_000), channel.calls.last())
    }

    @Test fun transportTimeoutIsPropagatedWithoutSendingAnotherStop() = runTest {
        val timeout = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
        val channel = InterruptChannel { throw timeout }
        val failure = assertFailsWith<RemoteRpcException> {
            CodexSessionCarrier(channel).interrupt("thread-on-host", "turn-on-host")
        }
        assertEquals(timeout, failure)
        assertEquals(1, channel.calls.size)
    }

    private fun typertSuccess(value: JsonValue): JsonValue = obj("ok" to true, "value" to value)

    private data class Call(val method: String, val params: JsonValue.JObject, val timeoutMs: Long)

    private class InterruptChannel(
        override val capabilities: Set<String> = setOf("harness.remote.v3", "codex.appserver.v1"),
        private val reply: (Call) -> JsonValue,
    ) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val events = emptyFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Call>()

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            val call = Call(method, params, timeoutMs)
            calls += call
            return reply(call)
        }

        override suspend fun close() = Unit
    }
}
