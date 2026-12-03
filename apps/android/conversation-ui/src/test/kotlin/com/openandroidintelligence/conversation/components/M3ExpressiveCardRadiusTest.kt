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

/** 验证 Expressive 卡片默认圆角与统一 20dp 卡片令牌保持一致。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class M3ExpressiveCardRadiusTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun expressiveCardsDefaultToUnifiedCardCornerRadius() {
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
                }
            }
        }
        compose.waitForIdle()

        assertEquals(20.dp, AppRadius.Card)
        assertEquals(AppRadius.Bubble, AppRadius.Card)
        // 20dp 圆角下，卡片左上角 (2, 2) 像素位于圆角弧外，露出宿主背景色。
        assertColor("Default M3ExpressiveCard uses 20dp AppRadius.Card", scheme.background, capturePixelAt("default-radius-card", rootView, 2, 2))
        assertColor("Default M3ExpandableExpressiveCard uses 20dp AppRadius.Card", scheme.background, capturePixelAt("default-radius-expandable", rootView, 2, 2))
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
