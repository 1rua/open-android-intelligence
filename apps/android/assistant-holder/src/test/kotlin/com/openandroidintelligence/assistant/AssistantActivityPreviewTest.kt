package com.openandroidintelligence.assistant

import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Message
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.assistant.AssistantStateDto
import com.openandroidintelligence.conversation.assistant.AssistantStateFrames
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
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
@Config(sdk = [31, 34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantActivityPreviewTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    @Suppress("DEPRECATION")
    fun systemBackClosesThePreviewBeforeLeavingTheFallbackActivity() {
        val lifecycle = Robolectric.buildActivity(AssistantActivity::class.java).setup()
        val activity = lifecycle.get()
        try {
            connectWithAttachment()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("attachment-image-target:photo").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("attachment-image-target:photo").performClick()
            compose.onNodeWithContentDescription("关闭大图预览").assertIsDisplayed()

            compose.runOnIdle { activity.onBackPressed() }
            compose.onNodeWithContentDescription("关闭大图预览").assertDoesNotExist()
            assertFalse(activity.isFinishing)
            compose.onNodeWithTag(AssistantSessionRootTags.ROOT).assertIsDisplayed()

            compose.runOnIdle { activity.onBackPressed() }
            assertTrue(activity.isFinishing)
        } finally {
            lifecycle.pause().stop().destroy()
        }
    }

    private fun connectWithAttachment() {
        val application = RuntimeEnvironment.getApplication()
        val service = Messenger(Handler(Looper.getMainLooper()) { incoming ->
            if (incoming.data.getString("command") == "connect") incoming.replyTo.send(attachmentFrame())
            true
        })
        shadowOf(application).boundServiceConnections.single()
            .onServiceConnected(ComponentName(application, "TestBridge"), service.binder)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun attachmentFrame(): Message {
        val attachment = TimelineAttachment(
            "photo", "photo.png", "image/png", previewBytes = png(), localState = AttachmentLocalState.SAVED,
        )
        val entry = TimelineEntry("message", "user", "预览图片", true, 1L, false, null, attachments = listOf(attachment))
        val state = AssistantStateDto(
            revision = 1L, connected = true, sessionReady = true, sessionId = "session", activeThread = "thread",
        )
        return requireNotNull(AssistantStateFrames.build("token", state, listOf(entry), null))
    }

    private fun png(): ByteArray {
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            image.recycle()
        }
    }
}
