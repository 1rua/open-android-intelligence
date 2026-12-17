package com.openandroidintelligence.mobile

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.*
import com.openandroidintelligence.mobile.plugins.thirdPartyOnlyHost
import com.openandroidintelligence.mobile.settings.notifications.NotificationSettingsScreen
import com.openandroidintelligence.mobile.settings.security.SecuritySettingsScreen
import com.openandroidintelligence.mobile.settings.capabilities.DeviceCapabilitiesScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openandroidintelligence.ui.resources.R as UiR

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun eachCategoryReturnsBeforeClosingTheSettingsRoot() {
        var closes = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        val context = ApplicationProvider.getApplicationContext<Application>()
        val environment = environment()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val host = thirdPartyOnlyHost(context, environment.pairingGrants, environment.trustMode,
            NativePluginLoader(environment.trustMode), "settings-navigation-test")
        val runtime = RemoteRuntime(context, scope, host, environment.pairingGrants)
        try {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                MaterialTheme {
                    SettingsScreen(environment, { closes++ }, runtime = runtime.localSettings, remoteRuntime = runtime)
                }
            }
            listOf("外观与交互", "连接与账号", "通知与提醒", "设备能力（测试中）", "安全与隐私", "高级设置与关于").forEach { category ->
                compose.onNodeWithText(category).performScrollTo().performClick()
                val pageTitle = category
                try {
                    compose.onNodeWithText(pageTitle).assertIsDisplayed()
                } catch (failure: AssertionError) {
                    throw AssertionError("打开分类「$category」后页面标题「$pageTitle」未显示", failure)
                }
                if (category == "连接与账号") {
                    compose.onNodeWithText(context.getString(UiR.string.remote_client_role)).assertIsDisplayed()
                    // 主动连接与当前账号都可合法显示“未登录”，断言须绑定具体角色行。
                    compose.onNode(hasText(context.getString(UiR.string.remote_role_signed_out)) and
                        hasAnyAncestor(hasTestTag("remote-client-status")), useUnmergedTree = true).assertIsDisplayed()
                    compose.onNodeWithText("允许后台任务").assertIsDisplayed().assertIsOff().assertIsNotEnabled()
                    compose.onNodeWithText("手机控制 已关闭").assertIsDisplayed()
                }
                compose.runOnIdle { dispatcher.onBackPressed() }
                compose.onNodeWithText("设置").assertIsDisplayed()
                assertEquals("分类「$category」返回时应保留设置根页面", 0, closes)
            }
            compose.runOnIdle { dispatcher.onBackPressed() }
            assertEquals(1, closes)
        } finally { scope.cancel() }
    }

    @Test fun notificationPreferenceRemainsCheckedWhenAndroidBlocksIt() {
        compose.setContent {
            MaterialTheme {
                NotificationSettingsScreen(
                    SettingsUiState(replyNotificationsWired = true, replyNotificationsEnabled = true, replyNotificationsAllowed = false),
                    SettingsPresentation.SCREEN, {}, {},
                )
            }
        }
        compose.onNodeWithText("Agent 任务通知").assertIsOn()
        compose.onNodeWithText("系统未允许；App 偏好仍保留").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("通知读取范围").assertDoesNotExist()
        compose.onNodeWithText("通知主动推送").assertDoesNotExist()
    }

    @Test fun logTabsAndLegacyAuditUseTheSameSafeSummaryAndReturnToTheirOwners() {
        val environment = environment()
        environment.audit.record("platform", "private-account", "private-pairing", "kernel.sms.read", AuditOutcome.DENIED, "private-request")
        compose.setContent {
            MaterialTheme { SettingsScreen(environment, onBack = {}, presentation = SettingsPresentation.SIDEBAR) }
        }
        compose.onNodeWithText("高级设置与关于").performScrollTo().performClick()
        compose.onNodeWithText("日志记录").performScrollTo().performClick()
        compose.onNodeWithText("运行日志").assertIsSelected()
        compose.onNodeWithText("审计日志").performClick().assertIsSelected()
        assertSafeAuditSummary()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("高级设置与关于").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("安全与隐私").performScrollTo().performClick()
        compose.onNodeWithText("授权与调用记录").performScrollTo().performClick()
        compose.onNodeWithText("授权与调用记录").assertIsDisplayed()
        assertSafeAuditSummary()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("安全与隐私").assertIsDisplayed()
    }

    @Config(qualifiers = "zh-rCN-w480dp-h960dp-mdpi")
    @Test fun operatingSystemActionsAreGroupedSeparatelyFromTheNotificationPreference() {
        compose.setContent {
            MaterialTheme {
                NotificationSettingsScreen(
                    SettingsUiState(replyNotificationsWired = true, replyNotificationsEnabled = true),
                    SettingsPresentation.SCREEN, {}, {},
                )
            }
        }
        compose.onNodeWithText("Agent 任务通知").assertIsOn()
        assertConsecutive("系统通知权限", "系统通知设置")
        assertConsecutive("系统通知设置", "会话气泡")
        assertConsecutive("会话气泡", "实时任务状态")
    }

    @Config(qualifiers = "zh-rCN-w480dp-h960dp-mdpi")
    @Test fun pluginStatusFollowsTrustModeAndStoppedControlsCannotDispatchRequests() {
        var events = 0
        compose.setContent {
            MaterialTheme {
                SecuritySettingsScreen(
                    SettingsUiState(isEmergencyStopped = true, allowDeveloperTrustMode = true),
                    SettingsPresentation.SCREEN, {}, { events++ }, {}, { events++ },
                )
            }
        }
        assertConsecutive("开发者信任模式", "插件运行环境")
        for (label in listOf("开发者信任模式", "紧急停止所有插件")) {
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled().performTouchInput { click() }
        }
        assertEquals(0, events)
    }

    private fun assertConsecutive(before: String, after: String) {
        val first = compose.onNodeWithText(before).fetchSemanticsNode()
        val second = compose.onNodeWithText(after).fetchSemanticsNode()
        val gap = with(compose.density) { ListItemDefaults.SegmentedGap.roundToPx().toFloat() }
        assertEquals(gap, second.boundsInRoot.top - first.boundsInRoot.bottom, 0.1f)
    }

    @Config(qualifiers = "zh-rCN-w480dp-h960dp-mdpi")
    @Test fun deviceOperationsStayGroupedAndPluginManagementStaysSeparate() {
        val settings = environment()
        compose.setContent {
            MaterialTheme {
                DeviceCapabilitiesScreen(settings, SettingsPresentation.SCREEN, {}, {}, {})
            }
        }
        assertConsecutive("屏幕", "短信")
        assertConsecutive("短信", "通知")
        assertConsecutive("通知", "通话")
        compose.onNodeWithText("插件管理").assertIsDisplayed()
    }

    private fun assertSafeAuditSummary() {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("kernel.sms.read").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("kernel.sms.read").assertIsDisplayed()
        compose.onNodeWithText("链完整性：没有可校验的审计链").assertIsDisplayed()
        compose.onNodeWithText("可见 1 条 · 已校验 0 条").assertIsDisplayed()
        compose.onNodeWithText("private-account", substring = true).assertDoesNotExist()
        compose.onNodeWithText("private-pairing", substring = true).assertDoesNotExist()
        compose.onNodeWithText("private-request", substring = true).assertDoesNotExist()
    }

    private fun environment(): PlatformSettingsEnvironment {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val trust = DeveloperTrustMode()
        val sink = InMemoryAuditSink()
        val audit = AndroidAuditStore(sink)
        val grants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit)
        grants.bind(PairingGrantBinding("https://core.example", "test-account", "test-install"))
        val kernel = PluginKernel(
            HostEnvelope(emptySet()), PhoneLimits(emptySet()), emptyMap(), audit, trust,
            NativePluginLoader(trust), CapabilityProviderSelector(emptyMap()), { id -> grants.currentKernelGrant(id) },
        )
        return PlatformSettingsEnvironment(trust, audit, sink, true, kernel, grants, AppearancePreferences(context))
    }
}
