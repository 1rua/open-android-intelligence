package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.DrawerValue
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
