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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertCountEquals
import androidx.test.core.app.ApplicationProvider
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

    @Test fun 只有完整版设置显示手机能力和急停且两版都保留聊天通知与审计() {
        val settings = nativeTestSettings()
        setContent { SettingsScreen(settings, onBack = {}) }
        val control = compose.onNodeWithText("设备能力（测试中）")
        val full = BuildConfig.FLAVOR == "full"
        if (full) control.assertExists() else control.assertDoesNotExist()
        compose.onNodeWithText("通知与提醒").assertExists()
        compose.onNodeWithText("安全与隐私").performScrollTo().performClick()
        compose.onNodeWithText("授权与调用记录").assertExists()
        val stop = compose.onNodeWithText("紧急停止所有设备能力")
        if (full) stop.assertExists() else stop.assertDoesNotExist()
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
}
