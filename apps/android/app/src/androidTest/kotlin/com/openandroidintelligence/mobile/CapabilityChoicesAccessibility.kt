package com.openandroidintelligence.mobile

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.mobile.phone.CapabilityPolicy
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.settings.capabilities.CapabilityAuthorizationModeCard
import org.junit.Assert.assertFalse

/** 只在界面中切换模式，不写入设备授权。 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal fun AccessibilityGateInstrumentedTest.checkSmsAuthorizationChoices() {
    val policy = mutableStateOf(CapabilityPolicy(enabled = false, mode = READ_ONLY))
    compose.setContent {
        OpenAndroidIntelligenceTheme(darkTheme = true, dynamicColor = false, reduceMotion = true) {
            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                CapabilityAuthorizationModeCard(BuiltInDeviceCapability.SMS, policy.value, true) { policy.value = it }
            }
        }
    }
    val readOnly = compose.onNodeWithTag("capability-mode:sms:READ_ONLY")
    val manual = compose.onNodeWithTag("capability-mode:sms:MANUAL")
    val automatic = compose.onNodeWithTag("capability-mode:sms:AUTOMATIC")
    readOnly.assertAccessibleControl(Role.RadioButton).assertIsSelected()
    manual.assertAccessibleControl(Role.RadioButton).assertIsNotSelected().performClick().assertIsSelected()
    automatic.assertAccessibleControl(Role.RadioButton).assertIsNotSelected().tryPerformAccessibilityChecks()
    readOnly.assertIsNotSelected()
    compose.runOnIdle { assertFalse(policy.value.enabled) }
}
