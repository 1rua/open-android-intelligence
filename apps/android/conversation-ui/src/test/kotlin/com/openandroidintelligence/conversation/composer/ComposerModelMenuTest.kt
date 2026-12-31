package com.openandroidintelligence.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w640dp-h320dp-land-mdpi")
class ComposerModelMenuTest {
    @get:Rule val compose = createComposeRule()

    @Test fun longCatalogFitsAboveBottomToolbarAndScrollsToTheLastOption() {
        val selections = mutableListOf<String>()
        val models = List(80) { ComposerModelOption("key-$it", "Model $it", "Provider ${it / 10}") }
        showComposer(
            ComposerModelSelectorState(null, models, null, emptyList(), onSelectModel = selections::add, onSelectEffort = {}),
        )

        val anchor = compose.onNodeWithTag(UnifiedComposerTags.MODEL_SELECTOR)
        anchor.performClick()
        val menu = compose.onNode(isPopup()).getUnclippedBoundsInRoot()
        val spaceAbove = anchor.getUnclippedBoundsInRoot().top
        assertTrue("菜单高 ${menu.height}，入口上方可用高度 $spaceAbove", menu.height <= spaceAbove)
        compose.onNodeWithText("Provider 0").assertIsDisplayed()
        compose.onNodeWithText("Model 0").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        compose.onNode(hasScrollAction() and hasAnyAncestor(isPopup())).performScrollToNode(hasText("Model 79"))
        compose.onNodeWithText("Model 79").assertIsDisplayed().performClick()
        assertEquals(listOf("key-79"), selections)
        compose.onNode(isPopup()).assertDoesNotExist()
        compose.onNodeWithTag("chat-composer-input").assertIsFocused()
    }

    @Test fun 长模型名不会遮住窄屏思考强度按钮() {
        val selectedEfforts = mutableListOf<String>()
        val model = "provider/very-long-model-identifier-with-date-2026-12-31"
        showComposer(
            ComposerModelSelectorState(
                model, listOf(ComposerModelOption("model", model)), "maximum",
                listOf(ComposerEffortOption("max", "maximum")), onSelectModel = {}, onSelectEffort = selectedEfforts::add,
            ),
            width = 332.dp,
        )
        val toolbar = compose.onNodeWithTag(UnifiedComposerTags.TOOLBAR)
        toolbar.assert(hasScrollAction())
        val effort = compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR)
        assertTrue("强度按钮应完整位于工具栏内", effort.getUnclippedBoundsInRoot().right <= toolbar.getUnclippedBoundsInRoot().right)
        effort.assertIsDisplayed().performClick()
        compose.onNodeWithTag(UnifiedComposerTags.effortOption("max")).performClick()
        assertEquals(listOf("max"), selectedEfforts)
    }

    @Test fun 极窄时仍能横滑看到思考强度() {
        val model = "provider/very-long-model-identifier-with-date-2026-12-31"
        showComposer(
            ComposerModelSelectorState(model, listOf(ComposerModelOption("model", model)), "maximum",
                listOf(ComposerEffortOption("max", "maximum")), onSelectModel = {}, onSelectEffort = {}),
            width = 205.dp,
        )
        val toolbar = compose.onNodeWithTag(UnifiedComposerTags.TOOLBAR)
        val effort = compose.onNodeWithTag(UnifiedComposerTags.EFFORT_SELECTOR, useUnmergedTree = true)
        toolbar.performTouchInput { swipeLeft() }
        effort.assertIsDisplayed().performClick()
        compose.onNodeWithTag(UnifiedComposerTags.effortOption("max")).assertIsDisplayed()
    }

    private fun showComposer(selector: ComposerModelSelectorState, width: Dp = Dp.Unspecified) {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    UnifiedComposer(
                        modifier = if (width == Dp.Unspecified) Modifier else Modifier.width(width),
                        state = UnifiedComposerState(draft = "", modelSelector = selector),
                        callbacks = UnifiedComposerCallbacks(
                            onDraftChange = {}, onSend = {}, onStop = {}, onAttachClick = {}, onVoiceClick = {},
                        ),
                    )
                }
            }
        }
        compose.onNodeWithTag("chat-composer-input").performClick()
    }
}
