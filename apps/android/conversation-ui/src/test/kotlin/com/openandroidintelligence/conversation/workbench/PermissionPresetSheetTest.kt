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
    fun `权限面板展示宿主名称和描述并回传旧预设同名的原始标识`() {
        val selected = mutableListOf<String>()
        val permission = SessionPermissionState(
            currentPreset = "workspace-write",
            options = listOf(
                PermissionPresetOption("workspace-write", "Workspace review", "Host review description"),
                PermissionPresetOption("danger-full-access", "Host policy"),
            ),
            supported = true,
        )
        mountSheet(stateProvider = { permission }, onSelect = { selected += it })

        compose.onNodeWithText("Workspace review").assertIsDisplayed()
        compose.onNodeWithText("Host review description").assertIsDisplayed()
        compose.onNodeWithText("Host policy").assertIsDisplayed()
        compose.onNodeWithText("标准模式").assertDoesNotExist()
        compose.onNodeWithText("完全权限").assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).assertIsSelected()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("danger-full-access")).performClick()
        assertEquals(listOf("danger-full-access"), selected)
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
    fun `未列入实时目录的当前权限不作为菜单选项`() {
        val selected = mutableListOf<String>()
        val permission = SessionPermissionState(
            currentPreset = "custom",
            options = listOf(PermissionPresetOption("read-only", "Read-only")),
            supported = true,
        )
        mountSheet(stateProvider = { permission }, onSelect = { selected += it })
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("custom")).assertDoesNotExist()
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only")).performClick()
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
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("auto")).assertDoesNotExist()

        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("workspace-write")).performClick()
        assertEquals(listOf("workspace-write"), selected)
    }
}
