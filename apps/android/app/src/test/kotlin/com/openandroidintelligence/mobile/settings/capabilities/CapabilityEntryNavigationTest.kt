package com.openandroidintelligence.mobile.settings.capabilities

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.SettingsScreen
import com.openandroidintelligence.mobile.plugins.TestAlpPackages
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class CapabilityEntryNavigationTest {
    @get:Rule val compose = createComposeRule()

    // 中英文分别锁定标题、未知能力兜底和系统设置入口的实际文案。
    @Test
    @Config(qualifiers = "zh-rCN-w480dp-h960dp-160dpi")
    fun `插件入口显示简体中文能力详情`() =
        assertPluginDetails("读取短信", "权限与能力设置", "打开应用权限设置", "每次手动")

    @Test
    @Config(qualifiers = "en-rUS-w480dp-h960dp-160dpi")
    fun `插件入口显示英文能力详情`() =
        assertPluginDetails("Read SMS", "Permissions and capabilities", "Open app permissions", "Confirm every time")

    private fun assertPluginDetails(knownTitle: String, unknownTitle: String, settingsButton: String, manualMode: String) {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        installPlugin(app)
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = true) {
                SettingsScreen(environment = app.platformSettingsEnvironment(), onBack = {})
            }
        }
        // 概览入口和插件管理按钮沿用当前生产文案。
        compose.onNodeWithText(app.getString(UiR.string.capability_settings_title)).performScrollTo().performClick()
        compose.onNodeWithTag("capability-entry:plugins").performScrollTo().performClick()
        openCapability(KNOWN_READ, "$knownTitle · 1")
        compose.onNodeWithText(manualMode).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(settingsButton).performScrollTo().assertIsDisplayed()

        // 同一插件的两个没有展示文案的能力也必须能从详情标题区分。
        compose.onNodeWithContentDescription("返回").performClick()
        openCapability(UNKNOWN_READ, "$unknownTitle · 2")
        compose.onNodeWithContentDescription("返回").performClick()
        openCapability(UNKNOWN_ARCHIVE, "$unknownTitle · 3")
    }

    private fun openCapability(id: String, title: String) {
        // 从插件自己的权限入口选择已验签的能力声明。
        compose.onNodeWithText("系统权限与后台任务").performScrollTo().performClick()
        val choice = compose.onNodeWithTag("plugin-capability-choice:$PLUGIN_ID:$id@$VERSION")
        choice.performScrollTo().performClick()
        choice.assertDoesNotExist()
        val heading = compose.onNode(hasText(title) and !hasAnyAncestor(hasScrollAction()))
        // 弹窗退出早于详情导航完成，等待新详情标题真正进入可视区。
        compose.waitUntil(timeoutMillis = 5_000) { heading.isDisplayed() }
        heading.assertIsDisplayed()
        val card = hasTestTag("capability-policy:$PLUGIN_ID:$id@$VERSION")
        compose.onNode(hasText(title) and hasAnyAncestor(card), useUnmergedTree = true).assertExists()

        // 未合并语义树包括滚动区域、卡片正文及无障碍描述。带版本或截去版本的 ID 都不能显示。
        val hasRawId = hasText(id, substring = true) or hasContentDescription(id, substring = true)
        compose.onAllNodes(hasRawId, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun installPlugin(app: OpenAndroidIntelligenceApplication) {
        val ids = listOf(KNOWN_READ, UNKNOWN_READ, UNKNOWN_ARCHIVE)
        val capabilities = Json.of(mapOf(
            "provides" to ids.map { id -> mapOf("id" to id, "version" to VERSION, "schema" to "schemas/$id.json") },
            "depends" to emptyList<Any>(),
            // 声明真实读取权限，详情应提供 Android 权限入口。
            "kernelPrimitives" to listOf(mapOf("id" to "kernel.sms.read", "version" to VERSION, "purpose" to "读取测试短信")),
        )) as JsonValue.JObject
        app.pluginHost.installStore.install(TestAlpPackages.signedPackage(id = PLUGIN_ID, capabilities = capabilities))
        app.pluginHost.reload()
        assertTrue(app.pluginHost.entries(PLUGIN_ID).map { it.key }.containsAll(ids.map { "$it@$VERSION" }))
    }

    private companion object {
        const val PLUGIN_ID = "org.example.capability.entry"
        const val KNOWN_READ = "org.openandroidintelligence.sms.query"
        const val UNKNOWN_READ = "org.example.capability.entry.read"
        const val UNKNOWN_ARCHIVE = "org.example.capability.entry.archive"
        const val VERSION = "1.0.0"
    }
}
