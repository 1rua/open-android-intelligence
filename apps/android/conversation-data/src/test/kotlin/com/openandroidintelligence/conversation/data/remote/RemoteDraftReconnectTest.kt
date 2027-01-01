package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 使用真正的传输认领边界区分排队期间断线和回执丢失。 */
class RemoteDraftReconnectTest : RemoteRepositoryFixture() {
    private val workspace = RemoteWorkspace(AgentEndpoint(key("work", "pi"), "工作区"), "/work")
    private val channel = AcpHistoryTestChannel(obj())

    @Test fun `离线后仅允许替换尚未交给传输的草稿预建`() = runTest {
        for (claimed in listOf(false, true)) {
            val transport = PausedTransport(claimed)
            val rpc = RemoteRpcSession(channel.scope, channel.capabilities, transport, backgroundScope)
            val original = RemoteConversationRepository(AcpSessionCarrier(rpc, "pi"), workspace, backgroundScope, { null })
            try {
                original.prepareNewDraft()
                transport.ready.await()
            } finally {
                original.close()
                rpc.close()
            }
            val next = object : RemoteRpcChannel by channel {
                override val scope = channel.scope.copy(connectionId = "next", generation = 2)
                var requests = 0
                override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                    assertEquals("session/new", params.text("method"))
                    requests++
                    return obj("sessionId" to ACP_FIXTURE_SESSION)
                }
            }
            val restored = RemoteConversationRepository(AcpSessionCarrier(next, "pi"), workspace, backgroundScope, { null })
            try {
                restored.restoreOpenDraft(original.metadata)
                restored.prepareNewDraft()
                val failure = restored.draftCreationFailure()
                if (claimed) {
                    assertEquals(RemoteDeliveryOutcome.UNKNOWN, (failure as RemoteSessionException).deliveryOutcome)
                    assertEquals(0, next.requests)
                } else {
                    assertNull(failure)
                    assertEquals(RemoteLocalIds.encode(ACP_FIXTURE_SESSION), restored.createConversation(scope, "first").id.value)
                    assertEquals(1, next.requests)
                }
            } finally {
                restored.close()
            }
        }
    }

    private class PausedTransport(private val claimed: Boolean) : RemoteMessageTransport {
        val ready = CompletableDeferred<Unit>()
        override suspend fun send(bytes: ByteArray) = send(bytes) { true }
        override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
            if (claimed) check(canSend())
            ready.complete(Unit)
            awaitCancellation()
        }
        override fun onMessage(handler: (ByteArray) -> Unit) = AutoCloseable {}
        override fun onClose(handler: (String) -> Unit) = AutoCloseable {}
        override suspend fun close() = Unit
    }
}
