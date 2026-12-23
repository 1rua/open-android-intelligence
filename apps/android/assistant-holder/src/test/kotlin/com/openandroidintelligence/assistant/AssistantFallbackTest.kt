package com.openandroidintelligence.assistant

import android.content.Context
import com.openandroidintelligence.conversation.theme.ThemePalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantFallbackTest {
    @Test fun startupBeforeBridgeUsesMonetUnlessExplicitlyDisabled() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(readFallbackAppearance(context).dynamicColor)
        val preferences = context.getSharedPreferences("open_android_intelligence_appearance", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("dynamic_color", false).apply()
        val appearance = readFallbackAppearance(context)
        assertFalse(appearance.dynamicColor)
        assertEquals(ThemePalette.EMBER, appearance.resolvedPalette())
    }

    @Test fun startupBeforeBridgeUsesStreamingHapticsUnlessExplicitlyDisabled() {
        val context = RuntimeEnvironment.getApplication()
        assertTrue(readFallbackAppearance(context).streamingHapticFeedback)

        val preferences = context.getSharedPreferences("open_android_intelligence_appearance", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("streaming_haptic_feedback", false).apply()

        assertFalse(readFallbackAppearance(context).streamingHapticFeedback)
    }
}
