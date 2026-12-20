package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Rect
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.phone.BuiltInDeviceCapability
import com.openandroidintelligence.mobile.phone.CapabilityAuthorizationMode
import com.openandroidintelligence.mobile.phone.CapabilityPolicy
import com.openandroidintelligence.mobile.phone.PhoneActions
import com.openandroidintelligence.mobile.phone.PhoneFailure
import com.openandroidintelligence.mobile.phone.PhoneResult
import com.openandroidintelligence.mobile.phone.PhoneSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34], shadows = [SnapshotWindowServiceShadow::class])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenOverlayInvalidationTest : ScreenSnapshotFixture() {
    @Test fun 已解锁但缺少用户到场广播时新请求仍能读取当前窗口() = withScreenPhone { read ->
        val keyguard = shadowOf(service.getSystemService(KeyguardManager::class.java))
        val old = read("ui.dump_tree")
        keyguard.setKeyguardLocked(true)
        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        shadowOf(Looper.getMainLooper()).idle()
        keyguard.setKeyguardLocked(false)
        assertTrue(service.getSystemService(PowerManager::class.java).isInteractive)
        assertEquals(false, JsonFields.bool(read("phone.status").data, "locked"))
        val current = read("ui.dump_tree")
        assertEquals(TARGET_PACKAGE, JsonFields.string(current.data, "foregroundPackage"))
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", (runCatching { old.requireContentAccess() }.exceptionOrNull() as? PhoneFailure)?.code)
    }

    @Test fun 熄屏广播到达前即使尚未显示锁屏也禁止读取和交付旧界面() = withScreenPhone { read ->
        val old = read("ui.dump_tree")
        val power = service.getSystemService(PowerManager::class.java)
        shadowOf(power).turnScreenOn(false)
        assertEquals(false, power.isInteractive)
        assertEquals(false, service.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val next = runCatching { read("ui.dump_tree") }
        assertEquals("SCREEN_DEVICE_LOCKED", (next.exceptionOrNull() as? PhoneFailure)?.code)
        assertEquals("SCREEN_DEVICE_LOCKED", (runCatching { old.requireContentAccess() }.exceptionOrNull() as? PhoneFailure)?.code)
    }

    private fun withScreenPhone(test: suspend (suspend (String) -> PhoneResult) -> Unit) = runTest {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return@runTest
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val settings = PhoneSettings(service)
        val group = BuiltInDeviceCapability.SCREEN
        settings.setDeviceCapabilityPolicy(group, CapabilityPolicy(true, CapabilityAuthorizationMode.READ_ONLY), settings.policy(group))
        val component = ComponentName(service, ScreenAccessibilityService::class.java)
        Settings.Secure.putString(service.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, component.flattenToString())
        val phone = PhoneActions(service)
        suspend fun read(op: String) = phone.execute(op, Json.parse("{}") as JsonValue.JObject, "desktop",
            {}, { error("读屏不应派发动作") }, { error("读屏无需写操作确认") })
        val manager = RecordingWindow(service.getSystemService(WindowManager::class.java))
        PhoneControlOverlay(service, manager).use { ui ->
            PhoneLocalControlUiRegistry.current = ui
            NativePhoneScreenRegistry.current = realScreenPort(gestureContext())
            try {
                installTargetWindow()
                test(::read)
            } finally {
                NativePhoneScreenRegistry.current = null
            }
        }
    }

    @Test fun 本机浮层的延迟事件不影响同一前台的导航() = runTest {
        val port = realScreenPort()
        installTargetWindow()
        val snapshot = port.execute(request("initial"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        installTargetAndOverlayWindows()
        dispatchWindowsChanged(OVERLAY_WINDOW_ID)
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        installTargetWindow()
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, null, OVERLAY_WINDOW_ID)
        dispatchWindowsChanged(OVERLAY_WINDOW_ID)
        val action = ScreenCommand.Screen(snapshotId(snapshot), ScreenAction.Global("home"))
        assertEquals(true, port.execute(request("home"), action, {}, { false }).result["performed"])
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33])
    fun 未再出现的本机浮层迟到内容事件不使同一目标的主页动作失效() = runTest {
        val port = realScreenPort()
        installTargetAndOverlayWindows()
        val initial = port.execute(request("dump-before-overlay-removal"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(initial)
        val generation = ScreenAccessibilityConnection.generation

        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, OVERLAY_WINDOW_ID)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        // 已卸载的窗口不在当前列表里，只吸收该窗口迟到的内容事件。
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        installTargetWindow()
        val duringRemoval = port.execute(request("dump-during-overlay-removal"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(duringRemoval)
        installTargetWindow()
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, null, OVERLAY_WINDOW_ID)
        installTargetWindow()
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, OVERLAY_WINDOW_ID)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        installTargetWindow()
        val result = port.execute(request("home-after-overlay-removal"),
            ScreenCommand.Screen(snapshotId(duringRemoval), ScreenAction.Global("home")), {}, { false })
        assertEquals(true, result.result["performed"])
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33])
    fun 卸载前后的同号无根浮层均不能沿用历史归属() = runTest {
        val port = realScreenPort()
        for (detached in listOf(false, true)) {
            installTargetAndOverlayWindows()
            val before = port.execute(request("read"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            if (detached) ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
            installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
            assertTapStale(port, request("stale"), snapshotId(before))
            assertTrue(shadowService.globalActionsPerformed.isEmpty())
        }
    }

    @Test
    @Config(sdk = [33])
    fun 事件包名为本机也不能让未知无根浮层通过快照复核() = runTest {
        val port = realScreenPort()
        val request = request("unknown-rootless-overlay")
        installTargetWindow()
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)

        installTargetAndRootlessOverlay(THIRD_PARTY_OVERLAY_WINDOW_ID)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, THIRD_PARTY_OVERLAY_WINDOW_ID)
        installTargetAndRootlessOverlay(THIRD_PARTY_OVERLAY_WINDOW_ID)
        assertTapStale(port, request, snapshotId(baseline))
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun 本机浮层根节点缺失期间的目标焦点变化仍使快照失效() = runTest {
        val port = realScreenPort()
        val request = request("focus-changes-with-rootless-overlay")
        installTargetAndOverlayWindows()
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })

        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID, focused = false)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, OVERLAY_WINDOW_ID)
        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID, focused = false)
        assertTapStale(port, request, snapshotId(baseline))
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun 同号第三方浮层出现后不能沿用本机卸载记录() = runTest {
        assertOverlayReuseInvalidatesTap { dispatchWindowsChanged(OVERLAY_WINDOW_ID) }
    }

    @Test
    @Config(sdk = [33])
    fun 其他业务内容事件也复核待确认的本机卸载记录() = runTest {
        assertOverlayReuseInvalidatesTap {
            dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, TARGET_PACKAGE, TARGET_WINDOW_ID)
        }
    }

    private suspend fun assertOverlayReuseInvalidatesTap(onReuse: () -> Unit) {
        val port = realScreenPort()
        val request = request("third-party-reuses-held-window-id")
        installTargetAndOverlayWindows()
        port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)

        installTargetAndThirdPartyOverlayWindows(id = OVERLAY_WINDOW_ID)
        onReuse()
        installTargetWindow()
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })

        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, null, OVERLAY_WINDOW_ID)
        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
        assertTapStale(port, request, snapshotId(baseline))
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    fun 持续第三方无障碍浮层时本机审批浮层显隐不改变代次且不扩大读取权限() = runTest {
        installTargetAndThirdPartyOverlayWindows()
        val port = realScreenPort()
        val request = request("sustained-third-party-overlay-tap")
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(baseline)
        val generation = ScreenAccessibilityConnection.generation

        installTargetThirdPartyAndOwnOverlayWindows()
        dispatchWindowsChanged(OVERLAY_WINDOW_ID, service.packageName)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        // 本机审批浮层也不能变成业务节点；这里同时刷新系统返回的窗口所有权对象。
        installTargetThirdPartyAndOwnOverlayWindows()
        val latest = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(latest)
        assertTrue(snapshotId(latest) != snapshotId(baseline))
        installTargetAndThirdPartyOverlayWindows()
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        dispatchWindowsChanged(OVERLAY_WINDOW_ID, service.packageName)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        installTargetThirdPartyAndOwnOverlayWindows()
        val result = port.execute(request, ScreenCommand.Screen(snapshotId(latest), ScreenAction.Global("back")), {}, { false })
        assertTrue(result.result.getValue("performed").toString().contains("true"))
        assertEquals("SCREEN_READ_PERMISSION_REQUIRED", result.ui!!["observationError"])
        assertEquals(null, result.ui!!["snapshotId"])
    }

    @Test
    fun 第三方无障碍浮层新增不进入业务树但使旧快照失效() = runTest {
        assertThirdPartyOverlayChangeInvalidates(
            requestId = "third-party-overlay-added-tap",
            installInitial = { installTargetWindow() },
            installChanged = { installTargetAndThirdPartyOverlayWindows() },
        )
    }

    @Test
    fun 第三方无障碍浮层移除不进入业务树但使旧快照失效() = runTest {
        assertThirdPartyOverlayChangeInvalidates(
            requestId = "third-party-overlay-removed-tap",
            installInitial = { installTargetAndThirdPartyOverlayWindows() },
            installChanged = { installTargetWindow() },
        )
    }

    @Test
    fun 第三方无障碍浮层移动不进入业务树但使旧快照失效() = runTest {
        assertThirdPartyOverlayChangeInvalidates(
            requestId = "third-party-overlay-moved-tap",
            installInitial = { installTargetAndThirdPartyOverlayWindows(bounds = Rect(10, 10, 60, 60)) },
            installChanged = { installTargetAndThirdPartyOverlayWindows(bounds = Rect(40, 40, 90, 90)) },
        )
    }

    @Test
    fun 捕获业务窗口与窗口指纹不一致时清空基线并保守失效() = runTest {
        installTargetWindow()
        val mismatched = ObservedWindows(
            targets = listOf(ScreenWindowState(
                TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, 1, true, true,
                ScreenBounds(0, 0, 90, 200), TARGET_PACKAGE,
            )),
            auxiliary = emptySet(),
            ownOverlayIds = emptySet(),
        )
        val backend = GenerationBackend(observedWindows = mismatched)
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("mismatched-window-fingerprint")
        port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val generation = ScreenAccessibilityConnection.generation

        installTargetAndOverlayWindows()
        dispatchWindowsChanged(OVERLAY_WINDOW_ID, service.packageName)
        assertTrue(ScreenAccessibilityConnection.generation > generation)
    }

    private fun installTargetAndThirdPartyOverlayWindows(
        bounds: Rect = Rect(10, 10, 60, 60),
        id: Int = THIRD_PARTY_OVERLAY_WINDOW_ID,
    ) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val thirdPartyOverlay = window(id,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, active = false, focused = false,
            packageName = THIRD_PARTY_OVERLAY_PACKAGE, bounds = bounds,
            text = THIRD_PARTY_OVERLAY_TEXT, clickable = true)
        shadowService.setWindows(listOf(target, thirdPartyOverlay))
    }

    private fun installTargetThirdPartyAndOwnOverlayWindows() {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val ownOverlay = window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = service.packageName, bounds = Rect(0, 120, 100, 200))
        val thirdPartyOverlay = window(THIRD_PARTY_OVERLAY_WINDOW_ID,
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, active = false, focused = false,
            packageName = THIRD_PARTY_OVERLAY_PACKAGE, bounds = Rect(10, 10, 60, 60),
            text = THIRD_PARTY_OVERLAY_TEXT, clickable = true)
        shadowService.setWindows(listOf(target, ownOverlay, thirdPartyOverlay))
    }

    private suspend fun assertThirdPartyOverlayChangeInvalidates(
        requestId: String,
        installInitial: () -> Unit,
        installChanged: () -> Unit,
    ) {
        installInitial()
        val port = realScreenPort()
        val request = request(requestId)
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(baseline)
        val snapshotId = snapshotId(baseline)
        val generation = ScreenAccessibilityConnection.generation

        installChanged()
        dispatchWindowsChanged(THIRD_PARTY_OVERLAY_WINDOW_ID)
        assertTrue(ScreenAccessibilityConnection.generation > generation)

        // 第三方浮层只参与窗口元数据指纹，新快照仍不得返回它的窗口、文本或可点节点。
        installChanged()
        assertBusinessTreeOnly(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))
        installChanged()
        assertTapStale(port, request, snapshotId)
    }

    private fun assertBusinessTreeOnly(result: ScreenResponse) {
        val windows = result.result.getValue("windows") as List<*>
        assertEquals(listOf(TARGET_WINDOW_ID), windows.map { (it as Map<*, *>)["id"] })
        val nodes = (result.result.getValue("nodes") as List<*>).map { it as Map<*, *> }
        assertTrue(nodes.all { it["windowId"] == TARGET_WINDOW_ID })
        assertTrue(nodes.none { it["text"] == THIRD_PARTY_OVERLAY_TEXT })
    }

    private fun installTargetAndRootlessOverlay(id: Int, focused: Boolean = true) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = focused, packageName = TARGET_PACKAGE)
        val overlay = window(id, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = null)
        shadowService.setWindows(listOf(target, overlay))
    }
}
