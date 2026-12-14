package com.openandroidintelligence.plugin.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.theme.Dimensions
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
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PluginScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private lateinit var view: View
    private val submissions = mutableListOf<PluginUiActionValue>()
    private val examples = UiContribution(
        id = "preferences",
        title = "插件设置",
        root = UiComponent.Section(
            id = "general",
            label = "常规",
            children = listOf(
                UiComponent.Toggle("notify", "启用通知", true, UiActionId.SET_SETTING),
                UiComponent.Select(
                    id = "sync", label = "同步方式", value = "manual",
                    options = listOf(UiSelectOption("manual", "手动同步"), UiSelectOption("auto", "自动同步")),
                    action = UiActionId.SET_SETTING,
                ),
                UiComponent.Button("refresh", "立即同步", UiActionId.INVOKE_CAPABILITY),
            ),
        ),
    )

    @Test fun lightCompactSelection() = checkSelection("light", 360.dp)

    @Test fun darkCompactSelection() = checkSelection("dark", 360.dp, dark = true)

    @Test
    @Config(qualifiers = "zh-rCN-w900dp-h800dp-mdpi")
    fun dynamicWideSelectionWithLargeText() = checkSelection("dynamic-wide-large", 840.dp, dynamic = true, scale = 1.5f)

    private fun checkSelection(name: String, width: Dp, dark: Boolean = false, dynamic: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale)) {
                OpenAndroidIntelligenceTheme(darkTheme = dark, dynamicColor = dynamic) {
                    Surface(Modifier.width(width).testTag("plugin-preview"), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        PluginDeclarativeUi(
                            contribution = examples,
                            onAction = { _, _, value -> submissions.add(value) },
                            modifier = Modifier.padding(Dimensions.SpaceMedium),
                        )
                    }
                }
            }
        }
        compose.onNodeWithTag("plugin-preview").assertWidthIsEqualTo(width)
        compose.onNodeWithText("手动同步").assertIsSelected()
        val action = compose.onNodeWithText("自动同步").assertHeightIsAtLeast(48.dp).assertIsNotSelected()
        val idle = frame()
        compose.mainClock.autoAdvance = false
        val pressed = try {
            action.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(320)
            compose.runOnIdle { assertTrue(submissions.isEmpty()) }
            frame()
        } finally {
            action.performTouchInput { up() }
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals(listOf(PluginUiActionValue.ChoiceValue("auto")), submissions) }
        assertFalse("按住时官方列表应产生独立的形状反馈", idle.sameAs(pressed))
        verify(idle, "$name-resting")
        verify(pressed, "$name-pressed")
    }

    private fun frame(): Bitmap {
        val bounds = compose.onNodeWithTag("plugin-preview").fetchSemanticsNode().boundsInRoot
        return compose.runOnIdle {
            Bitmap.createBitmap(bounds.width.roundToInt(), bounds.height.roundToInt(), Bitmap.Config.ARGB_8888).also {
                view.draw(Canvas(it).apply { translate(-bounds.left, -bounds.top) })
            }
        }
    }

    private fun verify(bitmap: Bitmap, name: String) {
        val golden = File("src/test/resources/screenshots/plugin-$name.png")
        if (!java.lang.Boolean.getBoolean("roborazzi.test.record")) {
            check(java.lang.Boolean.getBoolean("roborazzi.test.verify"))
            assertTrue("缺少插件界面基准图 ${golden.path}", golden.isFile)
        }
        bitmap.captureRoboImage(golden, RoborazziOptions(captureType = RoborazziOptions.CaptureType.Screenshot()))
    }
}
