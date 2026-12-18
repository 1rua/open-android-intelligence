package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenForegroundDispatchTest : ScreenSnapshotFixture() {
    private val navigationActions = listOf(
        "back" to AccessibilityService.GLOBAL_ACTION_BACK,
        "home" to AccessibilityService.GLOBAL_ACTION_HOME,
        "recents" to AccessibilityService.GLOBAL_ACTION_RECENTS,
        "notifications" to AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
        "quickSettings" to AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
    )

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
}
