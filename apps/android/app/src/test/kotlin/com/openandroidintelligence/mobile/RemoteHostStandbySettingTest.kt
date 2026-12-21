package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteHostStandbySettingTest : RemoteRuntimeRedesignTestSupport() {
    @get:Rule val compose = createComposeRule()
    private val writes = mutableListOf<Pair<RemoteActiveAccount, Boolean>>()
    private var writable = true
    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val hostStandbyEnabled = MutableStateFlow(false)
        override suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean): Boolean {
            writes += account to enabled
            if (!writable || connection.account.value != account) return false
            hostStandbyEnabled.value = enabled
            return true
        }
    }

    @Test fun 保存失败显示原开关状态并允许手动重试() {
        val selected = connection.restorableAccount
        connection.account.value = selected
        compose.setContent { MaterialTheme { RemoteHostStandbySetting(runtime, selected) } }
        val row = compose.onNodeWithText("允许后台任务")
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            row.assertDoesNotExist()
            assertEquals(0, writes.size)
            return
        }
        row.assertIsOff().performClick()
        row.assertIsOn()
        compose.onNodeWithText("手机控制 已开启").assertIsDisplayed()
        writable = false
        row.performClick().assertIsOn()
        compose.onNodeWithText("操作失败", substring = true).assertIsDisplayed()
        compose.onNodeWithText("手机控制 已开启", substring = true).assertIsDisplayed()
        writable = true
        row.performClick().assertIsOff()
        compose.onNodeWithText("手机控制 已关闭").assertIsDisplayed()
        assertEquals(listOf(selected to true, selected to false, selected to false), writes)
        compose.runOnIdle { connection.account.value = selected.copy(epoch = selected.epoch + 1) }
        row.assertIsNotEnabled().assertIsOff()
    }
}
