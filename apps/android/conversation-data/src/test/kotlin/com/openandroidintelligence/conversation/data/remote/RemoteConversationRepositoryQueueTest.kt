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
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
