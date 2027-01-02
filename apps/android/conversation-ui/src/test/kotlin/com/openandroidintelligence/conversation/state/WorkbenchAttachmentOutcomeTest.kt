package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.MessageOutcomeQuery
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.MessageReceipt
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAttachmentOutcomeTest {
    @Test fun `重试查询确认旧轮次已受理时释放附件且只显示一个原请求`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        host.queryResult = TimelineMessage("confirmed", "user", emptyList(), 1,
            conversationId = ConversationId(ATTACHMENT_THREAD), clientMessageId = original.clientMessageId, generationId = "gen_1")
        fixture.workbench.enqueueDraft()
        host.generationId.value = "gen_2"
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original), host.requests)
        assertEquals("confirmed", fixture.userRows.single().key)
        assertEquals(listOf("photo"), fixture.uploads.released)
        assertTrue(fixture.visibleIds.isEmpty())
        assertFalse(fixture.state.hasUnknownSubmissionOutcome)
    }

    @Test fun `确认原消息不存在且仍在原轮次时保留请求号和投递方式重试`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original, original), host.requests)
        assertFalse(fixture.state.hasUnknownSubmissionOutcome)
    }

    @Test fun `引导断线后轮次改变仍查询原请求且不把旧附件发入新轮次`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        host.generationId.value = "gen_2"
        assertEquals(original.clientMessageId.value, fixture.workbench.enqueueDraft())
        runCurrent()
        assertUnknownSteering(fixture, host, original)
    }

    @Test fun `引导重试点击后轮次改变不能跳过查询并把原断线改为确定未发`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        assertEquals(original.clientMessageId.value, fixture.workbench.enqueueDraft())
        host.generationId.value = "gen_2"
        runCurrent()
        assertUnknownSteering(fixture, host, original)
    }

    @Test fun `恢复待核对消息也不能将断线前的带图引导重发到另一轮`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        host.generationId.value = "gen_2"
        fixture.workbench.retryPendingSubmissions()
        runCurrent()
        assertUnknownSteering(fixture, host, original)
    }

    private fun assertUnknownSteering(fixture: AttachmentSubmissionFixture, host: AttachmentQueryHost, original: OutgoingMessage) {
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original), host.requests)
        val atom = fixture.persistence.loadSendAtoms(ATTACHMENT_THREAD).single()
        assertEquals(LocalSubmissionState.OUTCOME_UNKNOWN, atom.submissionState)
        assertFalse(atom.confirmedNotDelivered)
        assertEquals("", fixture.state.draft)
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertTrue(fixture.userRows.isEmpty())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.loseAttachmentReceipt(host: AttachmentQueryHost, mode: MessageDeliveryMode): AttachmentSubmissionFixture {
    val fixture = openAttachmentWorkbench(withMedia = true, host = host)
    fixture.stage("photo", verified = true)
    fixture.workbench.editDraft("原文和图片")
    host.reply = { throw IOException("RESPONSE_LOST") }
    fixture.workbench.enqueueDraft(mode)
    runCurrent()
    assertTrue(fixture.state.hasUnknownSubmissionOutcome)
    assertEquals("", fixture.state.draft)
    assertEquals(listOf("photo"), fixture.visibleIds)
    host.reply = { MessageAcceptance("accepted", it.clientMessageId.value) }
    return fixture
}

internal class AttachmentQueryHost : AttachmentSubmissionHost(), GenerationTracker, MessageOutcomeQuery {
    override val generationId = MutableStateFlow<String?>("gen_1")
    var queryResult: TimelineMessage? = null
    var queryGate: CompletableDeferred<Unit>? = null
    val queries = mutableListOf<Pair<String, ClientMessageId>>()
    override suspend fun steerMessage(conversationId: String, message: OutgoingMessage) = submitMessage(conversationId, message)
    override suspend fun queryReceipt(conversationId: String, clientMessageId: ClientMessageId): MessageReceipt {
        queries += conversationId to clientMessageId
        queryGate?.await()
        return queryResult?.let(MessageReceipt::Found) ?: MessageReceipt.NotFound
    }
}
