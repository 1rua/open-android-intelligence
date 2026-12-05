package com.openandroidintelligence.mobile.settings.capabilities

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantInspector
import com.openandroidintelligence.mobile.plugins.DeviceCapabilityGrantState
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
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

    @Test fun `授权结果回调触发读取系统状态并刷新状态行`() {
        showCard()
        val request = nativeRequest("sms", Manifest.permission.READ_SMS)
        status("sms").assertTextEquals(compose.activity.getString(UiR.string.capability_status_disabled))
        compose.runOnIdle { shadowOf(compose.activity.application).grantPermissions(Manifest.permission.READ_SMS) }
        respond(request, PackageManager.PERMISSION_GRANTED)
        status("sms").assertTextEquals(compose.activity.getString(UiR.string.capability_status_ready))
        assertSettingsAction("sms")
        assertEquals(1, compose.runOnIdle { refreshes })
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

    private fun showCard() {
        compose.setContent {
            MaterialTheme {
                BuiltInCapabilitySystemPermissions(group.value, mode.value, ready.value) {
                    refreshes++
                    ready.value = readPermissions()
                }
            }
        }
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
        return compose.runOnIdle {
            val shadow = shadowOf(compose.activity)
            val intent = checkNotNull(shadow.nextStartedActivity)
            // AndroidX 将契约请求转换成系统权限控制器的 Intent。
            assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", intent.action)
            val request = checkNotNull(shadow.lastRequestedPermission)
            assertEquals(listOf(permission), request.requestedPermissions.toList())
            request
        }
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
