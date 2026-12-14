package com.openandroidintelligence.mobile.settings

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.InputChipDefaults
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
import com.openandroidintelligence.mobile.push.PushFilterEditor
import com.openandroidintelligence.ui.resources.R as UiR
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
        val categories = SettingsCategory.entries
        val rows = categories.map { compose.onNodeWithText(it.label) }
        val bounds = rows.map { it.fetchSemanticsNode().touchBoundsInRoot }
        val gaps = bounds.zipWithNext { current, next -> next.top - current.bottom }
        val screen = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue("底部分组应利用可用高度", bounds.last().bottom >= screen.bottom * 0.86f)
        assertTrue("组间留白应比组内更明显", gaps[1] > gaps[0] && gaps[3] > gaps[2])
        rows.forEach { it.assertHeightIsAtLeast(48.dp).performClick() }
        assertEquals(categories.map { it.route }, routes)
    }

    @Test fun addFilterUsesOfficialPressedOutlineAndActsOnlyOnRelease() {
        lateinit var pressed: Shape
        var count = 0
        compose.setContent {
            MaterialExpressiveTheme {
                pressed = ButtonDefaults.shapes().pressedShape
                Column {
                    SettingsTonalPillButton("添加", { count++ }, Modifier.testTag("add"))
                }
            }
        }
        val button = compose.onNodeWithTag("add")
        val initial = button.fetchSemanticsNode().touchBoundsInRoot
        compose.mainClock.autoAdvance = false
        button.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(400L)
        assertShape("add", pressed)
        assertEquals(initial, button.fetchSemanticsNode().touchBoundsInRoot)
        assertEquals(0, count)
        button.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals(1, count) }
        button.assertHeightIsAtLeast(48.dp)
    }

    @Test fun filterHasOfficialRestAndSelectedShapes() {
        lateinit var rest: Shape
        lateinit var active: Shape
        val chosen = mutableStateOf(false)
        compose.setContent {
            MaterialExpressiveTheme {
                val shapes = FilterChipDefaults.shapes()
                rest = shapes.shape
                active = shapes.selectedShape
                SettingsFilterPill("关键词", chosen.value, enabled = true, { chosen.value = true }, Modifier.testTag("filter"))
            }
        }
        assertShape("filter", rest)
        compose.onNodeWithTag("filter").performClick().assertIsSelected()
        assertShape("filter", active)
    }

    @Test fun populatedFilterFieldKeepsItsPurposeAndUsesOfficialBodyScale() {
        compose.setContent {
            MaterialExpressiveTheme {
                SettingsPillTextField("过滤内容", {}, "关键词", modifier = Modifier.testTag("input"))
            }
        }
        val field = compose.onNodeWithTag("input").assertHeightIsAtLeast(48.dp)
        val layouts = mutableListOf<TextLayoutResult>()
        field.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(Typography().bodyLarge.fontSize, layouts.single().layoutInput.style.fontSize)
        assertEquals(listOf("关键词"), field.fetchSemanticsNode().config[SemanticsProperties.ContentDescription])
    }

    @Test fun savedFilterUsesNativeInputChipAndCanBeRemoved() {
        lateinit var rest: Shape
        val values = mutableStateOf(setOf("Mail"))
        compose.setContent {
            MaterialExpressiveTheme {
                rest = InputChipDefaults.shapes().shape
                PushFilterEditor(
                    labelRes = UiR.string.capability_push_keywords_hint,
                    values = values.value,
                    enabled = true,
                    tagPrefix = "entry",
                    onChange = { values.value = it },
                )
            }
        }
        assertShape("entry-chip-Mail", rest)
        compose.onNodeWithTag("entry-chip-Mail").performClick()
        compose.onNodeWithTag("entry-chip-Mail").assertDoesNotExist()
        compose.runOnIdle { assertEquals(emptySet<String>(), values.value) }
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
