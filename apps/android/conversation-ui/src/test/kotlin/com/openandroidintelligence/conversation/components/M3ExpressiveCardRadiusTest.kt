package com.openandroidintelligence.conversation.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.AppRadius
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 验证 Expressive 卡片默认圆角与统一 20dp 卡片令牌保持一致。
 *
 * 45° 对角线上的圆弧交点为 `d = R * (1 - 1 / sqrt(2))`：
 * - 12dp → 3.51dp，16dp → 4.69dp，20dp → 5.86dp，24dp → 7.03dp。
 * 因此在 480dpi（1dp = 3px）下取样外侧 `(5.2.dp, 5.2.dp)` 与内侧 `(6.4.dp, 6.4.dp)`，
 * 能够严格区分 20dp 与 12dp / 16dp / 24dp，并远离抗锯齿边缘。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-480dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class M3ExpressiveCardRadiusTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun expressiveCardsDefaultToUnified20DpCornerRadiusDistinguishedFrom16DpAnd24Dp() {
        val scheme = lightColorScheme()
        lateinit var rootView: View

        compose.setContent {
            MaterialTheme(colorScheme = scheme) {
                rootView = LocalView.current
                Column(Modifier.width(200.dp).background(scheme.background)) {
                    M3ExpressiveCard(
                        modifier = Modifier.fillMaxWidth().testTag("default-radius-card"),
                        containerColor = scheme.primary,
                    ) { Text("Default Card") }
                    M3ExpandableExpressiveCard(
                        expanded = false,
                        onExpandedChange = {},
                        modifier = Modifier.fillMaxWidth().testTag("default-radius-expandable"),
                        containerColor = scheme.primary,
                        header = { Text("Default Expandable", modifier = Modifier.padding(12.dp)) },
                        expandedContent = { Text("Body") },
                    )
                    M3ExpressiveCard(
                        modifier = Modifier.fillMaxWidth().testTag("control-16dp-card"),
                        containerColor = scheme.primary,
                        restingCornerRadius = 16.dp,
                    ) { Text("Control 16dp") }
                    M3ExpressiveCard(
                        modifier = Modifier.fillMaxWidth().testTag("control-24dp-card"),
                        containerColor = scheme.primary,
                        restingCornerRadius = 24.dp,
                    ) { Text("Control 24dp") }
                }
            }
        }
        compose.waitForIdle()

        assertEquals(20.dp, AppRadius.Card)
        assertEquals(AppRadius.Bubble, AppRadius.Card)
        val outerPx = with(compose.density) { 5.2.dp.roundToPx() }
        val innerPx = with(compose.density) { 6.4.dp.roundToPx() }

        // 对照组自证采样点几何区分力：16dp 在外侧点已填充，24dp 在内侧点仍露背景。
        assertColor("16dp control card must be filled at 5.2dp probe", scheme.primary, capturePixelAt("control-16dp-card", rootView, outerPx, outerPx))
        assertColor("24dp control card must expose background at 6.4dp probe", scheme.background, capturePixelAt("control-24dp-card", rootView, innerPx, innerPx))

        // 默认 M3ExpressiveCard 与 M3ExpandableExpressiveCard 必须精确落入 20dp 圆弧区间。
        assertCornerRadius20Dp("default-radius-card", rootView, scheme.background, scheme.primary, outerPx, innerPx)
        assertCornerRadius20Dp("default-radius-expandable", rootView, scheme.background, scheme.primary, outerPx, innerPx)
    }

    private fun assertCornerRadius20Dp(
        tag: String,
        rootView: View,
        background: Color,
        fill: Color,
        outerPx: Int,
        innerPx: Int,
    ) {
        assertColor("$tag must expose background outside 20dp arc (rules out 12dp/16dp)", background, capturePixelAt(tag, rootView, outerPx, outerPx))
        assertColor("$tag must be filled inside 20dp arc (rules out 24dp)", fill, capturePixelAt(tag, rootView, innerPx, innerPx))
    }

    private fun capturePixelAt(tag: String, rootView: View, x: Int, y: Int): Color {
        val bounds = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val map = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(
                bounds.width.toInt().coerceAtLeast(1),
                bounds.height.toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            rootView.draw(canvas)
            bitmap.asImageBitmap()
        }.toPixelMap()
        return map[x.coerceIn(0, map.width - 1), y.coerceIn(0, map.height - 1)]
    }

    private fun assertColor(message: String, expected: Color, actual: Color) {
        assertEquals(message, expected.red, actual.red, 0.03f)
        assertEquals(message, expected.green, actual.green, 0.03f)
        assertEquals(message, expected.blue, actual.blue, 0.03f)
    }
}
