package com.openandroidintelligence.conversation.components

import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisclosureCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun headerKeepsItsSizeAndBodyActionsAreIndependent() {
        val expanded = mutableStateOf(false)
        var copies = 0
        compose.setContent {
            MaterialTheme {
                DisclosureCard(
                    expanded = expanded.value,
                    onExpandedChange = { expanded.value = it },
                    toggleClickLabel = "展开或收起",
                    toggleStateDescription = if (expanded.value) "展开" else "收起",
                    modifier = Modifier.testTag("card"),
                    header = { Text("详情") },
                    expandedContent = {
                        SelectionContainer { Text("正文") }
                        TextButton(onClick = { copies++ }) { Text("复制") }
                    },
                )
            }
        }
        val header = compose.onNodeWithText("详情").assertHeightIsAtLeast(48.dp)
        val pressedHeader = header
        val width = pressedHeader.fetchSemanticsNode().boundsInRoot.width
        compose.mainClock.autoAdvance = false
        header.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(width, pressedHeader.fetchSemanticsNode().boundsInRoot.width, 0.1f)
        header.performTouchInput { up() }
        compose.mainClock.autoAdvance = true
        compose.onNodeWithText("复制").performClick()
        assertEquals(1, copies)
        header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "展开"))
        compose.onNodeWithText("正文").assertExists()
        header.performClick()
        compose.onNodeWithText("正文").assertDoesNotExist()
    }

    @Test fun readOnlyHeaderHasNoActionAndDisabledActionCannotToggle() {
        compose.setContent {
            androidx.compose.foundation.layout.Column {
                DisclosureCard(false, null, header = { Text("只读") }, expandedContent = { Text("正文") })
                DisclosureCard(false, { error("不可触发") }, enabled = false,
                    header = { Text("不可用") }, expandedContent = { Text("正文") })
            }
        }
        compose.onNodeWithText("只读").assertHasNoClickAction()
        compose.onNodeWithText("不可用").assertIsNotEnabled()
    }
}
