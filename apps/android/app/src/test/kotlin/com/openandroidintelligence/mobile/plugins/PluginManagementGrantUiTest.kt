package com.openandroidintelligence.mobile.plugins

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

// Unicode 转义只保留两位数字，到文件末尾为止。
private const val TRUNCATED_UNICODE_JSON = """{"k":"\u12"""

/** 插件页只提供能力详情快捷入口，不另行修改策略、提供者或系统授权。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class PluginManagementGrantUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var store: PluginInstallStore
    private lateinit var app: OpenAndroidIntelligenceApplication
    private val pluginId = "org.example.device"
    private val first = "org.example.device.read"
    private val second = "org.example.device.control"

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        store = PluginInstallStore(app)
        store.installRoot.deleteRecursively()
    }

    @After fun tearDown() { store.installRoot.deleteRecursively() }

    private fun install() {
        val capabilities = Json.of(mapOf(
            "provides" to listOf(first, second).map { id ->
                mapOf("id" to id, "version" to "1.0.0", "schema" to "schemas/$id.json")
            },
            "depends" to emptyList<Any>(),
            "kernelPrimitives" to listOf(
                mapOf("id" to "kernel.screen.read", "version" to "1.0.0", "purpose" to "测试读取"),
                mapOf("id" to "kernel.screen.control", "version" to "1.0.0", "purpose" to "测试控制"),
            ),
        )) as JsonValue.JObject
        val contribution = """{"id":"settings-main","title":"插件设置","root":{"type":"section","id":"root","children":[{"type":"permission-request","id":"request","label":"请求读取授权","capability":"$first","action":"request-grant"},{"type":"capability-picker","id":"provider","label":"选择控制提供者","capability":"$second","action":"select-provider"},{"type":"permission-request","id":"primitive","label":"请求系统原语","capability":"kernel.screen.read","action":"request-grant"},{"type":"button","id":"choose","label":"选择插件能力","action":"request-grant"},{"type":"button","id":"invoke","label":"调用示例能力","action":"invoke-capability"},{"type":"permission-request","id":"unknown","label":"未知能力","capability":"org.example.missing","action":"request-grant"}]}}"""
        store.install(TestAlpPackages.signedPackage(id = pluginId, capabilities = capabilities, settingsContributionJson = contribution))
        app.pluginHost.reload()
    }

    @Test fun declarativeGrantAndProviderActionsOpenExactlyTheDeclaredCapability() {
        install()
        val entries = app.pluginHost.entries(pluginId)
        assertEquals(setOf(first, second), entries.map { it.id }.toSet())
        val policies = entries.associate { it.key to app.pluginHost.capabilityPolicy(pluginId, it.key) }
        val opened = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store, onOpenCapability = { id, key -> opened += id to key }) }
        }
        compose.onNodeWithText("请求读取授权").performScrollTo().performClick()
        assertEquals(pluginId to entries.single { it.id == first }.key, opened.last())
        compose.onNodeWithText("选择控制提供者").performScrollTo().performClick()
        assertEquals(pluginId to entries.single { it.id == second }.key, opened.last())
        assertEquals(2, opened.size)
        entries.forEach { assertEquals(policies[it.key], app.pluginHost.capabilityPolicy(pluginId, it.key)) }
        compose.onNodeWithTag("plugin-grant:accessibility").assertDoesNotExist()
    }

    @Test fun genericActionLetsUserChooseAmongAllDeclaredCapabilities() {
        install()
        val entries = app.pluginHost.entries(pluginId)
        var opened: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store, onOpenCapability = { id, key -> opened = id to key }) }
        }
        compose.onNodeWithText("选择插件能力").performScrollTo().performClick()
        compose.onNodeWithText("权限与能力设置").assertIsDisplayed()
        val target = entries.single { it.id == second }
        compose.onNodeWithTag("plugin-capability-choice:$pluginId:${target.key}").performScrollTo().performClick()
        assertEquals(pluginId to target.key, opened)
    }

    @Test fun primitiveGrantActionLetsUserChooseBetweenMatchingDeclaredCapabilities() {
        install()
        val entries = app.pluginHost.entries(pluginId)
        var opened: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store, onOpenCapability = { id, key -> opened = id to key }) }
        }
        compose.onNodeWithText("请求系统原语").performScrollTo().performClick()
        compose.onNodeWithText("权限与能力设置").assertIsDisplayed()
        val target = entries.single { it.id == first }
        compose.onNodeWithTag("plugin-capability-choice:$pluginId:${target.key}").performScrollTo().performClick()
        assertEquals(pluginId to target.key, opened)
    }

    @Test fun unknownDeclaredActionDoesNotOpenOrChangeAnUnrelatedCapability() {
        install()
        val policies = app.pluginHost.entries(pluginId).associate { it.key to app.pluginHost.capabilityPolicy(pluginId, it.key) }
        var opened = 0
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store, onOpenCapability = { _, _ -> opened++ }) }
        }
        compose.onNodeWithText("未知能力").performScrollTo().performClick()
        compose.onNodeWithText("插件请求的能力未声明，无法打开能力设置。").assertExists()
        assertEquals(0, opened)
        assertTrue(app.pluginHost.entries(pluginId).all { app.pluginHost.capabilityPolicy(pluginId, it.key) == policies[it.key] })
    }

    @Test fun directEntryRoutesToTheSameCapabilityEditor() {
        install()
        val target = app.pluginHost.entries(pluginId).single { it.id == first }
        var opened: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store, onOpenCapability = { id, key -> opened = id to key }) }
        }
        compose.onNodeWithTag("plugin-open-capability:$pluginId:${target.key}").performScrollTo().performClick()
        assertEquals(pluginId to target.key, opened)
    }

    @Test fun truncatedUnicodeJsonInInvokeDialogShowsFailureWithoutCrashing() {
        ShadowLog.clear()
        install()
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, true, {}, store = store) }
        }
        compose.onNodeWithText("调用示例能力").performScrollTo().performClick()
        compose.onNodeWithText("调用插件能力").assertIsDisplayed()
        compose.onNodeWithText("JSON 参数").performTextReplacement(TRUNCATED_UNICODE_JSON)
        compose.onNodeWithText("执行").performClick()

        assertTruncatedUnicodeFailure(
            operation = "PLUGIN_CAPABILITY_INVOKE_FAILED",
            expectedNotice = app.getString(UiR.string.settings_plugin_invoke_failed_notice),
            expectedError = JsonError::class.java,
            expectedMessage = "Truncated unicode escape at offset 8",
        )
    }

    @Test fun truncatedUnicodeManifestInFileInstallShowsFailureWithoutInstalling() {
        ShadowLog.clear()
        val uri = Uri.parse("content://test.plugin/truncated.alp")
        val packageBytes = TestAlpPackages.malformedManifestPackage(TRUNCATED_UNICODE_JSON)
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { packageBytes.inputStream() }
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, false, {}, store = store) }
        }
        compose.onNodeWithTag(PLUGIN_INSTALL_ENTRY_TAG).performScrollTo().performClick()
        val activity = compose.activity
        val request = shadowOf(activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
        compose.runOnIdle {
            activity.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK, Intent().setData(uri))
        }

        assertTruncatedUnicodeFailure(
            operation = "PLUGIN_INSTALL_FAILED",
            expectedNotice = "安装失败：无法读取或处理所选插件包。",
            expectedError = IllegalStateException::class.java,
            expectedMessage = "JSON_INVALID:badUnicode",
        )
        assertTrue(store.listInstalled().isEmpty())
    }

    private fun assertTruncatedUnicodeFailure(
        operation: String,
        expectedNotice: String,
        expectedError: Class<out Throwable>,
        expectedMessage: String,
    ) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(expectedNotice)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(expectedNotice).performScrollTo().assertIsDisplayed()
        val warning = ShadowLog.getLogsForTag("PluginManagementScreen").single { it.msg == operation }
        assertEquals(Log.WARN, warning.type)
        assertEquals(expectedError, warning.throwable?.javaClass)
        assertEquals(expectedMessage, warning.throwable?.message)
    }

    @Test fun runPluginIoActionCatchesMalformedJsonAndBoundsErrorsWhilePropagatingCancellation() = runBlocking {
        val jsonFailure = runPluginIoAction("TEST_JSON") { throw JsonError("Truncated unicode escape") }
        assertTrue(jsonFailure.exceptionOrNull() is JsonError)
        val boundsFailure = runPluginIoAction("TEST_BOUNDS") { throw StringIndexOutOfBoundsException("short escape") }
        assertTrue(boundsFailure.exceptionOrNull() is StringIndexOutOfBoundsException)
        val argFailure = runPluginIoAction("TEST_ARG") { throw IllegalArgumentException("bad arg") }
        assertTrue(argFailure.exceptionOrNull() is IllegalArgumentException)
        try {
            runPluginIoAction("TEST_CANCEL") { throw CancellationException("cancelled") }
            fail("CancellationException 必须继续传播")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun pluginUpdateAndRemovalDialogStringsProvideEnglishTranslations() {
        assertEquals("Confirm plugin update", app.getString(UiR.string.settings_plugin_update_dialog_title))
        assertEquals("Approve update", app.getString(UiR.string.settings_plugin_update_dialog_confirm))
        assertEquals("Cancel", app.getString(UiR.string.settings_plugin_dialog_cancel))
        assertEquals("Remove damaged package", app.getString(UiR.string.settings_plugin_remove_damaged_dialog_title))
        assertEquals("Confirm plugin uninstall", app.getString(UiR.string.settings_plugin_uninstall_dialog_title))
        assertEquals("Invoke plugin capability", app.getString(UiR.string.settings_plugin_invoke_dialog_title))
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun capabilityDialogRendersEnglishCopyAfterOpeningFromPluginEntry() {
        install()
        val runtimeAvailable = mutableStateOf(true)
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                PluginManagementScreen(true, runtimeAvailable.value, {}, store = store, onOpenCapability = { _, _ -> })
            }
        }
        compose.onNodeWithText("选择插件能力").performScrollTo().performClick()
        compose.onNodeWithText("Permissions and capabilities").assertIsDisplayed()
        compose.onNodeWithTag("plugin-capability-choice:$pluginId:$first@1.0.0")
            .assertIsDisplayed().assertTextContains("Risk: write; requires: kernel.screen.read, kernel.screen.control")

        // 宿主不可用后恢复仍打开的弹窗，应回显空状态。
        compose.runOnIdle { runtimeAvailable.value = false }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("This plugin has no configurable capabilities.").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        compose.onNodeWithText("Permissions and capabilities").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun remoteInstallSheetRendersEnglishCopyAfterOpeningFromSettingsEntry() {
        compose.setContent {
            MaterialTheme { PluginManagementScreen(true, false, {}, store = store) }
        }
        compose.onNodeWithText("从网络地址安装").performScrollTo().performClick()
        compose.onNodeWithText("Install from URL").assertIsDisplayed()
        val warning = "Provide the server certificate public key fingerprint (SPKI, not the certificate fingerprint) " +
            "or a file digest. After downloading, the app still verifies the plugin author’s signature and the package contents."
        compose.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        listOf(
            "HTTPS URL of the plugin package or index",
            "Certificate public key fingerprint (SPKI, sha256:…)",
            "SHA-256 file digest (alternative to the public key fingerprint)",
            "Plugin ID in the index (leave blank for direct package downloads)",
            "Download and verify",
        ).forEach { text -> compose.onNodeWithText(text).performScrollTo().assertIsDisplayed() }
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("Install from URL").assertDoesNotExist()
    }
}
