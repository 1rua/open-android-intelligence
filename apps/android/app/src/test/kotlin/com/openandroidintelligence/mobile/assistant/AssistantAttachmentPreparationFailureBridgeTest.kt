package com.openandroidintelligence.mobile.assistant

import android.graphics.Color
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.ports.AttachmentDraftCoordinator
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantAttachmentPreparationFailureBridgeTest {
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
