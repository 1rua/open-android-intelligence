package com.openandroidintelligence.mobile.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.openandroidintelligence.mobile.SettingsPresentation
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-mdpi", application = Application::class)
class SettingsActionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun themeModeMorphsOnPressAndSelectionWithoutResizingTheTarget() {
        val chosen = mutableStateOf(0)
        lateinit var pressed: Shape
        lateinit var checked: Shape
        compose.setContent {
            MaterialExpressiveTheme {
                val shapes = ButtonGroupDefaults.connectedMiddleButtonShapes()
                pressed = shapes.pressedShape
                checked = shapes.checkedShape
                SettingsAdaptiveSingleChoiceSelector(
                    listOf(0, 1, 2), chosen.value, { listOf("跟随系统", "浅色", "深色")[it] },
                    { chosen.value = it }, itemModifier = { Modifier.testTag("mode-$it") },
                )
            }
        }
        val light = compose.onNodeWithTag("mode-1")
        val initial = light.fetchSemanticsNode().touchBoundsInRoot
        compose.mainClock.autoAdvance = false
        light.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(440L)
        assertShape("mode-1", pressed)
        assertEquals(initial, light.fetchSemanticsNode().touchBoundsInRoot)
        assertEquals(0, chosen.value)
        light.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        light.assertIsSelected().assertHeightIsAtLeast(48.dp)
        assertShape("mode-1", checked)
        assertEquals(1, chosen.value)
    }

    @Test fun settingsOverviewSeparatesCategoriesAndKeepsNavigationInOrder() {
        val routes = mutableListOf<String>()
        compose.setContent {
            MaterialExpressiveTheme {
                SettingsOverview(SettingsPresentation.SCREEN, {}, { routes += it })
            }
        }
        val context = ApplicationProvider.getApplicationContext<Application>()
        val categories = SettingsCategory.entries
        val rows = categories.map { compose.onNodeWithText(context.getString(it.labelRes)) }
        val bounds = rows.map { it.fetchSemanticsNode().touchBoundsInRoot }
        val gaps = bounds.zipWithNext { current, next -> next.top - current.bottom }
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("底部分组应利用可用高度", bounds.last().bottom >= screen.bottom * 0.86f)
        assertTrue("组间留白应比组内更明显", gaps[1] > gaps[0] && gaps[3] > gaps[2])
        rows.forEach { it.assertHeightIsAtLeast(48.dp).performClick() }
        assertEquals(categories.map { it.route }, routes)
    }

    @Test fun readOnlyPermissionUsesBadgeTypeWithoutATapTarget() {
        compose.setContent {
            MaterialExpressiveTheme {
                SettingsStatusPill("已就绪", Modifier.testTag("read-only"))
            }
        }
        val label = compose.onNodeWithTag("read-only", useUnmergedTree = true).assertHasNoClickAction()
        val layouts = mutableListOf<TextLayoutResult>()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(Typography().labelSmall.fontSize, layouts.single().layoutInput.style.fontSize)
    }

    private fun assertShape(tag: String, expected: Shape) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        val size = Size(node.boundsInRoot.width, node.boundsInRoot.height)
        fun outline(shape: Shape) = shape.createOutline(size, LayoutDirection.Ltr, compose.density)
        assertEquals(outline(expected), outline(node.config[SemanticsProperties.Shape]))
    }
}
