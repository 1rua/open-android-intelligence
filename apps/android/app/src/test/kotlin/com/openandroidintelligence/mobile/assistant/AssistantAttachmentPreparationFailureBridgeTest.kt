package com.openandroidintelligence.mobile.assistant

import android.graphics.Color
import android.os.ParcelFileDescriptor
import com.openandroidintelligence.assistant.AssistantScreenImportIpc
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.NEXT_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantAttachmentPreparationFailureBridgeTest {
    @Test
    fun 读取到截断附件时返回失败且不把原始异常写入日志() = withAssistantScreenImportBridge {
        val request = AssistantScreenImportIpc.Request("short-screen", requireNotNull(state.sessionId))
        val file = invalidPng()
        send(AssistantScreenImportIpc.COMMAND) {
            AssistantScreenImportIpc.writeRequest(this, request)
            putParcelable("content", ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            putInt("size", file.length().toInt() + 1)
            putString("filename", "screen.png")
        }
        await { request.requestId in results }
        assertNull(results.getValue(request.requestId).draftId)
        assertTrue(state.attachments.isEmpty())
        val failure = ShadowLog.getLogsForTag("AssistantBridge").last()
        assertNull(failure.throwable)
        assertEquals("ASSISTANT_ATTACHMENT_READ_FAILED:IllegalStateException", failure.msg)
    }

    @Test
    fun pickerPreparationFailureRejectsQuickSendOfBothImages() {
        val failure = BeforeDraftIdFailure("blue.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            val files = mapOf("red" to png("prepare-red", Color.RED), "blue" to png("prepare-blue", Color.BLUE))
            GalleryProvider(files, displayName = { "$it.png" }).register()
            send("attachment") {
                putStringArray("uris", files.keys.map { "content://$PICKER_AUTHORITY/$it" }.toTypedArray())
                putInt("count", files.size)
            }
            val keptId = awaitWaitingSend(failure, "两张相册图片一起发送")
            assertRejectedDraft(keptId, "两张相册图片一起发送", "附件未能加入草稿，请重新选择")
            awaitHistory(local(MAIN_SESSION))
            send("send") { putString("sendRequestId", "retry-edited-draft") }
            await { state.sendReceipt?.requestId == "retry-edited-draft" }
            assertTrue(state.sendReceipt?.clientMessageId != null)
        }
    }

    @Test
    fun overlappingScreenPreparationFailureRejectsQuickSendAndReturnsItsOwnReceipt() {
        val failure = BeforeDraftIdFailure("failed-screen.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            sendScreen("unprepared-screen", png("unprepared", Color.RED), filename = "failed-screen.png")
            await { failure.entered.isCompleted }
            val acceptedId = importPng("prepared-screen", png("prepared", Color.BLUE), expectedCount = 1)
            val keptId = awaitWaitingSend(failure, "两张圈选图片一起发送")

            await { "unprepared-screen" in results }
            assertNull(results.getValue("unprepared-screen").draftId)
            assertEquals(acceptedId, keptId)
            assertRejectedDraft(keptId, "两张圈选图片一起发送", "屏幕附件无法读取，请重新圈选")
        }
    }

    @Test
    fun retiredBatchFailureRejectsSendWhileAnotherImportStillHoldsReadiness() {
        val failure = BeforeDraftIdFailure("failed-screen.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            sendFailingScreen(failure)
            val text = "第一张已失败，第二张仍在读取"
            withPausedScreenRead("remaining-screen", png("remaining", Color.BLUE)) {
                failure.release.complete(Unit)
                // 第一批已退出且准备槽位已释放，第二批仍占着读取计数。
                await { "failed-screen" in results && controller.availableAttachmentSlots == MAX_COMPOSER_ATTACHMENTS }
                assertNull(results.getValue("failed-screen").draftId)
                assertEquals(1, controller.pendingAttachmentImportCount)
                send("send") {
                    putString("text", text)
                    putString("sendRequestId", SEND_ID)
                }
                assertNull(state.sendReceipt)
            }
            await { "remaining-screen" in results }
            val keptId = requireNotNull(results.getValue("remaining-screen").draftId)
            assertRejectedDraft(keptId, text, "屏幕附件无法读取，请重新圈选")
        }
    }

    @Test
    fun settledFailureRejectsFirstSendAndAcceptsExplicitRetry() {
        val failure = BeforeDraftIdFailure("failed-screen.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            val keptId = importPng("kept-screen", png("kept", Color.BLUE), expectedCount = 1)
            sendFailingScreen(failure)
            failure.release.complete(Unit)
            await { "failed-screen" in results && controller.isAssistantHandoffReady() }
            assertNull(results.getValue("failed-screen").draftId)

            val text = "两张图都已结算后点击发送"
            send("send") {
                putString("text", text)
                putString("sendRequestId", SEND_ID)
            }
            assertRejectedDraft(keptId, text, "屏幕附件无法读取，请重新圈选")
            // 重复投递原命令仍保持拒绝，新的发送请求才提交保留下来的草稿。
            send("send") { putString("sendRequestId", SEND_ID) }
            assertNull(state.sendReceipt?.clientMessageId)
            assertAcceptedDraft("retry-settled-failure", "$text（已编辑）", keptId)
        }
    }

    @Test
    fun selectingAgainSupersedesAnAlreadySettledFailure() {
        val failure = BeforeDraftIdFailure("failed-screen.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            sendFailingScreen(failure)
            failure.release.complete(Unit)
            await { "failed-screen" in results && controller.isAssistantHandoffReady() }
            assertNull(results.getValue("failed-screen").draftId)

            val keptId = importPng("reselected-screen", png("reselected", Color.BLUE), expectedCount = 1)
            assertAcceptedDraft("send-reselected", "重新选图后发送", keptId)
        }
    }

    @Test
    fun oldTargetFailureDoesNotRejectTheNewThreadDraft() {
        val failure = BeforeDraftIdFailure("failed-screen.png")
        withAssistantScreenImportBridge(local(MAIN_SESSION), wrapUploads = failure::wrap) {
            sendFailingScreen(failure)
            val next = local(NEXT_SESSION)
            try {
                controller.openThread(next)
                await { state.activeThread == next }
                val keptId = importPng("new-thread-screen", png("new-thread", Color.BLUE), expectedCount = 1)
                failure.release.complete(Unit)
                await { "failed-screen" in results && controller.isAssistantHandoffReady() }
                assertNull(results.getValue("failed-screen").draftId)
                assertAcceptedDraft("send-new-thread", "新对话的草稿", keptId, next)
            } finally {
                failure.release.complete(Unit)
            }
        }
    }

    private suspend fun AssistantScreenImportBridgeFixture.Bridge.sendFailingScreen(failure: BeforeDraftIdFailure) {
        sendScreen("failed-screen", png("failure", Color.RED), filename = "failed-screen.png")
        await { failure.entered.isCompleted && controller.pendingAttachmentImportCount == 0 }
    }

    // 附件处理和本地历史恢复各自完成。保留导入交错，只在预期成功的点击前等目标会话就绪。
    private suspend fun AssistantScreenImportBridgeFixture.Bridge.awaitHistory(target: String) {
        await { controller.state.value.let { it.activeThreadId == target && it.historyHydrated } }
    }

    private suspend fun AssistantScreenImportBridgeFixture.Bridge.assertAcceptedDraft(
        id: String, text: String, keptId: String, target: String = local(MAIN_SESSION),
    ) {
        awaitHistory(target)
        send("send") {
            putString("text", text)
            putString("sendRequestId", id)
        }
        await { state.sendReceipt?.requestId == id }
        val clientId = requireNotNull(state.sendReceipt?.clientMessageId)
        await { frames.any { frame -> frame.state.timeline.any { it.clientMessageId == clientId } } }
        val entry = frames.firstNotNullOf { frame -> frame.state.timeline.firstOrNull { it.clientMessageId == clientId } }
        assertEquals(text, entry.text)
        assertEquals(keptId, entry.attachments.single().draftId)
    }

    private suspend fun AssistantScreenImportBridgeFixture.Bridge.awaitWaitingSend(
        failure: BeforeDraftIdFailure,
        text: String,
    ): String {
        try {
            await { failure.entered.isCompleted && state.attachments.size == 1 }
            val keptId = state.attachments.single().draftId
            send("send") {
                putString("text", text)
                putString("sendRequestId", SEND_ID)
            }
            assertNull(state.sendReceipt)
            return keptId
        } finally {
            failure.release.complete(Unit)
        }
    }

    private suspend fun AssistantScreenImportBridgeFixture.Bridge.assertRejectedDraft(
        keptId: String,
        text: String,
        notice: String,
    ) {
        await { state.sendReceipt?.requestId == SEND_ID }
        assertNull(state.sendReceipt?.clientMessageId)
        assertEquals(notice, state.notice?.message)
        assertFalse(frames.any { frame -> frame.state.timeline.any { it.text == text } })
        assertEquals(text, state.draft)
        assertEquals(ComposerState.EDITING.name, state.composer)
        assertEquals(keptId, state.attachments.single().draftId)
        val edited = "$text（已编辑）"
        send("draft") { putString("text", edited) }
        await { state.draft == edited }
        assertEquals(keptId, state.attachments.single().draftId)
    }

    /** 仅一个导入在调用真实暂存器之前抛错，因而不会得到草稿 ID。 */
    private class BeforeDraftIdFailure(private val filename: String) {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        fun wrap(delegate: AttachmentDraftCoordinator): AttachmentDraftCoordinator =
            object : AttachmentDraftCoordinator by delegate {
                override suspend fun prepare(selection: LocalAttachmentSelection): AttachmentDraft {
                    if (selection.filename != filename) return delegate.prepare(selection)
                    entered.complete(Unit)
                    release.await()
                    throw IOException("测试附件在分配草稿 ID 前失败")
                }
            }
    }

    private companion object {
        const val SEND_ID = "send-with-unprepared-image"
    }
}
