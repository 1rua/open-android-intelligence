package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PermissionPresetSheetTest {

    @get:Rule
    val compose = createComposeRule()

    private fun mountSheet(
        stateProvider: () -> SessionPermissionState,
        onSelect: (String) -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    PermissionPresetSheetContent(
                        permission = stateProvider(),
                        callbacks = SessionQuickControlCallbacks(onSelectPermissionPreset = onSelect),
                        onDismiss = {},
                    )
                }
            }
        }
    }

    @Test
    fun autoAndCustomPresetsDisplayChineseLocalizedTitlesAndDescriptions() {
        val permission = SessionPermissionState(
            currentPreset = "auto",
            options = listOf(
                PermissionPresetOption("auto", "auto"),
                PermissionPresetOption("custom", "custom"),
            ),
            supported = true,
        )
        mountSheet(stateProvider = { permission })

        compose.onNodeWithText("替我审批").assertIsDisplayed()
        compose.onNodeWithText("由服务端按自动策略处理常规审批，高风险操作仍受后端规则约束").assertIsDisplayed()
        compose.onNodeWithText("自定义").assertIsDisplayed()
        compose.onNodeWithText("当前使用服务端配置的自定义权限或审批策略").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("auto")).assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w411dp-h891dp-420dpi")
    fun autoAndCustomPresetsDisplayEnglishLocalizedTitlesAndDescriptions() {
        val permission = SessionPermissionState(
            currentPreset = "custom",
            options = listOf(
                PermissionPresetOption("auto", "auto"),
                PermissionPresetOption("custom", "custom"),
            ),
            supported = true,
        )
        mountSheet(stateProvider = { permission })

        compose.onNodeWithText("Auto-approve").assertIsDisplayed()
        compose.onNodeWithText(
            "Lets the server handle routine approvals automatically; risky actions remain governed by backend rules",
        ).assertIsDisplayed()
        compose.onNodeWithText("Custom").assertIsDisplayed()
        compose.onNodeWithText("Uses a custom permission or approval policy configured by the server").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("custom")).assertIsSelected()
    }

    @Test
    fun unknownNativeModesPassThroughBackendNameValueAndDescription() {
        var pillLabel = ""
        val permission = SessionPermissionState(
            currentPreset = "agent",
            options = listOf(
                PermissionPresetOption("agent", "Agent Mode", "Runs native agent workflow"),
                PermissionPresetOption("plan", "   ", "Produces plan before edits"),
                PermissionPresetOption("ask", "ask", null),
            ),
            supported = true,
        )
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    pillLabel = permissionPresetPillLabel(permission)
                    PermissionPresetSheetContent(
                        permission = permission,
                        callbacks = SessionQuickControlCallbacks(),
                        onDismiss = {},
                    )
                }
            }
        }

        assertEquals("Agent Mode", pillLabel)
        compose.onNodeWithText("Agent Mode").assertIsDisplayed()
        compose.onNodeWithText("Runs native agent workflow").assertIsDisplayed()
        compose.onNodeWithText("plan").assertIsDisplayed()
        compose.onNodeWithText("Produces plan before edits").assertIsDisplayed()
        compose.onNodeWithText("ask").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("agent")).assertIsSelected()
    }

    @Test
    fun currentPresetMissingFromOptionsIsPinnedAtTopSelectedAndCannotResubmit() {
        val selected = mutableListOf<String>()
        val permission = SessionPermissionState(
            currentPreset = "custom",
            options = listOf(
                PermissionPresetOption("read-only", "Read-only"),
                PermissionPresetOption("workspace-write", "Standard"),
                PermissionPresetOption("danger-full-access", "Full access"),
            ),
            supported = true,
        )
        mountSheet(stateProvider = { permission }, onSelect = { selected += it })

        val customNode = compose.onNodeWithTag(SessionQuickControlTags.permissionOption("custom"))
        val readOnlyNode = compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only"))

        customNode.assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("自定义").assertIsDisplayed()
        compose.onNodeWithText("当前使用服务端配置的自定义权限或审批策略").assertIsDisplayed()

        val customTop = customNode.fetchSemanticsNode().boundsInRoot.top
        val readOnlyTop = readOnlyNode.fetchSemanticsNode().boundsInRoot.top
        assertTrue(customTop < readOnlyTop, "当前未列出的预设应置顶展示: custom=$customTop readOnly=$readOnlyTop")

        customNode.performClick()
        assertTrue(selected.isEmpty(), "已选中的兜底当前项不可重复提交")

        readOnlyNode.performClick()
        assertEquals(listOf("read-only"), selected)
    }

    @Test
    fun whitespaceCurrentPresetMatchingExistingOptionDoesNotDuplicateRow() {
        val permission = SessionPermissionState(
            currentPreset = " custom ",
            options = listOf(
                PermissionPresetOption("read-only", "Read-only"),
                PermissionPresetOption("custom", "custom"),
            ),
            supported = true,
        )
        mountSheet(stateProvider = { permission })

        compose.onAllNodesWithTag(SessionQuickControlTags.permissionOption("custom")).assertCountEquals(1)
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("custom")).assertIsSelected()
    }

    @Test
    fun fullBackendErrorIsVisibleWithoutTruncationAndAllowsRetry() {
        val selected = mutableListOf<String>()
        val fullError = "当前会话正忙，暂时无法切换权限模式 (CODEX_THREAD_BUSY: turn_in_progress，请等待本轮结束后重试)"
        var permission by mutableStateOf(
            SessionPermissionState(
                currentPreset = "auto",
                options = listOf(
                    PermissionPresetOption("read-only", "Read-only"),
                    PermissionPresetOption("workspace-write", "Standard"),
                ),
                supported = true,
                error = fullError,
            ),
        )
        mountSheet(stateProvider = { permission }, onSelect = { selected += it })

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_ERROR)
            .assertIsDisplayed()
            .assertTextContains(fullError)
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("auto")).assertIsSelected()

        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).performClick()
        assertEquals(listOf("workspace-write"), selected)
    }
}
