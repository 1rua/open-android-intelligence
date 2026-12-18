package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenOverlayInvalidationTest : ScreenSnapshotFixture() {
    @Test
    fun 本机浮层的延迟状态事件和重复无包名事件不使同一个目标失效() {
        installTargetWindow()
        GenerationBackend().read()
        installTargetAndOverlayWindows()
        val shown = ScreenAccessibilityConnection.observeWindows(service)!!
        fun invalid(type: Int, id: Int, windows: ObservedWindows) =
            ScreenAccessibilityConnection.requiresInvalidation(type, null, id, windows)
        assertTrue(!invalid(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, OVERLAY_WINDOW_ID, shown))
        assertTrue(!invalid(AccessibilityEvent.TYPE_WINDOWS_CHANGED, OVERLAY_WINDOW_ID, shown))
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        installTargetWindow()
        val removed = ScreenAccessibilityConnection.observeWindows(service)!!
        assertTrue(!invalid(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, OVERLAY_WINDOW_ID, removed))
        assertTrue(invalid(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, FOREIGN_WINDOW_ID, removed))
        assertTrue(invalid(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, TARGET_WINDOW_ID, removed))
    }

    @Test
    @Config(sdk = [33])
    fun 本机浮层根节点消失和迟到内容事件均不使同一目标的主页动作失效() = runTest {
        val port = realScreenPort()
        installTargetAndOverlayWindows()
        val initial = port.execute(request("dump-before-overlay-removal"), ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(initial)
        val generation = ScreenAccessibilityConnection.generation

        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, OVERLAY_WINDOW_ID)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        // 列表里仍有已卸载浮层时的新一次采样也须建立目标窗口基线。
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        installTargetAndRootlessOverlay(OVERLAY_WINDOW_ID)
        val duringRemoval = port.execute(request("dump-during-overlay-removal"), ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(duringRemoval)
        installTargetWindow()
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, null, OVERLAY_WINDOW_ID)
        installTargetWindow()
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName, OVERLAY_WINDOW_ID)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        installTargetWindow()
        val result = port.execute(request("home-after-overlay-removal"),
            ControlOperation.Screen(snapshotId(duringRemoval), ScreenAction.Global("home")), {}, { false })
        assertEquals(ControlValue.Boolean(true), result.result.values["performed"])
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33])
    fun 事件包名为本机也不能让未知无根浮层通过快照复核() = runTest {
        val port = realScreenPort()
        val request = request("unknown-rootless-overlay")
        installTargetWindow()
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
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
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })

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
        port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)

        installTargetAndThirdPartyOverlayWindows(id = OVERLAY_WINDOW_ID)
        onReuse()
        installTargetWindow()
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })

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
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(baseline)
        val snapshotId = snapshotId(baseline)
        val generation = ScreenAccessibilityConnection.generation

        installTargetThirdPartyAndOwnOverlayWindows()
        dispatchWindowsChanged(OVERLAY_WINDOW_ID, service.packageName)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        // 本机审批浮层也不能变成业务节点；这里同时刷新系统返回的窗口所有权对象。
        installTargetThirdPartyAndOwnOverlayWindows()
        assertBusinessTreeOnly(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        installTargetAndThirdPartyOverlayWindows()
        ScreenAccessibilityConnection.overlayDetached(OVERLAY_WINDOW_ID)
        dispatchWindowsChanged(OVERLAY_WINDOW_ID, service.packageName)
        assertEquals(generation, ScreenAccessibilityConnection.generation)

        installTargetThirdPartyAndOwnOverlayWindows()
        val result = port.execute(request, ControlOperation.Screen(snapshotId, ScreenAction.Global("back")), {}, { false })
        assertTrue(result.result.values.getValue("performed").toString().contains("true"))
        assertEquals(ControlValue.Text("SCREEN_READ_PERMISSION_REQUIRED"), result.ui!!.values["observationError"])
        assertEquals(ControlValue.Null, result.ui!!.values["snapshotId"])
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
        port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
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
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertBusinessTreeOnly(baseline)
        val snapshotId = snapshotId(baseline)
        val generation = ScreenAccessibilityConnection.generation

        installChanged()
        dispatchWindowsChanged(THIRD_PARTY_OVERLAY_WINDOW_ID)
        assertTrue(ScreenAccessibilityConnection.generation > generation)

        // 第三方浮层只参与窗口元数据指纹，新快照仍不得返回它的窗口、文本或可点节点。
        installChanged()
        assertBusinessTreeOnly(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        installChanged()
        assertTapStale(port, request, snapshotId)
    }

    private fun assertBusinessTreeOnly(result: PhoneControlResult) {
        val windows = (result.result.values.getValue("windows") as ControlValue.Array).values
            .map { it as ControlValue.Object }
        assertEquals(listOf(ControlValue.Number(TARGET_WINDOW_ID.toString())),
            windows.map { it.values.getValue("id") })

        val nodes = (result.result.values.getValue("nodes") as ControlValue.Array).values
            .map { it as ControlValue.Object }
        assertTrue(nodes.all { it.values.getValue("windowId") == ControlValue.Number(TARGET_WINDOW_ID.toString()) })
        assertTrue(nodes.none { it.values["text"] == ControlValue.Text(THIRD_PARTY_OVERLAY_TEXT) })
    }

    private fun installTargetAndRootlessOverlay(id: Int, focused: Boolean = true) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = focused, packageName = TARGET_PACKAGE)
        val overlay = window(id, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = null)
        shadowService.setWindows(listOf(target, overlay))
    }
}
