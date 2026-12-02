package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CursorQuestionStartupTest {
    @Test fun `收件箱交接完成前不开会话流，已结束的问题不会重新下发`() = checkStartup(available = true)

    @Test fun `旧 Host 的收件箱读取不可用仍可打开会话流`() = checkStartup(available = false)

    private fun checkStartup(available: Boolean) = runTest {
        val channel = Channel()
        val carrier = AcpSessionCarrier(channel, "cursor")
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
            channel.scope.hostDeviceId, BackendId(carrier.backend), "workspace")
        val conversationId = RemoteLocalIds.encode(SESSION)
        val repository = RemoteConversationRepository(
            carrier, RemoteWorkspace(AgentEndpoint(key, "工作区"), "/workspace"), backgroundScope, { conversationId },
        )
        try {
            val cards = repository.observeAgentQuestions(conversationId) as StateFlow<List<AgentQuestionCard>>
            val opening = async { repository.timeline(conversationId, PageRequest()) }
            runCurrent()
            assertEquals(listOf("attention.follow"), channel.calls)
            assertFalse(opening.isCompleted)
            assertTrue(cards.value.isEmpty())

            // 切换工作区时，宿主可以在收件箱响应前消费上一端的待答请求。
            channel.hostPending = false
            if (available) channel.baseline.complete(obj("revision" to 10L, "items" to emptyList<JsonValue>()))
            else channel.baseline.completeExceptionally(RemoteRpcException("FEATURE_NOT_SUPPORTED"))
            opening.await()
            assertTrue(channel.calls.contains("agent.acp.stream.open"))
            assertTrue(cards.value.isEmpty())
        } finally {
            repository.close()
        }
    }

    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.cursor.v1", "attention.inbox.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<String>()
        val baseline = CompletableDeferred<JsonValue>()
        var hostPending = true

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method
            return when (method) {
                "attention.follow" -> baseline.await()
                "agent.acp.stream.open" -> {
                    if (hostPending) events.emit(RemoteRpcEvent("agent.acp.frame", obj(
                        "streamId" to params.requiredText("streamId"),
                        "frame" to obj("method" to "cursor/ask_question", "params" to obj(
                            "sessionId" to SESSION, "requestHandle" to "pending-1", "question" to "请填写代码格式",
                        )),
                    )))
                    JsonValue.JNull
                }
                "agent.acp.transfer.commit" -> obj("kind" to "inline", "response" to obj("events" to emptyList<JsonValue>()))
                else -> JsonValue.JNull
            }
        }
        override suspend fun close() = Unit
    }

    private companion object {
        const val SESSION = "cursor-thread"
    }
}
