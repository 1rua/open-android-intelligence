/* Adapted from ActionExecutor.kt, Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.content.Context
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class NativeNodeAction(val scrollsNode: Boolean = false) {
    CLICK, LONG_CLICK, SET_TEXT,
    SCROLL_FORWARD(true), SCROLL_BACKWARD(true), SCROLL_UP(true), SCROLL_DOWN(true), SCROLL_LEFT(true), SCROLL_RIGHT(true),
}

/** 业务树窗口与事件指纹必须来自同一次系统窗口枚举，但两者仍保持不同暴露范围。 */
internal data class ScreenWindowCapture(
    val windows: List<ScreenTreeWindow>,
    val observed: ObservedWindows?,
) {
    /** 只有本轮系统枚举中唯一活动、有焦点且有包名的应用窗可作为重叠滚动目标。 */
    fun activeApplicationWindow(): ScreenWindowState? {
        val active = windows.singleOrNull { it.window.active } ?: return null
        if (active.window.id !in 0 until Int.MAX_VALUE || active.window.type != AccessibilityWindowInfo.TYPE_APPLICATION ||
            !active.window.focused || active.packageName.isNullOrBlank()) return null
        return observed?.targets?.singleOrNull { it.active }?.takeIf { it.matches(active) }
    }
}

/** 系统动作入口提供最后一次目标复核，并在完整动作成功时确认。 */
internal class ScreenDispatch(
    private val dispatch: (refreshTarget: (() -> Unit)?, checkTarget: () -> Unit, submit: () -> Boolean) -> Boolean,
    val confirm: () -> Unit,
    val rechecksApplication: Boolean = false,
) {
    fun perform(refreshTarget: (() -> Unit)? = null, checkTarget: () -> Unit, submit: () -> Boolean): Boolean =
        dispatch(refreshTarget, checkTarget, submit)
}

internal interface ScreenRuntime {
    fun availability(): String?
    fun generation(): Long
    fun controlGeneration(): Long = generation()
    fun foregroundGeneration(): Long = generation()
    fun supportsWindowRefresh(): Boolean = false
    fun freshControlWindows(): ScreenWindowCapture = throw ScreenOperationException("SCREEN_STALE_REFERENCE")
    fun freshControlTopology(): ObservedWindows = throw ScreenOperationException("SCREEN_STALE_REFERENCE")
    fun display(): ScreenDisplay
    fun windows(): ScreenWindowCapture
    fun windowsForDisplaySom(protection: LocalUiCaptureProtection): ScreenWindowCapture =
        throw ScreenOperationException("SCREEN_REDACTION_UNPROVABLE")
    fun requireCurrentApplicationWindow(expected: ScreenWindowState) {
        val captured = windows()
        try { if (captured.activeApplicationWindow() != expected) throw ScreenOperationException("SCREEN_STALE_REFERENCE") }
        finally { captured.windows.forEach { it.root.close() } }
    }
    fun nodeAction(expected: ScreenNode, action: NativeNodeAction, text: String?, generation: Long, dispatch: ScreenDispatch,
        applicationWindow: ScreenWindowState? = null): Boolean
    suspend fun gesture(points: List<Pair<Int, Int>>, durationMs: Long, generation: Long, dispatch: ScreenDispatch, drag: Boolean = false): Boolean
    fun global(action: String, generation: Long, dispatch: ScreenDispatch): Boolean
    fun launch(packageName: String, generation: Long, dispatch: ScreenDispatch): Boolean
}

/**
 * Native Android implementation. Callers own OAI local grants; beforeDispatch rechecks
 * them immediately before every system effect and before returning screen content.
 */
class AndroidScreenBackend internal constructor(private val runtime: ScreenRuntime) : ScreenBackend {
    constructor(context: Context) : this(AndroidAccessibilityRuntime(context.applicationContext))
    private val reader = ScreenTreeReader()
    private val actionLock = Mutex()
    private data class Capture(val tree: ScreenTreeReader.Observation, val generation: Long, val activeApplication: ScreenWindowState?,
        val observed: ObservedWindows?, val statusBars: List<ScreenWindowState>)

    override fun availability(): String? = runtime.availability()

    internal fun captureGeneration(): Long = runtime.generation()

    override fun read(query: ScreenReadQuery): ScreenSnapshot = reader.select(capture().tree.snapshot, query)

    internal fun readForDisplaySom(query: ScreenReadQuery, protection: LocalUiCaptureProtection): ScreenSnapshot =
        reader.select(capture { runtime.windowsForDisplaySom(protection) }.tree.snapshot, query)

    private fun capture(
        dragSelection: Map<String, Boolean> = emptyMap(),
        readWindows: () -> ScreenWindowCapture = runtime::windows,
    ): Capture {
        ready()
        val generation = runtime.generation()
        val controlGeneration = runtime.controlGeneration()
        val foregroundGeneration = runtime.foregroundGeneration()
        val display = runtime.display()
        val windowCapture = readWindows()
        val windows = windowCapture.windows
        try {
            if (windows.isEmpty()) throw ScreenOperationException("SCREEN_WINDOW_UNAVAILABLE")
            // 包名和窗口号取自同一活动业务窗。系统保留的动态窗口号也无法指明本次快照的目标。
            val active = windows.singleOrNull { it.window.active }?.takeIf {
                !it.packageName.isNullOrBlank() && it.window.id in 0 until Int.MAX_VALUE
            }
            // 整体快照仍要求所有业务窗口身份可核对。单独的前台滚动证明只使用当前应用窗。
            val observed = windowCapture.observed?.takeIf { observed ->
                observed.targets.none { it.packageName.isNullOrBlank() } && observed.matchesBusinessWindows(windows)
            }
            val activeApplication = windowCapture.activeApplicationWindow()
            val statusBars = observed?.targets.orEmpty().filter {
                isStatusBarWindow(it.type, it.packageName, it.bounds, it.active, it.focused)
            }
            val tree = reader.observe(windows, display, generation, active?.packageName, active?.window?.id,
                controlGeneration.takeIf { observed != null },
                foregroundGeneration.takeIf { runtime.supportsWindowRefresh() && activeApplication != null && statusBars.isNotEmpty() },
                observed?.targets.orEmpty(), dragSelection)
            if (runtime.generation() != generation || runtime.display() != display) throw ScreenOperationException("SCREEN_CHANGED")
            ready()
            val verifiedStatusBars = statusBars.filter { it.id in tree.verifiedStatusBarIds }
            ScreenAccessibilityConnection.noteSnapshotWindows(windows.size, observed, tree.networkSpeedWindowIds, tree.verifiedStatusBarIds)
            if (runtime.generation() != generation) throw ScreenOperationException("SCREEN_CHANGED")
            return Capture(tree, generation, activeApplication, observed, verifiedStatusBars)
        } catch (failure: ScreenOperationException) { throw failure }
        catch (_: SecurityException) { throw ScreenOperationException("ACCESSIBILITY_SERVICE_UNAVAILABLE") }
        catch (_: RuntimeException) { throw ScreenOperationException("SCREEN_READ_FAILED") }
        finally { windows.forEach { it.root.close() } }
    }

    override suspend fun execute(
        expectedRevision: String, action: ScreenAction, observeAfterAction: Boolean, beforeDispatch: () -> Unit,
    ): ScreenActionResult = executeWithRevision(expectedRevision, null, action, observeAfterAction, beforeDispatch)

    internal suspend fun executeWithRevision(expectedRevision: String, foregroundRevision: String?, action: ScreenAction,
        observeAfterAction: Boolean, beforeDispatch: () -> Unit): ScreenActionResult {
        val lease = currentCoroutineContext()[ScreenControlLease]
            ?: throw ScreenOperationException("SCREEN_CONTROL_LEASE_REQUIRED")
        lease.ensureCurrent()
        return actionLock.withLock {
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                lease.ensureCurrent()
                val captured = capture()
                val (tree, generation, activeApplication) = captured
                val snapshot = tree.snapshot
                val needsScopedRevision = expectedRevision != snapshot.revision
                val coordinateAction = action.isCoordinateAction()
                val recheckScopedTopology = coordinateAction || action is ScreenAction.Global
                val scopedApplication = activeApplication?.takeIf {
                    (needsScopedRevision || coordinateAction) && foregroundRevision != null &&
                        foregroundRevision == snapshot.foregroundRevision && actionTargetsApplication(action, captured, it)
                }
                if (needsScopedRevision && scopedApplication == null) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                var verified = captured
                var dragSelection = emptyMap<String, Boolean>()
                fun checkDisplay() {
                    ready()
                    if (runtime.display() != snapshot.display) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                }
                fun checkTarget() {
                    checkDisplay()
                    if (runtime.generation() != verified.generation) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                }
                fun guard(check: () -> Unit = ::checkTarget) {
                    lease.ensureCurrent()
                    check()
                    beforeDispatch()
                    lease.ensureCurrent()
                }
                val dispatch = ScreenDispatch(dispatch = { refreshSystemTarget, checkSystemTarget, submit ->
                    val check = if (scopedApplication == null) ::checkTarget else ::checkDisplay
                    guard(check)
                    val refresh: (() -> Unit)? = if (scopedApplication == null) refreshSystemTarget else {
                        {
                            // 持久记录之后再读取真实窗口和前台子树。手势续段也须通过同一证明。
                            val current = capture(dragSelection, runtime::freshControlWindows)
                            if (current.activeApplication != scopedApplication || current.tree.foregroundRevision != foregroundRevision ||
                                !actionTargetsApplication(action, current, scopedApplication)) {
                                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                            }
                            verified = current
                            refreshSystemTarget?.invoke()
                        }
                    }
                    lease.dispatchSystemEffect(check, refresh, finalSystemCheck = {
                        checkSystemTarget()
                        if (scopedApplication != null) {
                            // 坐标和系统导航由 Android 按当前窗口派发。最后一次授权复核后再读取窗口和焦点。
                            val finalWindows = if (recheckScopedTopology) runtime.freshControlTopology() else verified.observed
                            if (finalWindows?.targets != verified.observed?.targets ||
                                !actionTargetsApplication(action, verified, scopedApplication, finalWindows)) {
                                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                            }
                        }
                        checkTarget()
                        if (scopedApplication != null && action is ScreenAction.Drag && dragSelection.isEmpty()) {
                            // 按住本身可切换选中态。沿用本次动作已核实的节点与坐标，只对续段恢复原选中态哈希。
                            dragSelection = verified.tree.nodes.filter {
                                it.windowId == scopedApplication.id && action.x in it.bounds.left until it.bounds.right &&
                                    action.y in it.bounds.top until it.bounds.bottom
                            }.associate { it.nodeId to it.selected }
                        }
                        if (scopedApplication != null && recheckScopedTopology) {
                            // 系统窗口读取可能跨过撤权或到期时间，实际派发前再次核对租约。
                            lease.ensureCurrent()
                            if (runtime.generation() != verified.generation) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                        }
                    }, submit = submit)
                }, confirm = lease::confirmSystemEffect, rechecksApplication = scopedApplication != null)
                fun node(id: String): ScreenNode = snapshot.nodes.singleOrNull { it.nodeId == id }
                    ?.also {
                        if (!it.enabled || it.password) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                    }
                    ?: throw ScreenOperationException("SCREEN_NODE_NOT_FOUND")
                fun point(x: Int?, y: Int?): Pair<Int, Int> {
                    if (x == null || y == null || x !in 0 until snapshot.display.widthPixels || y !in 0 until snapshot.display.heightPixels) {
                        throw ScreenOperationException("SCREEN_COORDINATES_INVALID")
                    }
                    val protected = com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current?.protectedBounds
                    if (protected != null && x >= protected.left && x < protected.right && y >= protected.top && y < protected.bottom)
                        throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
                    return x to y
                }
                fun duration(ms: Long): Long = ms.also {
                    if (it !in 50..3000) throw ScreenOperationException("SCHEMA_INVALID")
                }
                fun protectedPath(points: List<Pair<Int, Int>>) {
                    val protected = com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current?.protectedBounds ?: return
                    if (points.minOf { it.first } <= protected.right && points.maxOf { it.first } >= protected.left &&
                        points.minOf { it.second } <= protected.bottom && points.maxOf { it.second } >= protected.top)
                        throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
                }
                fun semantic(id: String, kind: NativeNodeAction, text: String? = null): Boolean {
                    val target = node(id)
                    val protected = com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current?.protectedBounds
                    val protectedScrollWindow = if (protected != null && overlaps(target.bounds, protected)) {
                        // 系统滚动直接投递给业务节点。等待本机窗口布局时仍按全屏保护。
                        activeApplication?.takeIf {
                            kind.scrollsNode && it.id == target.windowId && protected.right <= snapshot.display.widthPixels &&
                                protected.bottom <= snapshot.display.heightPixels
                        } ?: throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
                    } else null
                    when (kind) {
                        NativeNodeAction.CLICK -> if (!target.clickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                        NativeNodeAction.LONG_CLICK -> if (!target.longClickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                        NativeNodeAction.SET_TEXT -> if (!target.editable) throw ScreenOperationException("SCREEN_TARGET_NOT_EDITABLE")
                        else -> if (!target.scrollable) throw ScreenOperationException("SCREEN_TARGET_NOT_SCROLLABLE")
                    }
                    guard()
                    return runtime.nodeAction(target, kind, text, generation, dispatch, scopedApplication ?: protectedScrollWindow)
                }
                val performed = when (action) {
                    is ScreenAction.Click -> {
                        val nodeId = action.nodeId
                        if (nodeId != null) {
                            if (action.x != null || action.y != null) throw ScreenOperationException("SCHEMA_INVALID")
                            semantic(nodeId, NativeNodeAction.CLICK)
                        } else {
                            val coordinate = point(action.x, action.y)
                            guard()
                            runtime.gesture(listOf(coordinate), 100, generation, dispatch)
                        }
                    }
                    is ScreenAction.LongPress -> {
                        val nodeId = action.nodeId
                        duration(action.durationMs)
                        if (nodeId != null) {
                            if (action.x != null || action.y != null) throw ScreenOperationException("SCHEMA_INVALID")
                            semantic(nodeId, NativeNodeAction.LONG_CLICK)
                        } else {
                            val coordinate = point(action.x, action.y)
                            guard()
                            runtime.gesture(listOf(coordinate), action.durationMs.coerceAtLeast(500), generation, dispatch)
                        }
                    }
                    is ScreenAction.SetText -> {
                        if (action.text.length > 4096) throw ScreenOperationException("SCHEMA_INVALID")
                        semantic(action.nodeId, NativeNodeAction.SET_TEXT, action.text)
                    }
                    is ScreenAction.Scroll -> semantic(action.nodeId, when (action.direction) {
                        "forward" -> NativeNodeAction.SCROLL_FORWARD
                        "backward" -> NativeNodeAction.SCROLL_BACKWARD
                        "up" -> NativeNodeAction.SCROLL_UP
                        "down" -> NativeNodeAction.SCROLL_DOWN
                        "left" -> NativeNodeAction.SCROLL_LEFT
                        "right" -> NativeNodeAction.SCROLL_RIGHT
                        else -> throw ScreenOperationException("SCHEMA_INVALID")
                    })
                    is ScreenAction.Swipe -> {
                        val points = listOf(point(action.x, action.y), point(action.endX, action.endY))
                        protectedPath(points)
                        val ms = duration(action.durationMs)
                        guard(); runtime.gesture(points, ms, generation, dispatch)
                    }
                    is ScreenAction.Drag -> {
                        val points = listOf(point(action.x, action.y), point(action.endX, action.endY))
                        protectedPath(points)
                        val ms = duration(action.durationMs)
                        // The runtime holds the first point before continuing the same stroke.
                        guard(); runtime.gesture(points, ms, generation, dispatch, drag = true)
                    }
                    is ScreenAction.Global -> {
                        if (action.globalAction !in SYSTEM_NAVIGATION_ACTION_IDS) throw ScreenOperationException("SCHEMA_INVALID")
                        guard(); runtime.global(action.globalAction, generation, dispatch)
                    }
                    is ScreenAction.LaunchApp -> {
                        if (!Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(action.packageName) || action.packageName.length > 256) {
                            throw ScreenOperationException("SCHEMA_INVALID")
                        }
                        guard(); runtime.launch(action.packageName, generation, dispatch)
                    }
                }
                if (!performed) throw ScreenOperationException("SCREEN_ACTION_REJECTED")
                if (!observeAfterAction) return@withContext ScreenActionResult(true, null)
                // Android acceptance is reported separately from the observed post-action state.
                // No sleep, retry or invented guarantee that the target app has finished rendering.
                try {
                    lease.ensureCurrent()
                    beforeDispatch()
                    val observed = read(ScreenReadQuery())
                    beforeDispatch()
                    lease.ensureCurrent()
                    ScreenActionResult(true, observed)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: ScreenOperationException) { ScreenActionResult(true, null, failure.code) }
                catch (failure: ScreenAuthorizationException) { ScreenActionResult(true, null, failure.code) }
                catch (_: Exception) { ScreenActionResult(true, null, "SCREEN_STATE_UNAVAILABLE") }
            }
        }
    }

    private fun actionTargetsApplication(action: ScreenAction, captured: Capture, application: ScreenWindowState,
        observed: ObservedWindows? = captured.observed): Boolean {
        val statusBounds = captured.statusBars.map { it.bounds }
        val protected = com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry.current?.protectedBounds
        fun inApplication(nodeId: String): Boolean = captured.tree.nodes.any { node ->
            node.nodeId == nodeId && node.windowId == application.id && statusBounds.none { overlaps(node.bounds, it) } &&
                (protected == null || !overlaps(node.bounds, protected) || action is ScreenAction.Scroll &&
                    protected.right <= captured.tree.display.widthPixels && protected.bottom <= captured.tree.display.heightPixels)
        }
        fun pathInApplication(x: Int?, y: Int?, endX: Int? = x, endY: Int? = y): Boolean {
            if (x == null || y == null || endX == null || endY == null) return false
            val bounds = application.bounds
            if (x !in bounds.left until bounds.right || endX !in bounds.left until bounds.right ||
                y !in bounds.top until bounds.bottom || endY !in bounds.top until bounds.bottom) return false
            val pathBounds = ScreenBounds(minOf(x, endX), minOf(y, endY), maxOf(x, endX) + 1, maxOf(y, endY) + 1)
            val windows = observed ?: return false
            val interceptsPath: (ScreenWindowState) -> Boolean = {
                it.id != application.id && it.layer >= application.layer && overlaps(pathBounds, it.bounds)
            }
            return windows.targets.none(interceptsPath) && windows.auxiliary.none(interceptsPath) &&
                statusBounds.none { overlaps(pathBounds, it) } && (protected == null || !overlaps(pathBounds, protected))
        }
        return when (action) {
            is ScreenAction.Click -> action.nodeId?.let(::inApplication) ?: pathInApplication(action.x, action.y)
            is ScreenAction.LongPress -> action.nodeId?.let(::inApplication) ?: pathInApplication(action.x, action.y)
            is ScreenAction.SetText -> inApplication(action.nodeId)
            is ScreenAction.Scroll -> inApplication(action.nodeId)
            is ScreenAction.Swipe -> pathInApplication(action.x, action.y, action.endX, action.endY)
            is ScreenAction.Drag -> pathInApplication(action.x, action.y, action.endX, action.endY)
            is ScreenAction.Global -> {
                // 只能从同一有焦点的业务应用派发。返回还可能由输入法接收，输入法可见时走整树门禁。
                val windows = observed ?: return false
                action.globalAction in SYSTEM_NAVIGATION_ACTION_IDS &&
                    windows.targets.singleOrNull { it.active || it.focused } == application &&
                    windows.targets.none {
                        it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                            (action.globalAction == "back" && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
                    } && windows.auxiliary.none { it.active || it.focused }
            }
            is ScreenAction.LaunchApp -> false
        }
    }

    private fun ready() { availability()?.let { throw ScreenOperationException(it) } }
}

private fun ObservedWindows.matchesBusinessWindows(windows: List<ScreenTreeWindow>): Boolean {
    val states = targets + auxiliary
    return windows.all { captured -> states.firstOrNull { it.id == captured.window.id }?.matches(captured) == true }
}

private fun ScreenWindowState.matches(captured: ScreenTreeWindow): Boolean =
    id == captured.window.id && type == captured.window.type && layer == captured.window.layer &&
        active == captured.window.active && focused == captured.window.focused &&
        bounds == captured.window.bounds && packageName == captured.packageName

private fun ScreenAction.isCoordinateAction(): Boolean = when (this) {
    is ScreenAction.Click -> nodeId == null
    is ScreenAction.LongPress -> nodeId == null
    is ScreenAction.Swipe, is ScreenAction.Drag -> true
    else -> false
}

private fun overlaps(a: ScreenBounds, b: ScreenBounds): Boolean =
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
