package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CapabilityAuthorizationModeCardTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `屏幕分段胶囊直接可切换三种授权并同步说明`() = assertWritableModes(BuiltInDeviceCapability.SCREEN)

    @Test fun `短信分段胶囊直接可切换三种授权并同步说明`() = assertWritableModes(BuiltInDeviceCapability.SMS)

    @Test fun `通知静态展示只读模式与说明且无下拉交互`() = assertReadOnlyMode(BuiltInDeviceCapability.NOTIFICATION)

    @Test fun `通话静态展示只读模式与说明且无下拉交互`() = assertReadOnlyMode(BuiltInDeviceCapability.CALL)

    @Test fun `授权暂不可修改时分段按钮禁用且点击不改变策略`() {
        val group = BuiltInDeviceCapability.SCREEN
        val policy = render(group, editable = false)

        option(group, MANUAL).assertIsNotEnabled().performTouchInput { click() }

        assertEquals(READ_ONLY, policy.value.mode)
    }

    private fun assertWritableModes(group: BuiltInDeviceCapability) {
        val policy = render(group, initial = CapabilityPolicy(enabled = false, mode = READ_ONLY))
        option(group, READ_ONLY).assertIsDisplayed().assertIsSelected()
        description(group).assertTextEquals(copy(UiR.string.capability_mode_read_only_desc))

        option(group, MANUAL).assertIsNotSelected().performClick().assertIsSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = MANUAL), policy.value)
        description(group).assertTextEquals(copy(UiR.string.capability_mode_manual_desc))

        option(group, AUTOMATIC).assertIsNotSelected().performClick().assertIsSelected()
        option(group, MANUAL).assertIsNotSelected()
        assertEquals(CapabilityPolicy(enabled = false, mode = AUTOMATIC), policy.value)
        description(group).assertTextEquals(copy(UiR.string.capability_mode_automatic_desc))
    }

    private fun assertReadOnlyMode(group: BuiltInDeviceCapability) {
        render(group)
        card(group).assertHasNoClickAction()
        option(group, READ_ONLY).assertIsDisplayed().assertTextEquals(copy(UiR.string.capability_mode_read_only))
        description(group).assertIsDisplayed().assertTextEquals(copy(UiR.string.capability_mode_read_only_desc))
        option(group, MANUAL).assertDoesNotExist()
        option(group, AUTOMATIC).assertDoesNotExist()
    }

    private fun render(
        group: BuiltInDeviceCapability,
        editable: Boolean = true,
        initial: CapabilityPolicy = CapabilityPolicy(mode = READ_ONLY),
    ) = mutableStateOf(initial).also { policy ->
        compose.setContent {
            MaterialTheme {
                Column(Modifier.width(320.dp)) {
                    CapabilityAuthorizationModeCard(group, policy.value, editable) { policy.value = it }
                }
            }
        }
    }

    private fun card(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-card:${group.routeKey}")

    private fun description(group: BuiltInDeviceCapability) = compose.onNodeWithTag("capability-mode-desc:${group.routeKey}")

    private fun option(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode) =
        compose.onNodeWithTag("capability-mode:${group.routeKey}:${mode.name}")

    private fun copy(resource: Int) = ApplicationProvider.getApplicationContext<Application>().getString(resource)
}
