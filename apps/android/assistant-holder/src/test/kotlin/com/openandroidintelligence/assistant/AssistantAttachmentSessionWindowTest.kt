package com.openandroidintelligence.assistant

import android.os.Bundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantAttachmentSessionWindowTest {
    @Test
    fun backDismissesTheImageBeforeItClosesTheVoiceInteractionSession() {
        val service = Robolectric.buildService(AssistantSessionService::class.java).create()
        val session = service.get().onNewSession(null)
        shadowOf(session).create()
        try {
            session.onShow(Bundle(), 0)
            val ui = ReflectionHelpers.getField<AssistantSessionUiController>(session, "uiState")
            ui.dispatch(AssistantUiEvent.SendRequested(accepted = true))
            ui.attachmentPreview.open("selected-image")

            session.onBackPressed()
            assertEquals(AssistantSurfaceState.EXPANDED_CONVERSATION, ui.visible()?.surface)
            assertFalse(ui.attachmentPreview.dismiss())

            session.onBackPressed()
            assertNull(ui.visible())
        } finally {
            session.onDestroy()
            service.destroy()
        }
    }
}
