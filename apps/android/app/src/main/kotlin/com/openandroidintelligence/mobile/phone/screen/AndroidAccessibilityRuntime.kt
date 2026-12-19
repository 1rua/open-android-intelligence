/* Adapted from ScreenReader.kt / ActionExecutor.kt / HermesAccessibilityService.kt,
 * Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal val SYSTEM_NAVIGATION_ACTION_IDS = mapOf(
    "back" to AccessibilityService.GLOBAL_ACTION_BACK,
    "home" to AccessibilityService.GLOBAL_ACTION_HOME,
    "recents" to AccessibilityService.GLOBAL_ACTION_RECENTS,
    "notifications" to AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
    "quickSettings" to AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS,
)

internal class AndroidAccessibilityRuntime(private val context: Context) : ScreenRuntime {
    private fun service(): ScreenAccessibilityService = ScreenAccessibilityConnection.service
        ?: throw ScreenOperationException("ACCESSIBILITY_SERVICE_UNAVAILABLE")

    override fun availability(): String? = when {
        ScreenAccessibilityConnection.service == null -> "ACCESSIBILITY_SERVICE_UNAVAILABLE"
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true -> "SCREEN_DEVICE_LOCKED"
        else -> null
    }

    override fun generation(): Long = ScreenAccessibilityConnection.generation
    override fun controlGeneration(): Long = ScreenAccessibilityConnection.controlGeneration
    override fun foregroundGeneration(): Long = ScreenAccessibilityConnection.foregroundGeneration

    @Suppress("DEPRECATION")
    override fun display(): ScreenDisplay {
        val manager = context.getSystemService(WindowManager::class.java)
            ?: throw ScreenOperationException("SCREEN_DISPLAY_UNAVAILABLE")
        val bounds = manager.maximumWindowMetrics.bounds
        return ScreenDisplay(bounds.width(), bounds.height(), manager.defaultDisplay.rotation)
    }

    override fun windows(): ScreenWindowCapture = readWindows(null)

    override fun supportsWindowRefresh(): Boolean = Build.VERSION.SDK_INT >= 33

    override fun freshControlWindows(): ScreenWindowCapture {
        clearControlCache()
        return windows()
    }

    override fun freshControlTopology(): ObservedWindows = ScreenAccessibilityConnection.observeWindows(clearControlCache())
        ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")

    private fun clearControlCache(): ScreenAccessibilityService {
        val accessibility = service()
        val cleared = screenCall({ failScreenRead(it, "SCREEN_STALE_REFERENCE") }) {
            Build.VERSION.SDK_INT >= 33 && accessibility.clearCache()
        }
        if (!cleared) {
            ScreenRejection.CACHE.trace()
            throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
        return accessibility
    }

    override fun windowsForDisplaySom(protection: LocalUiCaptureProtection): ScreenWindowCapture = readWindows(protection)

    private fun readWindows(protection: LocalUiCaptureProtection?): ScreenWindowCapture {
        val service = service()
        val result = ArrayList<ScreenTreeWindow>()
        var handedOff = false
        try {
            return screenCall({ failScreenRead(it) }) {
                val states = collectWindows(service, result, protection != null)
                val observed = if (states.isEmpty()) {
                    // 仅列表为空时回退。活动根不能证明整屏完整，也不允许建立窗口基线。
                    if (protection != null) {
                        ScreenRejection.MISSING_WINDOW.trace()
                        throw ScreenOperationException("SCREEN_REDACTION_UNPROVABLE")
                    }
                    addActiveRoot(service, result)
                    null
                } else {
                    ScreenAccessibilityConnection.classifyWindows(service, states).also {
                        if (protection != null) requireRedaction(states, it, protection)
                    }
                }
                ScreenWindowCapture(result, observed).also { handedOff = true }
            }
        } finally {
            if (!handedOff) result.forEach { it.root.close() }
        }
    }

    /** 业务窗口和指纹共享一次枚举。每个根只允许被树接管或在此释放一次。 */
    private fun collectWindows(service: ScreenAccessibilityService, result: MutableList<ScreenTreeWindow>,
        requireChildren: Boolean): List<ScreenWindowState> {
        val windows = service.windows
        return try {
            windows.map { window ->
                val root = screenOr(null) { window.root }
                var adopted = false
                try {
                    val state = window.snapshotState(screenOr(null) { root?.packageName?.toString() })
                    if (state.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && root != null &&
                        result.size < ScreenTreeReader.MAX_WINDOWS + 1) {
                        val info = ScreenWindow(state.id, state.type, state.layer, state.active, state.focused, state.bounds)
                        result += ScreenTreeWindow(info, AndroidTreeNode(root, requireChildren), state.packageName)
                        adopted = true
                    }
                    state
                } finally {
                    if (!adopted) root?.let(::recycleWindowInfo)
                }
            }
        } finally {
            windows.forEach(::recycleWindowInfo)
        }
    }

    private fun addActiveRoot(service: ScreenAccessibilityService, result: MutableList<ScreenTreeWindow>) {
        val root = service.rootInActiveWindow ?: return
        var adopted = false
        try {
            val rect = Rect()
            root.getBoundsInScreen(rect)
            result += ScreenTreeWindow(ScreenWindow(root.windowId, AccessibilityWindowInfo.TYPE_APPLICATION,
                0, true, true, rect.toScreenBounds()), AndroidTreeNode(root), root.packageName?.toString())
            adopted = true
        } finally {
            if (!adopted) recycleWindowInfo(root)
        }
    }

    private fun requireRedaction(states: List<ScreenWindowState>, observed: ObservedWindows, protection: LocalUiCaptureProtection) {
        // 整屏取帧会包含树外像素，只豁免已确认归属且整个窗口落在保护区域内的本机浮层。
        if (states.any { state ->
                if (state.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) {
                    state.id !in observed.ownOverlayIds || !protection.covers(state.bounds)
                } else state.packageName.isNullOrBlank()
            }) {
            ScreenRejection.WINDOW_PROTECTION.trace()
            throw ScreenOperationException("SCREEN_REDACTION_UNPROVABLE")
        }
    }

    override fun nodeAction(expected: ScreenNode, action: NativeNodeAction, text: String?, generation: Long,
        dispatch: ScreenDispatch, applicationWindow: ScreenWindowState?): Boolean {
        return withActionNode(expected, applicationWindow) { node ->
            requireCurrentNode(node, expected, applicationWindow)
            checkGeneration(generation)
            val arguments = textArguments(action, text)
            val refresh = applicationWindow?.let { refreshActionNode(it, node, expected, dispatch.rechecksApplication) }
            dispatch.perform(refresh, { if (!dispatch.rechecksApplication) checkGeneration(generation) }) {
                node.raw.performAction(androidNodeAction(action), arguments)
            }.also { if (it) dispatch.confirm() }
        }
    }

    private fun withActionNode(expected: ScreenNode, applicationWindow: ScreenWindowState?,
        perform: (AndroidTreeNode) -> Boolean): Boolean {
        val indices = nodeIndices(expected.nodeId)
        val capture = windows()
        val children = ArrayList<ScreenTreeNode>()
        try {
            requireCapturedApplication(applicationWindow, expected, capture)
            val target = locateNode(capture.rootOf(expected.windowId), indices, children)
            return perform(target)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: ScreenOperationException) { throw failure }
        catch (failure: ScreenAuthorizationException) { throw failure }
        catch (failure: SecurityException) {
            throw ScreenOperationException("ACCESSIBILITY_SERVICE_UNAVAILABLE").apply { initCause(failure) }
        }
        catch (failure: IllegalStateException) {
            throw ScreenOperationException("SCREEN_STALE_REFERENCE").apply { initCause(failure) }
        }
        finally {
            children.asReversed().forEach { it.close() }
            capture.windows.forEach { it.root.close() }
        }
    }

    private fun ScreenWindowCapture.rootOf(id: Int) = windows.singleOrNull { it.window.id == id }?.root
        ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")

    private fun nodeIndices(nodeId: String): List<String> {
        val parts = nodeId.substringAfter(':', "").split('.')
        if (parts.firstOrNull() != "0" || parts.size > ScreenTreeReader.MAX_DEPTH + 1) {
            throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
        return parts.drop(1)
    }

    private fun refreshActionNode(window: ScreenWindowState, node: AndroidTreeNode, expected: ScreenNode,
        rechecksApplication: Boolean): () -> Unit = {
        // 持久派发记录写入后，再核对焦点和节点。
        if (!rechecksApplication) requireCurrentApplicationWindow(window)
        requireCurrentNode(node, expected, window)
    }

    private fun textArguments(action: NativeNodeAction, text: String?): Bundle? =
        if (action == NativeNodeAction.SET_TEXT) Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        } else null

    private fun requireCapturedApplication(application: ScreenWindowState?, expected: ScreenNode, capture: ScreenWindowCapture) {
        if (application == null) return
        if (expected.windowId != application.id || capture.activeApplicationWindow() != application) {
            throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
    }

    private fun locateNode(root: ScreenTreeNode, indices: List<String>, children: MutableList<ScreenTreeNode>): AndroidTreeNode {
        var target = root
        for (part in indices) {
            val index = part.toIntOrNull() ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            if (index !in 0 until target.childCount) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            target = target.child(index) ?: throw ScreenOperationException("SCREEN_STALE_REFERENCE")
            children += target
        }
        return target as AndroidTreeNode
    }

    private fun requireCurrentNode(node: AndroidTreeNode, expected: ScreenNode, application: ScreenWindowState?) {
        if (!node.raw.refresh() || !node.visible || ScreenTreeReader().describe(node, expected.nodeId,
                expected.windowId, expected.parentId, expected.depth) != expected) {
            throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
        if (application != null &&
            (node.raw.windowId != application.id || node.raw.packageName?.toString() != application.packageName)) {
            throw ScreenOperationException("SCREEN_STALE_REFERENCE")
        }
    }

    private fun androidNodeAction(action: NativeNodeAction): Int = when (action) {
        NativeNodeAction.CLICK -> AccessibilityNodeInfo.ACTION_CLICK
        NativeNodeAction.LONG_CLICK -> AccessibilityNodeInfo.ACTION_LONG_CLICK
        NativeNodeAction.SET_TEXT -> AccessibilityNodeInfo.ACTION_SET_TEXT
        NativeNodeAction.SCROLL_FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        NativeNodeAction.SCROLL_BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        NativeNodeAction.SCROLL_UP -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        NativeNodeAction.SCROLL_DOWN -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        NativeNodeAction.SCROLL_LEFT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        NativeNodeAction.SCROLL_RIGHT -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
    }

    override fun requireCurrentApplicationWindow(expected: ScreenWindowState) {
        val currentService = service()
        val matches = if (Build.VERSION.SDK_INT >= 33 && currentService.clearCache()) {
            ScreenAccessibilityConnection.observeWindows(currentService)?.targets?.singleOrNull { it.active } == expected
        } else {
            // Android 12 用系统焦点查询和活动根确认身份。窗口列表本身可能来自缓存。
            fun belongsToTarget(node: AccessibilityNodeInfo?): Boolean {
                if (node == null) return false
                return try { node.windowId == expected.id && node.packageName?.toString() == expected.packageName }
                finally { recycleWindowInfo(node) }
            }
            belongsToTarget(currentService.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)) &&
                belongsToTarget(currentService.rootInActiveWindow)
        }
        if (!matches) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
    }

    override suspend fun gesture(points: List<Pair<Int, Int>>, durationMs: Long, generation: Long,
        dispatch: ScreenDispatch, drag: Boolean): Boolean {
        val path = Path().apply {
            moveTo(points.first().first.toFloat(), points.first().second.toFloat())
            for (point in points.drop(1)) lineTo(point.first.toFloat(), point.second.toFloat())
        }
        if (!drag) {
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            return dispatchStroke(stroke, durationMs, generation, dispatch, completesAction = true)
        }
        // Android's continued stroke holds the finger down before moving the same pointer.
        val holdPath = Path().apply { moveTo(points.first().first.toFloat(), points.first().second.toFloat()) }
        val hold = GestureDescription.StrokeDescription(holdPath, 0, 500, true)
        if (!dispatchStroke(hold, 500, generation, dispatch, completesAction = false)) return false
        // The hold may already have triggered an application's long-click. A failure
        // before/during the continuation must never claim that no operation happened.
        return screenCall({ throw ScreenOperationException("SCREEN_ACTION_OUTCOME_UNKNOWN").initCause(it) }) {
            val movement = hold.continueStroke(path, 0, durationMs, false)
            if (!dispatchStroke(movement, durationMs, generation, dispatch, completesAction = true)) {
                throw ScreenOperationException("SCREEN_ACTION_OUTCOME_UNKNOWN")
            }
            true
        }
    }

    private suspend fun dispatchStroke(stroke: GestureDescription.StrokeDescription, durationMs: Long,
        generation: Long, dispatch: ScreenDispatch, completesAction: Boolean): Boolean {
        val settled = CompletableDeferred<Unit>()
        var dispatched = false
        try {
            return withTimeout(durationMs + 1500) {
                currentCoroutineContext().ensureActive()
                suspendCancellableCoroutine { continuation ->
                    val gesture = GestureDescription.Builder().addStroke(stroke).build()
                    val accessibility = service()
                    val handler = Handler(Looper.getMainLooper())
                    val callback = object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            // 最后一段完成即记录事实，协程可能因断线而无法恢复。
                            if (completesAction) dispatch.confirm()
                            settled.complete(Unit)
                            if (continuation.isActive) continuation.resume(true)
                        }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            settled.complete(Unit)
                            if (continuation.isActive) continuation.resumeWithException(ScreenOperationException("SCREEN_ACTION_OUTCOME_UNKNOWN"))
                        }
                    }
                    val accepted = try {
                        dispatch.perform(checkTarget = { if (!dispatch.rechecksApplication) checkGeneration(generation) }) {
                            accessibility.dispatchGesture(gesture, callback, handler)
                        }
                    } catch (failure: SecurityException) { throw ScreenOperationException("ACCESSIBILITY_SERVICE_UNAVAILABLE").initCause(failure) }
                    dispatched = accepted
                    if (!accepted && continuation.isActive) continuation.resume(false)
                    // Android cannot recall an accepted stroke. Cancellation cleanup retains
                    // control ownership until the system callback or a bounded fallback.
                }
            }
        } catch (failure: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw ScreenOperationException("SCREEN_ACTION_OUTCOME_UNKNOWN").initCause(failure)
        } finally {
            if (!currentCoroutineContext().isActive && dispatched && !settled.isCompleted) {
                withContext(NonCancellable) {
                    withTimeoutOrNull(durationMs + 1500) { settled.await() }
                }
            }
        }
    }

    override fun global(action: String, generation: Long, dispatch: ScreenDispatch): Boolean {
        checkGeneration(generation)
        val nativeAction = SYSTEM_NAVIGATION_ACTION_IDS[action] ?: throw ScreenOperationException("SCHEMA_INVALID")
        val accessibility = service()
        return try {
            dispatch.perform(checkTarget = { if (!dispatch.rechecksApplication) checkGeneration(generation) }) {
                accessibility.performGlobalAction(nativeAction)
            }.also { if (it) dispatch.confirm() }
        }
        catch (failure: SecurityException) { throw ScreenOperationException("ACCESSIBILITY_SERVICE_UNAVAILABLE").initCause(failure) }
    }

    override fun launch(packageName: String, generation: Long, dispatch: ScreenDispatch): Boolean {
        checkGeneration(generation)
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: throw ScreenOperationException("SCREEN_APP_NOT_FOUND")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val accessibility = service()
        return try {
            // 已重新读取并核对前台的动作由执行器比较最新代次，不能再拿写入派发记录前的旧值拦截。
            dispatch.perform(checkTarget = { if (!dispatch.rechecksApplication) checkGeneration(generation) }) {
                accessibility.startActivity(intent)
                true
            }.also { if (it) dispatch.confirm() }
        } catch (failure: SecurityException) { throw ScreenOperationException("SCREEN_APP_LAUNCH_DENIED").initCause(failure) }
        catch (failure: android.content.ActivityNotFoundException) { throw ScreenOperationException("SCREEN_APP_NOT_FOUND").initCause(failure) }
    }

    private fun checkGeneration(expected: Long) {
        availability()?.let { throw ScreenOperationException(it) }
        if (generation() != expected) throw ScreenOperationException("SCREEN_STALE_REFERENCE")
    }
}

internal class AndroidTreeNode(
    val raw: AccessibilityNodeInfo,
    private val requireCompleteChildren: Boolean = false,
) : ScreenTreeNode {
    override val text get() = raw.text?.toString()
    override val description get() = raw.contentDescription?.toString()
    override val resourceId get() = raw.viewIdResourceName
    override val className get() = raw.className?.toString()
    override val bounds get() = Rect().also { raw.getBoundsInScreen(it) }.toScreenBounds()
    override val visible get() = raw.isVisibleToUser
    override val clickable get() = raw.isClickable
    override val longClickable get() = raw.isLongClickable
    override val scrollable get() = raw.isScrollable
    override val editable get() = raw.isEditable
    override val focused get() = raw.isFocused
    override val selected get() = raw.isSelected
    override val enabled get() = raw.isEnabled
    override val password get() = raw.isPassword
    override val childCount get() = raw.childCount
    override fun child(index: Int): ScreenTreeNode? {
        val child = screenCall({ failure ->
            if (requireCompleteChildren) {
                ScreenRejection.CHILD_READ.trace()
                throw ScreenOperationException("SCREEN_REDACTION_UNPROVABLE").initCause(failure)
            }
            throw failure
        }) { raw.getChild(index) }
        // 系统明确返回空槽时，由遍历器记录所属窗口。读取异常仍按上面的错误路径拒绝。
        return child?.let { AndroidTreeNode(it, requireCompleteChildren) }
    }
    override fun close() = recycleWindowInfo(raw)
}

private fun LocalUiCaptureProtection.covers(bounds: ScreenBounds): Boolean =
    ready && bounds.left < bounds.right && bounds.top < bounds.bottom && maskedRegions.any { mask ->
        mask.left <= bounds.left && mask.top <= bounds.top && mask.right >= bounds.right && mask.bottom >= bounds.bottom
    }

private fun Rect.toScreenBounds() = ScreenBounds(left, top, right, bottom)
