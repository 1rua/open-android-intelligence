package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.data.remote.AcpAntigravityHistoryRepositoryTest.HistoryChannel
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcDiagnostic
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlin.test.assertFailsWith
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpAntigravityPromptTransferTest {
    @Test fun `宿主拒绝已过期的分片提交后重连仍能读取完整空页`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptCommitError = transferNotFound()) { emptyHistory }
        val deliveries = mutableListOf<PendingDelivery>()
        val carrier = factory.create(channel, BACKEND)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null },
            attachmentContent = { _, _ -> imagePrompt }, onEvent = { _, event ->
                if (event is VerifiedConversationEvent.PendingDeliveryUpdated) deliveries += event.delivery
            })
        try {
            val created = repository.createConversation(conversationScope, "local-new").id.value
            repository.submitMessage(created, OutgoingMessage(ClientMessageId("chunked"), "发送图片。", listOf("draft")))
            runCurrent()
        } finally {
            repository.close()
        }

        withReconnectedRepository(factory, channel) { reconnected, id ->
            val page = reconnected.timeline(id, PageRequest())
            assertTrue(page.hasCompleteHistory)
            assertTrue(page.messages.isEmpty())
        }
        val delivery = deliveries.single()
        assertEquals(PendingDeliveryState.FAILED, delivery.state)
        assertEquals("REMOTE_SUBMISSION_NOT_SENT", delivery.errorCode)
        assertEquals("TRANSFER_NOT_FOUND", delivery.failure?.code)
        assertEquals(ConversationFailureOrigin.REMOTE, delivery.failure?.origin)
        assertEquals("The ACP transfer is not active.", delivery.failure?.message)
    }

    @Test fun `分片提交成功后读回执遇到同码仍为未知`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptReceiptReadError = transferNotFound()) { emptyHistory }
        val failure = assertFailsWith<RemoteSessionException> { submitPrompt(factory, channel, imagePrompt) }
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
        assertEquals("TRANSFER_NOT_FOUND", failure.failure?.code)
        assertReconnectedHistoryNotReturned(factory, channel)
    }

    @Test fun `直接请求遇到同码仍按直接拒绝处理且空历史可重试`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptResult = { throw transferNotFound() }) { emptyHistory }
        val content = listOf(obj("type" to "text", "text" to "发送提示。"))
        val failure = assertFailsWith<RemoteRpcException> { submitPrompt(factory, channel, content) }
        assertEquals(RemoteDeliveryOutcome.REJECTED, failure.deliveryOutcome)
        assertEquals("TRANSFER_NOT_FOUND", failure.code)
        assertReconnectedHistoryNotReturned(factory, channel)
    }

    @Test fun `本机同码错误不证明分片提交未受理`() = runTest {
        val factory = AcpSessionCarrier.Factory()
        val rejection = RemoteRpcException("TRANSFER_NOT_FOUND", origin = RemoteRpcFailureOrigin.LOCAL)
        val channel = HistoryChannel(SESSION, createdSession = NEW_SESSION, promptCommitError = rejection) { emptyHistory }
        val failure = assertFailsWith<RemoteRpcException> { submitPrompt(factory, channel, imagePrompt) }
        assertEquals(RemoteDeliveryOutcome.REJECTED, failure.deliveryOutcome)
        assertReconnectedHistoryNotReturned(factory, channel)
    }

    private suspend fun submitPrompt(factory: AcpSessionCarrier.Factory, channel: HistoryChannel, content: List<JsonValue>) {
        val carrier = factory.create(channel, BACKEND)
        val created = carrier.create(carrier.workspaces().single()).id
        carrier.prompt(created, "prompt", content)
    }

    private suspend fun TestScope.assertReconnectedHistoryNotReturned(factory: AcpSessionCarrier.Factory, channel: HistoryChannel) {
        withReconnectedRepository(factory, channel) { repository, id ->
            val failure = assertFailsWith<RemoteSessionException> { repository.timeline(id, PageRequest()) }
            assertEquals("REMOTE_HISTORY_NOT_RETURNED", failure.code)
        }
    }

    private suspend fun TestScope.withReconnectedRepository(
        factory: AcpSessionCarrier.Factory,
        original: HistoryChannel,
        verify: suspend (RemoteConversationRepository, String) -> Unit,
    ) {
        original.close()
        val scope = original.scope.copy(connectionId = "reconnected", generation = 2)
        val channel = HistoryChannel(NEW_SESSION, scope = scope) { emptyHistory }
        val carrier = factory.create(channel, BACKEND)
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { null })
        try {
            val id = repository.listConversations(conversationScope, PageRequest()).conversations.single().id.value
            verify(repository, id)
        } finally {
            repository.close()
        }
    }

    private fun transferNotFound(): RemoteRpcException = RemoteRpcException(
        "TRANSFER_NOT_FOUND", RemoteDeliveryOutcome.REJECTED, RemoteRpcFailureOrigin.REMOTE,
        RemoteRpcDiagnostic("TRANSFER_NOT_FOUND", obj("message" to "The ACP transfer is not active.")),
    )

    private companion object {
        const val BACKEND = "antigravity"
        const val SESSION = "fixture-antigravity"
        const val NEW_SESSION = "new-antigravity"
        val imagePrompt = listOf(obj("type" to "image", "mimeType" to "image/png", "data" to "AA=="))
        val emptyHistory = obj("events" to emptyList<JsonValue>())
        val conversationScope = ConversationScope("profile", "https://remote.example", "account", "install")
    }
}
