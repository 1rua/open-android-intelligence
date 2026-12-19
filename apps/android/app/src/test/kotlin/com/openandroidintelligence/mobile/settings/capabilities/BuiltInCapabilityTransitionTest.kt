package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.nativeTestSettings
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.phone.CapabilityPolicy
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BuiltInCapabilityTransitionTest {
    @get:Rule val compose = createComposeRule()
    private val settings = nativeTestSettings()
    private val sms = BuiltInDeviceCapability.SMS

    private fun restricted(): Boolean {
        if (com.openandroidintelligence.mobile.BuildConfig.ALLOW_PHONE_CONTROL) return false
        mount()
        compose.onNodeWithTag("capability-page-enabled:sms").assertIsNotEnabled()
        compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").assertIsNotEnabled()
        return true
    }

    @Test fun 切换发送模式不会隐式授权并保留最后一次选择() {
        if (restricted()) return
        mount()
        compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").performClick()
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").performClick().assertIsSelected()
        compose.onNodeWithTag("capability-page-enabled:sms").assertIsOff()
        val saved = CapabilityPolicy(false, CapabilityAuthorizationMode.READ_ONLY)
        compose.waitUntil(5000) { settings.phoneSettings.policy(sms) == saved }
        assertEquals(saved, nativeTestSettings().phoneSettings.policy(sms))
    }

    @Test fun 已开启短信改为只读后不再展示发送权限入口() {
        if (restricted()) return
        val phone = settings.phoneSettings
        phone.setDeviceCapabilityPolicy(sms, CapabilityPolicy(true), phone.policy(sms))
        mount()
        compose.waitUntil(5000) { compose.onAllNodes(androidx.compose.ui.test.hasTestTag("grant-action:sms-send")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").performClick()
        compose.onNodeWithTag("grant-action:sms-send").assertDoesNotExist()
        compose.waitUntil(5000) { phone.policy(sms).mode == CapabilityAuthorizationMode.READ_ONLY }
        assertEquals(CapabilityPolicy(true, CapabilityAuthorizationMode.READ_ONLY), phone.policy(sms))
    }

    private fun mount() {
        compose.setContent {
            MaterialTheme {
                BuiltInCapabilitySettingsScreen(sms, settings, SettingsPresentation.SCREEN, {})
            }
        }
    }
}
