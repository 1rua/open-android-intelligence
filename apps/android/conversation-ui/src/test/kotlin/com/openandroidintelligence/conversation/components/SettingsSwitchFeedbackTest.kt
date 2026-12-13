package com.openandroidintelligence.conversation.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SettingsSwitchFeedbackTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pressingTheLabelExpandsTheNativeThumbAndCancellationDoesNotToggle() {
        var changes = 0
        lateinit var root: View
        var thumbColor = Color.Unspecified
        compose.setContent {
            MaterialTheme {
                root = LocalView.current
                thumbColor = SwitchDefaults.colors().uncheckedThumbColor
                SettingsSectionCard(contentPadding = PaddingValues()) {
                    SettingsSwitchItem("系统动态取色", false, { changes++ }, Modifier.testTag("switch"))
                }
            }
        }
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(1)
        val row = compose.onNodeWithTag("switch")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .assertHeightIsAtLeast(48.dp)
        val bounds = row.fetchSemanticsNode().boundsInRoot
        val resting = thumbPixels(root, thumbColor, bounds.center.y.toInt(), bounds.right.toInt())
        row.performTouchInput { down(centerLeft) }
        compose.mainClock.advanceTimeBy(300L)
        val pressed = thumbPixels(root, thumbColor, bounds.center.y.toInt(), bounds.right.toInt())
        assertTrue("按住开关行左侧时原生拇指应变大，静息 $resting，按下 $pressed", resting > 0 && pressed > resting)
        row.performTouchInput { cancel() }
        row.assertIsOff()
        assertEquals(0, changes)
        assertEquals(resting, thumbPixels(root, thumbColor, bounds.center.y.toInt(), bounds.right.toInt()))
    }

    // 直接绘制真实 Compose 视图，只在开关所在的行尾区域观察拇指前景。
    private fun thumbPixels(root: View, color: Color, centerY: Int, right: Int): Int = compose.runOnIdle {
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        (right * 3 / 4 until right).count { x -> bitmap.getPixel(x, centerY) == color.toArgb() }
    }
}
