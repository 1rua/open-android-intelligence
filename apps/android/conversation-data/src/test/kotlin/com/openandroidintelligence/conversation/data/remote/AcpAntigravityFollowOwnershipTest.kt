package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailureException
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFailsWith
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AcpAntigravityFollowOwnershipTest {
    @Test fun `另一连接持有Antigravity会话时仍可读取宿主存档正文`() = runTest {
        val channel = OwnershipChannel()
        withRepository(channel) { repository, id ->
            val page = repository.timeline(id, PageRequest())
            assertTrue(page.hasCompleteHistory)
            assertEquals(listOf("请概括样例。", "样例只有一行。"),
                page.messages.flatMap { it.parts.filterIsInstance<MessagePart.Text>() }.map { it.value })
            val failure = assertFailsWith<ConversationFailureException> {
                repository.submitMessage(id, OutgoingMessage(ClientMessageId("attempt"), "继续"))
            }.failure
            assertEquals("CURSOR_SESSION_OWNED", failure.code)
        }
    }

    @Test fun `本地同码开流拒绝不绕过Antigravity历史读取`() = runTest {
        val channel = OwnershipChannel(RemoteRpcFailureOrigin.LOCAL, rejectHistoryRead = true)
        withRepository(channel) { repository, id ->
            val failure = assertFailsWith<ConversationFailureException> {
                repository.timeline(id, PageRequest())
            }.failure
            assertEquals("CURSOR_SESSION_OWNED", failure.code)
        }
    }

    private suspend fun TestScope.withRepository(
        channel: OwnershipChannel,
        verify: suspend (RemoteConversationRepository, String) -> Unit,
    ) {
        val carrier = AcpSessionCarrier(channel, "antigravity")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope,
            { RemoteLocalIds.encode(SESSION) })
        try {
            val scope = ConversationScope("profile", "https://remote.example", "account", "install")
            val id = repository.listConversations(scope, PageRequest()).conversations.single().id.value
            verify(repository, id)
        } finally {
            repository.close()
        }
    }

    private class OwnershipChannel(
        private val rejectionOrigin: RemoteRpcFailureOrigin = RemoteRpcFailureOrigin.REMOTE,
        private val rejectHistoryRead: Boolean = false,
        private val delegate: RemoteRpcChannel =
            AcpAntigravityHistoryRepositoryTest.HistoryChannel(SESSION) { historyFixture() },
    ) : RemoteRpcChannel by delegate {
        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            if (method == "agent.acp.stream.open") {
                assertEquals(SESSION, params.requiredText("sessionId"))
                throw RemoteRpcException("CURSOR_SESSION_OWNED", origin = rejectionOrigin)
            }
            if (rejectHistoryRead && method == "agent.acp.transfer.commit") {
                error("不应在本地开流拒绝时读取历史")
            }
            return delegate.invoke(method, params, requestId, timeoutMs)
        }
    }

    private companion object {
        const val SESSION = "fixture-antigravity"

        fun historyFixture(): JsonValue =
            requireNotNull(requireNotNull(AcpAntigravityFollowOwnershipTest::class.java.classLoader)
                .getResourceAsStream("remote-acp-wire/antigravity-history.json"))
                .bufferedReader().use { Json.parse(it.readText()) }
    }
}
