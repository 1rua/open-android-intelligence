package com.openandroidintelligence.conversation.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantThemeDefaultTest {
    @Test fun missingAppearanceFollowsSystemButExplicitOptOutSurvives() {
        assertTrue(AssistantAppearanceDto().dynamicColor)
        assertTrue(requireNotNull(decodeState("""{"version":2,"appearance":{}}""")).appearance.dynamicColor)
        val state = AssistantStateDto(appearance = AssistantAppearanceDto(dynamicColor = false))
        assertFalse(requireNotNull(decodeState(encodeState(state))).appearance.dynamicColor)
    }

    @Test fun missingPaletteFallsBackToEmberWithoutChangingExplicitIndigo() {
        for ((field, expected) in listOf("" to "EMBER", ""","palette":" " """ to "EMBER", ""","palette":"INDIGO" """ to "INDIGO")) {
            val json = """{"version":2,"appearance":{"dynamicColor":false$field}}"""
            assertEquals(expected, requireNotNull(decodeState(json)).appearance.palette)
        }
    }

    @Test fun missingHapticPreferenceFollowsEnabledDefault() {
        assertTrue(requireNotNull(decodeState("""{"version":2,"appearance":{}}""")).appearance.streamingHapticFeedback)
        assertTrue(requireNotNull(decodeState("""{"version":2}""")).appearance.streamingHapticFeedback)
    }
}
