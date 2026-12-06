package com.openandroidintelligence.mobile.settings.capabilities

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.LocalWindowMaxWidth
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.AppearanceSettings
import com.openandroidintelligence.mobile.onboarding.OnboardingFlow
import com.openandroidintelligence.mobile.onboarding.OnboardingStage
import com.openandroidintelligence.mobile.onboarding.OnboardingState
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantInspector
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantState
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowActivity.PermissionsRequest
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuiltInCapabilitySystemPermissionsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val group = mutableStateOf(BuiltInDeviceCapability.SMS)
    private val mode = mutableStateOf(MANUAL)
    private val ready = mutableStateOf(emptySet<String>())
    private var refreshes = 0

    @Before fun denyRuntimePermissions() {
        shadowOf(compose.activity.application).denyPermissions(
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
        )
    }

    @Test fun `四项首次点击均通过真实 launcher 请求对应系统权限`() {
        showCard()
        val smsPermissions = listOf(
            "sms" to Manifest.permission.READ_SMS,
            "sms-send" to Manifest.permission.SEND_SMS,
            "sms-subscription" to Manifest.permission.READ_PHONE_STATE,
        )
        for ((key, permission) in smsPermissions) {
            respond(nativeRequest(key, permission), PackageManager.PERMISSION_DENIED)
        }
        compose.runOnIdle { group.value = BuiltInDeviceCapability.CALL }
        nativeRequest("call-log", Manifest.permission.READ_CALL_LOG)
    }

    @Test fun `可再次申请时重试 不再弹窗时前往本应用设置`() {
        showCard()
        val permission = Manifest.permission.READ_SMS
        val initial = nativeRequest("sms", permission)
        setRationale(permission, true)
        respond(initial, PackageManager.PERMISSION_DENIED)

        val retry = nativeRequest("sms", permission)
        assertNotSame(initial, retry)
        setRationale(permission, false)
        respond(retry, PackageManager.PERMISSION_DENIED)

        assertSettingsAction("sms")
        action("sms").performClick()
        compose.runOnIdle {
            val activity = compose.activity
            val shadow = shadowOf(activity)
            assertSame(retry, shadow.lastRequestedPermission)
            val settings = checkNotNull(shadow.nextStartedActivity)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settings.action)
            assertEquals("package", settings.data?.scheme)
            assertEquals(activity.packageName, settings.data?.schemeSpecificPart)
        }
    }

    @Test fun `取消系统弹窗后仍能发起首次授权`() {
        showCard()
        val permission = Manifest.permission.READ_SMS
        val initial = nativeRequest("sms", permission)
        respond(initial, decision = null)
        assertNotSame(initial, nativeRequest("sms", permission))
    }

    @Test fun `取消首次申请即使返回拒绝结果也能再次申请`() {
        showCard()
        val permission = Manifest.permission.READ_SMS
        val initial = nativeRequest("sms", permission)
        // Android 14 和 15 的取消路径可能返回当前的未授权状态。
        respond(initial, PackageManager.PERMISSION_DENIED)
        assertNotSame(initial, nativeRequest("sms", permission))
    }

    @Test fun `引导首次取消后仍可申请短信读取权限`() {
        val showOnboarding = showOnboardingAndCapability()
        val initial = onboardingSmsRequest()
        respond(initial, PackageManager.PERMISSION_DENIED)
        val retry = onboardingSmsRequest()
        assertNotSame(initial, retry)
        respond(retry, decision = null)
        compose.runOnIdle { showOnboarding.value = false }
        nativeRequest("sms", Manifest.permission.READ_SMS)
    }

    @Test fun `引导和详情都识别已确认不能再申请的权限`() {
        val permission = Manifest.permission.READ_SMS
        val showOnboarding = showOnboardingAndCapability()
        val first = onboardingSmsRequest()
        setRationale(permission, true)
        respond(first, PackageManager.PERMISSION_DENIED)
        val second = onboardingSmsRequest()
        assertNotSame(first, second)
        setRationale(permission, false)
        respond(second, PackageManager.PERMISSION_DENIED)
        compose.runOnIdle { showOnboarding.value = false }
        assertSettingsAction("sms")
        action("sms").performClick()
        assertNoNewRequest(second)
        compose.runOnIdle { showOnboarding.value = true }
        onboardingSmsAction(UiR.string.perm_action_settings).performScrollTo().performClick()
        assertNoNewRequest(second)
    }

    private fun assertNoNewRequest(lastRequest: PermissionsRequest) {
        compose.runOnIdle {
            val shadow = shadowOf(compose.activity)
            assertSame(lastRequest, shadow.lastRequestedPermission)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadow.nextStartedActivity?.action)
        }
    }

    @Test fun `授权结果回调触发读取系统状态并转为低调就绪标签`() {
        showCard()
        val request = nativeRequest("sms", Manifest.permission.READ_SMS)
        status("sms").assertTextEquals(compose.activity.getString(UiR.string.capability_status_disabled))
        compose.runOnIdle { shadowOf(compose.activity.application).grantPermissions(Manifest.permission.READ_SMS) }
        respond(request, PackageManager.PERMISSION_GRANTED)
        status("sms").assertTextEquals(compose.activity.getString(UiR.string.capability_status_ready))
        action("sms").assertDoesNotExist()
        compose.onNodeWithTag("capability-system-settings-entry").assertExists()
        assertEquals(1, compose.runOnIdle { refreshes })
    }

    @Test fun `系统权限卡片头部统一入口跳转到对应系统设置`() {
        ready.value = setOf("sms", "sms-send", "sms-subscription", "accessibility", "notifications")
        showCard()
        compose.onNodeWithTag("capability-system-settings-entry").performClick()
        assertSpecialSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)

        compose.runOnIdle { group.value = BuiltInDeviceCapability.SCREEN }
        compose.onNodeWithTag("capability-system-settings-entry").performClick()
        assertSpecialSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)

        compose.runOnIdle { group.value = BuiltInDeviceCapability.NOTIFICATION }
        compose.onNodeWithTag("capability-system-settings-entry").performClick()
        assertSpecialSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }

    @Test fun `短信手动页没有无障碍入口且只读页只显示读取权限`() {
        showCard()
        action("accessibility").assertDoesNotExist()
        action("sms").assertExists()
        action("sms-send").assertExists()
        action("sms-subscription").assertExists()
        compose.runOnIdle { mode.value = READ_ONLY }
        action("sms").assertExists()
        action("sms-send").assertDoesNotExist()
        action("sms-subscription").assertDoesNotExist()
        action("accessibility").assertDoesNotExist()
    }

    @Test fun `屏幕与通知直接打开各自的专属系统设置`() {
        group.value = BuiltInDeviceCapability.SCREEN
        showCard()
        assertSettingsAction("accessibility")
        action("accessibility").performClick()
        assertSpecialSettings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        compose.runOnIdle { group.value = BuiltInDeviceCapability.NOTIFICATION }
        assertSettingsAction("notifications")
        action("notifications").performClick()
        assertSpecialSettings(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h640dp-160dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `窄屏英文大字模式下未就绪权限操作放到下方且文案完整显示`() {
        group.value = BuiltInDeviceCapability.SCREEN
        compose.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalWindowMaxWidth provides 320.dp,
                LocalDensity provides Density(baseDensity.density, fontScale = 2f),
            ) {
                MaterialTheme { Box(Modifier.width(288.dp)) { PermissionCard() } }
            }
        }
        val label = compose.activity.getString(UiR.string.capability_action_open_settings)
        val statusBounds = status("accessibility").fetchSemanticsNode().boundsInRoot
        val actionBounds = action("accessibility").fetchSemanticsNode().boundsInRoot
        assertTrue("操作按钮应置于状态下方", actionBounds.top >= statusBounds.bottom - 1f)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertEquals("权限操作文案应完整可见", label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse("权限操作文案不应纵向溢出", layout.didOverflowHeight)
        for (line in 0 until layout.lineCount) {
            assertFalse("权限操作文案不应省略", layout.isLineEllipsized(line))
            assertTrue("权限操作文案不应越界", layout.getLineRight(line) <= layout.size.width + 1f)
        }
    }

    private fun showOnboardingAndCapability(): MutableState<Boolean> {
        val showOnboarding = mutableStateOf(true)
        val preferences = AppearancePreferences(compose.activity)
        compose.setContent {
            MaterialTheme {
                if (showOnboarding.value) {
                    OnboardingFlow(
                        state = OnboardingState(stage = OnboardingStage.PERMISSIONS),
                        appearanceSettings = AppearanceSettings(),
                        appearancePreferences = preferences,
                        onStageChange = {},
                        onGatewaySelected = {},
                        onFinished = {},
                        onExit = {},
                    )
                } else {
                    PermissionCard()
                }
            }
        }
        return showOnboarding
    }

    private fun showCard() {
        compose.setContent { MaterialTheme { PermissionCard() } }
    }

    @Composable
    private fun PermissionCard() {
        BuiltInCapabilitySystemPermissions(group.value, mode.value, ready.value) {
            refreshes++
            ready.value = readPermissions()
        }
    }

    private fun onboardingSmsRequest(): PermissionsRequest {
        onboardingSmsAction(UiR.string.perm_action_enable).performScrollTo().performClick()
        return inspectNativeRequest(Manifest.permission.READ_SMS)
    }

    private fun onboardingSmsAction(labelRes: Int): SemanticsNodeInteraction {
        val button = hasText(compose.activity.getString(labelRes)) and hasClickAction()
        return compose.onNode(button and hasAnyAncestor(hasTestTag("permission-card-sms")))
    }

    private fun readPermissions(): Set<String> {
        val inspector = DeviceCapabilityGrantInspector(compose.activity, { false }, { false }, { false })
        return builtInSystemPermissionRequirements(group.value, mode.value)
            .filter { inspector.state(it) == DeviceCapabilityGrantState.GRANTED }.mapTo(linkedSetOf()) { it.key }
    }

    private fun action(key: String) = compose.onNodeWithTag("grant-action:$key")

    private fun status(key: String) = compose.onNodeWithTag("grant-status:$key")

    private fun nativeRequest(key: String, permission: String): PermissionsRequest {
        action(key).assertTextEquals(compose.activity.getString(UiR.string.capability_detail_request_permission)).performClick()
        return inspectNativeRequest(permission)
    }

    private fun inspectNativeRequest(permission: String): PermissionsRequest = compose.runOnIdle {
        val shadow = shadowOf(compose.activity)
        val intent = checkNotNull(shadow.nextStartedActivity)
        // AndroidX 将契约请求转换成系统权限控制器的 Intent。
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", intent.action)
        val request = checkNotNull(shadow.lastRequestedPermission)
        assertEquals(listOf(permission), request.requestedPermissions.toList())
        request
    }

    private fun setRationale(permission: String, shouldShow: Boolean) {
        compose.runOnIdle { shadowOf(compose.activity.packageManager).setShouldShowRequestPermissionRationale(permission, shouldShow) }
    }

    // 经 Android 框架交回授权结果，以复位系统的请求进行中状态，再触发正式回调。
    private fun respond(request: PermissionsRequest, decision: Int?) {
        compose.runOnIdle {
            val data = decision?.let {
                Intent().putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", request.requestedPermissions)
                    .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", intArrayOf(it))
            }
            ReflectionHelpers.callInstanceMethod<Void>(
                compose.activity,
                "dispatchRequestPermissionsResult",
                ClassParameter.from(Int::class.javaPrimitiveType, request.requestCode),
                ClassParameter.from(Intent::class.java, data),
            )
        }
    }

    private fun assertSettingsAction(key: String) {
        action(key).assertTextEquals(compose.activity.getString(UiR.string.capability_action_open_settings))
    }

    private fun assertSpecialSettings(expectedAction: String) {
        compose.runOnIdle {
            val shadow = shadowOf(compose.activity)
            assertEquals(expectedAction, checkNotNull(shadow.nextStartedActivity).action)
            assertNull(shadow.lastRequestedPermission)
        }
    }
}
