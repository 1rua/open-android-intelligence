package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Rect
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowKeyguardManager

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [34], shadows = [SnapshotWindowServiceShadow::class])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenEffectConfirmationTest : ScreenSnapshotFixture() {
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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetAndOverlayWindows()
        dispatchWindowsChanged()
        installTargetWindow()
        dispatchWindowsChanged()
        installTargetWindow()

        try {
            val result = port.execute(request, ScreenCommand.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
            assertEquals("back", backend.effects.single())
            assertTrue(result.result.getValue("performed").toString().contains("true"))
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
        val id = snapshotId(port.execute(initial, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))
        var dispatches = 0
        val action = ScreenCommand.Screen(id, ScreenAction.Global("back"))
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
            ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))
        installTargetWindow()
        var persisted = false
        val actionContext = request("confirm-before-returning").copy(confirmScreenEffect = { persisted = true })
        val action = async {
            port.execute(actionContext, ScreenCommand.Screen(snapshot, ScreenAction.Global("home")), {}, { false })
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
            ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))
        installTargetWindow()
        val actionContext = request("locked-before-first-system-call").copy(beforeDispatch = { fences++ })
        val failure = runCatching {
            port.execute(actionContext, ScreenCommand.Screen(snapshot, ScreenAction.Global("home")), revalidate = {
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
        val dump = ScreenCommand.DumpTree(ScreenReadQuery())
        val first = snapshotId(port.execute(request("observe-first-snapshot"), dump, {}, { true }))
        val second = snapshotId(port.execute(request("observe-second-snapshot"), dump, {}, { true }))
        assertTrue(first != second)

        // 新观测会撤销上一份快照，即使业务窗口没有变化，也不能复用原授权目标。
        val stale = runCatching {
            port.execute(request("stale-observation"), ScreenCommand.Screen(first, ScreenAction.Global("back")), {}, { true })
        }.exceptionOrNull()
        assertEquals("SNAPSHOT_STALE", (stale as? ControlRequestException)?.code)
        assertTrue(backend.effects.isEmpty())
        val action = ScreenCommand.Screen(second, ScreenAction.Global("back"))
        val initialCaptures = backend.captures
        val withoutRead = port.execute(request("observe-action-without-read"), action, {}, { false })
        assertEquals(1, backend.captures - initialCaptures)
        assertEquals(true, withoutRead.result["performed"])
        val deniedUi = checkNotNull(withoutRead.ui)
        assertEquals(null, deniedUi["snapshotId"])
        assertEquals("SCREEN_READ_PERMISSION_REQUIRED", deniedUi["observationError"])

        val fresh = snapshotId(port.execute(request("observe-fresh"), dump, {}, { true }))
        val capturesAfterFirstAction = backend.captures
        val withRead = async {
            port.execute(request("observe-action-with-read"), action.copy(snapshotId = fresh), {}, { true })
        }
        runCurrent()
        assertEquals(listOf("back", "back"), backend.effects)
        advanceTimeBy(399)
        runCurrent()
        assertEquals(1, backend.captures - capturesAfterFirstAction)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, backend.captures - capturesAfterFirstAction)
        val observedUi = checkNotNull(withRead.await().ui)
        assertEquals(true, observedUi["settled"])
        assertTrue(observedUi["snapshotId"] is String)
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
            port.execute(request("overlay-removal-som"), ScreenCommand.CaptureSom(), {}, { true })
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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetAndToastWindows()
        dispatchWindowsChanged()
        installTargetWindow()
        dispatchWindowsChanged()
        installTargetWindow()
        val result = port.execute(request, ScreenCommand.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
        assertEquals("back", backend.effects.single())
        assertTrue(result.result.getValue("performed").toString().contains("true"))
    }

    @Test
    fun targetWindowChangeStillTurnsFreshDumpIntoStaleTap() = runTest {
        installTargetWindow()
        val backend = GenerationBackend()
        val port = NativePhoneScreen(RuntimeEnvironment.getApplication(), backend, unownedFrameSource())
        val request = request("target-change-tap")
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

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
        val snapshotId = snapshotId(port.execute(request, ScreenCommand.DumpTree(ScreenReadQuery()), {}, { true }))

        installTargetWindow(active = false, focused = false, withOverlay = true)
        dispatchWindowsChanged()
        installTargetWindow(active = false, focused = false)
        assertTapStale(port, request, snapshotId)
    }

    private fun installTargetAndToastWindows() {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = true, focused = true, packageName = TARGET_PACKAGE)
        val toast = window(TOAST_WINDOW_ID, AccessibilityWindowInfo.TYPE_SYSTEM,
            active = false, focused = false, packageName = service.packageName, bounds = Rect(0, 150, 100, 200))
        shadowService.setWindows(listOf(target, toast))
    }
}
