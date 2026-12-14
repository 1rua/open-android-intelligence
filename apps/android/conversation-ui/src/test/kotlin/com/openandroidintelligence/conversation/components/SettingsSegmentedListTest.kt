package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-mdpi")
class SettingsSegmentedListTest {
    @get:Rule val compose = createComposeRule()

    @Test fun hostChoiceExposesSelectionAndNavigationStaysAButton() {
        val chosen = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Column {
                    SettingsListItem(
                        "主机", Modifier.testTag("host"), selected = chosen.value, onClick = { chosen.value = true },
                    )
                    SettingsNavigationItem("详情", {}, Modifier.testTag("navigation"))
                }
            }
        }
        compose.onNodeWithTag("host")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertHeightIsAtLeast(48.dp)
            .assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithTag("navigation")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHeightIsAtLeast(48.dp)
    }

    @Test fun selectedDestinationRemainsAButtonInTheDetailSidebar() {
        compose.setContent {
            MaterialTheme {
                SettingsSegmentedList(1) {
                    SettingsNavigationItem("详情", {}, Modifier.testTag("route"), selected = true)
                }
            }
        }
        compose.onNodeWithTag("route")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertIsSelected()
    }

    @Test fun firstMiddleLastAndSingleRowsFollowOfficialSegmentShapesAndGap() {
        val count = mutableStateOf(3)
        val shapes = mutableListOf<Shape>()
        compose.setContent {
            MaterialTheme {
                shapes.clear()
                repeat(count.value) { shapes += ListItemDefaults.segmentedShapes(it, count.value).shape }
                SettingsSegmentedList(count.value) { index ->
                    SettingsNavigationItem("入口 $index", {}, Modifier.testTag("row-$index"))
                }
            }
        }
        compose.waitForIdle()
        val first = compose.onNodeWithTag("row-0").fetchSemanticsNode().boundsInRoot
        val next = compose.onNodeWithTag("row-1").fetchSemanticsNode().boundsInRoot
        val gap = with(compose.density) { ListItemDefaults.SegmentedGap.toPx() }
        assertEquals(gap, next.top - first.bottom, 0.1f)
        shapes.forEachIndexed(::assertRowShape)
        compose.runOnIdle { count.value = 1 }
        compose.waitForIdle()
        assertRowShape(0, shapes.single())
    }

    private fun assertRowShape(index: Int, expected: Shape) {
        val row = compose.onNodeWithTag("row-$index").fetchSemanticsNode()
        val size = Size(row.boundsInRoot.width, row.boundsInRoot.height)
        fun outline(shape: Shape): Outline = shape.createOutline(size, LayoutDirection.Ltr, compose.density)
        assertEquals(outline(expected), outline(row.config[SemanticsProperties.Shape]))
    }
}
