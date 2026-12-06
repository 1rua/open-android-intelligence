package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.assistant.AssistantSendReceiptDto
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.resources.R as UiR
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantAttachmentSessionWindowTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun backDismissesTheImageBeforeItClosesTheVoiceInteractionSession() {
        installBridge()
        val service = Robolectric.buildService(AssistantSessionService::class.java).create()
        val session = service.get().onNewSession(null)
        val window = shadowOf(session)
        window.create()
        try {
            session.show(Bundle(), 0)
            assertTrue(window.isWindowShowing)
            val send = RuntimeEnvironment.getApplication().getString(UiR.string.assistant_compact_action_send)
            compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription(send).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(send).performClick()

            val thumbnail = compose.onNodeWithTag(THUMBNAIL_TAG)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(THUMBNAIL_TAG).fetchSemanticsNodes().isNotEmpty() }
            thumbnail.assertIsDisplayed().performClick()
            val close = compose.onNodeWithContentDescription("关闭大图预览")
            close.assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(IMAGE_TAG, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag(IMAGE_TAG, useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag(AssistantSessionRootTags.ROOT).assertDoesNotExist()

            compose.runOnIdle { session.onBackPressed() }
            close.assertDoesNotExist()
            assertTrue(window.isWindowShowing)
            thumbnail.assertIsDisplayed()

            compose.runOnIdle { session.onBackPressed() }
            assertFalse(window.isWindowShowing)
        } finally {
            session.onDestroy()
            service.destroy()
        }
    }

    /** 主进程测试端只替换 Binder 对端，连接、发送接纳与图片数据均经过真实帧。 */
    private fun installBridge() {
        val application = RuntimeEnvironment.getApplication()
        val bridge = Messenger(Handler(Looper.getMainLooper()) { incoming ->
            when (incoming.data.getString("command")) {
                "connect" -> incoming.replyTo.send(stateFrame())
                "send" -> incoming.replyTo.send(stateFrame(requireNotNull(incoming.data.getString("sendRequestId"))))
            }
            true
        })
        shadowOf(application).setComponentNameAndServiceForBindService(ComponentName(application, "TestBridge"), bridge.binder)
    }

    private fun stateFrame(sendRequestId: String? = null): Message {
        val state = AssistantStateDto(
            revision = if (sendRequestId == null) 1L else 2L,
            connected = true,
            sessionReady = true,
            sessionId = "session",
            activeThread = "thread",
            draft = if (sendRequestId == null) "请看图片" else "",
            sendReceipt = sendRequestId?.let { AssistantSendReceiptDto(it, "message") },
        )
        val entries = if (sendRequestId == null) emptyList() else listOf(imageEntry())
        return requireNotNull(AssistantStateFrames.build("token", state, entries, null))
    }

    private fun imageEntry(): TimelineEntry {
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        val png = try {
            ByteArrayOutputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            image.recycle()
        }
        val attachment = TimelineAttachment(
            "photo", "photo.png", "image/png", previewBytes = png, localState = AttachmentLocalState.SAVED,
        )
        return TimelineEntry("message", "user", "请看图片", true, 1L, false, null, attachments = listOf(attachment))
    }

    private companion object {
        const val THUMBNAIL_TAG = "attachment-image-target:photo"
        const val IMAGE_TAG = "attachment-lightbox-image"
    }
}
