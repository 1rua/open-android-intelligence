package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 故障发生在真实公开 call 封装之后：服务端执行成功，客户端收不到结果。 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RemoteUnknownWireRecoveryTest {
    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("codex.appserver.v1", "agent.acp.v1", "agent.acp.hermes.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        var executions = 0
        val prompts = mutableListOf<JsonValue>()
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method.endsWith(".stream.open") || method.endsWith(".stream.close")) return obj()
            val nativeMethod = params.text("method")
            if (nativeMethod == "thread/resume") return obj()
            if (nativeMethod == "initialize") return obj("capabilities" to obj("loadSession" to false))
            if (nativeMethod == "turn/start" || nativeMethod == "session/prompt") {
                prompts += params
                executions++
                throw RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN)
            }
            error("意外公开调用：$method/$nativeMethod")
        }
        override suspend fun close() = Unit
    }
    @Test fun `Codex与ACP真实wire响应丢失不能用投影缺失判断未执行`() = runTest {
        for (backend in listOf("codex", "hermes")) {
            val channel = Channel()
            val carrier = if (backend == "codex") CodexSessionCarrier(channel) else AcpSessionCarrier(channel, backend)
            val endpoint = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), "account", "host", BackendId(backend), "workspace")
            val workspace = RemoteWorkspace(AgentEndpoint(endpoint, "工作区"), "/workspace")
            val local = RemoteLocalIds.encode("native-session")
            val original = ClientMessageId("original-request")
            val first = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
            first.submitMessage(local, OutgoingMessage(original, "执行一次")); runCurrent()
            assertEquals(1, channel.executions)
            assertEquals(GenerationState.OUTCOME_UNKNOWN, first.generationState.value)
            assertEquals("REMOTE_MESSAGE_QUERY_UNAVAILABLE", assertFailsWith<IOException> {
                first.queryMessage(local, original)
            }.message)
            first.close()
            val reopened = RemoteConversationRepository(carrier, workspace, backgroundScope, { local })
            assertEquals("REMOTE_MESSAGE_QUERY_UNAVAILABLE", assertFailsWith<IOException> {
                reopened.queryMessage(local, original)
            }.message)
            assertEquals(1, channel.executions)
            // ACP 的请求标识用于关联回显，回执丢失后仍不能据此再次派发。
            val promptParams = channel.prompts.single().at("params")
            assertNull(promptParams?.text("clientRequestId"))
            if (backend == "codex") assertNull(promptParams?.at("_meta"))
            else assertEquals("original-request", promptParams?.at("_meta")?.text("openandroidintelligence/clientRequestId"))
            reopened.close()
        }
    }
}
