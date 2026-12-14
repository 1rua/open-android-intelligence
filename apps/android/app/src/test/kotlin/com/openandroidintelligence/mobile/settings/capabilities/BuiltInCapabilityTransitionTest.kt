package com.openandroidintelligence.mobile.settings.capabilities

import android.Manifest
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.kernel.AndroidAuditStore
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.AUTOMATIC
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.MANUAL
import com.openandroidintelligence.kernel.CapabilityAuthorizationMode.READ_ONLY
import com.openandroidintelligence.kernel.CapabilityPolicy
import com.openandroidintelligence.kernel.DeveloperTrustMode
import com.openandroidintelligence.kernel.HostEnvelope
import com.openandroidintelligence.kernel.InMemoryPairingGrantStore
import com.openandroidintelligence.kernel.KernelPrimitiveProvider
import com.openandroidintelligence.kernel.KernelPrimitiveRegistry
import com.openandroidintelligence.kernel.LocalGrantContext
import com.openandroidintelligence.kernel.NativePluginLoader
import com.openandroidintelligence.kernel.PairingGrantBinding
import com.openandroidintelligence.kernel.PairingGrantState
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.kernel.PairingGrantStore
import com.openandroidintelligence.kernel.PhoneLimits
import com.openandroidintelligence.kernel.PluginKernel
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.LocalSettingsRuntime
import com.openandroidintelligence.mobile.ReplyNotificationSettings
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.SettingsPresentation
import com.openandroidintelligence.mobile.plugins.BuiltInDeviceCapability.SMS
import com.openandroidintelligence.mobile.plugins.BuiltInPackageReader
import com.openandroidintelligence.mobile.plugins.BundledPlugin
import com.openandroidintelligence.mobile.plugins.BundledPluginUnavailable
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.TestAlpPackages
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class, qualifiers = "zh-rCN-w480dp-h960dp-160dpi")
class BuiltInCapabilityTransitionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun `切换短信模式时按钮保持可用并保存最后一次选择`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {}) }
        }
        val manual = compose.onNodeWithTag("capability-mode:sms:MANUAL")
        // 保存与本机授权校验共用串行边界。在校验释放前，连续切换也应保留最后一次选择。
        val grants = environment.pairingGrants
        checkNotNull(grants.withCurrentGrantSnapshot(checkNotNull(grants.state.value)) {
            compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").performClick()
            compose.onNodeWithTag("capability-page-enabled:sms").assertIsEnabled()
            manual.assertIsEnabled().performClick()
        })
        compose.waitUntil("最后一次选择已写入", 5_000) { app.pluginHost.deviceCapabilityPolicy(SMS) == CapabilityPolicy(mode = MANUAL) }
        manual.assertIsSelected()
    }

    @Test fun `短信权限校验未返回时不闪现未开启或已就绪权限的申请入口`() = withSmsHost { host, grants, check ->
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
        host.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(pairingGrants = grants, devicePush = null)
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {}, host) }
        }
        compose.waitForCapabilityStatus("capability-effective-status:sms", "已开启")
        val automatic = compose.onNodeWithTag("capability-mode:sms:AUTOMATIC")
        automatic.performClick()
        // 发送能力的就绪检查尚未完成，已核实的读取权限和页面状态应继续可见。
        compose.waitUntil("已进入发送能力检查", 5_000) { check.started.count == 0L }
        automatic.assertIsSelected()
        compose.onNodeWithTag("capability-page-enabled:sms").assertIsOn()
        compose.onNodeWithTag("capability-effective-status:sms").assertTextEquals("已开启")
        compose.onNodeWithTag("grant-status:sms", true).assertTextEquals("已就绪")
        compose.onNodeWithTag("grant-action:sms").assertDoesNotExist()
        check.release.countDown()
        compose.waitUntil("显示自动模式相关权限", 5_000) {
            compose.onAllNodes(hasTestTag("grant-status:sms-send"), true).fetchSemanticsNodes().size == 1
        }
        compose.waitForCapabilityStatus("grant-status:sms-send", "已就绪")
        compose.onNodeWithTag("capability-effective-status:sms").assertTextEquals("已开启")
    }

    @Test fun `同帧点自动再撤回只读时不得写入中间授权`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        var completed = false
        val runtime = LocalSettingsRuntime(ReplyNotificationSettings(app), {}, {}, {}, refreshCapabilities = { completed = true })
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, runtime, SettingsPresentation.SCREEN, {}) }
        }
        val grants = environment.pairingGrants
        val start = checkNotNull(grants.state.value)
        val read = compose.onNodeWithTag("capability-mode:sms:READ_ONLY")
        val auto = compose.onNodeWithTag("capability-mode:sms:AUTOMATIC")
        checkNotNull(grants.withCurrentGrantSnapshot(start) {
            val enable = checkNotNull(auto.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val revert = checkNotNull(read.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            compose.runOnIdle {
                assertTrue(enable())
                assertTrue(revert())
            }
            read.assertIsSelected()
        })
        compose.waitUntil("模式变更已处理", 5_000) { completed }
        assertEquals(CapabilityPolicy(mode = READ_ONLY), app.pluginHost.deviceCapabilityPolicy(SMS))
        assertEquals("同帧撤回不能写入临时自动权限", start.revision, grants.state.value?.revision)
    }

    @Test fun `首笔写入已完成时仍接受上一帧控件发出的撤回`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        var completed = 0
        val runtime = LocalSettingsRuntime(ReplyNotificationSettings(app), {}, {}, {}, refreshCapabilities = { completed++ })
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, runtime, SettingsPresentation.SCREEN, {}) }
        }
        val read = compose.onNodeWithTag("capability-mode:sms:READ_ONLY")
        val revert = checkNotNull(read.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.waitUntil("第一笔已写入", 5_000) { completed == 1 }
            assertEquals(AUTOMATIC, app.pluginHost.deviceCapabilityPolicy(SMS).mode)
            compose.runOnIdle { assertTrue(revert()) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntil("已撤回自动授权", 5_000) { completed == 2 }
        read.assertIsSelected()
        assertEquals(READ_ONLY, app.pluginHost.deviceCapabilityPolicy(SMS).mode)
    }

    @Test fun `首笔仍在写入时追加又撤回自动模式也不能发布中间授权`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = MANUAL))
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        val grants = environment.pairingGrants
        val start = checkNotNull(grants.state.value)
        var completed = false
        val runtime = LocalSettingsRuntime(ReplyNotificationSettings(app), {}, {}, {}, refreshCapabilities = { completed = true })
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, runtime, SettingsPresentation.SCREEN, {}) }
        }
        val read = compose.onNodeWithTag("capability-mode:sms:READ_ONLY")
        fun choose(tag: String) {
            val select = compose.onNodeWithTag("capability-mode:sms:$tag").fetchSemanticsNode()
            compose.runOnIdle { assertTrue(checkNotNull(select.config[SemanticsActions.OnClick].action).invoke()) }
        }
        try {
            checkNotNull(grants.withCurrentGrantSnapshot(start) {
                read.performClick().assertIsSelected()
                // 保持画面停在只读，旧写入完成与新的两次操作在同一帧内交错。
                compose.mainClock.autoAdvance = false
                choose("AUTOMATIC")
            })
            val frame = compose.mainClock.currentTime
            compose.waitUntil("首笔只读已写入", 5_000) {
                val state = grants.state.value
                state != null && state.localError == null && state.revision > start.revision
            }
            compose.waitForIdle()
            choose("READ_ONLY")
            assertEquals("追加与撤回必须在同一帧", frame, compose.mainClock.currentTime)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntil("最后一次选择已处理", 5_000) { completed }
        read.assertIsSelected()
        assertEquals(READ_ONLY, app.pluginHost.deviceCapabilityPolicy(SMS).mode)
        assertEquals("只允许提交首笔只读", start.revision + 1, grants.state.value?.revision)
    }

    @Test fun `同帧关闭短信并调整模式后立即返回也不得重新开启能力`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        val visible = mutableStateOf(true)
        compose.setContent {
            if (visible.value) MaterialTheme {
                BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {})
            }
        }
        val grants = environment.pairingGrants
        compose.waitForIdle()
        checkNotNull(grants.withCurrentGrantSnapshot(checkNotNull(grants.state.value)) {
            // 同一帧内两处点击都来自旧布局，模式修改不得覆盖刚刚关闭的总开关。
            val toggle = compose.onNodeWithTag("capability-page-enabled:sms").fetchSemanticsNode()
            val mode = compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").fetchSemanticsNode()
            compose.runOnIdle {
                assertTrue(checkNotNull(toggle.config[SemanticsActions.OnClick].action).invoke())
                assertTrue(checkNotNull(mode.config[SemanticsActions.OnClick].action).invoke())
                visible.value = false
            }
            compose.onNodeWithTag("capability-page-enabled:sms").assertDoesNotExist()
        })
        compose.waitUntil("页面关闭后已记录模式", 5_000) { app.pluginHost.deviceCapabilityPolicy(SMS).mode == AUTOMATIC }
        assertTrue("变更模式不能取消关闭决定", !app.pluginHost.deviceCapabilityPolicy(SMS).enabled)
    }

    @Test fun `能力列表不把保存期间的保护状态当成各项全部关闭`() = checkListDuringSave(openDuringWrite = false)

    @Test fun `保存中首次返回列表也不闪现所有能力已关闭`() = checkListDuringSave(openDuringWrite = true)

    private fun checkListDuringSave(openDuringWrite: Boolean) {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        val environment = app.platformSettingsEnvironment()
        app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val visible = mutableStateOf(!openDuringWrite)
        compose.setContent {
            if (visible.value) MaterialTheme {
                DeviceCapabilitiesScreen(environment, SettingsPresentation.SCREEN, {}, {}, {})
            }
        }
        val notifications = compose.onNodeWithTag("capability-entry:notification")
        val sms = compose.onNodeWithTag("capability-entry:sms")
        if (!openDuringWrite) {
            notifications.assertTextContains("已开启")
            sms.assertTextContains("已开启")
        }
        // 用同步观察者暂停审计前的中间状态。底层继续拒绝操作，界面按提交结果更新。
        val grants = environment.pairingGrants
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            grants.state.first { it?.localError != null }
            started.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }
        val write = CoroutineScope(Dispatchers.IO).launch {
            app.pluginHost.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(enabled = false, mode = READ_ONLY))
        }
        try {
            compose.waitUntil("正在保存", 5_000) { started.count == 0L }
            assertTrue("内核在保存中仍会拒绝操作", !app.pluginHost.deviceCapabilityPolicy(SMS).enabled)
            if (openDuringWrite) {
                compose.runOnIdle { visible.value = true }
                notifications.assertExists()
                compose.onNode(hasText("已关闭")).assertDoesNotExist()
            } else {
                notifications.assertTextContains("已开启")
                sms.assertTextContains("已开启")
            }
        } finally {
            release.countDown()
            compose.waitUntil("本机保存完成", 5_000) { write.isCompleted && observer.isCompleted }
        }
        val closed = hasTestTag("capability-entry:sms") and hasText("已关闭")
        compose.waitUntil("总开关更新到列表", 5_000) { compose.onAllNodes(closed).fetchSemanticsNodes().size == 1 }
        notifications.assertTextContains("已开启")
    }

    @Test fun `切换后缺少发送权限时应如实报告未开启`() = withSmsHost { host, grants, check ->
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        shadowOf(app).denyPermissions(Manifest.permission.SEND_SMS)
        host.setDeviceCapabilityPolicy(SMS, CapabilityPolicy(mode = READ_ONLY))
        val environment = app.platformSettingsEnvironment().copy(pairingGrants = grants, devicePush = null)
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {}, host) }
        }
        compose.waitForCapabilityStatus("capability-effective-status:sms", "已开启")
        check.release.countDown()
        compose.onNodeWithTag("capability-mode:sms:AUTOMATIC").performClick()
        compose.waitForCapabilityStatus("capability-effective-status:sms", "未开启")
        compose.onNodeWithTag("grant-status:sms", true).assertTextEquals("已就绪")
        compose.onNodeWithTag("grant-action:sms-send").assertExists()
        checkNotNull(grants.withCurrentGrantSnapshot(checkNotNull(grants.state.value)) {
            compose.onNodeWithTag("capability-mode:sms:READ_ONLY").performClick().assertIsSelected()
            compose.onNodeWithTag("grant-action:sms-send").assertDoesNotExist()
            compose.onNodeWithTag("grant-status:sms", true).assertTextEquals("已就绪")
        })
        compose.waitForCapabilityStatus("capability-effective-status:sms", "已开启")
        compose.onNodeWithTag("grant-action:sms-send").assertDoesNotExist()
    }

    @Test fun `保存遇到外部关闭应放弃队列中后续的模式变更`() {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        val environment = app.platformSettingsEnvironment().copy(devicePush = null)
        val off = CapabilityPolicy(enabled = false, mode = READ_ONLY)
        app.pluginHost.setDeviceCapabilityPolicy(SMS, off.copy(enabled = true))
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {}) }
        }
        val grants = environment.pairingGrants
        val automatic = compose.onNodeWithTag("capability-mode:sms:AUTOMATIC")
        val manual = compose.onNodeWithTag("capability-mode:sms:MANUAL")
        compose.waitForIdle()
        checkNotNull(grants.withCurrentGrantSnapshot(checkNotNull(grants.state.value)) {
            automatic.performClick()
            manual.performClick()
            grants.updateCapabilityPolicy(SMS.policyKey, off)
        })
        waitForError()
        assertEquals(off, app.pluginHost.deviceCapabilityPolicy(SMS))
        compose.onNodeWithTag("capability-page-enabled:sms").assertIsOff()
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").assertIsSelected()
    }

    @Test fun `保存最终策略失败时恢复真实禁用状态`() = withSmsHost(RejectFinalWrite()) { host, grants, check ->
        check.release.countDown()
        val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
        val environment = app.platformSettingsEnvironment().copy(pairingGrants = grants, devicePush = null)
        compose.setContent {
            MaterialTheme { BuiltInCapabilitySettingsScreen(SMS, environment, null, SettingsPresentation.SCREEN, {}, host) }
        }
        compose.onNodeWithTag("capability-mode:sms:READ_ONLY").performClick()
        waitForError()
        assertFalse(host.deviceCapabilityPolicy(SMS).enabled)
        val unchecked = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off)
        val off = hasTestTag("capability-page-enabled:sms") and unchecked
        compose.waitUntil("显示本机写入失败后的实际状态", 5_000) { compose.onAllNodes(off).fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("capability-effective-status:sms").assertTextEquals("未开启")
    }

    private fun waitForError() {
        val error = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)
        val failed = hasTestTag("capability-page-enabled:sms") and error
        compose.waitUntil("保存失败需反馈", 5_000) { compose.onAllNodes(failed).fetchSemanticsNodes().size == 1 }
    }

    private class RejectFinalWrite(
        private val store: PairingGrantStore = InMemoryPairingGrantStore(),
    ) : PairingGrantStore by store {
        override fun save(binding: PairingGrantBinding, state: PairingGrantState) {
            if (state.localError == null) throw IOException("正式策略无法写入")
            store.save(binding, state)
        }
    }

    private fun withSmsHost(
        store: PairingGrantStore = InMemoryPairingGrantStore(),
        block: (ProductionPluginHost, PairingGrantStateHolder, SmsProvider) -> Unit,
    ) {
        assumeTrue(BuildConfig.ALLOW_RUNTIME_PLUGINS)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        val read = SmsProvider("kernel.sms.read")
        val send = SmsProvider("kernel.sms.send")
        val previous = listOf(read, send).mapNotNull { KernelPrimitiveRegistry.provider(it.primitiveId) }
        KernelPrimitiveRegistry.register(read)
        KernelPrimitiveRegistry.register(send)
        try {
            val app = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
            val audit = AndroidAuditStore()
            val grants = PairingGrantStateHolder(store, audit)
            val trust = DeveloperTrustMode()
            val reader = BuiltInPackageReader { plugin ->
                if (plugin == BundledPlugin.SMS) TestAlpPackages.compiledSmsPackage() else throw BundledPluginUnavailable(plugin)
            }
            val host = ProductionPluginHost(app, grants, trust, NativePluginLoader(trust), "sms-settings-test", reader)
            host.attach(PluginKernel(HostEnvelope(host.hostCapabilities), PhoneLimits(host.phoneCapabilities), host.runtimes,
                audit, trust, host.nativeLoader, host.selector, grants::currentKernelGrant,
                mediate = host::mediate, authorizeInvocation = host::authorizeKernelInvocation))
            block(host, grants, send)
        } finally {
            send.release.countDown()
            KernelPrimitiveRegistry.unregister(read)
            KernelPrimitiveRegistry.unregister(send)
            previous.forEach(KernelPrimitiveRegistry::register)
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    private class SmsProvider(override val primitiveId: String) : KernelPrimitiveProvider {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun availability(): String? {
            if (primitiveId.endsWith(".send")) {
                started.countDown()
                assertTrue("发送能力就绪校验未释放", release.await(15, TimeUnit.SECONDS))
            }
            return null
        }

        override suspend fun invoke(context: LocalGrantContext, input: ByteArray): ByteArray = error("设置页不能触发真实操作")
    }
}
