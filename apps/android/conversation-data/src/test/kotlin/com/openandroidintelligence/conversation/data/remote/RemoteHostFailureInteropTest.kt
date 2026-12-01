package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteHostFailureInteropTest {
    /** 使用 Host 出站回归生成的帧。RPC ID 和时间用固定测试值，错误字段原样回放。 */
    @Test fun `Host ACP 与 Codex 的出站失败通过真实载体到达会话时间线`() = runTest {
        for (backend in listOf("cursor", "codex")) {
            val fixtureName = if (backend == "codex") "codex" else "acp"
            val frame = javaClass.classLoader!!.getResourceAsStream("remote-error-wire/$fixtureName.json")!!.bufferedReader().use { it.readText() }
                .let(RemoteWireJson::parse)
            val transport = HostFailureWire(frame)
            val channelScope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
            val channel = RemoteRpcSession(channelScope, setOf("agent.acp.v1", "agent.acp.cursor.v1", "codex.appserver.v1"), transport, backgroundScope)
            val carrier = if (backend == "codex") CodexSessionCarrier(channel) else AcpSessionCarrier(channel, backend)
            val endpoint = AgentEndpoint(EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channelScope.origin),
                channelScope.accountId, channelScope.hostDeviceId, BackendId(backend), "workspace"), "工作区")
            val session = RemoteLocalIds.encode("owned")
            val observed = mutableListOf<VerifiedConversationEvent>()
            val repository = RemoteConversationRepository(carrier, RemoteWorkspace(endpoint, "/fixture"), backgroundScope, { session },
                onEvent = { _, event -> observed += event })
            try {
                repository.submitMessage(session, OutgoingMessage(ClientMessageId("fixture"), "请求"))
                runCurrent()
                assertEquals(GenerationState.FAILED, repository.generationState.value)
                val detail = observed.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().single().message.failure!!
                assertEquals(ConversationFailureOrigin.REMOTE, detail.origin)
                assertEquals("Provider HTTP 429: rate limit exceeded\nRetry after 30 seconds.", detail.message)
                assertEquals(if (backend == "codex") "-32042" else "RATE_LIMITED", detail.code)
                assertEquals("rate_limit", detail.reason)
                assertTrue(detail.details.orEmpty().contains("模型请求额度已用完"))
                assertTrue(detail.rawText.orEmpty().contains("Provider returned a quota error."))
                if (backend == "codex") {
                    assertTrue(observed.none { it is VerifiedConversationEvent.MessageStatus })
                    assertEquals(detail, observed.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>().single().delivery.failure)
                } else {
                    assertEquals(detail, observed.filterIsInstance<VerifiedConversationEvent.MessageStatus>().last().failure)
                }
            } finally {
                repository.close()
                channel.close()
            }
        }
    }

    private class HostFailureWire(private val frame: JsonValue) : RemoteMessageTransport {
        private var receive: ((ByteArray) -> Unit)? = null
        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            receive = handler
            return AutoCloseable { receive = null }
        }
        override fun onClose(handler: (String) -> Unit) = AutoCloseable {}
        override suspend fun close() = Unit
        override suspend fun send(bytes: ByteArray) {
            val request = RemoteWireJson.decode(bytes)
            val id = request.requiredText("id")
            val payload = requireNotNull(request.at("payload"))
            val call = payload.at("params")?.text("method")
            if (call == "turn/start") {
                val error = requireNotNull(frame.at("payload")).objectValue()
                emit(envelope("rpc.error", JsonValue.JObject(error.fields.map { (key, value) ->
                    key to if (key == "requestId") JsonValue.JString(id) else value
                })))
                return
            }
            val result = if (call == "session/prompt") obj("accepted" to true, "stopReason" to "in_progress") else obj()
            emit(envelope("rpc.response", obj("requestId" to id, "result" to result)))
            if (call == "session/prompt") emit(frame)
        }
        private fun envelope(type: String, payload: JsonValue) = obj("v" to 1, "timestamp" to 1, "type" to type,
            "id" to "fixture-response", "payload" to payload)
        private fun emit(value: JsonValue) { receive?.invoke(Json.canonical(value).encodeToByteArray()) }
    }
}
