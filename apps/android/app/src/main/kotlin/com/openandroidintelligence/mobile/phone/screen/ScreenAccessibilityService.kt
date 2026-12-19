/* Adapted from HermesAccessibilityService.kt, Hermes Relay da782a8d.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowMetrics
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenHostRegistry
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry

/** The system binds this service only after the user enables it in Android Settings. */
class ScreenAccessibilityService : AccessibilityService() {
    private var overlay: PhoneControlOverlay? = null
    private var overlayWindows: LocalOverlayWindowObserver? = null
    private var nativeScreen: NativePhoneScreen? = null
    override fun onServiceConnected() {
        super.onServiceConnected()
        overlay?.close()
        ScreenAccessibilityConnection.connect(this)
        val windowManager = getSystemService(WindowManager::class.java)
        val observer = LocalOverlayWindowObserver(windowManager) { id ->
            if (ScreenAccessibilityConnection.service === this) ScreenAccessibilityConnection.overlayDetached(id)
        }
        overlayWindows = observer
        overlay = PhoneControlOverlay(this, observer).also { PhoneLocalControlUiRegistry.current = it }
        val screen = NativePhoneScreen(this)
        nativeScreen = screen
        NativePhoneScreenRegistry.current = screen
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || ScreenAccessibilityConnection.service !== this) return
        // 只保留窗口 ID、类型、状态和包名等失效判定所需信息，不保留事件源或界面文本。
        ScreenAccessibilityConnection.onWindowEvent(event.eventType, event.packageName?.toString(), event.windowId,
            isStatusTextEvent = event::isNetworkSpeedTextEvent, isStatusSubtreeEvent = event::isStatusBarSubtreeEvent,
            isPassiveStatusEvent = event::isPassiveStatusPresentationEvent) {
            ScreenAccessibilityConnection.observeWindows(this)
        }
    }

    override fun onInterrupt() { ScreenAccessibilityConnection.interrupt(this) }
    override fun onUnbind(intent: Intent?): Boolean {
        releaseOwnedResources()
        ScreenAccessibilityConnection.disconnect(this)
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        releaseOwnedResources()
        ScreenAccessibilityConnection.disconnect(this)
        super.onDestroy()
    }

    internal fun attachedOverlayWindowId(): Int? = overlayWindows?.attachedWindowId()

    private fun releaseOwnedResources() {
        overlay?.close()
        overlay = null
        overlayWindows = null
        nativeScreen?.let { own ->
            own.stop()
            if (NativePhoneScreenRegistry.current === own) {
                NativePhoneScreenRegistry.current = null
            }
        }
        nativeScreen = null
    }
}

/** 从本服务交给窗口管理器的 View 读取窗口 ID，供根节点暂不可读时复核身份。 */
internal class LocalOverlayWindowObserver(
    private val system: WindowManager,
    private val onDetached: (Int) -> Unit,
) : WindowManager by system {
    private var registeredView: View? = null
    private var registeredWindowId: Int? = null

    // Kotlin 接口委托只转发抽象方法。系统窗口尺寸是 Java 默认方法，必须取实际管理器的实现。
    override fun getMaximumWindowMetrics(): WindowMetrics = system.maximumWindowMetrics
    override fun getCurrentWindowMetrics(): WindowMetrics = system.currentWindowMetrics

    override fun addView(view: View, params: ViewGroup.LayoutParams) {
        system.addView(view, params)
        if (params is WindowManager.LayoutParams && params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY) {
            registeredView = view
            registeredWindowId = null
        }
    }

    fun attachedWindowId(): Int? {
        val view = registeredView?.takeIf { it.isAttachedToWindow } ?: return null
        registeredWindowId?.let { return it }
        return screenOr(null) {
            val node = view.createAccessibilityNodeInfo()
            try { node.windowId.takeIf { it in 0 until Int.MAX_VALUE } }
            finally { recycleWindowInfo(node) }
        }.also { registeredWindowId = it }
    }

    override fun removeViewImmediate(view: View) {
        val owned = registeredView === view
        val id = if (owned) attachedWindowId() ?: registeredWindowId else null
        system.removeViewImmediate(view)
        if (owned) {
            registeredView = null
            registeredWindowId = null
            id?.let(onDetached)
        }
    }
}

/** Process lifetime only; feedback interruption and binding loss invalidate local screen grants. */
object ScreenAccessibilityConnection {
    @Volatile private var reference = WeakReference<ScreenAccessibilityService>(null)
    private val sequence = AtomicLong()
    private val controlSequence = AtomicLong()
    private val foregroundSequence = AtomicLong()
    private val layoutChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val layoutEvents: kotlinx.coroutines.flow.StateFlow<Long> get() = layoutChanges
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val windowStateLock = Any()
    private var snapshotTargets: List<ScreenWindowState>? = null
    private var snapshotNetworkSpeedWindows = emptySet<Int>()
    private data class StatusBarSnapshot(val targets: List<ScreenWindowState>, val ids: Set<Int>)
    private var verifiedStatusBars: StatusBarSnapshot? = null
    private var observedAuxiliary: Set<ScreenWindowState>? = emptySet()
    private var detachedOverlayId: Int? = null

    /** 窗口移除事件可能在窗口已离开系统列表后才送达。仅保留本机刚卸下的那个窗口的 ID。 */
    internal fun overlayDetached(windowId: Int) {
        if (windowId !in 0 until Int.MAX_VALUE) return
        synchronized(windowStateLock) { detachedOverlayId = windowId }
    }
    internal val generation: Long get() = sequence.get()
    internal val controlGeneration: Long get() = controlSequence.get()
    internal val foregroundGeneration: Long get() = foregroundSequence.get()
    internal val service: ScreenAccessibilityService?
        get() = reference.get()?.takeIf { ScreenHostRegistry.accessibilityConnected.value }
    internal fun changed(eventType: Int? = null, deferControlCheck: Boolean = false, deferForegroundCheck: Boolean = deferControlCheck) {
        sequence.incrementAndGet()
        if (!deferControlCheck) controlSequence.incrementAndGet()
        if (!deferForegroundCheck) foregroundSequence.incrementAndGet()
        when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> layoutChanges.value += 1
        }
    }
    internal fun connect(service: ScreenAccessibilityService) {
        reference = WeakReference(service)
        clearWindowState()
        ScreenHostRegistry.setAccessibilityConnected(true)
        changed()
    }
    internal fun interrupt(service: ScreenAccessibilityService) {
        if (reference.get() !== service) return
        // Android interrupts accessibility feedback without necessarily unbinding
        // the service. Revoke the local lease and stale references, retain the
        // system-bound instance for a later explicit local authorization.
        clearWindowState()
        changed()
        notifyDisconnected()
    }
    internal fun disconnect(service: ScreenAccessibilityService) {
        val current = reference.get()
        if (current != null && current !== service) return
        reference.clear()
        ScreenHostRegistry.setAccessibilityConnected(false)
        clearWindowState()
        changed()
        notifyDisconnected()
    }
    private fun notifyDisconnected() {
        listeners.forEach { listener -> screenOr(Unit, listener) }
    }

    /** Called for feedback interruption as well as an actual service disconnect. */
    fun addDisconnectListener(listener: () -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    /** 快照成功后记录与业务树同次枚举的完整窗口指纹；缺失时不建立乐观基线。 */
    internal fun noteSnapshotWindows(businessWindowCount: Int, observed: ObservedWindows?,
        networkSpeedWindows: Set<Int> = emptySet(), statusBarWindows: Set<Int> = emptySet()) {
        if (service == null) return
        if (Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) {
            val rootlessOverlays = observed?.auxiliary?.count { it.packageName == null } ?: 0
            Log.d(SCREEN_TRACE, "SNAPSHOT generation=$generation foregroundGeneration=$foregroundGeneration windows=$businessWindowCount " +
                "fingerprint=${observed != null} rootlessOwned=$rootlessOverlays")
        }
        synchronized(windowStateLock) {
            snapshotTargets = observed?.targets
            observedAuxiliary = observed?.auxiliary
            snapshotNetworkSpeedWindows = networkSpeedWindows
            // 不完整的读树不参与状态栏身份判定。之后的事件仍须用实测窗口拓扑佐证。
            if (observed != null) {
                if (statusBarWindows.isNotEmpty()) verifiedStatusBars = StatusBarSnapshot(observed.targets, statusBarWindows)
                else if (verifiedStatusBars?.targets != observed.targets) verifiedStatusBars = null
            }
        }
    }

    internal fun onWindowEvent(
        eventType: Int,
        eventPackage: String?,
        windowId: Int,
        isStatusTextEvent: () -> Boolean = { false },
        isStatusSubtreeEvent: () -> Boolean = { false },
        isPassiveStatusEvent: () -> Boolean = { false },
        observe: () -> ObservedWindows?,
    ) {
        val foreign = isForeignContent(eventType, eventPackage)
        val observed = if (shouldObserve(eventPackage, windowId, foreign)) observe() else null
        val statusWindow = observed?.targets?.any { it.id == windowId && it.isStatusBar() } == true
        val statusText = statusWindow && isStatusTextEvent()
        if (!requiresInvalidation(eventType, eventPackage, windowId, observed, statusText)) {
            // 已核实的状态栏叶文字只推进捕获代次，使旧帧和截断快照过期。
            if (statusText) changed(deferControlCheck = true)
            return
        }
        val (deferControl, deferForeground) = if (statusWindow) {
            statusBarChecks(windowId, observed, statusText, isStatusSubtreeEvent, isPassiveStatusEvent)
        } else false to false
        val deferred = deferControl || deferForeground
        traceRecheck(observed, statusWindow, deferred)
        if (!deferred) invalidateSnapshot(foreign, windowId)
        changed(eventType, deferControlCheck = deferControl, deferForegroundCheck = deferred)
    }

    private fun traceRecheck(observed: ObservedWindows?, statusWindow: Boolean, deferred: Boolean) {
        if (observed != null && Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) {
            Log.d(SCREEN_TRACE, "EVENT_RECHECK statusWindow=$statusWindow deferForeground=$deferred")
        }
    }

    private fun invalidateSnapshot(foreign: Boolean, windowId: Int) = synchronized(windowStateLock) {
        snapshotTargets = null
        observedAuxiliary = null
        snapshotNetworkSpeedWindows = emptySet()
        verifiedStatusBars = null
        if (foreign && detachedOverlayId == windowId) detachedOverlayId = null
    }

    private fun isForeignContent(type: Int, source: String?) =
        type != AccessibilityEvent.TYPE_WINDOWS_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            source != null && source != SYSTEM_UI && source != service?.packageName

    private fun shouldObserve(eventPackage: String?, windowId: Int, foreign: Boolean) = synchronized(windowStateLock) {
        // 曾卸载的另一个窗口可能已被第三方复用，有待核实的 ID 时仍检查归属。
        val otherDetachedWindow = detachedOverlayId?.let { it != windowId } == true
        val statusEventWithBaseline = eventPackage == SYSTEM_UI && verifiedStatusBars != null
        (snapshotTargets != null || statusEventWithBaseline) && (!foreign || otherDetachedWindow)
    }

    /** 系统可能同时上报网速文字和状态栏根变化。取帧仍须失效，操控执行前重新读全量快照比对。 */
    private fun statusBarChecks(windowId: Int, observed: ObservedWindows?, statusText: Boolean,
        subtree: () -> Boolean, passive: () -> Boolean): Pair<Boolean, Boolean> {
        val (knownSpeedBar, knownStatusBar) = synchronized(windowStateLock) {
            val knownSpeed = snapshotTargets == observed?.targets && windowId in snapshotNetworkSpeedWindows
            val knownBar = verifiedStatusBars?.let { it.targets == observed?.targets && windowId in it.ids } == true
            knownSpeed to knownBar
        }
        val knownSubtree = (knownSpeedBar || knownStatusBar) && subtree()
        val control = knownSpeedBar && knownSubtree
        val foreground = knownStatusBar && (statusText || knownSubtree || passive())
        return control to foreground
    }

    /**
     * TYPE_WINDOWS_CHANGED 不保证带有效包名或窗口 ID，必须用当前窗口列表判定。
     * 只有快照目标完全未变，且自家浮层/临时窗口状态确实发生增删时才不失效。
     */
    internal fun requiresInvalidation(
        eventType: Int,
        eventPackage: String?,
        windowId: Int,
        observed: ObservedWindows?,
        statusText: Boolean = false,
    ): Boolean {
        val observedEvent = observed?.let { WindowEvent(eventType, eventPackage, windowId, it, service?.packageName) }
        return synchronized(windowStateLock) {
            if (observedEvent == null) {
                observedAuxiliary = null
                return@synchronized true
            }
            observedEvent.invalidates(statusText)
        }
    }

    /** 在同一把锁内比较本次事件和上次快照，并推进辅助窗口基线。 */
    private class WindowEvent(
        val type: Int, val packageName: String?, val id: Int, val observed: ObservedWindows, val servicePackage: String?,
    ) {
        private val targetEvent = observed.targets.any { it.id == id }
        private val liveOverlay = id in observed.ownOverlayIds
        private val windowsChanged = type == AccessibilityEvent.TYPE_WINDOWS_CHANGED

        private fun isOwnedOverlay(detached: Boolean) = !targetEvent && (liveOverlay || detached) &&
            (windowsChanged || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
                packageName == null || packageName == servicePackage)

        private fun isAuxiliaryChange(changed: Boolean, previous: Set<ScreenWindowState>?) =
            windowsChanged && !targetEvent && changed && (id !in 1 until Int.MAX_VALUE ||
                previous?.any { it.id == id } == true || observed.auxiliary.any { it.id == id })

        fun invalidates(statusText: Boolean): Boolean {
            val detachedOverlay = detachedOverlayId == id
            val ownedOverlayEvent = isOwnedOverlay(detachedOverlay)
            val previousAuxiliary = observedAuxiliary
            val targetUnchanged = snapshotTargets == observed.targets
            val auxiliaryChanged = previousAuxiliary != null && previousAuxiliary != observed.auxiliary
            val auxiliaryEvent = isAuxiliaryChange(auxiliaryChanged, previousAuxiliary)
            observedAuxiliary = observed.auxiliary
            // 只有完整业务树中核实过的网速窗口才可豁免操控代次和布局事件。
            val verifiedStatusText = statusText && id in snapshotNetworkSpeedWindows
            val invalidate = !targetUnchanged || !(ownedOverlayEvent || auxiliaryEvent || verifiedStatusText)
            if (snapshotTargets != null && Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) {
                val rootlessTargets = observed.targets.count { it.packageName == null }
                val rootlessOverlays = observed.auxiliary.count { it.packageName == null }
                Log.d(SCREEN_TRACE, "WINDOW_EVENT type=$type sameTargets=$targetUnchanged ownedOverlay=$ownedOverlayEvent " +
                    "liveOverlay=$liveOverlay detachedOverlay=$detachedOverlay auxiliaryChanged=$auxiliaryChanged " +
                    "rootlessOwned=$rootlessOverlays rootlessTargets=$rootlessTargets statusText=$verifiedStatusText invalidate=$invalidate")
            }
            return invalidate
        }
    }

    /** 读取当前窗口的保守指纹。无法正常枚举时按未知事件失效。 */
    internal fun observeWindows(activeService: ScreenAccessibilityService): ObservedWindows? = screenOr(null) {
        val current = activeService.windows.orEmpty()
        val states = try {
            current.map { window ->
                val root = screenOr(null) { window.root }
                try { window.snapshotState(root?.packageName?.toString()) }
                finally { root?.let(::recycleWindowInfo) }
            }
        } finally {
            current.forEach(::recycleWindowInfo)
        }
        classifyWindows(activeService, states)
    }

    /** 快照和事件共用浮层判定。根为空时只使用本服务已知的确切窗口 ID。 */
    internal fun classifyWindows(activeService: ScreenAccessibilityService, states: List<ScreenWindowState>): ObservedWindows {
        val ownPackage = activeService.packageName
        val attachedId = activeService.attachedOverlayWindowId()
        return synchronized(windowStateLock) {
            if (service !== activeService) return@synchronized buildObservedWindows(states, ownPackage)
            val detachedId = detachedOverlayId
            if (detachedId != null && states.any { it.id == detachedId && !it.isCompatibleOwnOverlay(ownPackage) }) {
                detachedOverlayId = null
            }
            val knownIds = observedAuxiliary.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .mapTo(mutableSetOf()) { it.id }
            attachedId?.let(knownIds::add)
            detachedOverlayId?.let(knownIds::add)
            buildObservedWindows(states, ownPackage, knownIds)
        }
    }

    private fun clearWindowState() {
        synchronized(windowStateLock) {
            snapshotTargets = null
            snapshotNetworkSpeedWindows = emptySet()
            verifiedStatusBars = null
            observedAuxiliary = emptySet()
            detachedOverlayId = null
        }
    }
}

/** 显式启用的本机诊断只记事件分类和代次，不记录界面正文、包名或坐标。 */
internal const val SCREEN_TRACE = "OAI-Screen-Trace"

/** 拒绝阶段只使用本机固定枚举，不携带快照、目标、用户数据或异常正文。 */
internal enum class ScreenRejection {
    REFERENCE, FINAL_REFERENCE, REFRESH, FINAL_FOCUS, CACHE, FRAME_CHANGE, MISSING_WINDOW, WINDOW_PROTECTION,
    INCOMPLETE_FOREGROUND, UNKNOWN_WINDOW, INVALID_EDGE, INVALID_ROOT, EDGE_OVERFLOW, CHILD_READ, OPAQUE_MASK;

    fun trace() {
        if (ScreenAccessibilityConnection.service != null && Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) {
            Log.d(SCREEN_TRACE, "REJECT stage=$name")
        }
    }
}

internal data class ScreenWindowState(
    val id: Int,
    val type: Int,
    val layer: Int,
    val active: Boolean,
    val focused: Boolean,
    val bounds: ScreenBounds,
    val packageName: String?,
)

internal data class ObservedWindows(
    val targets: List<ScreenWindowState>,
    val auxiliary: Set<ScreenWindowState>,
    val ownOverlayIds: Set<Int>,
)

internal fun buildObservedWindows(
    states: List<ScreenWindowState>,
    ownPackage: String,
    knownOverlayIds: Set<Int> = emptySet(),
): ObservedWindows {
    val targets = ArrayList<ScreenWindowState>()
    val auxiliary = LinkedHashSet<ScreenWindowState>()
    val ownOverlayIds = LinkedHashSet<Int>()
    for (state in states) {
        val ownOverlay = state.isCompatibleOwnOverlay(ownPackage) && (state.packageName == ownPackage || state.id in knownOverlayIds)
        val ownTransientWindow = state.type == AccessibilityWindowInfo.TYPE_SYSTEM && !state.active && !state.focused &&
            state.packageName == ownPackage
        if (ownOverlay || ownTransientWindow) auxiliary += state else targets += state
        if (ownOverlay) ownOverlayIds += state.id
    }
    return ObservedWindows(
        targets = targets.sortedBy { it.id },
        auxiliary = auxiliary.toSet(),
        ownOverlayIds = ownOverlayIds.toSet(),
    )
}

private fun ScreenWindowState.isStatusBar(): Boolean = isStatusBarWindow(type, packageName, bounds, active, focused)

private fun ScreenWindowState.isCompatibleOwnOverlay(ownPackage: String): Boolean =
    type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && id in 0 until Int.MAX_VALUE &&
        (packageName == null || packageName == ownPackage)

internal fun AccessibilityWindowInfo.snapshotState(packageName: String?): ScreenWindowState {
    val rect = Rect()
    getBoundsInScreen(rect)
    return ScreenWindowState(id, type, layer, isActive, isFocused,
        ScreenBounds(rect.left, rect.top, rect.right, rect.bottom), packageName)
}

@Suppress("DEPRECATION")
internal fun recycleWindowInfo(value: AccessibilityWindowInfo) =
    recycleAccessibilityResource("SCREEN_WINDOW_RECYCLE_FAILED", value::recycle)

@Suppress("DEPRECATION")
internal fun recycleWindowInfo(value: AccessibilityNodeInfo) =
    recycleAccessibilityResource("SCREEN_NODE_RECYCLE_FAILED", value::recycle)

/** 兼容旧版 Android 对重复回收抛出的状态异常，诊断只记录固定分类。 */
private inline fun recycleAccessibilityResource(failureCode: String, recycle: () -> Unit) {
    try {
        recycle()
    } catch (failure: IllegalStateException) {
        if (failure is CancellationException) throw failure
        Log.w("ScreenAccessibility", failureCode)
    }
}
