package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantBubbleTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun assistantBodyHasNoDecorativeLineOrEndpoint() {
        val colors = lightColorScheme()
        lateinit var root: View
        compose.setContent {
            MaterialTheme(colorScheme = colors) {
                root = LocalView.current
                MessageTimeline(listOf(TimelineEntry("a", "assistant", "回复", false, 1, false, null)))
            }
        }
        val bounds = compose.onNodeWithTag("message-bubble:a").fetchSemanticsNode().boundsInRoot
        val strip = with(compose.density) { 12.dp.roundToPx() }
        val pixels = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(strip, bounds.height.toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            root.draw(canvas)
            List(bitmap.height) { y -> List(strip) { x -> bitmap.getPixel(x, y) } }
        }
        assertTrue(pixels.none { colors.primary.toArgb() in it })
        assertTrue(pixels.none { colors.tertiary.toArgb() in it })
    }
}
