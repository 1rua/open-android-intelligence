package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var view: View
    private var sends = 0

    @Test fun lightCompactAssistant() = checkComposer("light", 360.dp)

    @Test fun darkCompactAssistant() = checkComposer("dark", 360.dp, dark = true)

    @Test
    @Config(qualifiers = "zh-rCN-w900dp-h720dp-mdpi")
    fun dynamicWideAssistantWithLargeText() = checkComposer("dynamic-wide-large", 840.dp, dynamic = true, scale = 1.5f)

    private fun checkComposer(name: String, width: Dp, dark: Boolean = false, dynamic: Boolean = false, scale: Float = 1f) {
        val editor = TextFieldState("请整理今天的计划")
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = dynamic) {
                    Surface(Modifier.width(width).testTag("assistant-preview"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        Column(Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall)) {
                            AssistantDragHandle(onRequestHandoff = {})
                            AssistantCompactBar(
                                editor = editor,
                                onDraftChange = {},
                                isGenerating = false,
                                isStopping = false,
                                onSend = { sends++ },
                                onStop = {},
                                onStartRecording = {},
                                onStartScreenSelection = {},
                                animateEntrance = false,
                            )
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("assistant-preview").assertWidthIsEqualTo(width)
        compose.onNodeWithTag(AssistantCompactBarTags.HANDLE).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag(AssistantCompactBarTags.INPUT).assertIsDisplayed()
        val action = compose.onNodeWithContentDescription("发送消息").assertHeightIsAtLeast(48.dp)
        val idle = frame()
        compose.mainClock.autoAdvance = false
        val pressed = try {
            action.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(320)
            compose.runOnIdle { assertEquals(0, sends) }
            frame()
        } finally {
            action.performTouchInput { up() }
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals(1, sends) }
        assertFalse("发送键按住后必须显示交互反馈", idle.sameAs(pressed))
        verify(idle, "$name-resting")
        verify(pressed, "$name-pressed")
    }

    private fun frame(): Bitmap {
        val bounds = compose.onNodeWithTag("assistant-preview").fetchSemanticsNode().boundsInRoot
        return compose.runOnIdle {
            Bitmap.createBitmap(bounds.width.roundToInt(), bounds.height.roundToInt(), Bitmap.Config.ARGB_8888).also {
                view.draw(Canvas(it).apply { translate(-bounds.left, -bounds.top) })
            }
        }
    }

    private fun verify(bitmap: Bitmap, name: String) {
        val golden = File("src/test/resources/screenshots/assistant-$name.png")
        if (!java.lang.Boolean.getBoolean("roborazzi.test.record")) {
            check(java.lang.Boolean.getBoolean("roborazzi.test.verify"))
            assertTrue("缺少助理界面基准图 ${golden.path}", golden.isFile)
        }
        bitmap.captureRoboImage(golden, RoborazziOptions(captureType = RoborazziOptions.CaptureType.Screenshot()))
    }
}
