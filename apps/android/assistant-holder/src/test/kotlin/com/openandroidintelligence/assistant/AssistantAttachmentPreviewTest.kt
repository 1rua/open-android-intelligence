package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantAttachmentPreviewTest {
    @get:Rule val compose = createComposeRule()

    @Test fun restoredDraftDoesNotClaimTheNextScreenshotWithTheSameName() {
        val previous = screenshot("draft-a")
        val next = screenshot("draft-b")
        val firstPreview = png(Color.RED)
        val nextPreview = png(Color.BLUE)
        val state = mutableStateOf(AssistantState(connected = true, sessionId = "session", activeThread = "thread"))
        val client = AssistantBridgeClient(RuntimeEnvironment.getApplication())
        val controller = AssistantSessionUiController()
        val previews = AssistantLocalPreviews()
        try {
            compose.setContent { AssistantSessionContentWithState(state.value, client, controller, previews) }
            compose.runOnIdle {
                previews.put("selection", firstPreview)
                previews.markPendingImage("selection")
                state.value = state.value.copy(attachments = listOf(previous))
            }
            compose.onNodeWithTag(AssistantCompactBarTags.attachment(previous.draftId)).assertExists()
            assertArrayEquals(firstPreview, previews.thumbnail(previous.localKey))

            compose.runOnIdle { state.value = state.value.copy(attachments = emptyList()) }
            compose.onNodeWithTag(AssistantCompactBarTags.attachment(previous.draftId)).assertDoesNotExist()
            compose.runOnIdle {
                previews.put("selection", nextPreview)
                previews.markPendingImage("selection")
                state.value = state.value.copy(attachments = listOf(previous))
            }
            compose.onNodeWithTag(AssistantCompactBarTags.attachment(previous.draftId)).assertExists()
            assertArrayEquals(firstPreview, previews.thumbnail(previous.localKey))

            compose.runOnIdle { state.value = state.value.copy(attachments = listOf(previous, next)) }
            compose.onNodeWithTag(AssistantCompactBarTags.attachment(next.draftId)).assertExists()
            assertArrayEquals(nextPreview, previews.thumbnail(next.localKey))
            assertNull(previews.thumbnail("selection"))
        } finally {
            client.dispose()
            previews.close()
        }
    }

    private fun screenshot(id: String) = AssistantAttachmentDto(id, "assist-screen.png", "image/png", isImage = true, localKey = id)

    private fun png(color: Int): ByteArray = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
