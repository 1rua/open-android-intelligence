package com.openandroidintelligence.design.components

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppLoadingIndicatorTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var view: View

    @Test fun bothSourcesOfReducedMotionStopMorphingWithoutReportingAPercentage() {
        val motion = mutableStateOf(MotionPolicy())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialExpressiveTheme {
                view = LocalView.current
                CompositionLocalProvider(LocalMotionPolicy provides motion.value) {
                    AppLoadingIndicator(modifier = Modifier.testTag("load"))
                }
            }
        }
        val loading = SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo.Indeterminate,
        )
        val indicator = compose.onNodeWithTag("load")
        compose.mainClock.advanceTimeBy(32)
        indicator.assert(loading)
        assertFalse("默认加载时形状应变化", sameDrawingAfterAdvance())
        for (policy in listOf(MotionPolicy(reduceMotion = true), MotionPolicy(durationScale = 0f))) {
            compose.runOnIdle { motion.value = policy }
            compose.mainClock.advanceTimeBy(32)
            indicator.assert(loading)
            assertTrue("减少动态后图形应静止", sameDrawingAfterAdvance())
        }
    }

    private fun sameDrawingAfterAdvance(): Boolean {
        val first = capture()
        compose.mainClock.advanceTimeBy(240)
        return first.sameAs(capture())
    }

    private fun capture(): Bitmap = compose.runOnIdle {
        Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }
}
