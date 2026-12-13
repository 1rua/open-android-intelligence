package com.openandroidintelligence.conversation.assistant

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
}
