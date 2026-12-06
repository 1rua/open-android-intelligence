package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import android.content.ComponentName
import android.provider.Settings
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.control.remote.PhoneLocalControlUi
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.screen.accessibilityServiceClassName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuiltInCapabilityPagesTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `短信只读只依赖读取权限和提供者`() {
        val group = BuiltInDeviceCapability.SMS
        val read = group.reads.single().id
        val send = checkNotNull(group.write).id
        val sendingPermissions = setOf("sms", "sms-send", "sms-subscription")
        assertEquals(setOf("sms"), builtInSystemPermissionRequirements(group, READ_ONLY).map { it.key }.toSet())
        assertTrue(pageIsReady(group, READ_ONLY, setOf(read), setOf("sms")))
        assertFalse(pageIsReady(group, READ_ONLY, emptySet(), setOf("sms")))
        assertFalse(pageIsReady(group, AUTOMATIC, setOf(read), sendingPermissions))
        assertFalse(pageIsReady(group, AUTOMATIC, setOf(read, send), sendingPermissions - "sms-subscription"))
        assertTrue(pageIsReady(group, AUTOMATIC, setOf(read, send), sendingPermissions))
        assertFalse(pageIsReady(group, MANUAL, setOf(read, send), sendingPermissions))
        assertEquals(sendingPermissions, builtInSystemPermissionRequirements(group, MANUAL).map { it.key }.toSet())
        assertTrue(pageIsReady(group, MANUAL, setOf(read, send), sendingPermissions, manualConfirmationReady = true))
    }

    @Test fun `手动短信仍要求无障碍服务与本机确认窗口同时就绪`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val setting = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val previousSetting = Settings.Secure.getString(app.contentResolver, setting)
        val previousConnection = ScreenHostRegistry.accessibilityConnected.value
        val previousUi = PhoneLocalControlUiRegistry.current
        fun canConfirm(): Boolean = manualSmsConfirmationReady(app)
        try {
            val service = ComponentName(app, accessibilityServiceClassName())
            PhoneLocalControlUiRegistry.current = null
            ScreenHostRegistry.setAccessibilityConnected(true)
            Settings.Secure.putString(app.contentResolver, setting, service.flattenToString())
            assertFalse(canConfirm())
            PhoneLocalControlUiRegistry.current = RegisteredConfirmationUi
            assertTrue(canConfirm())
            Settings.Secure.putString(app.contentResolver, setting, "")
            assertFalse(canConfirm())
        } finally {
            PhoneLocalControlUiRegistry.current = previousUi
            ScreenHostRegistry.setAccessibilityConnected(previousConnection)
            Settings.Secure.putString(app.contentResolver, setting, previousSetting)
        }
    }

    @Test fun `屏幕和短信共用模式联动且关闭保留所选模式`() {
        for (group in listOf(BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.SMS)) {
            val write = checkNotNull(group.write)
            for (mode in group.modes) {
                val policy = CapabilityPolicy(mode = mode)
                assertTrue(group.reads.all { group.project(it, policy) == CapabilityPolicy(mode = READ_ONLY) })
                assertEquals(mode != READ_ONLY, group.project(write, policy).enabled)
                assertEquals(mode, group.project(write, policy).mode)
                val disabled = group.normalize(policy.copy(enabled = false))
                assertTrue(group.operations.none { group.project(it, disabled).enabled })
                assertEquals(mode, disabled.mode)
            }
        }
    }

    @Test fun `短信详情分段模式和权限随模式即时更新`() {
        val policy = mutableStateOf(CapabilityPolicy(mode = MANUAL))
        compose.setContent {
            MaterialTheme {
                CapabilityDetailLayout(BuiltInDeviceCapability.SMS, policy.value, DeviceCapabilityReadiness(false, setOf("sms")),
                    true, SettingsPresentation.SCREEN, {}, { policy.value = it }, configuration = {
                        Text("短信主动推送", Modifier.testTag("sms-configuration"))
                    })
            }
        }
        compose.onNodeWithTag("capability-effective-status:sms").assertTextEquals("未开启")
        compose.onNodeWithTag("grant-action:accessibility").assertDoesNotExist()
        // 已就绪权限隐藏逐行按钮，仅未就绪权限突出引导授权。
        compose.onNodeWithTag("grant-status:sms", useUnmergedTree = true).assertTextEquals("已就绪")
        compose.onNodeWithTag("grant-action:sms").assertDoesNotExist()
        compose.onNodeWithTag("grant-action:sms-send").assertExists()
        compose.onNodeWithTag("grant-action:sms-subscription").assertExists()
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").assertExists()
        compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").performClick()
        compose.onNodeWithTag("grant-action:accessibility").assertDoesNotExist()
        compose.onNodeWithTag("grant-action:sms-send").assertExists()
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").performClick()
        assertEquals(READ_ONLY, policy.value.mode)
        compose.onNodeWithTag("grant-status:sms", useUnmergedTree = true).assertTextEquals("已就绪")
        compose.onNodeWithTag("grant-action:sms").assertDoesNotExist()
        compose.onNodeWithTag("grant-action:sms-send").assertDoesNotExist()
        compose.onNodeWithTag("grant-action:sms-subscription").assertDoesNotExist()
        compose.onNodeWithTag("capability-page-enabled:sms").performClick().assertIsOff()
        assertEquals(CapabilityPolicy(enabled = false, mode = READ_ONLY), policy.value)
        compose.onNodeWithText("短信任务").assertDoesNotExist()
        compose.onNodeWithText("运行状态").assertDoesNotExist()
    }

    @Test fun `通知页静态展示只读说明且无其他选项`() {
        val group = BuiltInDeviceCapability.NOTIFICATION
        compose.setContent {
            MaterialTheme {
                CapabilityDetailLayout(group, group.normalize(CapabilityPolicy()), DeviceCapabilityReadiness(true, setOf("notifications")),
                    true, SettingsPresentation.SCREEN, {}, { }, configuration = {})
            }
        }
        compose.onNodeWithTag("capability-effective-status:notification").assertTextEquals("已开启")
        compose.onNodeWithTag("capability-mode:notification:READ_ONLY").assertExists()
        compose.onNodeWithTag("capability-mode-desc:notification").assertExists()
        compose.onNodeWithTag("capability-mode:notification:MANUAL").assertDoesNotExist()
        compose.onNodeWithTag("capability-mode:notification:AUTOMATIC").assertDoesNotExist()
    }

    @Test fun `未就绪使用错误语义色且就绪后转为低调状态展示`() {
        val group = BuiltInDeviceCapability.CALL
        val readiness = mutableStateOf(DeviceCapabilityReadiness(false, emptySet()))
        val palette = lightColorScheme()
        compose.setContent {
            MaterialTheme(colorScheme = palette) {
                CapabilityDetailLayout(group, group.normalize(CapabilityPolicy()), readiness.value,
                    true, SettingsPresentation.SCREEN, {}, {}, configuration = {})
            }
        }
        val capability = "capability-effective-status:call"
        val permission = "grant-status:call-log"
        assertEquals(palette.error, statusColor(capability))
        assertEquals(palette.error, statusColor(permission))
        compose.onNodeWithTag("grant-action:call-log").assertExists()
        compose.runOnIdle { readiness.value = DeviceCapabilityReadiness(true, setOf("call-log")) }
        assertEquals(palette.onSurfaceVariant, statusColor(capability))
        assertEquals(palette.onSurfaceVariant, statusColor(permission))
        compose.onNodeWithTag("grant-action:call-log").assertDoesNotExist()
        compose.onNodeWithTag("capability-system-settings-entry").assertExists()
    }

    private fun statusColor(tag: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().layoutInput.style.color
    }

    private object RegisteredConfirmationUi : PhoneLocalControlUi {
        override val protectedBounds: ScreenBounds? = null
        override suspend fun confirm(requestId: String, capability: String, localParameters: String?): Boolean =
            error("生效状态查询不能触发本机确认")
        override suspend fun executing(requestId: String) = error("生效状态查询不能执行请求")
        override suspend fun finish(requestId: String) = error("生效状态查询不能结束请求")
        override fun emergencyStop() = error("生效状态查询不能紧急停用")
    }
}
