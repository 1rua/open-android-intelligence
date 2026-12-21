/* Adapted from ActionExecutor.kt, Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.content.Context
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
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
    /** 语义操作只投递给当前唯一活动、获焦且归属可核实的窗口，系统页面同样适用。 */
    fun activeApplicationWindow(): ScreenWindowState? {
        val active = windows.singleOrNull { it.window.active } ?: return null
        if (active.window.id !in 0 until Int.MAX_VALUE || !active.window.focused || active.packageName.isNullOrBlank()) return null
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
    // 只保留最近一次已导出的有界观察，所有系统节点均在读取完成时释放。
    @Volatile private var latest: ScreenControlSnapshot? = null

    override fun availability(): String? = runtime.availability()

    override fun read(query: ScreenReadQuery): ScreenSnapshot {
        val observation = capture()
        return reader.select(observation.snapshot, query).also { latest = ScreenControlSnapshot(observation) }
    }

    internal fun rememberFrame(frame: SomObservation) { latest = ScreenControlSnapshot(frame.source) }
    internal fun discard() { latest = null }

    internal fun readForSom(protection: LocalUiCaptureProtection? = null): SomObservation {
        val current = capture {
            if (protection == null) runtime.windows() else runtime.windowsForDisplaySom(protection)
        }
        return SomObservation(current, windowOnly = protection == null)
    }

    private fun capture(readWindows: () -> ScreenWindowCapture = runtime::windows): ScreenTreeReader.Observation {
        ready()
        val generation = runtime.generation()
        val display = runtime.display()
        val capture = readWindows()
        try {
            return screenCall({ failScreenRead(it) }) {
                val active = capture.activeBusinessWindow()
                val observed = capture.observed?.takeIf { it.matchesBusinessWindows(capture.windows) }
                val result = reader.observe(capture.windows, display, generation, active?.packageName, active?.window?.id, observed)
                if (runtime.generation() != generation || runtime.display() != display) throw ScreenOperationException("SCREEN_CHANGED")
                ready()
                ScreenAccessibilityConnection.noteSnapshotWindows(observed)
                result
            }
        } finally {
            capture.windows.forEach { it.root.close() }
        }
    }

    private fun ScreenWindowCapture.activeBusinessWindow(): ScreenTreeWindow? {
        if (windows.isEmpty()) throw ScreenOperationException("SCREEN_WINDOW_UNAVAILABLE")
        return windows.singleOrNull { it.window.active }?.takeIf {
            !it.packageName.isNullOrBlank() && it.window.id in 0 until Int.MAX_VALUE
        }
    }

    override suspend fun execute(
        expectedRevision: String, action: ScreenAction, observeAfterAction: Boolean, beforeDispatch: () -> Unit,
    ): ScreenActionResult {
        val lease = currentCoroutineContext()[ScreenControlLease]
            ?: throw ScreenOperationException("SCREEN_CONTROL_LEASE_REQUIRED")
        lease.ensureCurrent()
        return actionLock.withLock {
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                lease.ensureCurrent()
                val saved = latest?.takeIf { it.scene.snapshot.revision == expectedRevision }
                    ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")
                val execution = Execution(saved, action, lease, beforeDispatch)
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

    /** 初检、写入派发记录后的复核及拖动续段均使用同一个目标。 */
    private inner class Execution(
        private val saved: ScreenControlSnapshot,
        private val action: ScreenAction,
        private val lease: ScreenControlLease,
        private val beforeDispatch: () -> Unit,
    ) {
        private val snapshot = saved.scene.snapshot
        private val generation = saved.scene.generation
        private val target = ScreenActionTarget(saved, action)
        private lateinit var currentSnapshot: ScreenSnapshot
        private val dispatch = ScreenDispatch(::submit, lease::confirmSystemEffect, runtime.supportsWindowRefresh())
        private var continuing = false

        private fun checkTarget() {
            ready()
            if (runtime.generation() != generation || runtime.display() != snapshot.display)
                throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }

        private fun guard() {
            lease.ensureCurrent()
            checkTarget()
            beforeDispatch()
            lease.ensureCurrent()
        }

        private fun submit(refresh: (() -> Unit)?, checkSystem: () -> Unit, submit: () -> Boolean): Boolean {
            guard()
            val refreshTarget: () -> Unit = {
                if (runtime.supportsWindowRefresh()) target.verify(capture(runtime::freshControlWindows), continuing)
                refresh?.invoke()
            }
            return lease.dispatchSystemEffect(::checkTarget, refreshTarget, {
                checkSystem()
                if (runtime.supportsWindowRefresh()) target.verifyWindows(runtime.freshControlTopology())
                checkTarget()
            }, submit).also { if (it) continuing = true }
        }

        private fun node(id: String): ScreenNode = currentSnapshot.nodes.singleOrNull { it.nodeId == id }
            ?.also {
                if (!it.enabled || it.password) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
            }
            ?: throw ScreenOperationException("SCREEN_NODE_NOT_FOUND")
        private fun point(x: Int?, y: Int?): Pair<Int, Int> {
            if (x == null || y == null || x !in 0 until snapshot.display.widthPixels || y !in 0 until snapshot.display.heightPixels) {
                throw ScreenOperationException("SCREEN_COORDINATES_INVALID")
            }
            return x to y
        }
        private fun duration(ms: Long, minimum: Long = 50): Long = ms.also {
            if (it !in minimum..3000) throw ScreenOperationException("SCHEMA_INVALID")
        }
        private fun semantic(id: String, kind: NativeNodeAction, text: String? = null): Boolean {
            val target = node(id)
            val window = saved.scene.windows?.targets?.singleOrNull { it.id == target.windowId }
                ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            requireSupported(target, kind)
            guard()
            return runtime.nodeAction(target, kind, text, generation, dispatch, window)
        }

        private fun requireSupported(target: ScreenNode, kind: NativeNodeAction) {
            when (kind) {
                NativeNodeAction.CLICK -> if (!target.clickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                NativeNodeAction.LONG_CLICK -> if (!target.longClickable) throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
                NativeNodeAction.SET_TEXT -> if (!target.editable) throw ScreenOperationException("SCREEN_TARGET_NOT_EDITABLE")
                else -> if (!target.scrollable) throw ScreenOperationException("SCREEN_TARGET_NOT_SCROLLABLE")
            }
        }

        suspend fun perform(): Boolean {
            val current = capture()
            target.verify(current)
            currentSnapshot = current.snapshot
            return performCurrent()
        }

        private suspend fun performCurrent(): Boolean = when (action) {
            is ScreenAction.Click -> press(action.nodeId, action.x, action.y, null)
            is ScreenAction.LongPress -> press(action.nodeId, action.x, action.y, duration(action.durationMs, 500))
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
            return runtime.gesture(listOf(coordinate), hold ?: 100, generation, dispatch)
        }

        private suspend fun move(x: Int, y: Int, endX: Int, endY: Int, durationMs: Long, drag: Boolean): Boolean {
            val points = listOf(point(x, y), point(endX, endY))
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
