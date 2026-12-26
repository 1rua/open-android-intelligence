package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlin.test.assertFails
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCarrierProtocolTest {
    private class Channel(extraCapabilities: Set<String> = emptySet()) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("harness.remote.v3", "codex.appserver.v1", "agent.acp.v1", "agent.acp.hermes.v1") + extraCapabilities
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<Pair<String, JsonValue.JObject>>()
        var result: suspend (String, JsonValue.JObject) -> JsonValue = { _, _ -> obj() }
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method to params
            return result(method, params)
        }
        override suspend fun close() = Unit
    }

    private val text = listOf(obj("type" to "text", "text" to "说明"))
    private val image = listOf(obj("type" to "image", "mimeType" to "image/png", "data" to "AA=="))

    @Test fun `ACP 在派发前拒绝非法请求标识和超长正文`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        for (id in listOf("", " ", "a".repeat(129), "a\rb", "a\nb", "a\u0000")) {
            val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", id, text) }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        }
        val tooLong = obj("type" to "text", "text" to "字".repeat(262_145))
        val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", "id", listOf(tooLong)) }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertTrue(channel.calls.isEmpty())
    }

    @Test fun `ACP 接受加载结果显式空身份并保留原会话校验`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        channel.result = { _, params -> when (params.text("method")) {
            "initialize" -> obj("capabilities" to obj("loadSession" to true))
            "session/load" -> obj("sessionId" to JsonValue.JNull)
            else -> error("意外请求")
        } }
        carrier.promptPreparation("existing")
        carrier.promptPreparation("existing")
        assertEquals(listOf("initialize", "session/load"), channel.calls.map { it.second.text("method") })
        channel.result = { _, _ -> obj("sessionId" to "different") }
        assertEquals("ACP_INVALID_SESSION", assertFailsWith<RemoteSessionException> {
            carrier.promptPreparation("other")
        }.code)
    }

    @Test fun `ACP 订阅结束与在途加载交错时同一会话不能并发加载`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        val release = CompletableDeferred<Unit>()
        var loads = 0
        channel.result = { _, params -> when (params.text("method")) {
            "initialize" -> obj("capabilities" to obj("loadSession" to true))
            "session/load" -> obj().also { loads++; release.await() }
            else -> obj()
        } }
        val first = async { carrier.promptPreparation("native") }
        runCurrent()
        assertEquals(1, loads)
        carrier.follow("native").first()
        val next = async { carrier.promptPreparation("native") }
        runCurrent()
        assertEquals(1, loads)
        release.complete(Unit)
        first.await()
        next.await()
        assertEquals(2, loads)
    }

    @Test fun `ACP 分片准备失败明确未发送且保留宿主错误`() = runTest {
        for (stage in listOf("open", "chunk")) {
            val channel = Channel()
            val carrier = AcpSessionCarrier(channel, "hermes")
            channel.result = { method, _ ->
                if (method.endsWith(".$stage")) throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
                obj()
            }
            val failure = assertFails { carrier.prompt("native", "id", image) }
            val status = (failure as? RemoteSessionException)?.deliveryOutcome ?: (failure as RemoteRpcException).deliveryOutcome
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, status)
            assertEquals("RPC_TIMEOUT", failure.conversationFailure()?.code)
            assertEquals("agent.acp.transfer.close", channel.calls.last().first)
            assertTrue(channel.calls.none { it.first.endsWith(".commit") })
        }
    }

    @Test fun `所有 ACP 后端的宿主提交找不到分片时提示词尚未发送`() = runTest {
        for (backend in listOf("hermes", "antigravity", "kimi", "opencode")) {
            val channel = Channel()
            channel.result = { method, _ ->
                if (method.endsWith(".commit")) throw RemoteRpcException("TRANSFER_NOT_FOUND", origin = RemoteRpcFailureOrigin.REMOTE)
                obj()
            }
            val failure = assertFailsWith<RemoteRpcException> { AcpSessionCarrier(channel, backend).prompt("native", "id", image) }
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
            assertEquals("TRANSFER_NOT_FOUND", failure.code)
        }
    }

    @Test fun `清理分片的网络异常不覆盖尚未提交的失败或已经收到的回执`() = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "hermes")
        var failOpen = true
        channel.result = { method, _ ->
            when {
                failOpen && method.endsWith(".open") -> throw IOException("open")
                method.endsWith(".close") -> throw IOException("close")
                method.endsWith(".commit") -> obj("kind" to "inline", "response" to obj("accepted" to true))
                else -> obj()
            }
        }
        val failure = assertFailsWith<RemoteSessionException> { carrier.prompt("native", "first", image) }
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
        assertEquals("open", failure.cause?.message)
        failOpen = false
        assertEquals(true, carrier.prompt("native", "second", image).flag("accepted"))
    }

    @Test fun `Codex 切回空线程时复用原生身份且按宿主限制读取首屏`() = runTest {
        val requests = mutableListOf<JsonValue>()
        val carrier = CodexSessionCarrier(CodexHistoryChannel { params ->
            requests += params
            obj("cursor" to -1, "records" to emptyList<JsonValue>(), "hasMore" to false)
        })
        repeat(2) {
            carrier.follow(CODEX_HISTORY_TEST_THREAD).first()
            val limit = if (it == 0) 500 else 0
            val page = carrier.history(CODEX_HISTORY_TEST_THREAD, PageRequest(limit = limit))
            assertTrue(page.historyAvailable && page.records.isEmpty())
        }
        assertEquals(listOf(200L, 1L), requests.map { it.number("maxMessages") })
    }

    @Test fun `Codex 读取历史及开流前校验线程标识`() = runTest {
        val channel = Channel()
        val carrier = CodexSessionCarrier(channel)
        for (blank in listOf("", "   ")) {
            assertFailsWith<RemoteSessionException> { carrier.history(blank, PageRequest()) }
            assertFailsWith<RemoteSessionException> { carrier.follow(blank).first() }
        }
        assertTrue(channel.calls.isEmpty())
    }
}
