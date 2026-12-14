package com.openandroidintelligence.mobile.plugins

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CapabilityAuthorizationControlsTest {
    @get:Rule val compose = createComposeRule()
    private val plugin = "org.example.device"
    private val read = "org.example.device.read@1.0.0"
    private val control = "org.example.device.control@1.0.0"

    @Test fun modesRemainConfigurableWithoutAConnectionAndDoNotTurnADisabledCapabilityOn() {
        val original = CapabilityPolicy(enabled = false)
        var saved = original
        compose.setContent {
            var policy by remember { mutableStateOf(saved) }
            MaterialTheme {
                CapabilityAuthorizationControls(plugin, read, true, policy, { saved = it; policy = it }, title())
            }
        }
        compose.onNodeWithTag("capability-mode:$plugin:$read:READ_ONLY").assertHeightIsAtLeast(48.dp).assertIsEnabled().performClick()
        compose.onNodeWithTag("capability-mode:$plugin:$read:READ_ONLY").assertIsSelected()
        assertEquals(original.copy(mode = CapabilityAuthorizationMode.READ_ONLY), saved)
        compose.onNodeWithTag("capability-mode:$plugin:$read:AUTOMATIC").performClick()
        compose.onNodeWithTag("capability-enabled:$plugin:$read").assertHeightIsAtLeast(48.dp).assertIsOff().performClick()
        assertEquals(original.copy(enabled = true, mode = CapabilityAuthorizationMode.AUTOMATIC), saved)
        compose.onNodeWithText("设置保存在本地。系统权限与确认提示仍需单独允许。", substring = true).assertExists()
    }

    @Test fun changingOneEntryDoesNotChangeAnotherCapabilityInTheSamePlugin() {
        var readPolicy = CapabilityPolicy()
        var controlPolicy = CapabilityPolicy()
        compose.setContent {
            var first by remember { mutableStateOf(readPolicy) }
            var second by remember { mutableStateOf(controlPolicy) }
            MaterialTheme {
                Column {
                    CapabilityAuthorizationControls(plugin, read, true, first, { readPolicy = it; first = it }, title())
                    CapabilityAuthorizationControls(plugin, control, false, second, { controlPolicy = it; second = it }, title())
                }
            }
        }
        compose.onNodeWithTag("capability-enabled:$plugin:$read").performClick()
        assertEquals(CapabilityPolicy(false), readPolicy)
        assertEquals(CapabilityPolicy(), controlPolicy)
        compose.onNodeWithTag("capability-enabled:$plugin:$control").assertIsOn()
        compose.onNodeWithTag("capability-mode:$plugin:$control:MANUAL").assertIsSelected()
    }

    @Test fun onlyReadCapabilitiesExplainThatAutomaticAddsNoPermissions() {
        compose.setContent {
            MaterialTheme {
                Column {
                    CapabilityAuthorizationControls(plugin, read, true, CapabilityPolicy(), {}, title())
                    CapabilityAuthorizationControls(plugin, control, false, CapabilityPolicy(), {}, title())
                }
            }
        }
        compose.onNodeWithTag("capability-read-only:$plugin:$read").assertExists()
        compose.onNodeWithTag("capability-read-only:$plugin:$control").assertDoesNotExist()
        compose.onNodeWithText("此能力仅提供读取；「允许只读」和「自动允许」不会产生额外权限差异。").assertExists()
    }

    @androidx.compose.runtime.Composable
    private fun title(): String = stringResource(UiR.string.settings_plugin_grant_dialog_title)
}
