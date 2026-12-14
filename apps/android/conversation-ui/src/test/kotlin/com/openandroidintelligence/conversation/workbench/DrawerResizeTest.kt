package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.TextField
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.StreamHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.state.Loadable
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w1000dp-h800dp-mdpi")
class DrawerResizeTest {
    @get:Rule val compose = createComposeRule()

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun tabletToggleReclaimsTheColumnAndKeepsBothDrafts() {
        val wide = mutableStateOf(true)
        compose.setContent {
            MaterialTheme {
                WorkbenchResponsiveShell(
                    wide.value, rememberDrawerState(DrawerValue.Closed), false, SidebarPanel.CONVERSATIONS,
                    true, {}, {}, drawerContent = {
                        ThreadDrawer(
                            "本地", Loadable.Empty, null, {}, {}, {}, {}, {}, showClose = !wide.value,
                            workspaceMenu = WorkspaceMenuState(groups = listOf(WorkspaceConversationGroup("one", "主工作区"))),
                        )
                    },
                    mainContent = {
                        val draft = androidx.compose.runtime.remember { mutableStateOf("当前草稿") }
                        Column(Modifier.fillMaxSize().testTag("pane")) {
                            WorkbenchTopBar(
                                "周末计划", "本地", StreamHealth.LIVE, null, wide.value,
                                true, false, false, false, {}, {}, {}, {}, {}, {},
                            )
                            TextField(draft.value, { draft.value = it })
                        }
                    }, settingsPanel = null,
                )
            }
        }
        compose.onNodeWithText("搜索会话…").performTextReplacement("计划")
        compose.onNodeWithText("当前草稿").performTextReplacement("编辑中的草稿")
        val toggle = compose.onNodeWithTag("chat-toggle-sidebar")
        val pane = compose.onNodeWithTag("pane")
        fun assertInSidebar() {
            val target = toggle.fetchSemanticsNode().boundsInRoot
            assertTrue("切换按钮须在左栏内", target.right <= pane.fetchSemanticsNode().boundsInRoot.left)
        }
        val titles = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Open Android Intelligence").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(titles) }
        assertTrue("折叠按钮不能截断标题", !titles.single().isLineEllipsized(0))
        val before = pane.fetchSemanticsNode().boundsInRoot.width
        assertInSidebar()
        toggle.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("计划").assertDoesNotExist()
        compose.onNodeWithText("编辑中的草稿").assertIsDisplayed()
        assertInSidebar()
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.width > before + 200f)
        compose.runOnIdle { wide.value = false }
        toggle.assertDoesNotExist()
        compose.onNodeWithTag("chat-open-drawer").assertIsDisplayed()
        compose.runOnIdle { wide.value = true }
        assertInSidebar()
        assertTrue(pane.fetchSemanticsNode().boundsInRoot.width > before + 200f)
        toggle.performClick()
        compose.onNodeWithText("计划").assertIsDisplayed()
        assertEquals(before, pane.fetchSemanticsNode().boundsInRoot.width, 1f)
    }

    @Test fun workspaceWithoutManagementKeepsTheAgentNameWithoutUpgradePrompts() {
        val menu = WorkspaceMenuState(
            agentTitle = "工作电脑",
            groups = listOf(WorkspaceConversationGroup("one", "主工作区", isActive = true)),
        )
        compose.setContent {
            MaterialTheme { WorkspaceConversationBrowser(menu, null, {}, {}, {}) }
        }
        compose.onNodeWithText("工作电脑").assertIsDisplayed()
        compose.onNodeWithText("暂不支持会话管理", substring = true).assertDoesNotExist()
        compose.onNodeWithText("长按会话并拖动可调整顺序").assertDoesNotExist()
    }

    @Test fun workspaceSearchSurvivesChangingBetweenModalAndPersistentDrawer() {
        val expanded = mutableStateOf(false)
        val threads = listOf(
            ConversationSummary(ConversationId("t1"), "第一项计划", 1000L, false),
            ConversationSummary(ConversationId("t2"), "其他内容", 2000L, false),
        )
        val group = WorkspaceConversationGroup("one", "主工作区", isActive = true, threads = Loadable.Ready(threads))
        val menu = WorkspaceMenuState(groups = listOf(group))
        compose.setContent {
            MaterialTheme {
                WorkbenchResponsiveShell(
                    expanded.value, rememberDrawerState(DrawerValue.Open), false, SidebarPanel.CONVERSATIONS,
                    true, {}, {}, drawerContent = {
                        WorkspaceConversationBrowser(menu, null, {}, {}, {})
                    }, mainContent = {}, settingsPanel = null,
                )
            }
        }
        compose.onNodeWithText("其他内容").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("计划")
        for (wide in listOf(false, true, false)) {
            compose.runOnIdle { expanded.value = wide }
            compose.onNodeWithText("计划").assertIsDisplayed()
            compose.onNodeWithText("第一项计划").assertIsDisplayed()
            compose.onNodeWithText("其他内容").assertDoesNotExist()
        }
    }
}
