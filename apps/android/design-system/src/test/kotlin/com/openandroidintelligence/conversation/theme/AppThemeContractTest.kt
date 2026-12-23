package com.openandroidintelligence.conversation.theme

import android.app.Application
import androidx.compose.animation.core.snap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppThemeContractTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun officialShapesAndTypeScaleKeepChineseBodyLeading() {
        assertEquals(Shapes(), AppShapes)
        val official = Typography()
        assertEquals(official.headlineLarge, AppTypography.headlineLarge)
        assertEquals(official.titleLarge, AppTypography.titleLarge)
        assertEquals(official.bodyLarge.copy(lineHeight = 26.sp), AppTypography.bodyLarge)
        assertEquals(official.bodyMedium.copy(lineHeight = 22.sp), AppTypography.bodyMedium)
        assertEquals(official.bodySmall.copy(lineHeight = 18.sp), AppTypography.bodySmall)
    }

    @Test
    fun dynamicByDefaultAndExpressiveUnlessReduced() {
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false) {
                val system = dynamicLightColorScheme(LocalContext.current)
                assertEquals(system.primary, MaterialTheme.colorScheme.primary)
                assertEquals(system.primaryFixed, MaterialTheme.colorScheme.primaryFixed)
                assertEquals(MotionScheme.expressive(), MaterialTheme.motionScheme)
            }
        }
    }

    @Test
    fun explicitOptOutFallsBackToBrandAndDisablesComponentMotion() {
        compose.setContent {
            OpenAndroidIntelligenceTheme(darkTheme = false, dynamicColor = false, reduceMotion = true) {
                assertEquals(ThemePalette.EMBER.lightScheme().primary, MaterialTheme.colorScheme.primary)
                assertEquals(snap<Float>(), MaterialTheme.motionScheme.defaultSpatialSpec<Float>())
                assertEquals(snap<Float>(), MaterialTheme.motionScheme.fastEffectsSpec<Float>())
            }
        }
    }

    @Test
    fun streamingHapticsAreOnByDefaultAndThemeRespectsOptOut() {
        compose.setContent {
            assertTrue(LocalStreamingHapticFeedbackEnabled.current)
            OpenAndroidIntelligenceTheme {
                assertTrue(LocalStreamingHapticFeedbackEnabled.current)
            }
            OpenAndroidIntelligenceTheme(streamingHapticFeedback = false) {
                assertFalse(LocalStreamingHapticFeedbackEnabled.current)
            }
        }
    }
}
