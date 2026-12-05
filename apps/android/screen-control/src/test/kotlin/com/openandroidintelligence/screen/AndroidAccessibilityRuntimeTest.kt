package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.shadows.ShadowKeyguardManager
import org.robolectric.shadows.ShadowPackageManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AndroidAccessibilityRuntimeTest {
    private lateinit var service: ScreenAccessibilityService
    private lateinit var shadowService: ShadowAccessibilityService
    private lateinit var runtime: AndroidAccessibilityRuntime

    @Before fun setup() {
        service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        shadowService = Shadow.extract(service)
        shadowService.setCanDispatchGestures(true)
        ScreenAccessibilityConnection.connect(service)
        runtime = AndroidAccessibilityRuntime(RuntimeEnvironment.getApplication())
    }

    @After fun disconnect() { ScreenAccessibilityConnection.disconnect(service) }

    private fun dispatch(before: () -> Unit = {}, confirm: () -> Unit = {}) = ScreenDispatch(
        dispatch = { refreshTarget, checkSystemTarget, submit ->
            before()
            refreshTarget?.invoke()
            checkSystemTarget()
            submit()
        },
        confirm = confirm,
    )

    @Suppress("DEPRECATION")
    @Test fun realAndroidNodeActionsReceiveCorrectActionIdsAndTextBundle() {
        val actions = mutableListOf<Pair<Int, String?>>()
        val root = AccessibilityNodeInfo.obtain().apply {
            text = "Edit"
            isVisibleToUser = true
            isEnabled = true
            isEditable = true
            isClickable = true
            isScrollable = true
            setBoundsInScreen(Rect(0, 0, 100, 100))
        }
        val rootShadow = Shadow.extract<ShadowAccessibilityNodeInfo>(root)
        rootShadow.setRefreshReturnValue(true)
        rootShadow.setOnPerformActionListener { action, arguments ->
            actions += action to arguments?.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)?.toString()
            true
        }
        fun installWindow() {
            val window = AccessibilityWindowInfo.obtain()
            Shadow.extract<ShadowAccessibilityWindowInfo>(window).apply {
                setId(9); setType(1); setActive(true); setBoundsInScreen(Rect(0, 0, 1080, 1920)); setRoot(root)
            }
            // Android returns newly owned windows on every getWindows call. The shadow
            // stores the supplied list, so refresh the fixture after production recycles it.
            shadowService.setWindows(listOf(window))
        }
        installWindow()
        val windows = runtime.windows().windows
        val snapshot = try {
            ScreenTreeReader().observe(windows, ScreenDisplay(1080, 1920, 0), runtime.generation(), "org.example", 9).snapshot
        } finally { windows.forEach { it.root.close() } }
        val expected = snapshot.nodes.single()
        installWindow()
        assertTrue(runtime.nodeAction(expected, NativeNodeAction.CLICK, null, runtime.generation(), dispatch()))
        installWindow()
        assertTrue(runtime.nodeAction(expected, NativeNodeAction.SET_TEXT, "输入值", runtime.generation(), dispatch()))
        installWindow()
        assertTrue(runtime.nodeAction(expected, NativeNodeAction.SCROLL_DOWN, null, runtime.generation(), dispatch()))
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK to null,
            AccessibilityNodeInfo.ACTION_SET_TEXT to "输入值",
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id to null), actions)
        root.recycle()
    }

    @Suppress("DEPRECATION")
    @Config(sdk = [33], shadows = [ScrollCacheServiceShadow::class])
    @Test fun 重叠滚动在系统派发前发现应用窗失去焦点时拒绝() {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = "org.example.list"
            isVisibleToUser = true
            isEnabled = true
            isScrollable = true
            setBoundsInScreen(Rect(0, 277, 1080, 1920))
        }
        var dispatched = false
        Shadow.extract<ShadowAccessibilityNodeInfo>(root).apply {
            setRefreshReturnValue(true)
            setOnPerformActionListener { _, _ -> dispatched = true; true }
        }
        val bounds = ScreenBounds(0, 0, 1080, 1920)
        val verifiedWindow = ScreenWindowState(9, AccessibilityWindowInfo.TYPE_APPLICATION, 0, true, true,
            bounds, "org.example.list")
        fun installWindow(focused: Boolean) {
            val window = AccessibilityWindowInfo.obtain()
            Shadow.extract<ShadowAccessibilityWindowInfo>(window).apply {
                setId(verifiedWindow.id); setType(verifiedWindow.type); setLayer(verifiedWindow.layer)
                setActive(true); setFocused(focused); setBoundsInScreen(Rect(0, 0, 1080, 1920)); setRoot(root)
            }
            Shadow.extract<ShadowAccessibilityNodeInfo>(root).setAccessibilityWindowInfo(window)
            shadowService.setWindows(listOf(window))
        }
        val node = ScreenTreeReader().describe(AndroidTreeNode(root), "w9:0", 9, null, 0)
        try {
            installWindow(true)
            var reachedDispatch = false
            val failure = runCatching {
                runtime.nodeAction(node, NativeNodeAction.SCROLL_FORWARD, null, runtime.generation(),
                    dispatch(before = { reachedDispatch = true; installWindow(false) }), verifiedWindow)
            }.exceptionOrNull()
            assertTrue(reachedDispatch)
            assertEquals(1, Shadow.extract<ScrollCacheServiceShadow>(service).cacheClears)
            assertEquals("SCREEN_STALE_REFERENCE", (failure as? ScreenOperationException)?.code)
            assertFalse(dispatched)
        } finally { root.recycle() }
    }

    @Test fun backAndHomeUsePlatformGlobalActionConstants() {
        assertTrue(runtime.global("back", runtime.generation(), dispatch()))
        assertTrue(runtime.global("home", runtime.generation(), dispatch()))
        assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_BACK, AccessibilityService.GLOBAL_ACTION_HOME), shadowService.globalActionsPerformed)
    }

    @Suppress("DEPRECATION")
    @Config(shadows = [RefreshRevokingNodeShadow::class])
    @Test fun authorizationRevokedDuringFreshNodeResolutionPreventsPerformAction() {
        val authorization = ScreenLocalAuthorization()
        val binding = ScreenAuthorizationBinding("account", "pairing", ControlRevision(1uL, 1uL, 1uL, 1uL))
        authorization.start(binding, setOf(ScreenPermission.CONTROL), ScreenTargetIdentity("org.example", "9", 1uL), 10_000)
        val root = AccessibilityNodeInfo.obtain().apply {
            text = "Button"; isVisibleToUser = true; isEnabled = true; isClickable = true
            setBoundsInScreen(Rect(0, 0, 100, 100))
        }
        val actions = mutableListOf<Int>()
        Shadow.extract<ShadowAccessibilityNodeInfo>(root).apply {
            setRefreshReturnValue(true)
            setOnPerformActionListener { action, _ -> actions += action; true }
        }
        val expected = ScreenTreeReader().describe(AndroidTreeNode(root), "w9:0", 9, null, 0)
        val window = AccessibilityWindowInfo.obtain()
        Shadow.extract<ShadowAccessibilityWindowInfo>(window).apply {
            setId(9); setType(1); setActive(true); setRoot(root)
            setBoundsInScreen(Rect(0, 0, 1080, 1920))
        }
        shadowService.setWindows(listOf(window))
        var resolved = false
        RefreshRevokingNodeShadow.afterRefresh = { resolved = true; authorization.revoke() }
        try {
            val failure = runCatching {
                runtime.nodeAction(expected, NativeNodeAction.CLICK, null, runtime.generation(), dispatch(before = {
                    assertTrue(resolved)
                    authorization.requirePermission(binding, ScreenPermission.CONTROL)
                }))
            }.exceptionOrNull()
            assertTrue(resolved)
            assertTrue(failure is ScreenAuthorizationException)
            assertEquals("SCREEN_SESSION_REQUIRED", (failure as ScreenAuthorizationException).code)
            assertTrue(actions.isEmpty())
        } finally { RefreshRevokingNodeShadow.afterRefresh = null; authorization.close(); root.recycle() }
    }

    @Test fun launchLookupRevocationPreventsStartActivity() {
        val app = RuntimeEnvironment.getApplication()
        val packageName = "org.example.launch"
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val resolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName; name = "$packageName.MainActivity"; enabled = true; exported = true
                applicationInfo = ApplicationInfo().apply { this.packageName = packageName; enabled = true }
            }
        }
        val packageManager = app.packageManager
        Shadow.extract<ShadowPackageManager>(packageManager).addResolveInfoForIntent(intent, resolve)
        assertNotNull(packageManager.getLaunchIntentForPackage(packageName))
        val authorization = ScreenLocalAuthorization()
        val binding = ScreenAuthorizationBinding("account", "pairing", ControlRevision(1uL, 1uL, 1uL, 1uL))
        authorization.start(binding, setOf(ScreenPermission.CONTROL), ScreenTargetIdentity("org.example", "9", 1uL), 10_000)
        var lookupStarted = false
        val revokingContext = object : ContextWrapper(app) {
            override fun getPackageManager(): PackageManager {
                lookupStarted = true
                authorization.revoke()
                return packageManager
            }
        }
        try {
            val launching = AndroidAccessibilityRuntime(revokingContext)
            val failure = runCatching {
                launching.launch(packageName, launching.generation(), dispatch(before = {
                    assertTrue(lookupStarted)
                    authorization.requirePermission(binding, ScreenPermission.CONTROL)
                }))
            }.exceptionOrNull()
            assertTrue(lookupStarted)
            assertTrue(failure is ScreenAuthorizationException)
            assertEquals("SCREEN_SESSION_REQUIRED", (failure as ScreenAuthorizationException).code)
            assertNull(shadowService.nextStartedActivity)
        } finally { authorization.close() }
    }

    @Test fun globalActionRechecksWindowGenerationAfterAuthorizationCallback() {
        val failure = runCatching {
            runtime.global("back", runtime.generation(), dispatch(before = { ScreenAccessibilityConnection.changed() }))
        }.exceptionOrNull()
        assertTrue(failure is ScreenOperationException)
        assertEquals("SCREEN_STALE_REFERENCE", (failure as ScreenOperationException).code)
        assertTrue(shadowService.globalActionsPerformed.isEmpty())
    }

    @Test fun swipeWaitsForSystemCallbackAndDragUsesTheSameContinuedPointer() = runTest {
        var checks = 0
        var confirmations = 0
        val dispatch = dispatch(before = { checks++ }, confirm = { confirmations++ })
        val swipe = async { runtime.gesture(listOf(10 to 20, 50 to 80), 400, runtime.generation(), dispatch) }
        runCurrent()
        assertFalse(swipe.isCompleted)
        val first = shadowService.gesturesDispatched.single()
        assertEquals(400, first.description().getStroke(0).duration)
        assertEquals(0, confirmations)
        first.callback().onCompleted(first.description())
        assertEquals(1, confirmations)
        runCurrent()
        assertTrue(swipe.await())
        val drag = async { runtime.gesture(listOf(20 to 30, 60 to 70), 800, runtime.generation(), dispatch, drag = true) }
        runCurrent()
        val hold = shadowService.gesturesDispatched[1]
        assertTrue(hold.description().getStroke(0).willContinue())
        hold.callback().onCompleted(hold.description())
        assertEquals(1, confirmations)
        runCurrent()
        val move = shadowService.gesturesDispatched[2]
        assertFalse(move.description().getStroke(0).willContinue())
        move.callback().onCompleted(move.description())
        assertEquals(2, confirmations)
        runCurrent()
        assertTrue(drag.await())
        assertEquals(3, checks)
    }

    @Test fun cancellingDispatchedGestureKeepsNextControllerQueuedUntilSystemCallback() = runTest {
        val manager = ScreenControlLeaseManager({ 1_000_000L + testScheduler.currentTime }, testScheduler.timeSource)
        var nextRan = false
        val first = launch {
            manager.withLease("first", 1_060_000, {}) {
                runtime.gesture(listOf(10 to 20, 50 to 80), 400, runtime.generation(), dispatch())
            }
        }
        runCurrent()
        val next = async { manager.withLease("next", 1_060_000, {}) { nextRan = true } }
        runCurrent()
        first.cancel()
        runCurrent()
        assertFalse(first.isCompleted)
        assertFalse(nextRan)
        val dispatched = shadowService.gesturesDispatched.single()
        dispatched.callback().onCompleted(dispatched.description())
        runCurrent()
        first.join(); next.await()
        assertTrue(first.isCancelled)
        assertTrue(nextRan)
        assertEquals(1, shadowService.gesturesDispatched.size)
    }

    @Test fun cancelledGestureWithoutCallbackHasBoundedCleanupAndDoesNotResend() = runTest {
        val manager = ScreenControlLeaseManager({ 1_000_000L + testScheduler.currentTime }, testScheduler.timeSource)
        var nextRan = false
        val first = launch {
            manager.withLease("first", 1_060_000, {}) {
                runtime.gesture(listOf(10 to 20, 50 to 80), 400, runtime.generation(), dispatch())
            }
        }
        runCurrent()
        val next = async { manager.withLease("next", 1_060_000, {}) { nextRan = true } }
        runCurrent()
        first.cancel()
        runCurrent()
        advanceTimeBy(1_899); runCurrent()
        assertFalse(nextRan)
        advanceTimeBy(1); runCurrent()
        first.join(); next.await()
        assertTrue(nextRan)
        assertEquals(1, shadowService.gesturesDispatched.size)
    }

    @Test fun missingGestureCallbackProducesUnknownOutcomeWithoutRetry() = runTest {
        val request = async { runCatching { runtime.gesture(listOf(10 to 20, 50 to 80), 100, runtime.generation(), dispatch()) } }
        runCurrent()
        advanceTimeBy(1601)
        runCurrent()
        assertEquals("SCREEN_ACTION_OUTCOME_UNKNOWN", (request.await().exceptionOrNull() as ScreenOperationException).code)
        assertEquals(1, shadowService.gesturesDispatched.size)
    }

    @Test fun revocationAfterDragHoldPreservesUnknownOutcomeAndDoesNotMove() = runTest {
        var checks = 0
        val request = async { runCatching {
            runtime.gesture(listOf(10 to 20, 50 to 80), 800, runtime.generation(), dispatch(before = {
                if (++checks > 1) throw ScreenAuthorizationException("SCREEN_SESSION_EXPIRED")
            }), drag = true)
        } }
        runCurrent()
        val hold = shadowService.gesturesDispatched.single()
        hold.callback().onCompleted(hold.description())
        runCurrent()
        assertEquals("SCREEN_ACTION_OUTCOME_UNKNOWN", (request.await().exceptionOrNull() as ScreenOperationException).code)
        assertEquals(1, shadowService.gesturesDispatched.size)
    }

    @Test fun 拖拽首段完成且下一段派发前锁屏时仍保留未知() = runTest {
        val leases = ScreenControlLeaseManager({ 1_000_000L }, testScheduler.timeSource)
        val confirmation = ScreenEffectConfirmation()
        val keyguard = RuntimeEnvironment.getApplication().getSystemService(KeyguardManager::class.java)
        var fences = 0
        val request = async { runCatching {
            leases.withLease("drag-locked-after-hold", 1_060_000L, {}, recordDispatch = {
                if (++fences == 2) Shadow.extract<ShadowKeyguardManager>(keyguard).setKeyguardLocked(true)
            }, effectConfirmation = confirmation) { lease ->
                val dispatch = ScreenDispatch(
                    dispatch = { refreshTarget, checkTarget, submit ->
                        lease.dispatchSystemEffect(refreshSystemTarget = refreshTarget, finalSystemCheck = checkTarget, submit = submit)
                    },
                    confirm = lease::confirmSystemEffect,
                )
                runtime.gesture(listOf(10 to 20, 50 to 80), 800, runtime.generation(), dispatch, drag = true)
            }
        } }
        runCurrent()
        val hold = shadowService.gesturesDispatched.single()
        hold.callback().onCompleted(hold.description())
        runCurrent()

        assertEquals(2, fences)
        assertEquals("SCREEN_ACTION_OUTCOME_UNKNOWN", (request.await().exceptionOrNull() as? ScreenOperationException)?.code)
        assertEquals(1, shadowService.gesturesDispatched.size)
        assertFalse(confirmation.isConfirmed)
    }

    @Test fun disconnectRevokesAvailabilityAndNotifiesLocalAuthority() {
        var revocations = 0
        val subscription = ScreenAccessibilityConnection.addDisconnectListener { revocations++ }
        try {
            ScreenAccessibilityConnection.disconnect(service)
            assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", runtime.availability())
            assertEquals(1, revocations)
        } finally { subscription.close() }
    }

    @Suppress("DEPRECATION")
    @Test fun interruptionRevokesLocalLeaseButKeepsSystemBoundServiceForNewConsent() {
        val authorization = ScreenLocalAuthorization()
        val binding = ScreenAuthorizationBinding("account", "pairing", ControlRevision(1uL, 1uL, 1uL, 1uL))
        val subscription = ScreenAccessibilityConnection.addDisconnectListener { authorization.revoke() }
        try {
            val previous = authorization.start(binding, setOf(ScreenPermission.READ), ttlMillis = 10_000)
            val generation = runtime.generation()
            service.onInterrupt()
            assertTrue(runtime.generation() > generation)
            assertEquals("SCREEN_SESSION_REQUIRED", authorization.status(binding).denialCode)
            assertSame(service, ScreenAccessibilityConnection.service)
            assertNull(runtime.availability())

            // No second onServiceConnected callback or Android permission toggle:
            // only new explicit local consent can establish the next screen lease.
            val renewed = authorization.start(binding, setOf(ScreenPermission.READ), ttlMillis = 10_000)
            assertNotEquals(previous.sessionId, renewed.sessionId)
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            try { service.onAccessibilityEvent(event) } finally { event.recycle() }
            assertEquals(renewed.sessionId, authorization.requirePermission(binding, ScreenPermission.READ).sessionId)
            assertNull(runtime.availability())
        } finally { subscription.close(); authorization.close() }
    }
}

/** Real runtime regression: revoke between the fresh node's refresh and native action. */
@Implements(AccessibilityNodeInfo::class)
class RefreshRevokingNodeShadow : ShadowAccessibilityNodeInfo() {
    companion object { var afterRefresh: (() -> Unit)? = null }
    @Implementation
    protected override fun refresh(): Boolean = super.refresh().also { afterRefresh?.invoke() }
}

@Implements(AccessibilityService::class)
class ScrollCacheServiceShadow : ShadowAccessibilityService() {
    var cacheClears = 0
        private set

    @Implementation
    protected fun clearCache(): Boolean {
        cacheClears++
        return true
    }
}

/** 测试中每次读取返回独立窗口副本，与系统实际交付行为一致。 */
@Implements(AccessibilityService::class)
class SnapshotWindowServiceShadow : ShadowAccessibilityService() {
    var failClear = false
    var onCacheClear: ((Int) -> Unit)? = null
    var cacheClears = 0
        private set

    @Implementation
    protected override fun getWindows(): List<AccessibilityWindowInfo> =
        super.getWindows().map { AccessibilityWindowInfo.obtain(it) }

    @Implementation
    protected fun clearCache(): Boolean {
        if (failClear) throw IllegalStateException("模拟缓存刷新失败")
        cacheClears++
        onCacheClear?.invoke(cacheClears)
        return true
    }
}
