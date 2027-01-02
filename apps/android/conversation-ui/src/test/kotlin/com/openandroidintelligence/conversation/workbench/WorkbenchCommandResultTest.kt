package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertiesAndroid
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.withCodexWorkbench
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
class WorkbenchCommandResultTest {
    @get:Rule val compose = createComposeRule()

    private fun openWorkbench(controller: WorkbenchController) {
        compose.setContent {
            MaterialTheme {
                WorkbenchScreen(controller, "gateway", {}, {}, {}, {}, null, onLogout = {})
            }
        }
    }

    @Test fun 技能列表可以滚动并标明截断() = runTest {
        withCodexWorkbench { controller, host ->
            openWorkbench(controller)
            host.skill = (1..160).joinToString("\n") { "skill-$it" }
            host.truncated = true
            compose.onNodeWithTag("chat-composer-input").performTextReplacement("/skills ")
            runCurrent()
            compose.onNodeWithTag("chat-composer-send").performClick()
            runCurrent()
            compose.onNodeWithTag("chat-command-result").assertIsDisplayed()
                .assertTextContains("部分结果", substring = true)
                .assertTextContains("\$skill-160", substring = true)
                .assert(SemanticsMatcher.expectValue(SemanticsPropertiesAndroid.TestTagsAsResourceId, true))
            compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("chat-command-result")))
                .assertIsDisplayed()
        }
    }

    @Test fun 手输分支命令回执超时展示待核实提醒并保留输入() = runTest {
        withCodexWorkbench { controller, host ->
            openWorkbench(controller)
            compose.onNodeWithTag("chat-composer-input").performTextReplacement("/fork")
            runCurrent()
            compose.onNodeWithTag("chat-composer-send").performClick()
            runCurrent()
            compose.onNodeWithTag("chat-command-result").assertIsDisplayed()
                .assertTextContains("避免重复操作", substring = true)
            compose.onNodeWithText("关闭").performClick()
            compose.onNodeWithTag("chat-composer-input").assertTextContains("/fork", substring = true)
            assertEquals(listOf("thread/fork" to "first"), host.operations)
        }
    }

    @Test fun 点选命令先填入输入框并在发送后展示真实回执() = runTest {
        withCodexWorkbench { controller, host ->
            openWorkbench(controller)
            compose.onNodeWithTag("chat-composer-input").performTextReplacement("/sta")
            runCurrent()
            val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
            // 空会话欢迎页也有同名快捷入口，选中覆盖在其上的输入菜单。
            compose.onAllNodes(hasText("/status") and button).onLast().performClick()
            runCurrent()
            assertEquals("/status ", controller.state.value.draft)
            assertEquals(emptyList<Any>(), host.operations)
            compose.onNodeWithTag("chat-composer-send").performClick()
            runCurrent()
            compose.onNodeWithTag("chat-command-result").assertIsDisplayed()
                .assertTextContains("模型：test-model", substring = true)
        }
    }
}
