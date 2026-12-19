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
        ScreenAccessibilityConnection.onWindowEvent(event)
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
    private val layoutChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val layoutEvents: kotlinx.coroutines.flow.StateFlow<Long> get() = layoutChanges
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val windowStateLock = Any()
    private var observedWindows: ObservedWindows? = null
    private var detachedOverlayId: Int? = null

    /** 窗口移除事件可能在窗口已离开系统列表后才送达。仅保留本机刚卸下的那个窗口的 ID。 */
    internal fun overlayDetached(windowId: Int) {
        if (windowId !in 0 until Int.MAX_VALUE) return
        synchronized(windowStateLock) { detachedOverlayId = windowId }
    }
    internal val generation: Long get() = sequence.get()
    internal val service: ScreenAccessibilityService?
        get() = reference.get()?.takeIf { ScreenHostRegistry.accessibilityConnected.value }
    /** 只有授权生命周期、前台切换和无法归属的窗口事件才会撤销已选目标。 */
    internal fun changed(eventType: Int? = null) {
        sequence.incrementAndGet()
        if (eventType != null) layoutChanges.value += 1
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

    internal fun noteSnapshotWindows(observed: ObservedWindows?) {
        if (service == null) return
        synchronized(windowStateLock) { observedWindows = observed }
    }

    /** 内容事件用于等待页面稳定。即将执行的动作和截图会自行核对真实窗口、节点及覆盖范围。 */
    internal fun onWindowEvent(event: AccessibilityEvent) {
        val type = event.eventType
        val id = event.windowId
        val previous = previousWindows(id) ?: return changed(type)
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            inspectTransition(previous, type, id)
            return
        }
        if (id in previous.ownOverlayIds || synchronized(windowStateLock) { detachedOverlayId == id }) return
        val source = previous.targets.singleOrNull { it.id == id }
        if (event.isPassword || source == null) changed(type)
        else if (source.active || source.focused) layoutChanges.value += 1
    }

    private fun previousWindows(id: Int): ObservedWindows? = synchronized(windowStateLock) {
        // 只认领卸载窗口自己的迟到事件。其他事件可能表示系统已复用号码。
        if (detachedOverlayId != id) detachedOverlayId = null
        observedWindows
    }

    private fun inspectTransition(previous: ObservedWindows, type: Int, id: Int) {
        val current = service?.let(::observeWindows)
        val pageChanged = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && previous.targets.any { it.active && it.id == id }
        if (current == null || pageChanged || !previous.sameForeground(current) || unknownTransition(previous, current, id)) {
            changed(type)
        }
        noteSnapshotWindows(current)
    }

    private fun unknownTransition(previous: ObservedWindows, current: ObservedWindows, id: Int): Boolean {
        if (previous != current || id in current.ownOverlayIds || synchronized(windowStateLock) { id == detachedOverlayId }) return false
        return current.targets.none { it.id == id }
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
            val knownIds = observedWindows?.auxiliary.orEmpty().filter { it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
                .mapTo(mutableSetOf()) { it.id }
            attachedId?.let(knownIds::add)
            detachedOverlayId?.let(knownIds::add)
            buildObservedWindows(states, ownPackage, knownIds)
        }
    }

    private fun clearWindowState() {
        synchronized(windowStateLock) {
            observedWindows = null
            detachedOverlayId = null
        }
    }
}

/** 显式启用的本机诊断只记事件分类和代次，不记录界面正文、包名或坐标。 */
internal const val SCREEN_TRACE = "OAI-Screen-Trace"

/** 拒绝阶段只使用本机固定枚举，不携带快照、目标、用户数据或异常正文。 */
internal enum class ScreenRejection {
    REFERENCE, FINAL_REFERENCE, CACHE, FRAME_CHANGE, MISSING_WINDOW, WINDOW_PROTECTION,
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
