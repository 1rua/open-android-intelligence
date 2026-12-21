package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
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
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.SettingsScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = OpenAndroidIntelligenceApplication::class,
    qualifiers = "zh-rCN-w480dp-h960dp-160dpi",
)
class BuiltInCapabilityNavigationTest {
    @get:Rule val compose = createComposeRule()

    // 以规格中的页面标题、权限名称和配置区作为独立预期。
    @Test fun `从设置进入屏幕页只有模式和无障碍权限区`() = assertPage(
        Page("screen", "屏幕", listOf("无障碍服务"), writeModes = true),
    )

    @Test fun `从设置进入短信页只有模式和系统权限`() = assertPage(
        Page("sms", "短信", listOf("读取短信", "发送短信", "读取电话状态"),
            writeModes = true),
    )

    @Test fun `从设置进入通知页保留读取范围`() = assertPage(
        Page("notification", "通知", listOf("通知使用权"),
            sections = listOf("通知读取范围", "选择应用")),
    )

    @Test fun `从设置进入通话页只有只读模式和通话权限区`() = assertPage(
        Page("call", "通话", listOf("读取通话记录")),
    )

    private fun openPage(route: String) {
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        val environment = app.platformSettingsEnvironment()
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                SettingsScreen(environment = environment, onBack = {})
            }
        }
        // 先进入能力列表，再点击生产入口，避免直接渲染详情组件。
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            compose.onNodeWithText("设备能力（测试中）").assertDoesNotExist()
            compose.onNodeWithTag("capability-entry:$route").assertDoesNotExist()
            return
        }
        compose.onNodeWithText("设备能力（测试中）").performScrollTo().performClick()
        compose.onNodeWithTag("capability-entry:$route").performScrollTo().performClick()
    }

    private fun assertPage(page: Page) {
        openPage(page.route)
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return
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
    )

    private companion object {
        const val DETAIL_MENU = "capability-detail-menu"
        const val PERMISSIONS = "capability-system-permissions"
    }
}
