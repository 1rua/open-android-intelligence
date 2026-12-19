package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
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
        val baseline = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        assertEquals(true, baseline.result.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration

        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = true))
        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(baseline), ScreenAction.Global("back")), {}, { false })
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
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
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
                ScreenCommand.Screen(snapshotId(saved), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
        assertTrue(actions.isEmpty())
    }

    @Test
    @Config(sdk = [33])
    fun 网速文字事件尚未送达时截断树变化也使旧操控引用失效() = runTest {
        val port = realScreenPort()
        val request = request("truncated-tree-delayed-network-speed-event")
        val dump = ScreenCommand.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = true)
        val baseline = port.execute(request, dump, {}, { true })
        assertEquals(true, baseline.result.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration

        // 第二次读取已经看到新文字，但对应的无障碍事件尚未送达。
        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val current = port.execute(request, dump, {}, { true })
        assertEquals(true, current.result.getValue("truncated"))
        assertNotEquals(baseline.result.getValue("hash"), current.result.getValue("hash"))

        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(baseline), ScreenAction.Global("back")), {}, { false })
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
        val dump = ScreenCommand.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = true)
        val partial = port.execute(request, dump, {}, { true })
        assertEquals(true, partial.result.getValue("truncated"))
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
        val complete = port.execute(request, dump, {}, { true })
        assertEquals(false, complete.result.getValue("truncated"))
        val raw = ScreenAccessibilityConnection.generation
        val control = ScreenAccessibilityConnection.controlGeneration
        val layout = ScreenAccessibilityConnection.layoutEvents.value

        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false))
        installTargetAndStatusBarWindows("9 KB/s", missingChild = false)
        val result = port.execute(request,
            ScreenCommand.Screen(snapshotId(complete), ScreenAction.Global("home")), {}, { false })
        assertEquals(true, result.result["performed"])

        installTargetAndStatusBarWindows("9 KB/s", missingChild = true)
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(partial), ScreenAction.Global("back")), {}, { false })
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
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 整屏取帧时已完全遮蔽的状态栏文字说明及被动图标更新可通过复核() = runTest {
        withLocalProtection()
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
        val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
            val label = installTargetAndStatusBarWindows("9 KB/s", missingChild = false)
            val updated = service.windows
            val bar = updated.single { it.id == STATUS_BAR_WINDOW_ID }
            val root = checkNotNull(bar.root)
            Shadow.extract<ShadowAccessibilityNodeInfo>(root).addChild(AccessibilityNodeInfo.obtain().apply {
                packageName = SYSTEM_UI
                isVisibleToUser = true
                contentDescription = "系统状态"
                setBoundsInScreen(Rect(5, 1, 10, 9))
            })
            Shadow.extract<ShadowAccessibilityWindowInfo>(bar).setRoot(root)
            shadowService.setWindows(updated)
            dispatchStatusEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, label,
                AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or AccessibilityEvent.CONTENT_CHANGE_TYPE_CONTENT_DESCRIPTION)
            displayFrame(snapshot)
        })
        val result = port.execute(request("masked-speed-refresh"), ScreenCommand.CaptureSom(false), {}, { true })
        assertTrue((result.result["nodes"] as List<*>).isEmpty())
        val image = checkNotNull(result.image)
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
        try {
            assertEquals(Color.BLACK, bitmap.getPixel(50, 5))
            assertEquals(Color.BLACK, bitmap.getPixel(50, 195))
            assertEquals(Color.GREEN, bitmap.getPixel(50, 15))
        } finally { bitmap.recycle() }
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 只要前台发生变化即使同时更新已遮蔽的状态栏也拒绝交付() = runTest {
        withLocalProtection()
        for (change in listOf("event", "active", "button", "password")) {
            installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
            lateinit var frame: SomFrame
            val port = realScreenPort(gestureContext(), SomFrameSource { snapshot ->
                dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, statusControl = change == "button"))
                when (change) {
                    "event" -> dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, TARGET_PACKAGE, TARGET_WINDOW_ID)
                    "active" -> installTargetWindow(packageName = "org.example.other")
                    "password" -> {
                        val privateInput = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true,
                            TARGET_PACKAGE) { isPassword = true }
                        shadowService.setWindows(listOf(privateInput) + service.windows.filterNot { it.id == TARGET_WINDOW_ID })
                    }
                }
                displayFrame(snapshot).also { frame = it }
            })
            val failure = runCatching {
                port.execute(request("masked-change-$change"), ScreenCommand.CaptureSom(false), {}, { true })
            }.exceptionOrNull()
            assertEquals(change, "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
            assertTrue(frame.bitmap.isRecycled)
        }
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 系统侧边栏外框比两个子节点窄二十五像素时遮蔽全部越界区域() = runTest {
        val display = ScreenDisplay(1080, 2316, 0)
        withLocalProtection(display)
        val edge = window(53, AccessibilityWindowInfo.TYPE_SYSTEM, false, false, "org.example.edge",
            Rect(1038, 439, 1080, 719)) {
            // 纯容器根不导出，两个子节点向左超出系统报告的可触区域，第三个槽无法读取。
            val labels = List(2) { index ->
                AccessibilityNodeInfo.obtain().apply {
                    isVisibleToUser = true
                    text = "系统条$index"
                    setBoundsInScreen(Rect(1013, 439, 1080, 719))
                }
            }
            ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children", labels + listOf(null))
        }
        Shadow.extract<ShadowAccessibilityWindowInfo>(edge).setLayer(2)
        val active = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true,
            TARGET_PACKAGE, Rect(0, 0, 1080, 2316), text = "页面")
        shadowService.setWindows(listOf(edge, active))
        val port = realScreenPort(screenContext(display), SomFrameSource(::displayFrame))
        val result = port.execute(request("edge-pixels"), ScreenCommand.CaptureSom(false), {}, { true })
        assertEquals(1, (result.result["nodes"] as List<*>).size)
        val image = checkNotNull(result.image)
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size)
        try {
            assertEquals(Color.GREEN, bitmap.getPixel(1012, 500))
            assertEquals(Color.BLACK, bitmap.getPixel(1013, 500))
            assertEquals(Color.BLACK, bitmap.getPixel(1079, 718))
            assertEquals(Color.GREEN, bitmap.getPixel(1013, 719))
        } finally { bitmap.recycle() }
    }

    private fun screenContext(display: ScreenDisplay): Context {
        val application = RuntimeEnvironment.getApplication()
        val manager = object : WindowManager by application.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() =
                WindowMetrics(Rect(0, 0, display.widthPixels, display.heightPixels), WindowInsets.CONSUMED)
        }
        return object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
    }

    private fun withLocalProtection(display: ScreenDisplay = ScreenDisplay(100, 200, 0)) {
        PhoneLocalControlUiRegistry.current = object : PhoneLocalControlUi {
            override val protectedBounds = ScreenBounds(40, 190, 60, 200)
            override fun captureProtection() = LocalUiCaptureProtection(1, display, 0, listOf(protectedBounds), true)
            override suspend fun confirm(requestId: String, capability: String, localParameters: String?) = error("本用例只读")
            override suspend fun executing(requestId: String) = error("本用例只验证端口")
            override suspend fun finish(requestId: String) = error("本用例只验证端口")
            override fun emergencyStop() = error("本用例不触发急停")
        }
    }

    private fun displayFrame(snapshot: ScreenSnapshot): SomFrame {
        val (width, height) = snapshot.display
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
        return SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display, ScreenBounds(0, 0, width, height), false)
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
            port.execute(request("som-network-speed-round-trip"), ScreenCommand.CaptureSom(), {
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
