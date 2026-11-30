package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityRecord
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ScreenSnapshotInvalidationTest {
    private lateinit var service: ScreenAccessibilityService
    private lateinit var shadowService: ShadowAccessibilityService
    private val navigationActions = listOf(
        "back" to AccessibilityService.GLOBAL_ACTION_BACK,
        "home" to AccessibilityService.GLOBAL_ACTION_HOME,
        "recents" to AccessibilityService.GLOBAL_ACTION_RECENTS,
        "notifications" to AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
        "quickSettings" to AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
    )

    @Before
    fun prepare() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        PhoneLocalControlUiRegistry.current = null
        service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        shadowService = Shadow.extract(service)
        ScreenAccessibilityConnection.connect(service)
    }

    @After
    fun restore() {
        ScreenAccessibilityConnection.disconnect(service)
        ScreenHostRegistry.controlLeases.revokeAll()
        PhoneLocalControlUiRegistry.current = null
        Dispatchers.resetMain()
    }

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
    fun 前台树完整时状态栏更新不取消已选语义滚动() = runTest {
        val port = realScreenPort()
        val request = request("foreground-app-status-refresh")
        val actions = mutableListOf<Int>()
        val dispatch: (Int) -> Unit = { actions += it }
        val dump = ControlOperation.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, dump, {}, { true })
        assertEquals(ControlValue.Boolean(true), saved.result.values.getValue("truncated"))
        val generation = ScreenAccessibilityConnection.generation
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch))
        val snapshot = snapshotId(saved)
        val statusClick = runCatching {
            port.execute(request, ControlOperation.Screen(snapshot, ScreenAction.Click(x = 20, y = 5)), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (statusClick as? ControlRequestException)?.code)
        val result = port.execute(request,
            ControlOperation.Screen(snapshot, ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        assertEquals(ControlValue.Boolean(true), result.result.values["performed"])
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), actions)
        assertEquals(generation + 1, ScreenAccessibilityConnection.generation)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 已核实窗口只刷新状态栏时系统导航仍能派发() = runTest {
        val port = realScreenPort()
        val request = request("navigation-status-refresh")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true)
        val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        assertEquals(ControlValue.Boolean(true), snapshot.result.values["truncated"])
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true))
        for ((action, _) in navigationActions) {
            val result = port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global(action)), {}, { false })
            assertEquals(ControlValue.Boolean(true), result.result.values["performed"])
        }
        assertEquals(navigationActions.map { it.second }, shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 可见输入法或第三方浮层时返回仍须校验完整快照() = runTest {
        val port = realScreenPort()
        for (type in listOf(AccessibilityWindowInfo.TYPE_INPUT_METHOD, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) {
            val request = request("navigation-interceptor-$type")
            fun install(speed: String): AccessibilityNodeInfo {
                val label = installTargetAndStatusBarWindows(speed, missingChild = false, missingAuxiliaryChild = true)
                val interceptor = window(58, type, active = false, focused = false,
                    packageName = THIRD_PARTY_OVERLAY_PACKAGE, bounds = Rect(10, 80, 100, 200))
                shadowService.setWindows(service.windows + interceptor)
                return label
            }
            install("1 KB/s")
            val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
            dispatchNetworkSpeedText(install("9 KB/s"))
            val failure = runCatching {
                port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global("back")), {}, { false })
            }.exceptionOrNull()
            assertEquals("窗口类型 $type 的真实结果 $failure", "SNAPSHOT_STALE", (failure as? ControlRequestException)?.code)
        }
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 未获焦的输入法允许已核实的桌面操作而外部浮层不允许() = runTest {
        val port = realScreenPort()
        for (type in listOf(AccessibilityWindowInfo.TYPE_INPUT_METHOD, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) {
            val request = request("home-interceptor-$type")
            fun install(speed: String): AccessibilityNodeInfo {
                val label = installTargetAndStatusBarWindows(speed, missingChild = false, missingAuxiliaryChild = true)
                val interceptor = window(58, type, active = false, focused = false,
                    packageName = THIRD_PARTY_OVERLAY_PACKAGE, bounds = Rect(10, 80, 100, 200))
                shadowService.setWindows(service.windows + interceptor)
                return label
            }
            install("1 KB/s")
            val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
            dispatchNetworkSpeedText(install("9 KB/s"))
            val result = runCatching {
                port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global("home")), {}, { false })
            }
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                assertEquals(ControlValue.Boolean(true), result.getOrThrow().result.values["performed"])
            } else {
                assertEquals("SNAPSHOT_STALE", (result.exceptionOrNull() as? ControlRequestException)?.code)
            }
        }
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 现有本机浮层在最终复核时获得焦点会阻止所有全局导航() = runTest {
        val port = realScreenPort()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        for ((action, _) in navigationActions) {
            val request = request("navigation-overlay-focus-$action")
            fun install(speed: String, focused: Boolean = false): AccessibilityNodeInfo {
                val label = installTargetAndStatusBarWindows(speed, missingChild = false, missingAuxiliaryChild = true)
                val overlay = window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                    active = false, focused = focused, packageName = service.packageName, bounds = Rect(10, 80, 70, 150))
                shadowService.setWindows(service.windows + overlay)
                return label
            }
            install("1 KB/s")
            val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
            dispatchNetworkSpeedText(install("9 KB/s"))
            val clearsBefore = shadow.cacheClears
            var focused = false
            val failure = runCatching {
                port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global(action)), revalidate = {
                    if (shadow.cacheClears == clearsBefore + 1 && !focused) {
                        install("9 KB/s", focused = true)
                        focused = true
                    }
                }, mayRead = { false })
            }.exceptionOrNull()
            assertTrue("$action 必须到达复核后的焦点变化", focused)
            assertEquals(clearsBefore + 2, shadow.cacheClears)
            assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        }
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 最后读取系统窗口时撤权应阻止已确认的系统导航() = runTest {
        val port = realScreenPort()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val request = request("navigation-revoked-during-final-window-read")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true)
        val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true))
        var revoked = false
        shadow.onCacheClear = { if (it == 2) revoked = true }
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global("quickSettings")), revalidate = {
                if (revoked) throw ControlRequestException("LOCAL_AUTHORIZATION_CHANGED")
            }, mayRead = { false })
        }.exceptionOrNull()
        assertTrue(revoked)
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", (failure as? ScreenEffectNotStartedException)?.code)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 新前台焦点在最终批准后出现时拒绝全局导航() = runTest {
        val port = realScreenPort()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val request = request("navigation-late-focused-window")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true)
        val snapshot = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true))
        var switched = false
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(snapshot), ScreenAction.Global("back")), revalidate = {
                if (shadow.cacheClears == 1 && !switched) {
                    val dialog = window(58, AccessibilityWindowInfo.TYPE_SYSTEM, active = true, focused = true,
                        packageName = SYSTEM_UI, bounds = Rect(10, 40, 80, 160))
                    shadowService.setWindows(service.windows + dialog)
                    switched = true
                }
            }, mayRead = { false })
        }.exceptionOrNull()
        assertTrue(switched)
        assertEquals(2, shadow.cacheClears)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 持久记录后前台子树变得不完整时拒绝已选语义滚动() = runTest {
        val port = realScreenPort()
        val request = request("foreground-tree-lost-after-ledger")
        val actions = mutableListOf<Int>()
        val dispatch: (Int) -> Unit = { actions += it }
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = {
            recorded = true
            installTargetAndStatusBarWindows("9 KB/s", missingChild = true, missingAuxiliaryChild = true, scroll = dispatch)
        })
        val failure = runCatching {
            port.execute(actionRequest,
                ControlOperation.Screen(snapshotId(saved), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        }.exceptionOrNull()
        assertTrue("预期已写派发记录，实际结果 $failure", recorded)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(actions.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 手势路径新增系统窗口时在派发前拒绝() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val request = request("system-window-on-swipe-path-after-ledger")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = {
            recorded = true
            val newWindow = window(58, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                active = false, focused = false, packageName = "org.example.foreign", bounds = Rect(10, 40, 40, 160))
            shadowService.setWindows(service.windows + newWindow)
        })
        val failure = runCatching {
            port.execute(actionRequest,
                ControlOperation.Screen(snapshotId(saved), ScreenAction.Swipe(20, 50, 20, 140)), {}, { false })
        }.exceptionOrNull()
        assertTrue("预期已写派发记录，实际结果 $failure", recorded)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 原修订相等时滑动也须在最后授权复核后检查新窗口() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val request = request("window-after-last-authorization-check")
        val dump = ControlOperation.DumpTree(ScreenReadQuery())
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false)
        val saved = port.execute(request, dump, {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false))
        val current = port.execute(request, dump, {}, { true })
        assertEquals(saved.result.values["revision"], current.result.values["revision"])
        var covered = false
        val failure = runCatching {
            port.execute(request, ControlOperation.Screen(snapshotId(saved), ScreenAction.Swipe(20, 50, 20, 140)), revalidate = {
                if (shadow.cacheClears == 1 && !covered) {
                    val newWindow = window(58, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                        active = false, focused = false, packageName = "org.example.foreign", bounds = Rect(10, 40, 40, 160))
                    shadowService.setWindows(service.windows + newWindow)
                    covered = true
                }
            }, mayRead = { false })
        }.exceptionOrNull()
        assertTrue(covered)
        assertEquals(2, shadow.cacheClears)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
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
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 拖动按住变为选中且并行读树缺失窗口根后仍可继续同一手势() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val request = request("network-speed-between-drag-strokes")
        val scroll: (Int) -> Unit = {}
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = scroll)
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        val outcome = async {
            port.execute(request, ControlOperation.Screen(snapshotId(saved), ScreenAction.Drag(20, 50, 20, 140)), {}, { false })
        }
        runCurrent()
        val hold = shadowService.gesturesDispatched.single()
        assertTrue(hold.description().getStroke(0).willContinue())
        val secondary = request("concurrent-partial-tree")
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = scroll,
            selected = true, missingAuxiliaryRoot = true)
        port.execute(secondary, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        val foreground = ScreenAccessibilityConnection.foregroundGeneration
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true,
            scroll = scroll, selected = true))
        assertEquals(foreground, ScreenAccessibilityConnection.foregroundGeneration)
        hold.callback().onCompleted(hold.description())
        runCurrent()
        val movement = shadowService.gesturesDispatched[1]
        assertFalse(movement.description().getStroke(0).willContinue())
        movement.callback().onCompleted(movement.description())
        assertEquals(ControlValue.Boolean(true), outcome.await().result.values["performed"])
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 首段缓存刷新异常返回未开始且零派发() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val request = request("clear-cache-failure-before-first-stroke")
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false, missingAuxiliaryChild = true))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = { recorded = true; shadow.failClear = true })
        val failure = runCatching {
            port.execute(actionRequest, ControlOperation.Screen(snapshotId(saved), ScreenAction.Swipe(20, 50, 20, 140)), {}, { false })
        }.exceptionOrNull()
        assertTrue(recorded)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 状态栏触摸目标变化时旧的前台操作引用也失效() = runTest {
        val port = realScreenPort()
        val request = request("interactive-status-target-is-not-passive")
        val actions = mutableListOf<Int>()
        val dispatch: (Int) -> Unit = { actions += it }
        installTargetAndStatusBarWindows("1 KB/s", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchNetworkSpeedText(installTargetAndStatusBarWindows("9 KB/s", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch, statusControl = true))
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

    @Test fun 观察浮层卸载时仍由系统提供显示尺寸() {
        val manager = service.getSystemService(android.view.WindowManager::class.java)
        val observed = LocalOverlayWindowObserver(manager) {}
        assertEquals(manager.maximumWindowMetrics.bounds, observed.maximumWindowMetrics.bounds)
        assertEquals(manager.currentWindowMetrics.bounds, observed.currentWindowMetrics.bounds)
    }

    @Test
    fun overlayRemovalWindowEventDoesNotTurnFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("overlay-removal-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetAndOverlayWindows()
        dispatchWindowsChanged()
        installTargetWindow()
        dispatchWindowsChanged()
        installTargetWindow()

        try {
            val result = port.execute(request, ControlOperation.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
            assertEquals("back", backend.effects.single())
            assertTrue(result.result.values.getValue("performed").toString().contains("true"))
        } catch (failure: ControlRequestException) {
            fail("浮层移除事件不应让真实目标快照陈旧，实际返回 ${failure.code}")
        }
    }

    @Test fun 派发前目标失效时保持未执行回执() = runTest {
        var staleBeforeDispatch = true
        val backend = GenerationBackend(beforeNative = {
            if (staleBeforeDispatch) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        })
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        installTargetWindow()
        val initial = request("native-fence-observe")
        val id = snapshotId(port.execute(initial, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        var dispatches = 0
        val action = ControlOperation.Screen(id, ScreenAction.Global("back"))
        val nativeCall = request("native-fence-action").copy(beforeDispatch = {
            assertTrue(backend.effects.isEmpty())
            dispatches++
        })

        val rejected = runCatching { port.execute(nativeCall, action, {}, { true }) }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (rejected as? ControlRequestException)?.code)
        assertTrue(backend.effects.isEmpty())
        assertEquals(0, dispatches)

        staleBeforeDispatch = false
        port.execute(nativeCall, action, {}, { true })
        assertEquals(listOf("back"), backend.effects)
        assertEquals(1, dispatches)
    }

    @Test fun 系统确认后外层尚未接收结果时已记录进程内事实() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val backend = AndroidScreenBackend(AndroidAccessibilityRuntime(app))
        var returnedByAndroid = false
        val port = NativePhoneScreen(app, object : ScreenBackend by backend {
            override suspend fun execute(expectedRevision: String, action: ScreenAction,
                observeAfterAction: Boolean, beforeDispatch: () -> Unit): ScreenActionResult {
                returnedByAndroid = backend.execute(expectedRevision, action, observeAfterAction, beforeDispatch).performed
                awaitCancellation()
            }
        }, unownedFrameSource())
        installTargetWindow()
        val snapshot = snapshotId(port.execute(request("dump-before-main-confirmation"),
            ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        installTargetWindow()
        var persisted = false
        val actionContext = request("confirm-before-returning").copy(confirmScreenEffect = { persisted = true })
        val action = async {
            port.execute(actionContext, ControlOperation.Screen(snapshot, ScreenAction.Global("home")), {}, { false })
        }
        runCurrent()
        try {
            assertTrue(returnedByAndroid)
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
            assertFalse(persisted)
            assertTrue(actionContext.screenEffectConfirmation.isConfirmed)
        } finally { action.cancelAndJoin() }
    }

    @Test fun 系统最后一次复核锁屏时明确拒绝首个动作() = runTest {
        var fences = 0
        val app = RuntimeEnvironment.getApplication()
        val keyguard = Shadow.extract<ShadowKeyguardManager>(app.getSystemService(KeyguardManager::class.java))
        val port = realScreenPort(app)
        installTargetWindow()
        val snapshot = snapshotId(port.execute(request("dump-before-final-lock"),
            ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))
        installTargetWindow()
        val actionContext = request("locked-before-first-system-call").copy(beforeDispatch = { fences++ })
        val failure = runCatching {
            port.execute(actionContext, ControlOperation.Screen(snapshot, ScreenAction.Global("home")), revalidate = {
                // 派发记录写入后，在租约最后一次授权检查返回时锁屏。
                if (fences == 1) keyguard.setKeyguardLocked(true)
            }, mayRead = { false })
        }.exceptionOrNull()

        assertEquals(1, fences)
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
        assertEquals("实际异常为 $failure", "SCREEN_DEVICE_LOCKED", (failure as? ScreenEffectNotStartedException)?.code)
    }

    @Test fun 操控只在独立读取获准时采集稳定后的屏幕树() = runTest {
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        installTargetWindow()
        val dump = ControlOperation.DumpTree(ScreenReadQuery())
        val first = snapshotId(port.execute(request("observe-first-snapshot"), dump, {}, { true }))
        val second = snapshotId(port.execute(request("observe-second-snapshot"), dump, {}, { true }))
        assertTrue(first != second)

        val action = ControlOperation.Screen(first, ScreenAction.Global("back"))
        val initialCaptures = backend.captures
        val withoutRead = port.execute(request("observe-action-without-read"), action, {}, { false })
        assertEquals(1, backend.captures - initialCaptures)
        assertEquals(ControlValue.Boolean(true), withoutRead.result.values["performed"])
        val deniedUi = checkNotNull(withoutRead.ui).values
        assertEquals(ControlValue.Null, deniedUi["snapshotId"])
        assertEquals(ControlValue.Text("SCREEN_READ_PERMISSION_REQUIRED"), deniedUi["observationError"])

        val capturesAfterFirstAction = backend.captures
        val withRead = async { port.execute(request("observe-action-with-read"), action, {}, { true }) }
        runCurrent()
        assertEquals(listOf("back", "back"), backend.effects)
        advanceTimeBy(399)
        runCurrent()
        assertEquals(1, backend.captures - capturesAfterFirstAction)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, backend.captures - capturesAfterFirstAction)
        val observedUi = checkNotNull(withRead.await().ui).values
        assertEquals(ControlValue.Boolean(true), observedUi["settled"])
        assertTrue(observedUi["snapshotId"] is ControlValue.Text)
    }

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
    fun overlayRemovalWindowEventDoesNotTurnFreshDumpIntoStaleSomCapture() = runTest {
        installTargetWindow()
        var eventSent = false
        val backend = GenerationBackend(onRead = { read ->
            if (read == 1 && !eventSent) {
                eventSent = true
                installTargetAndOverlayWindows()
                dispatchWindowsChanged()
                installTargetWindow()
                dispatchWindowsChanged()
                installTargetWindow()
            }
        })
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())

        try {
            port.execute(request("overlay-removal-som"), ControlOperation.CaptureSom, {}, { true })
        } catch (failure: ControlRequestException) {
            fail("浮层移除事件不应让真实目标截图快照陈旧，实际返回 ${failure.code}")
        }
    }

    @Test
    fun ownedToastWindowTransitionDoesNotTurnFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("toast-transition-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetAndToastWindows()
        dispatchWindowsChanged()
        installTargetWindow()
        dispatchWindowsChanged()
        installTargetWindow()
        val result = port.execute(request, ControlOperation.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
        assertEquals("back", backend.effects.single())
        assertTrue(result.result.values.getValue("performed").toString().contains("true"))
    }

    @Test
    fun targetWindowChangeStillTurnsFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("target-change-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        val layoutBefore = ScreenAccessibilityConnection.layoutEvents.value
        installTargetWindow(bounds = Rect(0, 0, 90, 200))
        dispatchWindowsChanged()
        assertTrue(ScreenAccessibilityConnection.layoutEvents.value > layoutBefore)
        installTargetWindow(bounds = Rect(0, 0, 90, 200))
        assertTapStale(port, request, snapshotId)
    }

    @Test
    fun samePackageContentEventStillTurnsFreshDumpIntoStaleTap() = runTest {
        installTargetWindow(packageName = service.packageName)
        val backend = GenerationBackend(targetPackage = service.packageName)
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("same-package-content-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetWindow(packageName = service.packageName)
        dispatchEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, service.packageName)
        installTargetWindow(packageName = service.packageName)
        assertTapStale(port, request, snapshotId)
    }

    @Test
    fun unknownWindowChangeWithoutOwnedAuxiliaryTransitionStillTurnsFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("unknown-window-change-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetWindow()
        dispatchWindowsChanged()
        installTargetWindow()
        assertTapStale(port, request, snapshotId)
    }

    @Test
    fun foreignWindowAdditionStillTurnsFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("foreign-window-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val foreign = window(FOREIGN_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = false, focused = false, packageName = "org.example.foreign")
        shadowService.setWindows(listOf(target, foreign))
        dispatchWindowsChanged()
        shadowService.setWindows(listOf(
            window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
                active = true, focused = true, packageName = TARGET_PACKAGE),
            window(FOREIGN_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
                active = false, focused = false, packageName = "org.example.foreign"),
        ))
        assertTapStale(port, request, snapshotId)
    }

    @Test
    fun ownedOverlayTransitionDoesNotHideTargetFocusChange() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("overlay-and-focus-tap")
        val snapshotId = snapshotId(port.execute(request, ControlOperation.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetWindow(active = false, focused = false, withOverlay = true)
        dispatchWindowsChanged()
        installTargetWindow(active = false, focused = false)
        assertTapStale(port, request, snapshotId)
    }

    private fun installTargetWindow(packageName: String = TARGET_PACKAGE, bounds: Rect = Rect(0, 0, 100, 200),
        active: Boolean = true, focused: Boolean = true, withOverlay: Boolean = false) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = active, focused = focused, packageName = packageName, bounds = bounds)
        val overlay = if (withOverlay) listOf(window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = service.packageName)) else emptyList()
        shadowService.setWindows(listOf(target) + overlay)
    }

    private fun installTargetAndOverlayWindows() {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val overlay = window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = service.packageName)
        shadowService.setWindows(listOf(target, overlay))
    }

    private fun installTargetAndRootlessOverlay(id: Int, focused: Boolean = true) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = focused, packageName = TARGET_PACKAGE)
        val overlay = window(id, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = null)
        shadowService.setWindows(listOf(target, overlay))
    }

    private fun installTargetAndToastWindows() {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val toast = window(TOAST_WINDOW_ID, AccessibilityWindowInfo.TYPE_SYSTEM,
            active = false, focused = false, packageName = service.packageName, bounds = Rect(0, 150, 100, 200))
        shadowService.setWindows(listOf(target, toast))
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

    private fun installTargetAndStatusBarWindows(speed: String, missingChild: Boolean,
        missingAuxiliaryChild: Boolean = false, scroll: ((Int) -> Unit)? = null,
        statusControl: Boolean = false, selected: Boolean = false, missingAuxiliaryRoot: Boolean = false): AccessibilityNodeInfo {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE) {
            if (scroll != null) {
                viewIdResourceName = "$TARGET_PACKAGE:id/list"
                isScrollable = true
                isEnabled = true
                isSelected = selected
                setBoundsInScreen(Rect(0, 20, 90, 150))
                ReflectionHelpers.setField(this, "mWindowId", TARGET_WINDOW_ID)
                Shadow.extract<ShadowAccessibilityNodeInfo>(this).apply {
                    setRefreshReturnValue(true)
                    setOnPerformActionListener { action, _ -> scroll(action); true }
                }
            }
            if (missingChild) {
                // 空槽模拟系统报告有子节点，却无法读取该节点。
                ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children",
                    listOf<AccessibilityNodeInfo?>(null))
            }
        }
        val bounds = Rect(0, 0, 100, 10)
        val label = AccessibilityNodeInfo.obtain().apply {
            packageName = SYSTEM_UI
            className = "android.widget.TextView"
            viewIdResourceName = "$SYSTEM_UI:id/network_speed_contentview"
            text = speed
            isVisibleToUser = true
            setBoundsInScreen(bounds)
            // 事件来源独立持有窗口 ID，窗口枚举回收窗口对象后仍能识别来源。
            ReflectionHelpers.setField(this, "mWindowId", STATUS_BAR_WINDOW_ID)
        }
        val status = window(STATUS_BAR_WINDOW_ID, AccessibilityWindowInfo.TYPE_SYSTEM,
            active = false, focused = false, packageName = SYSTEM_UI, bounds = bounds) {
            Shadow.extract<ShadowAccessibilityNodeInfo>(this).apply {
                addChild(label)
                if (statusControl) addChild(AccessibilityNodeInfo.obtain().apply {
                    this.packageName = SYSTEM_UI
                    isVisibleToUser = true
                    isClickable = true
                    setBoundsInScreen(Rect(80, 0, 100, 10))
                })
            }
        }
        val windows = mutableListOf(target, status)
        if (missingAuxiliaryChild) windows += window(59, AccessibilityWindowInfo.TYPE_SYSTEM,
            active = false, focused = false, packageName = "org.example.auxiliary".takeUnless { missingAuxiliaryRoot },
            bounds = Rect(95, 80, 100, 120)) {
            ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children",
                listOf<AccessibilityNodeInfo?>(null))
        }
        shadowService.setWindows(windows)
        return label
    }

    private fun window(id: Int, type: Int, active: Boolean, focused: Boolean, packageName: String?,
        bounds: Rect = Rect(0, 0, 100, 200), text: String? = null, clickable: Boolean = false,
        configureRoot: AccessibilityNodeInfo.() -> Unit = {}): AccessibilityWindowInfo =
        AccessibilityWindowInfo.obtain().also { window ->
            Shadow.extract<ShadowAccessibilityWindowInfo>(window).apply {
                setId(id)
                setType(type)
                setActive(active)
                setFocused(focused)
                setLayer(if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) 2 else 1)
                setBoundsInScreen(bounds)
                if (packageName != null) setRoot(AccessibilityNodeInfo.obtain().apply {
                    this.packageName = packageName
                    this.text = text
                    isClickable = clickable
                    isVisibleToUser = true
                    setBoundsInScreen(bounds)
                    configureRoot()
                })
            }
        }

    private fun dispatchNetworkSpeedText(label: AccessibilityNodeInfo) =
        dispatchStatusEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, label, AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT)

    private fun dispatchStatusEvent(eventType: Int, label: AccessibilityNodeInfo, changeTypes: Int = 0) {
        val event = AccessibilityEvent.obtain(eventType).apply {
            packageName = SYSTEM_UI
            contentChangeTypes = changeTypes
        }
        Shadow.extract<ShadowAccessibilityRecord>(event).apply {
            setWindowId(STATUS_BAR_WINDOW_ID)
            setSourceNode(label)
        }
        try { service.onAccessibilityEvent(event) } finally { event.recycle() }
    }

    private fun dispatchWindowsChanged(windowId: Int = 0, packageName: String? = null) =
        dispatchEvent(AccessibilityEvent.TYPE_WINDOWS_CHANGED, packageName, windowId)

    private fun dispatchEvent(type: Int, packageName: String?, windowId: Int = 0) {
        val event = AccessibilityEvent.obtain(type)
        event.packageName = packageName
        Shadow.extract<ShadowAccessibilityRecord>(event).setWindowId(windowId)
        try { service.onAccessibilityEvent(event) } finally { event.recycle() }
    }

    private fun unownedFrameSource() = SomFrameSource { snapshot ->
        val bitmap = Bitmap.createBitmap(snapshot.display.widthPixels, snapshot.display.heightPixels, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.BLUE) }
        SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display,
            ScreenBounds(0, 0, snapshot.display.widthPixels, snapshot.display.heightPixels), true)
    }

    private fun request(id: String) = ControlAccessBinding(
        RemoteControlPrincipal(
            ControlOrigin.fromCanonical("https://remote.example"),
            "account", "controller", "phone", "sha256:" + "a".repeat(64), "sha256:" + "b".repeat(64),
        ),
        1, "connection", 1,
    ).let { access ->
        PhoneExecutionContext(
            ControlRequestScope(ControlTaskScope(access.principal, "task", 1, "process"), id),
            access, "sha256:" + "c".repeat(64), {}, {},
        )
    }

    private fun snapshotId(result: PhoneControlResult): String =
        (result.result.values.getValue("snapshotId") as ControlValue.Text).value

    private fun gestureContext(): Context {
        val application = RuntimeEnvironment.getApplication()
        val manager = object : WindowManager by application.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() = WindowMetrics(Rect(0, 0, 100, 200), WindowInsets.CONSUMED)
        }
        return object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
    }

    private fun realScreenPort(
        context: Context = RuntimeEnvironment.getApplication(),
        frameSource: SomFrameSource = unownedFrameSource(),
    ): NativePhoneScreen = NativePhoneScreen(
        context,
        AndroidScreenBackend(AndroidAccessibilityRuntime(context)),
        frameSource,
    )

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

    private suspend fun assertTapStale(port: NativePhoneScreen, request: PhoneExecutionContext, snapshotId: String) {
        try {
            port.execute(request, ControlOperation.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
            fail("真实目标或未知窗口变化后，旧快照必须返回 SNAPSHOT_STALE")
        } catch (failure: ControlRequestException) {
            assertEquals("SNAPSHOT_STALE", failure.code)
        }
    }

    private inner class GenerationBackend(
        private val targetPackage: String = TARGET_PACKAGE,
        private val onRead: (Int) -> Unit = {},
        observedWindows: ObservedWindows? = null,
        beforeNative: () -> Unit = {},
    ) : ScreenBackend {
        private val runtime = TestRuntime(targetPackage, observedWindows, beforeNative)
        private val delegate = AndroidScreenBackend(runtime)
        var reads = 0
        val effects get() = runtime.effects
        val captures get() = runtime.captures

        override fun availability(): String? = null

        override fun read(query: ScreenReadQuery): ScreenSnapshot {
            val count = ++reads
            return delegate.read(query).also { onRead(count) }
        }

        override suspend fun execute(
            expectedRevision: String, action: ScreenAction, observeAfterAction: Boolean, beforeDispatch: () -> Unit,
        ): ScreenActionResult = delegate.execute(expectedRevision, action, observeAfterAction, beforeDispatch)
    }

    private inner class TestRuntime(
        private val targetPackage: String,
        observedWindows: ObservedWindows?,
        private val beforeNative: () -> Unit,
    ) : ScreenRuntime {
        val effects = mutableListOf<String>()
        var captures = 0
            private set

        override fun availability(): String? = null
        override fun generation(): Long = ScreenAccessibilityConnection.generation
        override fun display(): ScreenDisplay = ScreenDisplay(100, 200, 0)
        var observedOverride: ObservedWindows? = observedWindows
        override fun windows(): ScreenWindowCapture {
            captures++
            val windows = listOf(ScreenTreeWindow(
                ScreenWindow(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, 1, true, true,
                    ScreenBounds(0, 0, 100, 200)),
                TestNode(),
                targetPackage,
            ))
            val states = windows.map {
                ScreenWindowState(it.window.id, it.window.type, it.window.layer, it.window.active, it.window.focused,
                    it.window.bounds, it.packageName)
            }
            return ScreenWindowCapture(windows, observedOverride ?: buildObservedWindows(states, targetPackage))
        }
        override fun nodeAction(expected: com.openandroidintelligence.control.ScreenNode, action: NativeNodeAction,
            text: String?, generation: Long, dispatch: ScreenDispatch, applicationWindow: ScreenWindowState?): Boolean = false
        override suspend fun gesture(points: List<Pair<Int, Int>>, durationMs: Long, generation: Long,
            dispatch: ScreenDispatch, drag: Boolean): Boolean = false
        override fun global(action: String, generation: Long, dispatch: ScreenDispatch): Boolean {
            beforeNative()
            dispatch.before {}
            effects += action
            return true
        }
        override fun launch(packageName: String, generation: Long, dispatch: ScreenDispatch): Boolean = false
    }

    private class TestNode : ScreenTreeNode {
        override val text: String? = null
        override val description: String? = null
        override val resourceId: String? = null
        override val className: String? = "android.view.View"
        override val bounds = ScreenBounds(0, 0, 100, 200)
        override val visible = true
        override val clickable = false
        override val longClickable = false
        override val scrollable = false
        override val editable = false
        override val focused = false
        override val selected = false
        override val enabled = true
        override val password = false
        override val childCount = 0
        override fun child(index: Int): ScreenTreeNode? = null
        override fun close() = Unit
    }

    private companion object {
        const val TARGET_PACKAGE = "org.example.target"
        const val TARGET_WINDOW_ID = 7
        const val OVERLAY_WINDOW_ID = 9
        const val TOAST_WINDOW_ID = 11
        const val FOREIGN_WINDOW_ID = 13
        const val THIRD_PARTY_OVERLAY_WINDOW_ID = 15
        const val STATUS_BAR_WINDOW_ID = 17
        const val THIRD_PARTY_OVERLAY_PACKAGE = "org.example.floating"
        const val THIRD_PARTY_OVERLAY_TEXT = "第三方浮层按钮"
    }
}
