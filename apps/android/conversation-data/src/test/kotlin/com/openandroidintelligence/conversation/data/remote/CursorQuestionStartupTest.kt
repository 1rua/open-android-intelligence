package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.model.ConversationFailureException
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
import kotlinx.coroutines.test.TestScope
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

    @Test fun `Cursor 拒绝首次接管之后重试可打开原会话并恢复待答题`() = runTest {
        val channel = Channel()
        channel.ownedByAnotherClient = true
        channel.baseline.complete(obj("revision" to 10L, "items" to emptyList<JsonValue>()))
        val conversationId = RemoteLocalIds.encode(SESSION)
        val repository = repository(channel, conversationId)
        try {
            val cards = repository.observeAgentQuestions(conversationId) as StateFlow<List<AgentQuestionCard>>
            val failed = try {
                repository.timeline(conversationId, PageRequest())
                error("首端仍持有会话，应拒绝开流")
            } catch (cause: ConversationFailureException) {
                cause.failure
            }
            assertEquals("CURSOR_SESSION_OWNED", failed.code)
            assertTrue(cards.value.isEmpty())

            channel.ownedByAnotherClient = false
            repository.timeline(conversationId, PageRequest())
            runCurrent()
            assertEquals(2, channel.calls.count { it == "agent.acp.stream.open" })
            assertEquals(1, channel.calls.count { it == "attention.follow" })
            val (firstOpen, firstClose, secondOpen) = channel.streamCalls
            assertEquals("open", firstOpen.first)
            assertEquals("close" to firstOpen.second, firstClose)
            assertEquals("open", secondOpen.first)
            assertTrue(firstOpen.second != secondOpen.second)
            assertEquals(AgentQuestionState.PENDING, cards.value.single().state)
            assertEquals("请填写代码格式", cards.value.single().form.questions.single().prompt)
        } finally {
            repository.close()
        }
    }

    private fun checkStartup(available: Boolean) = runTest {
        val channel = Channel()
        val conversationId = RemoteLocalIds.encode(SESSION)
        val repository = repository(channel, conversationId)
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

    private fun TestScope.repository(channel: Channel, conversationId: String): RemoteConversationRepository {
        val carrier = AcpSessionCarrier(channel, "cursor")
        val key = EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin), channel.scope.accountId,
            channel.scope.hostDeviceId, BackendId(carrier.backend), "workspace")
        return RemoteConversationRepository(
            carrier, RemoteWorkspace(AgentEndpoint(key, "工作区"), "/workspace"), backgroundScope, { conversationId },
        )
    }

    private class Channel : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
        override val capabilities = setOf("agent.acp.v1", "agent.acp.cursor.v1", "attention.inbox.v1")
        override val events = MutableSharedFlow<RemoteRpcEvent>()
        val calls = mutableListOf<String>()
        val streamCalls = mutableListOf<Pair<String, String>>()
        val baseline = CompletableDeferred<JsonValue>()
        var hostPending = true
        var ownedByAnotherClient = false

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            calls += method
            return when (method) {
                "attention.follow" -> baseline.await()
                "agent.acp.stream.open" -> {
                    streamCalls += "open" to params.requiredText("streamId")
                    if (ownedByAnotherClient) throw RemoteRpcException("CURSOR_SESSION_OWNED")
                    if (hostPending) events.emit(RemoteRpcEvent("agent.acp.frame", obj(
                        "streamId" to params.requiredText("streamId"),
                        "frame" to obj("method" to "cursor/ask_question", "params" to obj(
                            "sessionId" to SESSION, "requestHandle" to "pending-1", "question" to "请填写代码格式",
                        )),
                    )))
                    JsonValue.JNull
                }
                "agent.acp.stream.close" -> {
                    streamCalls += "close" to params.requiredText("streamId")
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
