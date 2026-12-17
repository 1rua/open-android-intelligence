package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.encrypted.store.AndroidKeystoreOutboxKeyProvider
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.SettingsScreen
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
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
        Page("sms", "短信", listOf("读取短信", "发送短信", "读取电话状态"),
            sections = listOf("短信主动推送"), writeModes = true),
    )

    @Test fun `从设置进入通知页先是读取范围然后是主动推送`() = assertPage(
        Page("notification", "通知", listOf("通知使用权"),
            sections = listOf("通知读取范围", "选择应用", "通知主动推送")),
    )

    @Test fun `从设置进入通话页只有只读模式和通话权限区`() = assertPage(
        Page("call", "通话", listOf("读取通话记录")),
    )

    @Test fun `从短信设置开启推送并保存关键词后关闭会收起筛选`() {
        val runtime = requireNotNull(openPage("sms").devicePush?.runtime)
        val toggle = awaitEnabledControl("push-sms-enabled")
        val keywords = compose.onNodeWithTag("push-sms-mode-keywords")
        keywords.assertDoesNotExist()
        toggle.performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.snapshot().configuration.sms.enabled }
        // 写入账本先于 Compose 恢复可编辑状态，后续操作按实际控件就绪同步。
        awaitEnabledControl("push-sms-enabled").assertIsOn()
        awaitEnabledControl("push-sms-mode-keywords").performScrollTo().performClick()
        compose.waitUntil("已保存短信关键词模式", 5_000) { runtime.snapshot().configuration.sms.scope.mode == SmsScopeMode.KEYWORDS }
        awaitEnabledControl("push-sms-input").performScrollTo().performTextReplacement("快递")
        awaitEnabledControl("push-sms-add").performScrollTo().performClick()
        compose.waitUntil(5_000) { runtime.snapshot().configuration.sms.scope.keywords == setOf("快递") }
        awaitEnabledControl("push-sms-chip-快递").performScrollTo().assertIsDisplayed()
        awaitEnabledControl("push-sms-enabled").performScrollTo().performClick()
        compose.waitUntil(5_000) { !runtime.snapshot().configuration.sms.enabled }
        val unchecked = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off)
        val offToggle = hasTestTag("push-sms-enabled") and unchecked and isEnabled()
        compose.waitUntil(5_000) { compose.onAllNodes(offToggle).fetchSemanticsNodes().size == 1 }
        keywords.assertDoesNotExist()
        assertTrue(runtime.snapshot().configuration.sms.scope.keywords.contains("快递"))
    }

    @Test fun `没有推送运行时时通知页显示不可用且不显示开关`() {
        openPage("notification", pushAvailable = false)
        assertUnavailablePush("通知主动推送", "push-notification")
        compose.onAllNodes(hasText("选择应用")).assertCountEquals(1)
    }

    @Test fun `没有推送运行时时短信页显示不可用且不显示开关`() {
        openPage("sms", pushAvailable = false)
        assertUnavailablePush("短信主动推送", "push-sms")
        compose.onNodeWithTag("push-sms-mode-keywords").assertDoesNotExist()
    }

    private fun assertUnavailablePush(title: String, tag: String) {
        compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("不可用").assertIsDisplayed()
        compose.onNodeWithTag("$tag-enabled").assertDoesNotExist()
        compose.onNodeWithTag("$tag-input").assertDoesNotExist()
        compose.onNodeWithText("推送目标").assertDoesNotExist()
    }

    @Test fun `从通知设置开启推送会同时显示单独应用入口和关键词筛选`() {
        val app = openPage("notification")
        val toggle = awaitEnabledControl("push-notification-enabled")
        val input = hasTestTag("push-notification-input")
        compose.onAllNodes(hasText("选择应用")).assertCountEquals(1)
        toggle.performScrollTo().performClick()
        compose.waitUntil(5_000) { requireNotNull(app.devicePush?.runtime).snapshot().configuration.notifications.enabled }
        compose.waitUntil(5_000) { compose.onAllNodes(input).fetchSemanticsNodes().size == 1 }
        toggle.assertIsOn()
        compose.onAllNodes(hasText("选择应用")).assertCountEquals(2)
    }

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h900dp-160dpi")
    fun wideSmsDraftSurvivesCategorySwitch() = checkKeywordDraft("sms", "快递")

    @Test
    @Config(qualifiers = "zh-rCN-w1200dp-h900dp-160dpi")
    fun wideNotificationDraftSurvivesCategorySwitch() = checkKeywordDraft("notification", "邮件")

    private fun checkKeywordDraft(route: String, draft: String) {
        val runtime = requireNotNull(openPage(route).devicePush?.runtime)
        val prefix = "push-$route"
        awaitEnabledControl("$prefix-enabled").performScrollTo().performClick()
        if (route == "sms") awaitEnabledControl("push-sms-mode-keywords").performScrollTo().performClick()
        awaitEnabledControl("$prefix-input").performScrollTo().performTextReplacement(draft)
        val before = runtime.snapshot().configuration
        assertTrue(before.sms.scope.keywords.isEmpty() && before.notifications.scope.keywords.isEmpty())
        val categories = hasAnyAncestor(hasTestTag("settings-categories"))
        compose.onNode(hasText("外观与交互") and categories).performScrollTo().performClick()
        compose.onNodeWithTag("$prefix-input").assertDoesNotExist()
        compose.onNode(hasText("设备能力（测试中）") and categories).performScrollTo().performClick()
        awaitEnabledControl("$prefix-input").performScrollTo().assertTextContains(draft)
        assertEquals("切换分类不得把草稿写入筛选规则", before, runtime.snapshot().configuration)
        awaitEnabledControl("$prefix-add").performScrollTo().performClick()
        awaitEnabledControl("$prefix-chip-$draft").performScrollTo().assertIsDisplayed()
        awaitEnabledControl("$prefix-input").assertTextContains("")
    }

    private fun openPage(route: String, pushAvailable: Boolean = true): OpenAndroidIntelligenceApplication {
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, CapabilityPolicy(mode = CapabilityAuthorizationMode.MANUAL))
        val environment = app.platformSettingsEnvironment().let { if (pushAvailable) it else it.copy(devicePush = null) }
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                SettingsScreen(environment = environment, onBack = {})
            }
        }
        // 先进入能力列表，再点击生产入口，避免直接渲染详情组件。
        compose.onNodeWithText("设备能力（测试中）").performScrollTo().performClick()
        compose.onNodeWithTag("capability-entry:$route").performScrollTo().performClick()
        return app
    }

    private fun awaitEnabledControl(tag: String): SemanticsNodeInteraction {
        val enabledControl = hasTestTag(tag) and isEnabled()
        // Compose 会记住一次查询命中的节点 ID。等待期间每次重新按语义匹配。
        compose.waitUntil("控件 $tag 可操作", 5_000) { compose.onAllNodes(enabledControl).fetchSemanticsNodes().size == 1 }
        return compose.onNodeWithTag(tag).assertIsEnabled()
    }

    private fun assertPage(page: Page) {
        openPage(page.route)
        assertLayout(page)
        assertNoRetiredSections(page)
        assertModeOptions(page)
    }

    private fun assertLayout(page: Page) {
        val inMenu = hasAnyAncestor(hasTestTag(DETAIL_MENU))
        val outsideMenu = SemanticsMatcher("在菜单外") { !inMenu.matches(it) }
        val appBarTitle = compose.onNode(hasText(page.title) and outsideMenu)
        val title = compose.onNode(hasTestTag("capability-detail-title") and inMenu, useUnmergedTree = true)
        val status = compose.onNode(hasTestTag("capability-effective-status:${page.route}") and inMenu)
        val enabled = compose.onNode(hasTestTag("capability-page-enabled:${page.route}") and inMenu)
        val mode = compose.onNode(hasTestTag("capability-mode-card:${page.route}") and inMenu)
        val permissions = compose.onNode(hasTestTag(PERMISSIONS) and inMenu)
        page.pushToggle?.let { tag -> awaitEnabledControl(tag).assertIsOff() }
        val sections = page.sections.map { compose.onNode(hasText(it) and inMenu) }
        appBarTitle.assertIsDisplayed()
        title.assertIsDisplayed().assertTextEquals(page.title)
        status.assertIsDisplayed().assertTextEquals("未开启")
        enabled.assertIsDisplayed()
        assertVerticalOrder(listOf(appBarTitle, title, status, mode) + sections + permissions)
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
        compose.onNode(hasText("系统权限") and permissionDescendant, useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("capability-system-settings-entry") and permissionDescendant).assertExists()
        labels.forEach { label ->
            compose.onNode(hasText(label) and permissionDescendant, useUnmergedTree = true).assertExists()
        }
        val permissionStatus = hasText("已就绪") or hasText("未开启")
        compose.onAllNodes(permissionStatus and permissionDescendant, useUnmergedTree = true).assertCountEquals(labels.size)
        val settingsButton = (hasText("打开系统设置") or hasText("申请系统权限")) and hasClickAction()
        compose.onAllNodes(settingsButton).assertCountEquals(labels.size)
        compose.onAllNodes(settingsButton and permissionDescendant).assertCountEquals(labels.size)
        val card = compose.onNodeWithTag(PERMISSIONS).fetchSemanticsNode()
        val bottom = card.positionInRoot.y + card.size.height
        val hasTextValue = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        val visibleContent = hasTextValue or hasClickAction()
        val content = compose.onAllNodes(visibleContent and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes()
        assertTrue("权限卡片之后不应再有文字或操作", content.none { it.positionInRoot.y >= bottom })
    }

    private fun assertNoRetiredSections(page: Page) {
        // 拒绝旧能力详情、旧后台配置，以及混入其他能力页的专属配置。
        val retired = listOf("运行状态", "后台任务", "短信任务", "屏幕共享（备用）", "停止当前请求",
            "读取通知的标题与正文", "推送目标", "Android 系统权限")
        val otherSections = listOf("通知读取范围", "选择应用", "通知主动推送", "短信主动推送") - page.sections.toSet()
        compose.onNodeWithText("自动把通知发送给", substring = true).assertDoesNotExist()
        (retired + otherSections).forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        compose.onNodeWithText("org.openandroidintelligence.", substring = true).assertDoesNotExist()
        if (page.route == "sms") compose.onNodeWithTag("grant-action:accessibility").assertDoesNotExist()
    }

    private fun assertModeOptions(page: Page) {
        val readOnly = compose.onNodeWithTag("capability-mode:${page.route}:READ_ONLY")
        val manual = compose.onNodeWithTag("capability-mode:${page.route}:MANUAL")
        val automatic = compose.onNodeWithTag("capability-mode:${page.route}:AUTOMATIC")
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
        const val DETAIL_MENU = "capability-detail-menu"
        const val PERMISSIONS = "capability-system-permissions"
    }
}

/** 测试环境没有 Android 密钥硬件，仅替换取密钥；仍由正式推送运行时读取加密配置。 */
@Implements(AndroidKeystoreOutboxKeyProvider::class, isInAndroidSdk = false)
class CapabilityPageKeystoreShadow {
    @Implementation
    fun getOrCreate(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
}
