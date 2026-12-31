package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.TextField
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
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
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-mdpi")
@OptIn(ExperimentalComposeUiApi::class)
class DrawerSearchFocusTest {
    @get:Rule val compose = createComposeRule()

    // 模拟手机手指操作，避免测试环境的外接键盘模式优先聚焦图标按钮。
    private object TouchInput : InputModeManager {
        override val inputMode = InputMode.Touch
        override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
    }

    private val wide = mutableStateOf(false)
    private var inputRequests = 0
    private var editing = false

    @Test fun openingConversationDrawerLeavesSearchIdleUntilTapped() {
        showWorkbench()
        compose.onNodeWithTag("chat-open-drawer").performTouchInput { click() }
        assertSearchIdle(0)
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.assertIsFocused()
        compose.runOnIdle { assertEquals(1, inputRequests) }
    }

    @Test fun closingAndReopeningWorkspaceDrawerDoesNotRestartEditingTheSavedQuery() {
        showWorkbench(WorkspaceMenuState())
        compose.onNodeWithTag("chat-open-drawer").performTouchInput { click() }
        assertSearchIdle(0)
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.performTextReplacement("计划")
        compose.runOnIdle { assertTrue(editing) }
        compose.onNodeWithContentDescription("关闭抽屉").performTouchInput { click() }
        compose.onNode(hasSetTextAction()).assertIsNotDisplayed()
        compose.runOnIdle { assertFalse(editing) }
        compose.onNodeWithTag("chat-open-drawer").performTouchInput { click() }
        compose.onNodeWithText("计划").assertIsDisplayed()
        assertSearchIdle(1)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1000dp-h800dp-mdpi")
    fun switchingBetweenTabletAndPhoneDoesNotRestoreSearchEditing() {
        showWorkbench(WorkspaceMenuState())
        compose.onNodeWithTag("chat-open-drawer").performTouchInput { click() }
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.performTextReplacement("计划")
        compose.runOnIdle { wide.value = true }
        assertSearchIdle(1)
        compose.onNodeWithText("计划").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.assertIsFocused()
        compose.runOnIdle { wide.value = false }
        assertSearchIdle(2)
        compose.onNodeWithText("计划").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1000dp-h800dp-mdpi")
    fun hidingAndRestoringTabletSidebarDoesNotResumeEditing() {
        wide.value = true
        showWorkbench()
        assertSearchIdle(0)
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.performTextReplacement("计划")
        val toggle = compose.onNodeWithTag("chat-toggle-sidebar")
        toggle.performTouchInput { click() }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { assertFalse(editing) }
        toggle.performTouchInput { click() }
        assertSearchIdle(1)
        compose.onNodeWithText("计划").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1000dp-h800dp-mdpi")
    fun choosingAWorkspaceSearchResultEndsEditingOnTablet() {
        wide.value = true
        var selected = ""
        showWorkbench(workspace { selected = it })
        compose.onNode(hasSetTextAction()).performTouchInput { click() }.performTextReplacement("计划")
        compose.onNodeWithText("出行计划").performTouchInput { click() }
        compose.runOnIdle { assertEquals("t1", selected) }
        assertSearchIdle(1)
        compose.onNodeWithText("计划").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1000dp-h800dp-mdpi")
    fun choosingAConversationDoesNotStealTheMainEditorsFocus() {
        wide.value = true
        var selected = ""
        showWorkbench(workspace { selected = it }, withDraft = true)
        val draft = compose.onNodeWithText("草稿")
        draft.performTouchInput { click() }.assertIsFocused()
        compose.onNodeWithText("出行计划").performTouchInput { click() }
        compose.runOnIdle { assertEquals("t1", selected) }
        draft.assertIsFocused()
        compose.runOnIdle { assertEquals(1, inputRequests) }
    }

    private fun workspace(onSelected: (String) -> Unit): WorkspaceMenuState {
        val result = ConversationSummary(ConversationId("t1"), "出行计划", 1000L, false)
        val group = WorkspaceConversationGroup(
            "main", "工作区", isActive = false, threads = Loadable.Ready(listOf(result)),
        )
        return WorkspaceMenuState(groups = listOf(group), onOpenWorkspaceThread = { _, id -> onSelected(id) })
    }

    private fun assertSearchIdle(previousRequests: Int) {
        compose.onNode(hasSetTextAction()).assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle {
            assertEquals(previousRequests, inputRequests)
            assertFalse(editing)
        }
    }

    private fun showWorkbench(menu: WorkspaceMenuState? = null, withDraft: Boolean = false) {
        compose.setContent {
            val drawer = rememberDrawerState(DrawerValue.Closed)
            val scope = rememberCoroutineScope()
            CompositionLocalProvider(LocalInputModeManager provides TouchInput) {
                InterceptPlatformTextInput(interceptor = { _, _ ->
                    inputRequests++
                    editing = true
                    try {
                        awaitCancellation()
                    } finally {
                        editing = false
                    }
                }) {
                    WorkbenchResponsiveShell(
                        wide.value, drawer, false, SidebarPanel.CONVERSATIONS, false, {}, {},
                        drawerContent = {
                            ThreadDrawer(
                                "本地", Loadable.Empty, null, {}, {}, {}, {},
                                onCloseDrawer = { scope.launch { drawer.close() } },
                                showClose = !wide.value,
                                workspaceMenu = menu,
                            )
                        },
                        mainContent = {
                            Column {
                                WorkbenchTopBar(
                                    "周末计划", "本地", StreamHealth.LIVE, null, wide.value,
                                    RenameAction.ENABLED, false, false, false, { scope.launch { drawer.open() } }, {}, {}, {}, {}, {},
                                )
                                if (withDraft) TextField("草稿", {})
                            }
                        },
                        settingsPanel = null,
                    )
                }
            }
        }
    }
}
