package com.openandroidintelligence.screen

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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityNodeInfo
import org.robolectric.shadows.ShadowAccessibilityRecord
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowAccessibilityWindowInfo
import org.robolectric.util.ReflectionHelpers

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class ScreenSnapshotFixture {
    protected lateinit var service: ScreenAccessibilityService
    protected lateinit var shadowService: ShadowAccessibilityService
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

    protected fun installTargetWindow(packageName: String = TARGET_PACKAGE, bounds: Rect = Rect(0, 0, 100, 200),
        active: Boolean = true, focused: Boolean = true, withOverlay: Boolean = false) {
        val target = window(TARGET_WINDOW_ID, AccessibilityWindowInfo.TYPE_APPLICATION,
            active = active, focused = focused, packageName = packageName, bounds = bounds)
        val overlay = if (withOverlay) listOf(window(OVERLAY_WINDOW_ID, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            active = false, focused = false, packageName = service.packageName)) else emptyList()
        shadowService.setWindows(listOf(target) + overlay)
    }

    protected fun installTargetAndOverlayWindows() = installTargetWindow(withOverlay = true)

    private fun AccessibilityNodeInfo.simulateMissingChild() {
        // 空槽模拟系统报告有子节点，却无法读取该节点。
        ReflectionHelpers.setField(Shadow.extract<ShadowAccessibilityNodeInfo>(this), "children",
            listOf<AccessibilityNodeInfo?>(null))
    }

    private fun speedLabel(bounds: Rect, speed: String) =
        AccessibilityNodeInfo.obtain().apply {
            packageName = SYSTEM_UI
            className = "android.widget.TextView"
            viewIdResourceName = "$SYSTEM_UI:id/network_speed_contentview"
            text = speed
            isVisibleToUser = true
            setBoundsInScreen(bounds)
            // 事件来源独立持有窗口 ID，窗口枚举回收窗口对象后仍能识别来源。
            ReflectionHelpers.setField(this, "mWindowId", STATUS_BAR_WINDOW_ID)
        }

    protected fun installTargetAndStatusBarWindows(speed: String, missingChild: Boolean,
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
            if (missingChild) simulateMissingChild()
        }
        val bounds = Rect(0, 0, 100, 10)
        val label = speedLabel(bounds, speed)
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
            simulateMissingChild()
        }
        shadowService.setWindows(windows)
        return label
    }

    protected fun window(id: Int, type: Int, active: Boolean, focused: Boolean, packageName: String?,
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

    protected fun dispatchNetworkSpeedText(label: AccessibilityNodeInfo) =
        dispatchStatusEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, label, AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT)

    protected fun dispatchStatusEvent(eventType: Int, label: AccessibilityNodeInfo, changeTypes: Int = 0) {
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

    protected fun dispatchWindowsChanged(windowId: Int = 0, packageName: String? = null) =
        dispatchEvent(AccessibilityEvent.TYPE_WINDOWS_CHANGED, packageName, windowId)

    protected fun dispatchEvent(type: Int, packageName: String?, windowId: Int = 0) {
        val event = AccessibilityEvent.obtain(type)
        event.packageName = packageName
        Shadow.extract<ShadowAccessibilityRecord>(event).setWindowId(windowId)
        try { service.onAccessibilityEvent(event) } finally { event.recycle() }
    }

    protected fun unownedFrameSource() = SomFrameSource { snapshot ->
        val bitmap = Bitmap.createBitmap(snapshot.display.widthPixels, snapshot.display.heightPixels, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.BLUE) }
        SomFrame(bitmap, SystemClock.uptimeMillis(), snapshot.display,
            ScreenBounds(0, 0, snapshot.display.widthPixels, snapshot.display.heightPixels), true)
    }

    protected fun request(id: String) = ControlAccessBinding(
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

    protected fun snapshotId(result: PhoneControlResult): String =
        (result.result.values.getValue("snapshotId") as ControlValue.Text).value

    protected fun gestureContext(): Context {
        val application = RuntimeEnvironment.getApplication()
        val manager = object : WindowManager by application.getSystemService(WindowManager::class.java) {
            override fun getMaximumWindowMetrics() = WindowMetrics(Rect(0, 0, 100, 200), WindowInsets.CONSUMED)
        }
        return object : ContextWrapper(application) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.WINDOW_SERVICE) manager else super.getSystemService(name)
        }
    }

    protected fun realScreenPort(
        context: Context = RuntimeEnvironment.getApplication(),
        frameSource: SomFrameSource = unownedFrameSource(),
    ): NativePhoneScreen = NativePhoneScreen(
        context,
        AndroidScreenBackend(AndroidAccessibilityRuntime(context)),
        frameSource,
    )

    protected suspend fun assertTapStale(port: NativePhoneScreen, request: PhoneExecutionContext, snapshotId: String) {
        try {
            port.execute(request, ControlOperation.Screen(snapshotId, ScreenAction.Global("back")), {}, { true })
            fail("真实目标或未知窗口变化后，旧快照必须返回 SNAPSHOT_STALE")
        } catch (failure: ControlRequestException) {
            assertEquals("SNAPSHOT_STALE", failure.code)
        }
    }

    protected inner class GenerationBackend(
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
            return dispatch.perform(checkTarget = {}) { effects += action; true }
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

    protected companion object {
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
