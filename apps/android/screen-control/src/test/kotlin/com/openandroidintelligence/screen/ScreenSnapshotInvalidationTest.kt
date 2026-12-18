package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenSnapshotInvalidationTest : ScreenSnapshotFixture() {
    @Test fun 快照失效前后仅在需要比对时枚举系统窗口() {
        installTargetWindow()
        val start = ScreenAccessibilityConnection.generation
        var enumerations = 0
        fun event() = ScreenAccessibilityConnection.onWindowEvent(AccessibilityEvent.TYPE_WINDOWS_CHANGED, null, 0) {
            enumerations++
            ScreenAccessibilityConnection.observeWindows(service)
        }

        event()
        assertEquals(start + 1, ScreenAccessibilityConnection.generation)
        assertEquals(0, enumerations)

        GenerationBackend().read()
        installTargetAndOverlayWindows()
        event()
        assertEquals(start + 1, ScreenAccessibilityConnection.generation)
        assertEquals(1, enumerations)

        installTargetWindow(active = false, focused = false)
        event()
        assertEquals(start + 2, ScreenAccessibilityConnection.generation)
        assertEquals(2, enumerations)
        event()
        assertEquals(start + 3, ScreenAccessibilityConnection.generation)
        assertEquals(2, enumerations)
    }

    @Test fun 业务内容事件直接使操控快照失效而无需逐窗读取() {
        installTargetWindow()
        for (type in listOf(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED)) {
            GenerationBackend().read()
            val generation = ScreenAccessibilityConnection.generation
            val controlGeneration = ScreenAccessibilityConnection.controlGeneration
            ScreenAccessibilityConnection.onWindowEvent(type, TARGET_PACKAGE, TARGET_WINDOW_ID) {
                fail("已确认的外部业务内容变更无需同步读取窗口根节点")
                null
            }
            assertEquals(generation + 1, ScreenAccessibilityConnection.generation)
            assertEquals(controlGeneration + 1, ScreenAccessibilityConnection.controlGeneration)
        }
    }

    @Test fun 已确认的状态栏文字事件不隐藏真实窗口或业务内容变化() {
        val app = ScreenWindowState(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, 1, true, true,
            ScreenBounds(0, 0, 100, 200), TARGET_PACKAGE)
        val bar = ScreenWindowState(11, AccessibilityWindowInfo.TYPE_SYSTEM, 2, false, false,
            ScreenBounds(0, 0, 100, 10), "com.android.systemui")
        val windows = buildObservedWindows(listOf(app, bar), service.packageName)
        ScreenAccessibilityConnection.noteSnapshotWindows(2, windows, setOf(bar.id))
        val generation = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration
        val layout = ScreenAccessibilityConnection.layoutEvents.value
        fun event(window: ScreenWindowState, observed: ObservedWindows = windows, knownText: Boolean = true) {
            ScreenAccessibilityConnection.onWindowEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
                window.packageName, window.id, isStatusTextEvent = { knownText }) { observed }
        }
        event(bar)
        assertEquals(generation + 1, ScreenAccessibilityConnection.generation)
        assertEquals(control, ScreenAccessibilityConnection.controlGeneration)
        assertEquals(layout, ScreenAccessibilityConnection.layoutEvents.value)
        event(bar, knownText = false)
        assertEquals(generation + 2, ScreenAccessibilityConnection.generation)
        ScreenAccessibilityConnection.noteSnapshotWindows(2, windows, setOf(bar.id))
        event(app)
        assertEquals(generation + 3, ScreenAccessibilityConnection.generation)
        ScreenAccessibilityConnection.noteSnapshotWindows(2, windows, setOf(bar.id))
        event(bar, buildObservedWindows(listOf(app.copy(focused = false), bar), service.packageName))
        assertEquals(generation + 4, ScreenAccessibilityConnection.generation)
        assertEquals(control + 3, ScreenAccessibilityConnection.controlGeneration)
        assertEquals(layout + 3, ScreenAccessibilityConnection.layoutEvents.value)
    }

    @Test fun 已知状态栏子树变化使原始帧过期但延后复核操控() {
        val app = ScreenWindowState(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, 1, true, true,
            ScreenBounds(0, 0, 100, 200), TARGET_PACKAGE)
        val bar = ScreenWindowState(11, AccessibilityWindowInfo.TYPE_SYSTEM, 2, false, false,
            ScreenBounds(0, 0, 100, 10), "com.android.systemui")
        val windows = buildObservedWindows(listOf(app, bar), service.packageName)
        ScreenAccessibilityConnection.noteSnapshotWindows(2, windows, setOf(bar.id))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration
        fun subtree(observed: ObservedWindows = windows) = ScreenAccessibilityConnection.onWindowEvent(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, bar.packageName, bar.id, isStatusSubtreeEvent = { true }) { observed }

        subtree()
        assertEquals(raw + 1, ScreenAccessibilityConnection.generation)
        assertEquals(control, ScreenAccessibilityConnection.controlGeneration)

        subtree(buildObservedWindows(listOf(app.copy(focused = false), bar), service.packageName))
        assertEquals(raw + 2, ScreenAccessibilityConnection.generation)
        assertEquals(control + 1, ScreenAccessibilityConnection.controlGeneration)

        ScreenAccessibilityConnection.noteSnapshotWindows(2, windows)
        subtree()
        assertEquals(raw + 3, ScreenAccessibilityConnection.generation)
        assertEquals(control + 2, ScreenAccessibilityConnection.controlGeneration)
    }

    @Test
    @Config(sdk = [33])
    fun 业务树缺少子节点时网速文字事件使旧操控引用失效() = runTest {
        val port = realScreenPort()
        val request = request("truncated-tree-network-speed")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = true)
        val baseline = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertEquals(ControlValue.Boolean(true), baseline.result.values.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration

        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = true))
        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(baseline), ScreenAction.Global("back")), {}, { false })
        }.exceptionOrNull()
        assertEquals(
            "原始代次增量=${ScreenAccessibilityConnection.generation - raw}，" +
                "操控代次增量=${ScreenAccessibilityConnection.controlGeneration - control}，" +
                "已派发动作=${shadowService.globalActionsPerformed.size}",
            "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code,
        )
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
        assertEquals(raw + 1, ScreenAccessibilityConnection.generation)
        assertEquals(control + 1, ScreenAccessibilityConnection.controlGeneration)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 状态栏口令文字事件不走被动刷新例外() = runTest {
        val port = realScreenPort()
        val request = request("status-bar-password-event")
        val actions = mutableListOf<Int>()
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = { actions += it })
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        val baseline = ScreenAccessibilityConnection.foregroundGeneration
        val source = AccessibilityNodeInfo.obtain().apply {
            packageName = SYSTEM_UI
            isPassword = true
            ReflectionHelpers.setField(this, "mWindowId", STATUS_BAR_WINDOW_ID)
        }
        dispatchStatusEvent(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED, source)
        assertEquals(baseline + 1, ScreenAccessibilityConnection.foregroundGeneration)
        val failure = runCatching {
            port.execute(request,
                ControlOperation.Screen(snapshotId(saved), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
        assertTrue(actions.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun 网速文字事件尚未送达时截断树变化也使旧操控引用失效() = runTest {
        val port = realScreenPort()
        val request = request("truncated-tree-delayed-network-speed-event")
        val dump = ControlOperation.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = true)
        val baseline = port.execute(request, dump, {}, { true })
        assertEquals(ControlValue.Boolean(true), baseline.result.values.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration

        // 第二次读取已经看到新文字，但对应的无障碍事件尚未送达。
        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val current = port.execute(request, dump, {}, { true })
        assertEquals(ControlValue.Boolean(true), current.result.values.getValue("truncated"))
        assertNotEquals(baseline.result.values.getValue("hash"), current.result.values.getValue("hash"))

        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(baseline), ScreenAction.Global("back")), {}, { false })
        }.exceptionOrNull()
        assertEquals("事件送达前已派发动作=${shadowService.globalActionsPerformed.size}",
            "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
        assertEquals(raw, ScreenAccessibilityConnection.generation)
        assertEquals(control, ScreenAccessibilityConnection.controlGeneration)
    }

    @Test
    @Config(sdk = [33])
    fun 完整树间隔中的网速文字事件使截断快照过期且保留完整快照() = runTest {
        val port = realScreenPort()
        val request = request("interleaved-tree-network-speed")
        val dump = ControlOperation.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = true)
        val partial = port.execute(request, dump, {}, { true })
        assertEquals(ControlValue.Boolean(true), partial.result.values.getValue("truncated"))
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
        val complete = port.execute(request, dump, {}, { true })
        assertEquals(ControlValue.Boolean(false), complete.result.values.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration
        val layout = ScreenAccessibilityConnection.layoutEvents.value

        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false))
        installTargetAndStatusBarWindows("9 KB/s", missingChild = false)
        val result = port.execute(request,
            ControlOperation.Screen(snapshotId(complete), ScreenAction.Global("home")), {}, { false })
        assertEquals(ControlValue.Boolean(true), result.result.values["performed"])

        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(partial), ScreenAction.Global("back")), {}, { false })
        }.exceptionOrNull()
        assertEquals(
            "原始代次增量=${ScreenAccessibilityConnection.generation - raw}，" +
                "系统动作=${shadowService.globalActionsPerformed}",
            "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code,
        )
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
        assertEquals(raw + 1, ScreenAccessibilityConnection.generation)
        assertEquals(control, ScreenAccessibilityConnection.controlGeneration)
        assertEquals(layout, ScreenAccessibilityConnection.layoutEvents.value)
    }

    @Test
    fun 截图期间网速文字来回变化仍使旧帧失效() = runTest {
        val application = RuntimeEnvironment.getApplication()
        val manager = object : WindowManager by application.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() = WindowMetrics(Rect(0, 0, 100, 200), WindowInsets.CONSUMED, 1f)
        }
        val context = object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
        var frame: SomFrame? = null
        val port = realScreenPort(context = context, frameSource = SomFrameSource { snapshot ->
            unownedFrameSource().capture(snapshot).also {
                frame = it
                dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false))
                dispatchNetworkSpeedText(installTargetAndStatusBarWindows("1 KB/s", missingChild = false))
            }
        })
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
        val raw = ScreenAccessibilityConnection.generation
        val failure = runCatching {
            port.execute(request("som-network-speed-round-trip"), ControlOperation.CaptureSom, {
                // 每次复核获得新的窗口对象，模拟系统枚举并避免复用影子中已回收的窗口。
                if (frame != null) installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
            }, { true })
        }.exceptionOrNull()

        assertEquals(
            "原始代次增量=${ScreenAccessibilityConnection.generation - raw}，已取帧=${frame != null}，异常=$failure",
            "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code,
        )
        assertTrue(checkNotNull(frame).bitmap.isRecycled)
    }
}
