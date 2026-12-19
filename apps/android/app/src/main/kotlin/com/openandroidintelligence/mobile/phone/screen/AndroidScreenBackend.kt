/* Adapted from ActionExecutor.kt, Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.content.Context
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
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

    override fun read(query: ScreenReadQuery): ScreenSnapshot = reader.select(capture().tree.snapshot, query)

    /** 脱敏和取帧前后复核使用本机遍历所得的整棵树，回执的字节上限只在导出时生效。 */
    internal fun readForSom(protection: LocalUiCaptureProtection? = null): SomObservation {
        val current = capture {
            if (protection == null) runtime.windows() else runtime.windowsForDisplaySom(protection)
        }
        if (current.tree.gaps.isNotEmpty() && (current.activeApplication == null || current.observed == null)) {
            ScreenRejection.INCOMPLETE_FOREGROUND.trace()
            throw ScreenOperationException("SCREEN_REDACTION_UNPROVABLE")
        }
        val displayBars = if (protection != null) current.tree.verifiedStatusBarIds else emptySet()
        return SomObservation(current.tree.snapshot, current.generation, current.tree.gaps, displayBars, current.tree.visibleBounds)
    }

    private fun traceGaps(tree: ScreenTreeReader.Observation) {
        if (runtime !is AndroidAccessibilityRuntime || !Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) return
        // 只记缺失原因和分类，不记录窗口号、包名、节点内容、坐标或图像。
        for (gap in tree.gaps) {
            val window = gap.window
            Log.d(SCREEN_TRACE, "TREE_GAP reason=${gap.cause} type=${window.type} active=${window.active} " +
                "focused=${window.focused} verifiedForeground=${tree.foregroundRevision != null}")
        }
    }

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
            return screenCall({ failScreenRead(it) }) {
                val active = windowCapture.activeBusinessWindow()
                val observed = windowCapture.verifiedObservation()
                val activeApplication = windowCapture.activeApplicationWindow()
                val statusBars = observed?.targets.orEmpty().filter {
                    isStatusBarWindow(it.type, it.packageName, it.bounds, it.active, it.focused)
                }
                val tree = reader.observe(windows, display, generation, active?.packageName, active?.window?.id,
                    controlGeneration.takeIf { observed != null },
                    foregroundGeneration.takeIf { runtime.supportsWindowRefresh() && activeApplication != null && statusBars.isNotEmpty() },
                    observed?.targets.orEmpty(), dragSelection)
                traceGaps(tree)
                if (runtime.generation() != generation || runtime.display() != display) throw ScreenOperationException("SCREEN_CHANGED")
                ready()
                val verifiedStatusBars = statusBars.filter { it.id in tree.verifiedStatusBarIds }
                ScreenAccessibilityConnection.noteSnapshotWindows(windows.size, observed, tree.networkSpeedWindowIds, tree.verifiedStatusBarIds)
                if (runtime.generation() != generation) throw ScreenOperationException("SCREEN_CHANGED")
                Capture(tree, generation, activeApplication, observed, verifiedStatusBars)
            }
        } finally {
            windows.forEach { it.root.close() }
        }
    }

    private fun ScreenWindowCapture.activeBusinessWindow(): ScreenTreeWindow? {
        if (windows.isEmpty()) throw ScreenOperationException("SCREEN_WINDOW_UNAVAILABLE")
        // 包名和窗口号取自同一活动业务窗。系统保留的动态窗口号也无法指明本次快照的目标。
        return windows.singleOrNull { it.window.active }?.takeIf {
            !it.packageName.isNullOrBlank() && it.window.id in 0 until Int.MAX_VALUE
        }
    }

    // 整体快照要求所有业务窗均可核对，独立的前台滚动证明只使用当前应用窗。
    private fun ScreenWindowCapture.verifiedObservation() = observed?.takeIf {
        it.targets.none { target -> target.packageName.isNullOrBlank() } && it.matchesBusinessWindows(windows)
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
                val execution = Execution(captured, action, expectedRevision, foregroundRevision, lease, beforeDispatch)
                if (!execution.perform()) throw ScreenOperationException("SCREEN_ACTION_REJECTED")
                if (observeAfterAction) observeResult(lease, beforeDispatch) else ScreenActionResult(true, null)
            }
        }
    }

    /** 系统已经接受动作，即使随后的观察失败也不能重试原动作。 */
    private fun observeResult(lease: ScreenControlLease, beforeDispatch: () -> Unit) = screenCall({ failure ->
        val code = when (failure) {
            is ScreenOperationException -> failure.code
            is ScreenAuthorizationException -> failure.code
            else -> screenFailure(failure, "SCREEN_STATE_UNAVAILABLE")
        }
        ScreenActionResult(true, null, code)
    }) {
        lease.ensureCurrent()
        beforeDispatch()
        val observed = read(ScreenReadQuery())
        beforeDispatch()
        lease.ensureCurrent()
        ScreenActionResult(true, observed)
    }

    /** 一次动作绑定最初快照，按住和续段共享同一份租约和经复核的前台窗口。 */
    private inner class Execution(
        private val captured: Capture,
        private val action: ScreenAction,
        expectedRevision: String,
        private val foregroundRevision: String?,
        private val lease: ScreenControlLease,
        private val beforeDispatch: () -> Unit,
    ) {
        private val snapshot = captured.tree.snapshot
        private val generation = captured.generation
        private val coordinateAction = action.isCoordinateAction()
        private val recheckScopedTopology = coordinateAction || action is ScreenAction.Global || action is ScreenAction.LaunchApp
        private val scopedApplication: ScreenWindowState?
        private var verified = captured
        private var dragSelection = emptyMap<String, Boolean>()
        private val dispatch: ScreenDispatch

        init {
            val needsScopedRevision = expectedRevision != snapshot.revision
            scopedApplication = captured.activeApplication?.takeIf {
                (needsScopedRevision || coordinateAction || action is ScreenAction.LaunchApp) && foregroundRevision != null &&
                    foregroundRevision == snapshot.foregroundRevision && captured.targets(action, it)
            }
            if (needsScopedRevision && scopedApplication == null) {
                if (runtime is AndroidAccessibilityRuntime && Log.isLoggable(SCREEN_TRACE, Log.DEBUG)) {
                    Log.d(SCREEN_TRACE, "ACTION_STALE foregroundMatched=${foregroundRevision == snapshot.foregroundRevision} " +
                        "verified=${snapshot.foregroundRevision != null} application=${captured.activeApplication != null}")
                }
                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            }
            dispatch = ScreenDispatch(::submit, lease::confirmSystemEffect, rechecksApplication = scopedApplication != null)
        }

        private fun checkDisplay() {
            ready()
            if (runtime.display() != snapshot.display) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
        private fun checkTarget() {
            checkDisplay()
            if (runtime.generation() != verified.generation) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
        private fun guard(check: () -> Unit = ::checkTarget) {
            lease.ensureCurrent()
            check()
            beforeDispatch()
            lease.ensureCurrent()
        }

        private fun submit(refresh: (() -> Unit)?, checkSystem: () -> Unit, submit: () -> Boolean): Boolean {
            val check = if (scopedApplication == null) ::checkTarget else ::checkDisplay
            guard(check)
            val refreshTarget: (() -> Unit)? = if (scopedApplication == null) refresh else {
                { refreshApplication(scopedApplication, refresh) }
            }
            return lease.dispatchSystemEffect(check, refreshTarget, {
                checkSystem()
                scopedApplication?.let(::checkApplication)
                checkTarget()
                scopedApplication?.let(::rememberDragSelection)
                if (scopedApplication != null && recheckScopedTopology) {
                    // 系统窗口读取可能跨过撤权或到期时间，实际派发前再次核对租约。
                    lease.ensureCurrent()
                    if (runtime.generation() != verified.generation) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                }
            }, submit)
        }

        private fun refreshApplication(application: ScreenWindowState, refresh: (() -> Unit)?) {
            // 持久记录之后再读取真实窗口和前台子树。手势续段也须通过同一证明。
            val current = capture(dragSelection, runtime::freshControlWindows)
            if (current.activeApplication != application || current.tree.foregroundRevision != foregroundRevision ||
                !current.targets(action, application)) {
                ScreenRejection.REFRESH.trace()
                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            }
            verified = current
            refresh?.invoke()
        }

        private fun checkApplication(application: ScreenWindowState) {
            // 坐标、系统导航和应用启动在最后一次授权复核后再核对窗口和焦点。
            val windows = if (recheckScopedTopology) runtime.freshControlTopology() else verified.observed
            if (windows?.targets != verified.observed?.targets || !verified.targets(action, application, windows)) {
                ScreenRejection.FINAL_FOCUS.trace()
                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            }
        }

        private fun rememberDragSelection(application: ScreenWindowState) {
            if (action !is ScreenAction.Drag || dragSelection.isNotEmpty()) return
            // 按住本身可切换选中态。沿用本次动作已核实的节点与坐标，只对续段恢复原选中态哈希。
            dragSelection = verified.tree.nodes.filter {
                it.windowId == application.id && action.x in it.bounds.left until it.bounds.right &&
                    action.y in it.bounds.top until it.bounds.bottom
            }.associate { it.nodeId to it.selected }
        }

        private fun node(id: String): ScreenNode = snapshot.nodes.singleOrNull { it.nodeId == id }
            ?.also {
                if (!it.enabled || it.password) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
            }
            ?: throw ScreenOperationException("SCREEN_NODE_NOT_FOUND")
        private fun point(x: Int?, y: Int?): Pair<Int, Int> {
            if (x == null || y == null || x !in 0 until snapshot.display.widthPixels || y !in 0 until snapshot.display.heightPixels) {
                throw ScreenOperationException("SCREEN_COORDINATES_INVALID")
            }
            val protected = PhoneLocalControlUiRegistry.current?.protectedBounds
            if (protected != null && x >= protected.left && x < protected.right && y >= protected.top && y < protected.bottom)
                throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
            return x to y
        }
        private fun duration(ms: Long): Long = ms.also {
            if (it !in 50..3000) throw ScreenOperationException("SCHEMA_INVALID")
        }
        private fun protectedPath(points: List<Pair<Int, Int>>) {
            val protected = PhoneLocalControlUiRegistry.current?.protectedBounds ?: return
            if (points.minOf { it.first } <= protected.right && points.maxOf { it.first } >= protected.left &&
                points.minOf { it.second } <= protected.bottom && points.maxOf { it.second } >= protected.top)
                throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
        }
        private fun semantic(id: String, kind: NativeNodeAction, text: String? = null): Boolean {
            val target = node(id)
            val scrollWindow = protectedScrollWindow(target, kind)
            requireSupported(target, kind)
            guard()
            return runtime.nodeAction(target, kind, text, generation, dispatch, scopedApplication ?: scrollWindow)
        }

        private fun protectedScrollWindow(target: ScreenNode, kind: NativeNodeAction): ScreenWindowState? {
            val protected = PhoneLocalControlUiRegistry.current?.protectedBounds ?: return null
            if (!overlaps(target.bounds, protected)) return null
            // 系统滚动直接投递给业务节点。等待本机窗口布局时仍按全屏保护。
            return captured.activeApplication?.takeIf {
                kind.scrollsNode && it.id == target.windowId && protected.right <= snapshot.display.widthPixels &&
                    protected.bottom <= snapshot.display.heightPixels
            } ?: throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
        }

        private fun requireSupported(target: ScreenNode, kind: NativeNodeAction) {
            when (kind) {
                NativeNodeAction.CLICK -> if (!target.clickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                NativeNodeAction.LONG_CLICK -> if (!target.longClickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                NativeNodeAction.SET_TEXT -> if (!target.editable) throw ScreenOperationException("SCREEN_TARGET_NOT_EDITABLE")
                else -> if (!target.scrollable) throw ScreenOperationException("SCREEN_TARGET_NOT_SCROLLABLE")
            }
        }

        suspend fun perform(): Boolean = when (action) {
            is ScreenAction.Click -> press(action.nodeId, action.x, action.y, null)
            is ScreenAction.LongPress -> press(action.nodeId, action.x, action.y, duration(action.durationMs))
            is ScreenAction.SetText -> setText(action)
            is ScreenAction.Scroll -> semantic(action.nodeId, scrollAction(action.direction))
            is ScreenAction.Swipe -> move(action.x, action.y, action.endX, action.endY, action.durationMs, false)
            is ScreenAction.Drag -> move(action.x, action.y, action.endX, action.endY, action.durationMs, true)
            is ScreenAction.Global -> global(action.globalAction)
            is ScreenAction.LaunchApp -> launch(action.packageName)
        }

        private suspend fun press(id: String?, x: Int?, y: Int?, hold: Long?): Boolean {
            if (id != null) {
                if (x != null || y != null) throw ScreenOperationException("SCHEMA_INVALID")
                return semantic(id, if (hold == null) NativeNodeAction.CLICK else NativeNodeAction.LONG_CLICK)
            }
            val coordinate = point(x, y)
            guard()
            return runtime.gesture(listOf(coordinate), hold?.coerceAtLeast(500) ?: 100, generation, dispatch)
        }

        private suspend fun move(x: Int, y: Int, endX: Int, endY: Int, durationMs: Long, drag: Boolean): Boolean {
            val points = listOf(point(x, y), point(endX, endY))
            protectedPath(points)
            val ms = duration(durationMs)
            guard()
            return runtime.gesture(points, ms, generation, dispatch, drag)
        }

        private fun setText(command: ScreenAction.SetText): Boolean {
            if (command.text.length > 4096) throw ScreenOperationException("SCHEMA_INVALID")
            return semantic(command.nodeId, NativeNodeAction.SET_TEXT, command.text)
        }

        private fun scrollAction(direction: String) = when (direction) {
            "forward" -> NativeNodeAction.SCROLL_FORWARD
            "backward" -> NativeNodeAction.SCROLL_BACKWARD
            "up" -> NativeNodeAction.SCROLL_UP
            "down" -> NativeNodeAction.SCROLL_DOWN
            "left" -> NativeNodeAction.SCROLL_LEFT
            "right" -> NativeNodeAction.SCROLL_RIGHT
            else -> throw ScreenOperationException("SCHEMA_INVALID")
        }

        private fun global(name: String): Boolean {
            if (name !in SYSTEM_NAVIGATION_ACTION_IDS) throw ScreenOperationException("SCHEMA_INVALID")
            guard()
            return runtime.global(name, generation, dispatch)
        }

        private fun launch(name: String): Boolean {
            if (!Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(name) || name.length > 256) {
                throw ScreenOperationException("SCHEMA_INVALID")
            }
            guard()
            return runtime.launch(name, generation, dispatch)
        }
    }

    private fun Capture.targets(action: ScreenAction, application: ScreenWindowState, windows: ObservedWindows? = observed) =
        ScreenActionTarget(application, tree, statusBars, windows).matches(action)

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
