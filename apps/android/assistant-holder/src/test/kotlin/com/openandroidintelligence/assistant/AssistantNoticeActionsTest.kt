package com.openandroidintelligence.assistant

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantNoticeActionsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun retryAndCloseHaveIndependentTouchTargets() {
        val actions = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                AssistantNoticeBar("连接已断开", onDismiss = { actions += "关闭" }, onRetry = { actions += "重试" })
            }
        }
        compose.onNodeWithText("重试").assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithContentDescription("关闭提示").assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf("重试", "关闭"), actions)
    }

    @Test fun disconnectedConversationOffersAnAccessibleRouteToTheHost() {
        val controller = AssistantSessionUiController(
            AssistantUiState.Visible(surface = AssistantSurfaceState.EXPANDED_CONVERSATION),
        )
        var launches = 0
        compose.setContent {
            MaterialTheme {
                AssistantSessionRoot(
                    draft = "", onDraftChange = {}, enabled = false, isGenerating = false,
                    isStopping = false, hasUnknownOutcome = false, onSend = { false },
                    onStop = {}, onExit = {}, onOpenApp = { launches++ }, controller = controller, resetOnEntry = false,
                )
            }
        }
        compose.onNodeWithText("打开 App").assertHeightIsAtLeast(48.dp)
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, launches)
        compose.onNodeWithText("打开 App").performTouchInput { click() }
        compose.runOnIdle { assertEquals(2, launches) }
    }
}
