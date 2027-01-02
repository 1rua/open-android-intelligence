package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.MessageAcceptance
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchNativeAttachmentReceiptTest {
    @Test fun `原轮次明确受理引导后不把原图留在下一条输入里`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.STEER)
        val original = host.requests.single()
        host.reply = { MessageAcceptance("accepted", it.clientMessageId.value, "gen_1", MessageDeliveryMode.STEER) }
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original, original), host.requests)
        assertTrue(fixture.visibleIds.isEmpty())
        assertEquals(listOf("photo"), fixture.uploads.released)
        assertEquals("原文和图片", fixture.userRows.single().text)
    }

    @Test fun `助手收到消息后立即撤下此前的结果未知提示并释放附件`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val client = host.requests.single().clientMessageId.value
        host.deliveryState(client, PendingDeliveryState.OUTCOME_UNKNOWN)
        runCurrent()
        assertEquals(listOf("photo"), fixture.visibleIds)
        host.delivered(client)
        runCurrent()
        assertTrue(fixture.state.pendingDeliveries.isEmpty())
        assertTrue(fixture.visibleIds.isEmpty())
        assertEquals(listOf("photo"), fixture.uploads.released)
        assertEquals("原消息", fixture.userRows.single().text)
    }

    @Test fun `未知回执和正式受理相继在后台到达时不留下已经送达的草稿`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val client = host.requests.single().clientMessageId.value
        fixture.workbench.openThread("other")
        runCurrent()
        fixture.stage("other_photo", verified = true)
        host.deliveryState(client, PendingDeliveryState.OUTCOME_UNKNOWN)
        runCurrent()
        host.accept(client)
        runCurrent()
        assertEquals(listOf("other_photo"), fixture.visibleIds)
        assertEquals(listOf("photo"), fixture.uploads.released)
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertTrue(fixture.visibleIds.isEmpty())
        assertEquals("", fixture.state.draft)
        assertEquals("原消息", fixture.userRows.single().text)
    }

    @Test fun `同页核实已受理后撤下未知投递提示并显示真实消息`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val original = host.requests.single()
        host.deliveryState(original.clientMessageId.value, PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN")
        runCurrent()
        host.queryResult = TimelineMessage("accepted", "user", emptyList(), 1,
            conversationId = ConversationId(ATTACHMENT_THREAD), clientMessageId = original.clientMessageId)
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertTrue(fixture.state.pendingDeliveries.isEmpty())
        assertEquals("accepted", fixture.userRows.single().key)
        assertEquals(listOf(original), host.requests)
    }

    @Test fun `同页收到旧通道拒收时保留原文和附件但不出现假气泡`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val original = host.requests.single()
        host.deliveryState(original.clientMessageId.value, PendingDeliveryState.FAILED, "SEND_REJECTED")
        runCurrent()
        assertEquals("原消息", fixture.state.draft)
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertTrue(fixture.userRows.isEmpty())
        assertEquals(listOf(original), host.requests)
    }

    @Test fun `异步断线归还附件不回填原文且回切后先查询原消息`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val original = host.requests.single()
        host.deliveryState(original.clientMessageId.value, PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN")
        runCurrent()
        assertTrue(fixture.userRows.isEmpty())
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertEquals("", fixture.state.draft)
        fixture.workbench.openThread("other")
        runCurrent()
        assertTrue(fixture.visibleIds.isEmpty())
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals("", fixture.state.draft)
        assertEquals(listOf("photo"), fixture.visibleIds)
        host.queryResult = TimelineMessage("accepted", "user", emptyList(), 1,
            conversationId = ConversationId(ATTACHMENT_THREAD), clientMessageId = original.clientMessageId)
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original), host.requests)
        assertTrue(fixture.visibleIds.isEmpty())
        assertEquals("原消息", fixture.userRows.single().text)
    }

    @Test fun `切走后异步拒收只把原文和附件退回原会话且重试先核对`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val original = host.requests.single()
        fixture.workbench.openThread("other")
        runCurrent()
        fixture.workbench.editDraft("另一个会话")
        host.deliveryState(original.clientMessageId.value, PendingDeliveryState.FAILED, "SEND_REJECTED")
        runCurrent()
        assertEquals("另一个会话", fixture.state.draft)
        assertTrue(fixture.visibleIds.isEmpty())
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertTrue(fixture.userRows.isEmpty())
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertEquals("原消息", fixture.state.draft)
        assertFalse(fixture.persistence.loadSendAtoms(ATTACHMENT_THREAD).single().confirmedNotDelivered)
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original, original), host.requests)
    }

    @Test fun `异步断线后收到正式受理只释放原附件且不影响后来编辑的新稿`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = submitProvisional(host)
        val client = host.requests.single().clientMessageId.value
        host.deliveryState(client, PendingDeliveryState.OUTCOME_UNKNOWN, "REMOTE_SUBMISSION_OUTCOME_UNKNOWN")
        runCurrent()
        assertEquals(listOf("photo"), fixture.visibleIds)
        fixture.workbench.editDraft("后来写的内容")
        fixture.stage("next", verified = true)
        host.accept(client)
        runCurrent()
        assertEquals("后来写的内容", fixture.state.draft)
        assertEquals(listOf("next"), fixture.visibleIds)
        assertEquals(listOf("photo"), fixture.uploads.released)
        assertEquals(LocalSubmissionState.ACCEPTED, fixture.persistence.loadSendAtoms(ATTACHMENT_THREAD).single().submissionState)
        assertEquals("原消息", fixture.userRows.single().text)
    }

    private fun TestScope.submitProvisional(host: AttachmentQueryHost): AttachmentSubmissionFixture {
        val fixture = openAttachmentWorkbench(withMedia = true, host = host)
        host.reply = { MessageAcceptance("temporary", it.clientMessageId.value, authoritative = false) }
        fixture.stage("photo", verified = true)
        fixture.workbench.editDraft("原消息")
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertTrue(fixture.visibleIds.isEmpty())
        return fixture
    }
}
