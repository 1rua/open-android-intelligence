package com.openandroidintelligence.mobile

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.plugins.capabilityStatusLabel
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityProviderSelector
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryAuditSink
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 设置页协商能力与操作提示的界面语义：
 * 三态文案必须如实呈现，禁用条目点了必须真的没有反应。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "zh-rCN")
class SettingsCapabilityUiTest {

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @get:Rule
    val compose = createComposeRule()

    private fun setContent(content: @Composable () -> Unit) {
        compose.setContent {
            MaterialTheme {
                Surface { content() }
            }
        }
    }

    @Test
    fun aRecoveryNoticeOffersRetryWithoutDismissingTheFailure() {
        var retries = 0
        var dismissed = false
        setContent {
            OperationNoticeBanner("本地会话读取失败", onDismiss = { dismissed = true }, onRetry = { retries++ })
        }
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle {
            assertEquals(1, retries)
            assertFalse(dismissed)
        }
        compose.onNodeWithText("本地会话读取失败").assertExists()
    }

    @Test
    fun bubbleSettingsEntryOpensTheSystemBubbleControlsForThisApp() {
        setContent { ConversationBubbleSettingsItem() }
        compose.onNodeWithText("会话气泡").performClick()
        val intent = org.robolectric.Shadows.shadowOf(context).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    @Config(sdk = [36])
    fun liveUpdatesSettingsEntryOpensTheAndroid16PromotionControls() {
        setContent { LiveUpdatesSettingsItem() }
        compose.onNodeWithText("实时任务状态").performClick()
        val intent = org.robolectric.Shadows.shadowOf(context).nextStartedActivity
        assertEquals(android.provider.Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(android.provider.Settings.EXTRA_APP_PACKAGE))
    }

    @Test
    fun liveUpdatesSettingsEntryIsAbsentOnOlderAndroid() {
        setContent { LiveUpdatesSettingsItem() }
        compose.onNodeWithText("实时任务状态").assertDoesNotExist()
    }

    // ------------------------------------------------------------------
    // 协商能力分组（条目 3-15）
    // ------------------------------------------------------------------

    @Test
    fun negotiatedCapabilitiesGroupRendersAllDeclaredKeysWithHonestLabels() {
        val capabilities = negotiatedConversationUi(
            agreed = setOf("agent-command-catalog-v1", "message-batches-v1"),
            requested = setOf(
                "agent-command-catalog-v1",
                "message-batches-v1",
                "agent-command-new-v1",
            ),
        )
        setContent { NegotiatedCapabilitiesGroup(conversationUi = capabilities) }

        // 三种状态都必须真实出现，不能被折叠成同一种
        compose.onAllNodesWithText("已启用").assertCountEquals(2)
        compose.onAllNodesWithText("服务端不支持").assertCountEquals(1)
        // 客户端只声明了 3 项，其余能力保持「未声明」。
        compose.onAllNodesWithText("未声明").assertCountEquals(ConversationUiFeature.CLOSED_SET.size - 4)
        // 闭集全部渲染，并为会话管理提供人类可读的标签。
        for (label in negotiatedCapabilityLabels.values) {
            compose.onNodeWithText(label).assertExists()
        }
        compose.onNodeWithText("会话与文件夹管理").assertExists()
        compose.onNodeWithText("conversation-management-v1").assertDoesNotExist()
        compose.onNodeWithText("圈选结果回传").assertDoesNotExist()
        compose.onNodeWithText("attachment-status-v1").assertDoesNotExist()
    }

    @Test
    fun statusLabelFunctionMatchesTheRenderedWording() {
        assertEquals("已启用", context.getString(conversationUiStatusLabel(true)))
        assertEquals("服务端不支持", context.getString(conversationUiStatusLabel(false)))
        assertEquals("未声明", context.getString(conversationUiStatusLabel(null)))
    }

    // ------------------------------------------------------------------
    // 操作提示条（条目 2-1）：登出/续期结果不再静默
    // ------------------------------------------------------------------

    @Test
    fun operationNoticeBannerShowsTheReasonAndIsDismissable() {
        var dismissed = false
        setContent {
            OperationNoticeBanner(
                text = "服务器拒绝续期：刷新凭据已失效，本机自动登录凭据已清除，请重新登录。",
                onDismiss = { dismissed = true },
            )
        }

        compose.onNodeWithText("服务器拒绝续期：刷新凭据已失效，本机自动登录凭据已清除，请重新登录。")
            .assertIsDisplayed()
        compose.onNodeWithContentDescription(NOTICE_DISMISS_LABEL).performClick()
        assertTrue(dismissed)
    }

    // ------------------------------------------------------------------
    // 能力未接入条目的禁用态（条目 3-16）
    // ------------------------------------------------------------------

    @Test
    fun notificationPushPresentationCombinesWiringGrantsAndNegotiation() {
        val unwired = notificationPushCapabilityPresentation(
            grantsBound = true,
            mirrorAgreed = true,
            pushChannelWired = false,
        )
        assertFalse(unwired.enabled)
        assertEquals("未接入推送通道，通知推送不可用", context.getString(unwired.supporting))

        val wired = notificationPushCapabilityPresentation(
            grantsBound = true,
            mirrorAgreed = true,
            pushChannelWired = true,
        )
        assertTrue(wired.enabled)

        val unbound = notificationPushCapabilityPresentation(
            grantsBound = false,
            mirrorAgreed = true,
        )
        assertFalse(unbound.enabled)
        assertTrue(context.getString(unbound.supporting).contains("配对"))
    }

    @Test
    fun missingAndDeclinedSyncHaveDistinctPushExplanations() {
        val undeclared = notificationPushPresentation(pushChannelWired = true, mirrorAgreed = null)
        val refused = notificationPushPresentation(pushChannelWired = true, mirrorAgreed = false)
        assertEquals("服务端未声明支持会话同步，通知推送不可用", context.getString(undeclared.supporting))
        assertEquals("服务端不支持会话同步，通知推送不可用", context.getString(refused.supporting))
    }

    @Test
    fun missingStatusPointsToTheConnectionAndServerVersion() {
        assertEquals("服务端未提供能力状态，请检查连接与 OAI Core 版本", context.capabilityStatusLabel("STATUS_UNAVAILABLE"))
        assertEquals("尚未选择此能力提供者", context.capabilityStatusLabel("PROVIDER_NOT_SELECTED"))
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun englishStatusExplainsMissingServerSupportAndNextSteps() {
        assertEquals("Not supported by the server", context.getString(conversationUiStatusLabel(false)))
        assertEquals(
            "The server did not report capability status. Check the connection and the OAI Core version.",
            context.capabilityStatusLabel("STATUS_UNAVAILABLE"),
        )
    }

    @Test
    fun failedSyncRemainsRecoverable() {
        // 同步失败由状态主文案说明失败与自动重试，不追加设备不可恢复的阻塞解释。
        val syncing = context.capabilityStatusLabel("SYNC_FAILED", "NETWORK_ERROR")
        assertTrue("同步失败必须可见", syncing.contains("同步失败"))
        assertTrue("必须说明仍在重试", syncing.contains("重试"))
        assertFalse("同步失败不能表述成不可恢复", syncing.contains("不能在本机恢复"))
    }

    @Test
    fun capabilityStatusLabelNeverDropsTheRecoveryHint() {
        val label = context.capabilityStatusLabel("ANDROID_PERMISSION_REQUIRED", "ACCESSIBILITY_SERVICE_UNAVAILABLE")
        assertTrue(label.contains("Android 系统权限"))
        assertTrue("必须告诉用户这是可恢复的", label.contains("服务未连接"))

        val unavailable = context.capabilityStatusLabel("PROVIDER_UNAVAILABLE", "SCREEN_CAPTURE_UNSUPPORTED")
        assertTrue("真正不可用要说明不能恢复", unavailable.contains("不能在本机恢复"))

        val notificationListener = context.capabilityStatusLabel("PROVIDER_UNAVAILABLE", "NOTIFICATION_LISTENER_UNAVAILABLE")
        assertTrue(notificationListener.contains("服务未连接"))
        assertFalse(notificationListener.contains("不能在本机恢复"))
    }

    @Test
    fun localAuthorizationStorageErrorsRemainVisibleInCapabilityDiagnostics() {
        for (code in listOf(
            "LOCAL_AUTHORIZATION_STATE_INCOMPLETE",
            "INSTALLATION_CAPABILITY_MIGRATION_FAILED",
            "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED",
        )) {
            val label = context.capabilityStatusLabel("LOCAL_GRANT_REQUIRED", code)
            assertTrue(label.contains("无法读取本机授权设置，请检查存储或升级应用后重试"))
            assertTrue(label.contains(code))
            assertFalse(label.contains("复核"))
        }
    }

    @Test
    fun capabilityStatusLabelsExplainLegacyServerAndLocalReasonsWithoutInventingWireStates() {
        assertEquals(
            "服务端尚不支持 Android 统一授权，请升级 OAI Core；当前设备能力不可用",
            context.capabilityStatusLabel("AUTHORIZATION_MODEL_UNSUPPORTED"),
        )
        assertEquals("服务端仍使用旧账号能力策略，请升级 OAI Core", context.capabilityStatusLabel("GATEWAY_DISABLED"))
        assertEquals("本机能力尚未开启或需要重新同步", context.capabilityStatusLabel("LOCAL_GRANT_REQUIRED"))
        assertTrue(context.capabilityStatusLabel("SYNC_FAILED", "GRANT_STALE").contains("GRANT_STALE"))
        assertTrue(context.capabilityStatusLabel("SYNC_RETRYING", "NETWORK_ERROR").contains("正在重试同步"))
    }

    @Test
    fun pairingSettingsDescribeLocalCapabilitySwitchesAndSeparateSystemPermissions() {
        val trustMode = DeveloperTrustMode()
        val audit = AndroidAuditStore(InMemoryAuditSink())
        val environment = PlatformSettingsEnvironment(
            trustMode = trustMode,
            audit = audit,
            auditSink = InMemoryAuditSink(),
            allowDeveloperTrustMode = true,
            kernel = PluginKernel(
                hostEnvelope = HostEnvelope(primitives = emptySet()),
                phoneLimits = PhoneLimits(primitives = emptySet()),
                runtimes = emptyMap(),
                audit = audit,
                trustMode = trustMode,
                nativeLoader = NativePluginLoader(trustMode),
                providerSelector = CapabilityProviderSelector(phoneDefaults = emptyMap()),
                grants = { null },
            ),
            pairingGrants = PairingGrantStateHolder(InMemoryPairingGrantStore(), audit),
            appearance = AppearancePreferences(context),
        )
        setContent { SettingsScreen(environment = environment, onBack = {}) }

        compose.onNodeWithText("设备能力（测试中）").performScrollTo().performClick()
        // 主页面只保留三组六项与一个插件入口：新能力默认每次手动、系统权限独立检查这类
        // 技术说明已经移出这一层，改由各能力详情按真实状态呈现。
        listOf("屏幕", "短信", "通知", "通话", "插件管理").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().assertExists()
        }
        compose.onNodeWithText("新能力默认每次手动", substring = true).assertDoesNotExist()
        compose.onNodeWithText("系统权限独立检查", substring = true).assertDoesNotExist()
        assertTrue(
            "以下两种情况会清空本机授权" !in compose.onRoot().printToString(maxDepth = Int.MAX_VALUE),
        )
    }

    @Test
    fun aDisabledNotificationPushEntryDoesNotToggleWhenPressed() {
        var toggled: Boolean? = null
        setContent {
            NotificationPushCapabilityItem(
                checked = false,
                presentation = notificationPushPresentation(
                    pushChannelWired = false,
                    mirrorAgreed = true,
                ),
                onCheckedChange = { toggled = it },
            )
        }

        compose.onNodeWithText("Agent 任务通知").performClick()
        assertEquals("禁用条目点了不得触发回调", null, toggled)
    }

    @Test
    fun anEnabledNotificationPushEntryTogglesWhenPressed() {
        var toggled: Boolean? = null
        setContent {
            NotificationPushCapabilityItem(
                checked = false,
                presentation = notificationPushPresentation(
                    pushChannelWired = true,
                    mirrorAgreed = true,
                ),
                onCheckedChange = { toggled = it },
            )
        }

        compose.onNodeWithText("Agent 任务通知").performClick()
        assertEquals(true, toggled)
    }

    @Test
    fun unreadableLocalAuthorizationShowsStorageRecoveryInsteadOfLegacyMigrationReview() {
        for (code in listOf(
            "LOCAL_AUTHORIZATION_STATE_INCOMPLETE",
            "INSTALLATION_CAPABILITY_MIGRATION_FAILED",
            "LOCAL_AUTHORIZATION_MODEL_UNSUPPORTED",
            "LOCAL_AUTHORIZATION_MIGRATION_REQUIRED",
        )) {
            val label = deviceCapabilityReasonLabel(code)
            assertEquals("无法读取本机授权设置，请检查存储或升级应用后重试（$code）", label)
            assertFalse(label.contains("复核"))
        }
    }

    @Test
    fun deviceCapabilityFailureReasonsExplainRecoveryAndKeepTheActualCode() {
        assertEquals("状态已更新，正在重新读取（GRANT_STALE）", deviceCapabilityReasonLabel("GRANT_STALE"))
        assertEquals("本机设置已变化，正在同步最新设置（LOCAL_AUTHORIZATION_CHANGED）", deviceCapabilityReasonLabel("LOCAL_AUTHORIZATION_CHANGED"))
        assertEquals("网络暂不可用，连接恢复后自动重试（NETWORK_ERROR）", deviceCapabilityReasonLabel("NETWORK_ERROR"))
        assertEquals("尚未提供可识别的阻塞原因", deviceCapabilityReasonLabel("invalid private message"))
    }
}
