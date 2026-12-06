package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.AgentEndpoint
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteConversationRepositoryQueueTest {
    private val nativeSessionId = "codex:queue-session"
    private val conversationId = RemoteLocalIds.encode(nativeSessionId)
    private val workspace = RemoteWorkspace(
        AgentEndpoint(
            EndpointKey(RemoteServiceOrigin.fromCanonicalOrigin("https://remote.example"), "account", "host", BackendId("codex"), "queue"),
            "排队测试工作区",
        ),
        "workspace",
    )

    private val attachmentMessage = OutgoingMessage(ClientMessageId("attachment-message"), "attachment", listOf("draft-a"))

    @Test fun queuedAttachmentReadFailurePublishesNotSentWithoutPrompt() = runTest {
        val carrier = RepositoryTestCarrier(workspace).apply {
            promptResult = { obj("turn" to obj("id" to "previous-turn")) }
        }
        val events = mutableListOf<VerifiedConversationEvent>()
        val attachmentReads = mutableListOf<Pair<String, String>>()
        // 只在读取附件的边界注入故障，由仓储处理入队、轮次完成与实际投递。
        val repo = RemoteConversationRepository(
            carrier, workspace, backgroundScope, { conversationId },
            attachmentContent = { session, draft ->
                attachmentReads += session to draft
                throw IOException("ATTACHMENT_READ_FAILED")
            },
            onEvent = { _, event -> events += event },
        )
        val queued = OutgoingMessage(
            ClientMessageId("queued-attachment"), "排队附件", listOf("draft-a"), delivery = MessageDeliveryMode.QUEUE,
        )
        try {
            repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("previous"), "上一轮消息"))
            runCurrent()
            assertEquals(GenerationState.RUNNING, repo.generationState.value)
            val admission = repo.submitMessage(conversationId, queued)
            assertEquals(MessageDeliveryMode.QUEUE, admission.delivery)
            assertEquals(queued.clientMessageId, repo.pendingDeliveries(conversationId).single().clientMessageId)
            assertTrue(attachmentReads.isEmpty())
            assertEquals(listOf("上一轮消息"), carrier.prompts.map { it.second.single().text("text") })

            carrier.frames.emit(obj("method" to "turn/completed", "params" to obj(
                "threadId" to nativeSessionId, "turn" to obj("id" to "previous-turn", "status" to "completed"),
            )))
            runCurrent()

            assertEquals(listOf(conversationId to "draft-a"), attachmentReads)
            assertEquals("附件读取失败后未发出排队消息的 prompt", 1, carrier.prompts.size)
            assertNotSent(events, queued.clientMessageId)
        } finally {
            repo.close()
        }
    }

    @Test fun subscriptionFailureWhileDrainingRetainsQueueOrderAndOriginalRequest() = runTest {
        val wire = RepositoryTestCarrier(workspace).apply {
            promptResult = { obj("turn" to obj("id" to "turn-${prompts.size}")) }
        }
        var failFollow = false
        val requests = mutableListOf<String>()
        val carrier = object : RemoteSessionCarrier by wire {
            override fun sessionFollows(scope: CoroutineScope) = RemoteSessionFollows(
                open = { wire.followWithApprovalSource(it) },
                restoreSharedSubscriptions = { if (failFollow) throw IOException("REMOTE_STREAM_CLOSED") },
            )

            override suspend fun prompt(
                sessionId: String, requestId: String, content: List<JsonValue>, model: RemoteModelSelection?,
            ): JsonValue {
                requests += requestId
                return wire.prompt(sessionId, requestId, content, model)
            }
        }
        val uploadReads = mutableListOf<String>()
        val repo = RemoteConversationRepository(carrier, workspace, backgroundScope, { conversationId }, attachmentContent = { _, draft ->
            uploadReads += draft
            listOf(obj("type" to "resource_link", "uri" to "file:attachment"))
        })
        try {
            repo.submitMessage(conversationId, OutgoingMessage(ClientMessageId("previous"), "previous"))
            runCurrent()
            val queued = listOf(attachmentMessage, OutgoingMessage(ClientMessageId("later"), "later"))
            for (message in queued) {
                val result = repo.submitMessage(conversationId, message.copy(delivery = MessageDeliveryMode.QUEUE))
                assertEquals(MessageDeliveryMode.QUEUE, result.delivery)
            }
            failFollow = true
            wire.frames.emit(obj("method" to "turn/completed", "params" to obj(
                "threadId" to nativeSessionId, "turn" to obj("id" to "turn-1", "status" to "completed"),
            )))
            runCurrent()
            assertEquals(listOf("previous"), requests)
            assertTrue(uploadReads.isEmpty())
            assertEquals(queued.map { it.clientMessageId }, repo.pendingDeliveries(conversationId).map { it.clientMessageId })

            failFollow = false
            repo.retryPendingDeliveries(conversationId)
            runCurrent()
            assertEquals(listOf("previous", "attachment-message"), requests)
            assertEquals(listOf("draft-a"), uploadReads)
            assertEquals(listOf(ClientMessageId("later")), repo.pendingDeliveries(conversationId).map { it.clientMessageId })
        } finally {
            repo.close()
        }
    }

    @Test fun uploadPreparationErrorIsDefiniteMessageNonDelivery() = runTest {
        val uploadError = RemoteSessionException("REMOTE_UPLOAD_INVALID", deliveryOutcome = RemoteDeliveryOutcome.UNKNOWN)
        val wire = RepositoryTestCarrier(workspace)
        val repo = RemoteConversationRepository(wire, workspace, backgroundScope, { conversationId },
            attachmentContent = { _, _ -> throw uploadError })
        try {
            val failure = assertFailsWith<RemoteSessionException> { repo.submitMessage(conversationId, attachmentMessage) }
            assertSame(uploadError, failure.cause)
            assertEquals("REMOTE_ATTACHMENT_MESSAGE_NOT_SENT:REMOTE_UPLOAD_INVALID", failure.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
            assertEquals("REMOTE_UPLOAD_INVALID", failure.failure?.code)
            assertTrue(wire.prompts.isEmpty())
        } finally {
            repo.close()
        }
    }

    private fun assertNotSent(events: List<VerifiedConversationEvent>, clientId: ClientMessageId) {
        val failures = events.filterIsInstance<VerifiedConversationEvent.PendingDeliveryUpdated>()
            .map { it.delivery }.filter { it.state == PendingDeliveryState.FAILED }
        assertEquals("出队准备附件失败应发布一次投递失败事件", 1, failures.size)
        val delivery = failures.single()
        assertEquals(ConversationId(conversationId), delivery.conversationId)
        assertEquals(clientId, delivery.clientMessageId)
        assertEquals("REMOTE_SUBMISSION_NOT_SENT", delivery.errorCode)
        assertNull(delivery.generationId)
    }
}
