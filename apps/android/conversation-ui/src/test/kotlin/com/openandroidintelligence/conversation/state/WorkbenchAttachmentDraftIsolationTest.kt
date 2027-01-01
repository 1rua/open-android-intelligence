package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchAttachmentDraftIsolationTest {
    @Test fun `核对原请求期间不显示假气泡且查询失败不重发`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val host = AttachmentQueryHost().apply { queryGate = gate }
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.NORMAL)
        val original = host.requests.single()
        fixture.workbench.enqueueDraft()
        val atClick = fixture.userRows
        runCurrent()
        val querying = fixture.userRows
        gate.completeExceptionally(IOException("QUERY_FAILED"))
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertTrue(atClick.isEmpty() && querying.isEmpty() && fixture.userRows.isEmpty())
        assertEquals(listOf(original), host.requests)
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertTrue(fixture.state.hasUnknownSubmissionOutcome)
    }

    @Test fun `回执丢失后误输入再删空只核对原请求且保留原文和附件`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.NORMAL)
        val original = host.requests.single()
        fixture.workbench.editDraft("误")
        fixture.workbench.editDraft("")
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original, original), host.requests)
        assertEquals("原文和图片", fixture.userRows.single().text)
    }

    @Test fun `输入新文字时阻止夹带结果未知的原附件且移除后能发新稿`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.NORMAL)
        val original = host.requests.single()
        fixture.workbench.editDraft("新文字")
        assertNull(fixture.workbench.enqueueDraft())
        runCurrent()
        assertEquals("ATTACHMENT_DELIVERY_UNCONFIRMED", fixture.state.notice)
        assertEquals("新文字", fixture.state.draft)
        assertEquals(listOf("photo"), fixture.visibleIds)
        assertTrue(fixture.userRows.isEmpty())
        assertTrue(host.queries.isEmpty())
        assertEquals(listOf(original), host.requests)
        fixture.workbench.removeAttachment("photo")
        fixture.workbench.enqueueDraft()
        runCurrent()
        val fresh = host.requests.last()
        assertEquals("新文字", fresh.text)
        assertTrue(fresh.attachmentIds.isEmpty())
        assertTrue(fresh.clientMessageId != original.clientMessageId)
    }

    @Test fun `回切会话后不能把新增图片夹入待核对的原消息`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = loseAttachmentReceipt(host, MessageDeliveryMode.NORMAL)
        val original = host.requests.single()
        fixture.workbench.openThread("other")
        runCurrent()
        fixture.workbench.openThread(ATTACHMENT_THREAD)
        runCurrent()
        fixture.stage("next", verified = true)
        assertNull(fixture.workbench.enqueueDraft())
        assertEquals("ATTACHMENT_DELIVERY_UNCONFIRMED", fixture.state.notice)
        assertEquals(listOf("photo", "next"), fixture.visibleIds)
        fixture.workbench.removeAttachment("next")
        fixture.workbench.enqueueDraft()
        runCurrent()
        assertEquals(listOf(ATTACHMENT_THREAD to original.clientMessageId), host.queries)
        assertEquals(listOf(original, original), host.requests)
    }

    @Test fun `只保留结果未确认的一部分图片时不拆开发送`() = runTest {
        val host = AttachmentQueryHost()
        val fixture = openAttachmentWorkbench(host = host)
        fixture.stage("a", verified = true)
        fixture.stage("b", verified = true)
        fixture.workbench.editDraft("原文")
        host.reply = { throw IOException("RESPONSE_LOST") }
        fixture.workbench.enqueueDraft()
        runCurrent()
        fixture.workbench.removeAttachment("a")
        assertNull(fixture.workbench.enqueueDraft())
        runCurrent()
        assertEquals("ATTACHMENT_DELIVERY_UNCONFIRMED", fixture.state.notice)
        assertEquals(listOf("b"), fixture.visibleIds)
        assertEquals(1, host.requests.size)
        assertTrue(fixture.userRows.isEmpty())
    }
}
