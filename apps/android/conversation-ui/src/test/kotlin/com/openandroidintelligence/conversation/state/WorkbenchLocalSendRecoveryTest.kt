package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WorkbenchLocalSendRecoveryTest {
    @Test fun `短时断网的新消息和附件在原会话恢复后一起发送`() = runTest {
        val fixture = openAttachmentWorkbench()
        val controller = fixture.workbench
        fixture.stage("selected", verified = true)
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        controller.editDraft("断线时提交的消息")

        assertFalse(fixture.state.isOnline)
        assertTrue(fixture.state.canSend)
        val clientId = requireNotNull(controller.enqueueDraft())
        runCurrent()

        assertTrue(fixture.host.requests.isEmpty())
        controller.editDraft("下一条草稿")
        advanceTimeBy(2_000L)
        controller.setRemoteConversationOnline(true)
        runCurrent()

        assertEquals(listOf(ATTACHMENT_THREAD), fixture.host.targets)
        val accepted = fixture.host.requests.single()
        assertEquals(clientId, accepted.clientMessageId.value)
        assertEquals("断线时提交的消息", accepted.text)
        assertEquals(listOf("remote_selected"), accepted.attachmentIds)
        assertEquals("下一条草稿", fixture.state.draft)
    }

    @Test fun `首次断线的五秒已过时原稿恢复并等待用户重试`() = runTest {
        var elapsed = 100L
        val fixture = openAttachmentWorkbench(localSendRecoveryClock = { elapsed })
        val controller = fixture.workbench
        val attachment = fixture.stage("selected", verified = true)
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        controller.editDraft("待保留的文字")
        val clientId = requireNotNull(controller.enqueueDraft())
        runCurrent()

        elapsed += 4_900L
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        elapsed += 100L
        controller.updateRemoteCapabilities(online = true, send = true, delete = false, archive = false,
            rename = false, approvals = false)
        runCurrent()

        assertTrue(fixture.host.requests.isEmpty())
        assertEquals("待保留的文字", fixture.state.draft)
        assertEquals(listOf(attachment), fixture.visibleIds)
        assertEquals(clientId, controller.enqueueDraft())
        runCurrent()
        assertEquals(listOf("remote_selected"), fixture.host.requests.single().attachmentIds)
    }

    @Test fun `切换会话后仍可在原会话手动重试且不会混入新草稿`() = runTest {
        val fixture = openAttachmentWorkbench()
        val controller = fixture.workbench
        val attachment = fixture.stage("selected", verified = true)
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        controller.editDraft("只归原会话的消息")
        val clientId = requireNotNull(controller.enqueueDraft())
        controller.editDraft("原会话下一条草稿")
        controller.openThread("another")
        runCurrent()
        controller.editDraft("另一个会话的草稿")
        controller.setRemoteConversationOnline(true)
        runCurrent()

        assertTrue(fixture.host.requests.isEmpty())
        assertEquals("另一个会话的草稿", fixture.state.draft)
        assertEquals(emptyList<String>(), fixture.visibleIds)
        controller.openThread(ATTACHMENT_THREAD)
        runCurrent()
        assertEquals("原会话下一条草稿", fixture.state.draft)
        assertEquals(emptyList<String>(), fixture.visibleIds)
        assertEquals(clientId, fixture.state.recoveryFailures.single().clientMessageId.value)
        controller.retryLocalRecoveryDraft(clientId)
        runCurrent()

        assertEquals(listOf(ATTACHMENT_THREAD), fixture.host.targets)
        assertEquals("只归原会话的消息", fixture.host.requests.single().text)
        assertEquals(listOf("remote_$attachment"), fixture.host.requests.single().attachmentIds)
        assertEquals("原会话下一条草稿", fixture.state.draft)
    }

    @Test fun `短时断网暂存的句中技能重启重试仍带点选身份`() = runTest {
        val offline = openAttachmentWorkbench()
        val controller = offline.workbench
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        controller.editDraft("请用 \$tdd")
        controller.selectCommand("\$tdd")
        val clientId = requireNotNull(controller.enqueueDraft())
        controller.editDraft("下一份草稿")
        runCurrent()

        val restarted = openAttachmentWorkbench(checkpoint = offline.persistence.load())
        restarted.workbench.retryLocalRecoveryDraft(clientId)
        runCurrent()
        val sent = restarted.host.requests.single()
        assertEquals("请用 \$tdd ", sent.text)
        assertEquals(MessagePart.Command("\$tdd"), sent.command)
    }

    @Test fun `进程重启只恢复未发原稿并等用户再次确认`() = runTest {
        val offline = openAttachmentWorkbench()
        val controller = offline.workbench
        val attachment = offline.stage("selected", verified = true)
        controller.setRemoteConversationOnline(false, localSendRecoveryMillis = 5_000L)
        controller.editDraft("重启后可找回的原稿")
        val clientId = requireNotNull(controller.enqueueDraft())
        controller.editDraft("仍在写的另一份草稿")
        runCurrent()
        val saved = requireNotNull(offline.persistence.load())

        val restarted = openAttachmentWorkbench(checkpoint = saved)
        restarted.uploads.transition(attachment, AttachmentState.VERIFIED)
        assertTrue(restarted.host.requests.isEmpty())
        assertEquals("仍在写的另一份草稿", restarted.state.draft)
        assertEquals(clientId, restarted.state.recoveryFailures.single().clientMessageId.value)

        restarted.workbench.retryLocalRecoveryDraft(clientId)
        runCurrent()
        assertEquals("重启后可找回的原稿", restarted.host.requests.single().text)
        assertEquals(listOf("remote_$attachment"), restarted.host.requests.single().attachmentIds)
    }

    @Test fun `回连后附件尚未完成校验时仍必须在五秒内一起就绪`() = runTest {
        val fixture = openAttachmentWorkbench()
        val controller = fixture.workbench
        val attachment = fixture.stage("pending")
        controller.setRemoteConversationOnline(false, 5_000L)
        controller.editDraft("不能拆成纯文字")
        val clientId = requireNotNull(controller.enqueueDraft())
        advanceTimeBy(2_000L)
        controller.setRemoteConversationOnline(true)
        runCurrent()
        assertTrue(fixture.host.requests.isEmpty())

        advanceTimeBy(3_000L)
        runCurrent()
        fixture.uploads.transition(attachment, AttachmentState.VERIFIED)
        runCurrent()

        assertTrue(fixture.host.requests.isEmpty())
        assertEquals("不能拆成纯文字", fixture.state.draft)
        assertEquals(listOf(attachment), fixture.visibleIds)
        assertEquals(clientId, controller.enqueueDraft())
        runCurrent()
        assertEquals(listOf("remote_$attachment"), fixture.host.requests.single().attachmentIds)
    }

    @Test fun `发送结果未知的原消息不会随短时重连重发`() = runTest {
        val fixture = openAttachmentWorkbench()
        val controller = fixture.workbench
        fixture.host.reply = { throw IOException("NETWORK_INTERRUPTED") }
        controller.editDraft("已经交给传输的请求")
        val previous = requireNotNull(controller.enqueueDraft())
        runCurrent()
        assertTrue(fixture.state.hasUnknownSubmissionOutcome)

        controller.setRemoteConversationOnline(false, 5_000L)
        assertNull(controller.enqueueDraft())
        controller.editDraft("真正的新消息")
        val fresh = requireNotNull(controller.enqueueDraft())
        fixture.host.reply = { com.openandroidintelligence.conversation.ports.MessageAcceptance("new", it.clientMessageId.value) }
        controller.setRemoteConversationOnline(true)
        runCurrent()

        assertEquals(listOf(previous, fresh), fixture.host.requests.map { it.clientMessageId.value })
    }

    @Test fun `断线期间原来的排队和引导入口保持独立`() = runTest {
        val fixture = openAttachmentWorkbench()
        val controller = fixture.workbench
        controller.setRemoteConversationOnline(false, 5_000L)
        controller.editDraft("留在输入框")
        assertNull(controller.enqueueDraft(MessageDeliveryMode.QUEUE))
        assertNull(controller.enqueueDraft(MessageDeliveryMode.STEER))
        assertEquals("留在输入框", fixture.state.draft)

        controller.setRemoteConversationOnline(true)
        runCurrent()
        assertTrue(fixture.host.requests.isEmpty())
    }

}
