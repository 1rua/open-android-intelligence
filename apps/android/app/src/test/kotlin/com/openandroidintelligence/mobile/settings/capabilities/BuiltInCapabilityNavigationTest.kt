package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.encrypted.store.AndroidKeystoreOutboxKeyProvider
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.SettingsScreen
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = OpenAndroidIntelligenceApplication::class,
    qualifiers = "zh-rCN-w480dp-h960dp-160dpi",
    instrumentedPackages = ["com.openandroidintelligence.encrypted.store"],
    shadows = [CapabilityPageKeystoreShadow::class],
)
class BuiltInCapabilityNavigationTest {
    @get:Rule val compose = createComposeRule()

    // 以规格中的页面标题、权限名称和配置区作为独立预期。
    @Test fun `从设置进入屏幕页只有模式和无障碍权限区`() = assertPage(
        Page("screen", "屏幕", listOf("无障碍服务"), writeModes = true),
    )

    @Test fun `从设置进入短信页主动推送位于模式和权限之间`() = assertPage(
        Page("sms", "短信", listOf("读取短信", "发送短信", "读取电话状态", "无障碍服务"),
            sections = listOf("短信主动推送"), writeModes = true),
    )

    @Test fun `从设置进入通知页先是读取范围然后是主动推送`() = assertPage(
        Page("notification", "通知", listOf("通知使用权"),
            sections = listOf("通知读取范围", "选择应用", "通知主动推送")),
    )

    @Test fun `从设置进入通话页只有只读模式和通话权限区`() = assertPage(
        Page("call", "通话", listOf("读取通话记录")),
    )

    private fun assertPage(page: Page) {
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, CapabilityPolicy(mode = CapabilityAuthorizationMode.MANUAL))
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                SettingsScreen(environment = app.platformSettingsEnvironment(), onBack = {})
            }
        }
        // 先进入能力列表，再点击生产入口，避免直接渲染详情组件。
        compose.onNodeWithText("设备能力与授权").performScrollTo().performClick()
        compose.onNodeWithTag("capability-entry:${page.route}").performScrollTo().performClick()

        assertLayout(page)
        assertNoRetiredSections(page)
        assertModeOptions(page)
    }

    private fun assertLayout(page: Page) {
        val title = compose.onNodeWithText(page.title)
        val status = compose.onNodeWithTag("capability-effective-status:${page.route}")
        val enabled = compose.onNodeWithTag("capability-page-enabled:${page.route}")
        val mode = compose.onNodeWithTag("capability-mode-card:${page.route}")
        val permissions = compose.onNodeWithTag(PERMISSIONS)
        page.pushToggle?.let { tag ->
            // 正式主动推送区异步读取本机加密配置。
            val toggle = compose.onAllNodes(hasTestTag(tag))
            compose.waitUntil(timeoutMillis = 5_000) { toggle.fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag(tag).assertIsOff()
        }
        val sections = page.sections.map { compose.onNodeWithText(it) }
        // 权限区不应挤进顶部，也不能位于专属配置之前。
        title.assertIsDisplayed()
        status.assertIsDisplayed().assertTextEquals("未开启")
        enabled.assertIsDisplayed()
        assertVerticalOrder(listOf(title, status, mode) + sections + permissions)
        assertVerticalOrder(listOf(enabled, mode))
        assertPermissionsAreLast(page.permissions)
    }

    private fun assertVerticalOrder(nodes: List<SemanticsNodeInteraction>) {
        // 使用未裁切的位置比较同一个滚动坐标系内的真实顺序。
        val placed = nodes.map { it.fetchSemanticsNode() }
        placed.zipWithNext().forEachIndexed { index, (first, second) ->
            assertTrue("详情第 ${index + 1} 个区块应在下一区块之前", first.positionInRoot.y < second.positionInRoot.y)
        }
    }

    private fun assertPermissionsAreLast(labels: List<String>) {
        val permissionDescendant = hasAnyAncestor(hasTestTag(PERMISSIONS))
        labels.forEach { label ->
            compose.onNode(hasText(label) and permissionDescendant, useUnmergedTree = true).assertExists()
        }
        // 每条权限只展示名称、状态和系统设置按钮。
        val permissionStatus = hasText("已就绪") or hasText("未开启")
        compose.onAllNodes(permissionStatus and permissionDescendant, useUnmergedTree = true).assertCountEquals(labels.size)
        val hasTextValue = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        compose.onAllNodes(hasTextValue and permissionDescendant, useUnmergedTree = true).assertCountEquals(labels.size * 3)
        val settingsButton = hasText("打开系统设置") and hasClickAction()
        compose.onAllNodes(settingsButton).assertCountEquals(labels.size)
        compose.onAllNodes(settingsButton and permissionDescendant).assertCountEquals(labels.size)
        val card = compose.onNodeWithTag(PERMISSIONS).fetchSemanticsNode()
        val bottom = card.positionInRoot.y + card.size.height
        val visibleContent = hasTextValue or hasClickAction()
        val content = compose.onAllNodes(visibleContent and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes()
        assertTrue("权限卡片之后不应再有文字或操作", content.none { it.positionInRoot.y >= bottom })
    }

    private fun assertNoRetiredSections(page: Page) {
        // 拒绝旧能力详情、旧后台配置，以及混入其他能力页的专属配置。
        val retired = listOf("运行状态", "后台任务", "短信任务", "屏幕共享（备用）", "停止当前请求",
            "读取通知的标题与正文", "自动把通知发送给 Gateway", "推送目标", "Android 系统权限")
        val otherSections = listOf("通知读取范围", "选择应用", "通知主动推送", "短信主动推送") - page.sections.toSet()
        (retired + otherSections).forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        compose.onNodeWithText("org.openandroidintelligence.", substring = true).assertDoesNotExist()
    }

    private fun assertModeOptions(page: Page) {
        val readOnly = compose.onNodeWithTag("capability-mode:${page.route}:READ_ONLY")
        val manual = compose.onNodeWithTag("capability-mode:${page.route}:MANUAL")
        val automatic = compose.onNodeWithTag("capability-mode:${page.route}:AUTOMATIC")
        listOf(readOnly, manual, automatic).forEach { it.assertDoesNotExist() }
        compose.onNodeWithTag("capability-mode-card:${page.route}").performClick()
        readOnly.assertExists()
        if (page.writeModes) {
            manual.assertExists()
            automatic.assertExists()
        } else {
            manual.assertDoesNotExist()
            automatic.assertDoesNotExist()
        }
    }

    private data class Page(
        val route: String,
        val title: String,
        val permissions: List<String>,
        val sections: List<String> = emptyList(),
        val writeModes: Boolean = false,
    ) {
        val pushToggle: String?
            get() = when (route) {
                "sms" -> "push-sms-enabled"
                "notification" -> "push-notification-enabled"
                else -> null
            }
    }

    private companion object {
        const val PERMISSIONS = "capability-system-permissions"
    }
}

/** 测试环境没有 Android 密钥硬件，仅替换取密钥；仍由正式推送运行时读取加密配置。 */
@Implements(AndroidKeystoreOutboxKeyProvider::class, isInAndroidSdk = false)
class CapabilityPageKeystoreShadow {
    @Implementation
    fun getOrCreate(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}
