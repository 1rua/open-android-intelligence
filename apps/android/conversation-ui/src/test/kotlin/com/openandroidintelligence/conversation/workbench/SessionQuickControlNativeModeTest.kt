package com.openandroidintelligence.conversation.workbench

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.remote.PermissionPresetOption
import com.openandroidintelligence.conversation.remote.SessionPermissionState
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 对照验证 ACP 原生模式与标准权限预设在胶囊及弹层中的名称与说明展示。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN-w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SessionQuickControlNativeModeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun acpNativeModesNamedAutoCustomReadOnlyPreferHostMetadataWithoutPresetFallback() {
        val permission = SessionPermissionState(
            currentPreset = "auto",
            options = listOf(
                PermissionPresetOption(value = "auto", name = "自动路由", description = null, nativeModeId = "auto"),
                PermissionPresetOption(value = "custom", name = "", description = null, nativeModeId = "custom"),
                PermissionPresetOption(
                    value = "read-only",
                    name = "只读分析",
                    description = "仅读取仓库不修改文件",
                    nativeModeId = "read-only",
                ),
            ),
            supported = true,
        )
        mount(permission)

        compose.onNodeWithText("自动路由").assertIsDisplayed()
        compose.onNodeWithText("替我审批").assertDoesNotExist()

        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_SHEET).assertIsDisplayed()

        // auto 原生模式：仅显示宿主名称，不凭空补全自动审批预设说明。
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("auto"))
            .assertIsDisplayed()
            .assertTextEquals("自动路由")
        compose.onNodeWithText("替我审批").assertDoesNotExist()
        compose.onNodeWithText("由服务端按自动策略处理常规审批，高风险操作仍受后端规则约束").assertDoesNotExist()

        // custom 原生模式：宿主名称为空时直接显示 nativeModeId，且不套用标准预设文案。
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("custom"))
            .assertIsDisplayed()
            .assertTextEquals("custom")
        compose.onNodeWithText("自定义").assertDoesNotExist()
        compose.onNodeWithText("当前使用服务端配置的自定义权限或审批策略").assertDoesNotExist()

        // read-only 原生模式：优先显示宿主名称与宿主说明。
        compose.onNodeWithTag(SessionQuickControlTags.permissionOption("read-only"))
            .assertIsDisplayed()
            .assertTextEquals("只读分析", "仅读取仓库不修改文件")
        compose.onNodeWithText("只读模式").assertDoesNotExist()
        compose.onNodeWithText("仅允许读取和检索，禁止修改文件或执行写操作").assertDoesNotExist()
    }

    @Test
    fun standardPermissionPresetsStillUseLocalizedLabelsAndDescriptions() {
        val permission = SessionPermissionState(
            currentPreset = "auto",
            options = listOf(
                PermissionPresetOption(value = "auto", name = "Auto", description = null, nativeModeId = null),
                PermissionPresetOption(value = "custom", name = "Custom", description = null, nativeModeId = null),
                PermissionPresetOption(value = "read-only", name = "Read-only", description = null, nativeModeId = null),
            ),
            supported = true,
        )
        mount(permission)

        compose.onNodeWithText("替我审批").assertIsDisplayed()
        compose.onNodeWithTag(SessionQuickControlTags.PERMISSION_PILL).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("由服务端按自动策略处理常规审批，高风险操作仍受后端规则约束").assertIsDisplayed()
        compose.onNodeWithText("自定义").assertIsDisplayed()
        compose.onNodeWithText("当前使用服务端配置的自定义权限或审批策略").assertIsDisplayed()
        compose.onNodeWithText("只读模式").assertIsDisplayed()
        compose.onNodeWithText("仅允许读取和检索，禁止修改文件或执行写操作").assertIsDisplayed()
    }

    private fun mount(permission: SessionPermissionState) {
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    SessionQuickControlBar(
                        state = SessionQuickControlUiState(SessionQuickControlSnapshot(permission = permission)),
                        callbacks = SessionQuickControlCallbacks(),
                    )
                }
            }
        }
    }
}
