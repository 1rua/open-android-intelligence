package com.openandroidintelligence.assistant

import android.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantAttachmentPreviewTest {
    @get:Rule val compose = createComposeRule()

    private val screenWindow = AssistantScreenPreviewTestWindow(compose)

    @Test fun restoredDraftDoesNotClaimTheNextScreenshotWithTheSameName() = screenWindow.withWindow { bridge, previews ->
        val previous = screenWindow.screenshot("draft-a")
        val next = screenWindow.screenshot("draft-b")
        val firstPreview = screenWindow.submitScreen(bridge, Color.RED)
        bridge.confirm(request = 0, draftId = previous.draftId)
        bridge.publish(previous)
        screenWindow.attachment(previous).assertExists()
        assertArrayEquals(firstPreview, previews.thumbnail(previous.localKey))

        bridge.publish()
        screenWindow.attachment(previous).assertDoesNotExist()
        val nextPreview = screenWindow.submitScreen(bridge, Color.BLUE)
        bridge.publish(previous)
        screenWindow.attachment(previous).assertExists()
        assertArrayEquals(firstPreview, previews.thumbnail(previous.localKey))

        bridge.publish(previous, next)
        screenWindow.attachment(next).assertExists()
        assertNull(previews.thumbnail(next.localKey))
        bridge.confirm(request = 1, draftId = next.draftId)
        compose.waitForIdle()
        assertArrayEquals(nextPreview, previews.thumbnail(next.localKey))
    }
}
