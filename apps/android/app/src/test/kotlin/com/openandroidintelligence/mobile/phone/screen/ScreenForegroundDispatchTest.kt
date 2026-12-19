package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPackageManager

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34])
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
    @Config(sdk = [31, 32], shadows = [SnapshotWindowServiceShadow::class])
    fun 前台窗口已获焦时可滚动无输入焦点页面而其他窗口的输入焦点须拒绝() = runTest {
        val port = realScreenPort()
        val actions = mutableListOf<Int>()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val read = ScreenCommand.DumpTree(ScreenReadQuery())
        for (foreign in listOf(false, true)) {
            installPageAndWidget("进度", missingChild = false, scroll = { actions += it })
            shadow.setRootInActiveWindow(service.windows.first().root)
            if (foreign) shadow.inputFocus = AccessibilityNodeInfo.obtain().apply { packageName = "org.example.other" }
            val observation = port.execute(request("read-$foreign"), read, {}, { true })
            val scroll = ScreenCommand.Screen(snapshotId(observation), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward"))
            val result = runCatching { port.execute(request("scroll-$foreign"), scroll, {}, { false }) }
            if (!foreign) assertEquals(true, result.getOrThrow().result["performed"])
            else assertEquals("SNAPSHOT_STALE", (result.exceptionOrNull() as? ScreenEffectNotStartedException)?.code)
        }
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), actions)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 斜滑经过的列表外侧标签变化不干扰操作() = runTest {
        val port = realScreenPort(gestureContext())
        shadowService.setCanDispatchGestures(true)
        fun show(label: String) {
            val page = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true, TARGET_PACKAGE) {
                isScrollable = true
                val timer = AccessibilityNodeInfo.obtain().apply {
                    isVisibleToUser = true
                    text = label
                    setBoundsInScreen(Rect(65, 60, 85, 80))
                }
                Shadow.extract<org.robolectric.shadows.ShadowAccessibilityNodeInfo>(this).addChild(timer)
            }
            shadowService.setWindows(listOf(page))
        }
        show("10")
        val observation = port.execute(request("read"), ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        show("11")
        val swipe = ScreenCommand.Screen(snapshotId(observation), ScreenAction.Swipe(10, 50, 90, 150))
        val task = async { port.execute(request("swipe"), swipe, {}, { false }) }
        runCurrent()
        val gesture = shadowService.gesturesDispatched.single()
        gesture.callback().onCompleted(gesture.description())
        assertEquals(true, task.await().result["performed"])
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 全宽按钮与边缘部分重叠时可点但新窗口盖住按钮后阻止派发() = runTest {
        val port = realScreenPort(gestureContext())
        val actions = mutableListOf<Int>()
        fun show(left: Int) {
            val screen = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION, true, true,
                TARGET_PACKAGE, text = "详情", clickable = true) {
                isEnabled = true
                setBoundsInScreen(Rect(0, 40, 100, 80))
                org.robolectric.util.ReflectionHelpers.setField(this, "mWindowId", TARGET_WINDOW_ID)
                Shadow.extract<org.robolectric.shadows.ShadowAccessibilityNodeInfo>(this).apply {
                    setRefreshReturnValue(true)
                    setOnPerformActionListener { action, _ -> actions += action; true }
                }
            }
            val cover = window(52, AccessibilityWindowInfo.TYPE_SYSTEM, false, false, AUXILIARY_PACKAGE,
                Rect(left, 30, 100, 90))
            Shadow.extract<org.robolectric.shadows.ShadowAccessibilityWindowInfo>(cover).setLayer(2)
            shadowService.setWindows(listOf(screen, cover))
        }
        show(95)
        val query = ScreenCommand.DumpTree(ScreenReadQuery())
        val first = port.execute(request("full-width"), query, {}, { true })
        val click = ScreenAction.Click("w$TARGET_WINDOW_ID:0")
        port.execute(request("edge-click"), ScreenCommand.Screen(snapshotId(first), click), {}, { false })
        val latest = port.execute(request("next"), query, {}, { true })
        val dispatch = request("covered").copy(beforeDispatch = { show(15) })
        val failure = runCatching {
            port.execute(dispatch, ScreenCommand.Screen(snapshotId(latest), click), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), actions)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 前台树完整时附属窗更新不取消已选语义滚动() = runTest {
        val port = realScreenPort()
        val request = request("foreground-app-status-refresh")
        val actions = mutableListOf<Int>()
        val dispatch: (Int) -> Unit = { actions += it }
        val dump = ScreenCommand.DumpTree(ScreenReadQuery())
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, dump, {}, { true })
        assertEquals(true, saved.result.getValue("truncated"))
        val generation = ScreenAccessibilityConnection.generation
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch))
        val snapshot = snapshotId(saved)
        val statusClick = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshot, ScreenAction.Click(x = 20, y = 5)), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (statusClick as? ControlRequestException)?.code)
        val result = port.execute(request,
            ScreenCommand.Screen(snapshot, ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        assertEquals(true, result.result["performed"])
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), actions)
        assertEquals(generation, ScreenAccessibilityConnection.generation)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 已核实窗口只刷新附属窗时系统导航仍能派发() = runTest {
        val port = realScreenPort()
        val request = request("navigation-status-refresh")
        for ((action, _) in navigationActions) {
            installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
            val snapshot = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            assertEquals(true, snapshot.result["truncated"])
            dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
            val result = port.execute(request, ScreenCommand.Screen(snapshotId(snapshot), ScreenAction.Global(action)), {}, { false })
            assertEquals(true, result.result["performed"])
        }
        assertEquals(navigationActions.map { it.second }, shadowService.globalActionsPerformed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 前台完整且只刷新附属窗时按指定包名启动一次并确认执行() = runTest {
        val port = realScreenPort()
        val launch = launcher()
        val request = request("launch-after-status-refresh")
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery(operation = "state")), {}, { true })
        assertEquals(true, saved.result["truncated"])
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        val result = port.execute(request, ScreenCommand.Screen(snapshotId(saved), launch), {}, { false })
        assertEquals(true, result.result["performed"])
        assertEquals(launch.packageName, shadowService.nextStartedActivity?.component?.packageName)
        assertNull(shadowService.nextStartedActivity)
        assertTrue(request.screenEffectConfirmation.isConfirmed)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 启动写入派发记录期间仅外部内容变化时按刷新后的窗口核验() = runTest {
        val port = realScreenPort()
        val launch = launcher()
        val request = request("launch-during-value-update")
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val dispatch = request.copy(beforeDispatch = {
            dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        })
        val result = port.execute(dispatch, ScreenCommand.Screen(snapshotId(saved), launch), {}, { false })
        assertEquals(true, result.result["performed"])
        assertEquals(launch.packageName, shadowService.nextStartedActivity?.component?.packageName)
        assertNull(shadowService.nextStartedActivity)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 指定包启动不依赖页面内容但最终焦点切换必须拒绝() = runTest {
        val port = realScreenPort()
        val launch = launcher()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val request = request("launch-blocked")
        installPageAndWidget("昨日", missingChild = true)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        shadow.onCacheClear = { if (it == 2) installTargetWindow(focused = false) }
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(saved), launch), {}, { false })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertFalse(request.screenEffectConfirmation.isConfirmed)
        assertNull(shadowService.nextStartedActivity)
    }

    private fun launcher(): ScreenAction.LaunchApp {
        val target = "org.example.launch"
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(target)
        val resolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = target
                name = "$target.MainActivity"
                enabled = true
                exported = true
                applicationInfo = ApplicationInfo().apply { packageName = target; enabled = true }
            }
        }
        Shadow.extract<ShadowPackageManager>(service.packageManager).addResolveInfoForIntent(intent, resolve)
        return ScreenAction.LaunchApp(target)
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 返回操作前出现输入法或外部浮层时不得发送到新目标() = runTest {
        val port = realScreenPort()
        for (type in listOf(AccessibilityWindowInfo.TYPE_INPUT_METHOD, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) {
            val request = request("navigation-interceptor-$type")
            installTargetWindow()
            val snapshot = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            val interceptor = window(58, type, active = false, focused = false,
                packageName = THIRD_PARTY_OVERLAY_PACKAGE, bounds = Rect(10, 80, 100, 200))
            shadowService.setWindows(service.windows + interceptor)
            assertTapStale(port, request, snapshotId(snapshot))
        }
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 现有本机浮层在最终复核时获得焦点会阻止所有全局导航() = runTest {
        val port = realScreenPort()
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        for ((action, _) in navigationActions) {
            val request = request("navigation-overlay-focus-$action")
            fun install(value: String, focused: Boolean = false): AccessibilityNodeInfo {
                val label = installPageAndWidget(value, missingChild = false, missingAuxiliaryChild = true)
                val overlay = window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                    active = false, focused = focused, packageName = service.packageName, bounds = Rect(10, 80, 70, 150))
                shadowService.setWindows(service.windows + overlay)
                return label
            }
            install("1 %")
            val snapshot = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
            dispatchWidgetChange(install("9 %"))
            val clearsBefore = shadow.cacheClears
            var focused = false
            val failure = runCatching {
                port.execute(request, ScreenCommand.Screen(snapshotId(snapshot), ScreenAction.Global(action)), revalidate = {
                    if (shadow.cacheClears == clearsBefore + 1 && !focused) {
                        install("9 %", focused = true)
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
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val snapshot = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        var revoked = false
        shadow.onCacheClear = { if (it == 2) revoked = true }
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(snapshot), ScreenAction.Global("quickSettings")), revalidate = {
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
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val snapshot = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        var switched = false
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(snapshot), ScreenAction.Global("back")), revalidate = {
                if (shadow.cacheClears == 1 && !switched) {
                    val dialog = window(58, AccessibilityWindowInfo.TYPE_SYSTEM, active = true, focused = true,
                        packageName = AUXILIARY_PACKAGE, bounds = Rect(10, 40, 80, 160))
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
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = {
            recorded = true
            installPageAndWidget("9 %", missingChild = true, missingAuxiliaryChild = true, scroll = dispatch)
        })
        val failure = runCatching {
            port.execute(actionRequest,
                ScreenCommand.Screen(snapshotId(saved), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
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
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = {
            recorded = true
            val newWindow = window(58, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                active = false, focused = false, packageName = "org.example.foreign", bounds = Rect(10, 40, 40, 160))
            shadowService.setWindows(service.windows + newWindow)
        })
        val failure = runCatching {
            port.execute(actionRequest,
                ScreenCommand.Screen(snapshotId(saved), ScreenAction.Swipe(20, 50, 20, 140)), {}, { false })
        }.exceptionOrNull()
        assertTrue("预期已写派发记录，实际结果 $failure", recorded)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 滑动在最后授权复核后仍须检查新窗口() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        val request = request("window-after-last-authorization-check")
        val dump = ScreenCommand.DumpTree(ScreenReadQuery())
        installPageAndWidget("1 %", missingChild = false)
        val saved = port.execute(request, dump, {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false))
        val current = port.execute(request, dump, {}, { true })
        assertTrue(saved.result["hash"] != current.result["hash"])
        var covered = false
        val failure = runCatching {
            port.execute(request, ScreenCommand.Screen(snapshotId(current), ScreenAction.Swipe(20, 50, 20, 140)), revalidate = {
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
        val request = request("network-value-between-drag-strokes")
        val scroll: (Int) -> Unit = {}
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true, scroll = scroll)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val outcome = async {
            port.execute(request, ScreenCommand.Screen(snapshotId(saved), ScreenAction.Drag(20, 50, 20, 140)), {}, { false })
        }
        runCurrent()
        val hold = shadowService.gesturesDispatched.single()
        assertTrue(hold.description().getStroke(0).willContinue())
        val secondary = request("concurrent-partial-tree")
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true, scroll = scroll,
            selected = true, missingAuxiliaryRoot = true)
        port.execute(secondary, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        val foreground = ScreenAccessibilityConnection.generation
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true,
            scroll = scroll, selected = true))
        assertEquals(foreground, ScreenAccessibilityConnection.generation)
        hold.callback().onCompleted(hold.description())
        runCurrent()
        val movement = shadowService.gesturesDispatched[1]
        assertFalse(movement.description().getStroke(0).willContinue())
        movement.callback().onCompleted(movement.description())
        assertEquals(true, outcome.await().result["performed"])
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 首段缓存刷新异常返回未开始且零派发() = runTest {
        val port = realScreenPort(context = gestureContext())
        shadowService.setCanDispatchGestures(true)
        val request = request("clear-cache-failure-before-first-stroke")
        val shadow = Shadow.extract<SnapshotWindowServiceShadow>(service)
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false, missingAuxiliaryChild = true))
        var recorded = false
        val actionRequest = request.copy(beforeDispatch = { recorded = true; shadow.failClear = true })
        val failure = runCatching {
            port.execute(actionRequest, ScreenCommand.Screen(snapshotId(saved), ScreenAction.Swipe(20, 50, 20, 140)), {}, { false })
        }.exceptionOrNull()
        assertTrue(recorded)
        assertEquals("SNAPSHOT_STALE", (failure as? ScreenEffectNotStartedException)?.code)
        assertTrue(shadowService.gesturesDispatched.isEmpty())
    }

    @Test
    @Config(sdk = [33], shadows = [SnapshotWindowServiceShadow::class])
    fun 无关窗口新按钮不影响前台语义滚动() = runTest {
        val port = realScreenPort()
        val request = request("interactive-status-target-is-not-passive")
        val actions = mutableListOf<Int>()
        val dispatch: (Int) -> Unit = { actions += it }
        installPageAndWidget("1 %", missingChild = false, missingAuxiliaryChild = true, scroll = dispatch)
        val saved = port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true })
        dispatchWidgetChange(installPageAndWidget("9 %", missingChild = false,
            missingAuxiliaryChild = true, scroll = dispatch, widgetControl = true))
        val result = port.execute(request,
            ScreenCommand.Screen(snapshotId(saved), ScreenAction.Scroll("w$TARGET_WINDOW_ID:0", "forward")), {}, { false })
        assertEquals(true, result.result["performed"])
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD), actions)
    }
}
