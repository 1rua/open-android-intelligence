/* Adapted from ActionExecutor.kt, Hermes Relay da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt. */
package com.openandroidintelligence.screen

import android.view.accessibility.AccessibilityWindowInfo
import com.openandroidintelligence.control.*
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.gateway.schema.Json
import java.security.MessageDigest

/** 快照之间只保留节点几何、动作属性和内容摘要，原始文字与输入值随本次读屏结束释放。 */
internal class ScreenControlSnapshot(observation: ScreenTreeReader.Observation) {
    val scene = observation.copy(snapshot = observation.snapshot.copy(nodes = emptyList()))
    val nodes = observation.snapshot.nodes.map { it.copy(text = null, description = null) }
    private val labels = observation.snapshot.nodes.associate { it.nodeId to it.labelDigest() }

    private fun ScreenNode.labelDigest(): ByteArray? {
        if (text == null && description == null) return null
        val content = Json.canonical(Json.of(listOf(text, description))).encodeToByteArray()
        return MessageDigest.getInstance("SHA-256").digest(content)
    }

    fun matches(saved: List<ScreenNode>, current: List<ScreenNode>): Boolean =
        saved.size == current.size && current.withIndex().all { (index, node) ->
            node.copy(text = null, description = null) == saved[index] && labels[node.nodeId].contentEquals(node.labelDigest())
        }
}

/** 同一前台可持续更新内容。焦点、包名或其他可能接管操作的窗口变化必须重新观察。 */
internal fun ObservedWindows.sameForeground(other: ObservedWindows): Boolean {
    fun ObservedWindows.relevant() = targets.filter {
        it.active || it.focused || it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
            it.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
    }
    return relevant() == other.relevant() && other.auxiliary.none { it.active || it.focused }
}

/** 列表可能在同一路径复用按钮。核对本行的说明和按钮内部文案，旁边的其他控件可独立变化。 */
internal fun List<ScreenNode>.targetContext(targets: List<ScreenNode>): List<ScreenNode> {
    val ids = targets.mapTo(mutableSetOf()) { it.nodeId }
    val containers = targets.filter { it.clickable || it.longClickable }.map { it.nodeId + "." }
        .filterNot { parent -> targets.any { it.nodeId.startsWith(parent) && (it.clickable || it.longClickable) } }
    val lists = filter { it.scrollable }
    val rows = targets.filterNot { it.scrollable }.mapNotNullTo(mutableSetOf()) { target ->
        val parent = lists.filter { target.nodeId.startsWith(it.nodeId + ".") }.maxByOrNull { it.depth }
            ?: return@mapNotNullTo null
        val prefix = parent.nodeId + "."
        prefix + target.nodeId.removePrefix(prefix).substringBefore('.')
    }
    return filter { node ->
        node.nodeId in ids || containers.any { node.nodeId.startsWith(it) } || node.describesRow(rows)
    }
}

// 标题或整行也可以点击。其他输入框和开关有独立状态，不能当作本行的身份。
private fun ScreenNode.describesRow(rows: Set<String>): Boolean =
    !editable && !scrollable && checkedState == null && !password &&
        rows.any { nodeId == it || nodeId.startsWith(it + ".") }

/** 操作绑定最近一次观察到的真实目标。读取树的文本筛选和回执大小不影响本机核对。 */
internal class ScreenActionTarget(private val saved: ScreenControlSnapshot, private val action: ScreenAction) {
    private val original = saved.scene
    private val expected = original.snapshot
    private val nodeId = when (action) {
        is ScreenAction.Click -> action.nodeId
        is ScreenAction.LongPress -> action.nodeId
        is ScreenAction.Scroll -> action.nodeId
        is ScreenAction.SetText -> action.nodeId
        else -> null
    }
    private val node = nodeId?.let { id -> saved.nodes.singleOrNull { it.nodeId == id } }
    private val path = when (action) {
        is ScreenAction.Click -> point(action.x, action.y)
        is ScreenAction.LongPress -> point(action.x, action.y)
        is ScreenAction.Swipe -> rect(action.x, action.y, action.endX, action.endY)
        is ScreenAction.Drag -> rect(action.x, action.y, action.endX, action.endY)
        else -> null
    }

    private fun point(x: Int?, y: Int?) = if (x != null && y != null) rect(x, y, x, y) else null
    private fun rect(x: Int, y: Int, endX: Int, endY: Int) =
        ScreenBounds(minOf(x, endX), minOf(y, endY), maxOf(x, endX) + 1, maxOf(y, endY) + 1)

    fun verify(current: ScreenTreeReader.Observation, continuing: Boolean = false) {
        val snapshot = current.snapshot
        if (original.generation != current.generation || expected.display != snapshot.display ||
            expected.activeWindowId != snapshot.activeWindowId || expected.foregroundPackage != snapshot.foregroundPackage) stale()
        verifyWindows(original.windows)
        verifyWindows(current.windows)
        if (action is ScreenAction.Global || action is ScreenAction.LaunchApp) return
        if (path != null) verifyPath(current, path, continuing)
        else verifyNode(current)
    }

    private fun verifyNode(current: ScreenTreeReader.Observation) {
        val selected = node ?: throw ScreenOperationException("SCREEN_NODE_NOT_FOUND")
        val id = selected.windowId
        if (id !in original.completeWindows || id !in current.completeWindows) stale()
        if (!saved.matches(saved.nodes.selection(selected), current.snapshot.nodes.selection(selected))) stale()
    }

    private fun List<ScreenNode>.selection(selected: ScreenNode): List<ScreenNode> {
        val target = filter { it.nodeId == selected.nodeId }
        return if (action is ScreenAction.Scroll) target else targetContext(target)
    }

    private fun verifyPath(current: ScreenTreeReader.Observation, area: ScreenBounds, continuing: Boolean) {
        if (expected.activeWindowId !in original.completeWindows || expected.activeWindowId !in current.completeWindows) stale()
        if (!saved.matches(saved.nodes.onPath(area, continuing), current.snapshot.nodes.onPath(area, continuing))) stale()
        if (current.snapshot.nodes.any { it.password && overlaps(it.bounds, area) }) {
            throw ScreenOperationException("SCREEN_TARGET_NOT_INTERACTABLE")
        }
    }

    fun verifyWindows(current: ObservedWindows?) {
        val previous = original.windows ?: stale()
        if (current == null || !previous.sameForeground(current)) stale()
        val active = activeWindow(current)
        path?.let { verifyCoverage(current, active, it) }
        node?.let { verifyNodeWindow(current, active, it) }
    }

    private fun activeWindow(current: ObservedWindows): ScreenWindowState {
        val active = current.targets.singleOrNull { it.active } ?: stale()
        if (active.id != expected.activeWindowId || !active.focused || active.packageName.isNullOrBlank()) stale()
        if (current.targets.any { it.focused && it.id != active.id }) stale()
        return active
    }

    private fun verifyNodeWindow(current: ObservedWindows, window: ScreenWindowState, selected: ScreenNode) {
        val protected = PhoneLocalControlUiRegistry.current?.protectedBounds
        if (protected != null && overlaps(selected.bounds, protected) && !canScrollUnderOverlay(window, selected, protected))
            throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
        if (window.id != selected.windowId) stale()
        if (current.covered(window, selected.bounds) { cover ->
                // 语义滚动直接作用于已复核的列表，不会向本机控制条注入触摸。
                val localScroll = cover.id in current.ownOverlayIds && protected != null &&
                    protected.contains(cover.bounds) && canScrollUnderOverlay(window, selected, protected)
                localScroll || cover.stableSystemEdge(selected.bounds)
            }) stale()
    }

    private fun canScrollUnderOverlay(window: ScreenWindowState, selected: ScreenNode, bounds: ScreenBounds) =
        action is ScreenAction.Scroll && selected.windowId == window.id &&
            bounds.right <= expected.display.widthPixels && bounds.bottom <= expected.display.heightPixels

    private fun ScreenBounds.coversCenter(target: ScreenBounds): Boolean =
        target.left + (target.right - target.left) / 2 in left until right &&
            target.top + (target.bottom - target.top) / 2 in top until bottom

    /** 不让已有的系统边栏阻断整行操作。新增、移动、占据中心或不贴边的遮挡仍需重新观察。 */
    private fun ScreenWindowState.stableSystemEdge(target: ScreenBounds): Boolean {
        if (type != AccessibilityWindowInfo.TYPE_SYSTEM || active || focused || bounds.coversCenter(target)) return false
        if (original.windows?.targets?.contains(this) != true) return false
        val display = expected.display
        return bounds.left == 0 || bounds.top == 0 || bounds.right == display.widthPixels || bounds.bottom == display.heightPixels
    }

    private fun ObservedWindows.covered(active: ScreenWindowState, area: ScreenBounds,
        allowed: (ScreenWindowState) -> Boolean = { false }): Boolean =
        (targets + auxiliary).any { it.id != active.id && it.layer >= active.layer && overlaps(area, it.bounds) && !allowed(it) }

    private fun verifyCoverage(current: ObservedWindows, active: ScreenWindowState, area: ScreenBounds) {
        if (!ScreenBounds(0, 0, expected.display.widthPixels, expected.display.heightPixels).contains(area))
            throw ScreenOperationException("SCREEN_COORDINATES_INVALID")
        if (!active.bounds.contains(area)) stale()
        if (current.covered(active, area)) stale()
        if (PhoneLocalControlUiRegistry.current?.protectedBounds?.let { overlaps(it, area) } == true) {
            throw ScreenOperationException("SCREEN_LOCAL_UI_PROTECTED")
        }
    }

    private fun List<ScreenNode>.onPath(area: ScreenBounds, continuing: Boolean): List<ScreenNode> {
        val hit = filter { it.windowId == expected.activeWindowId && overlaps(it.bounds, area) && onStroke(it.bounds) }
        if (action is ScreenAction.Click || action is ScreenAction.LongPress) {
            return targetContext(hit)
        }
        return hit.map { it.beforeDragSelection(continuing) }
    }

    /** 仅比较滑动线段真正经过的控件。本机保护区与密码仍采用更保守的外接矩形。 */
    private fun onStroke(bounds: ScreenBounds) = when (action) {
        is ScreenAction.Swipe -> bounds.crosses(action.x, action.y, action.endX, action.endY)
        is ScreenAction.Drag -> bounds.crosses(action.x, action.y, action.endX, action.endY)
        else -> true
    }

    private fun ScreenBounds.crosses(x: Int, y: Int, endX: Int, endY: Int): Boolean {
        // 已确认两个外接矩形相交。若矩形四角都在直线同侧，线段不经过控件。
        fun side(a: Int, b: Int) = (a.toLong() - x) * (endY - y) - (b.toLong() - y) * (endX - x)
        val sides = longArrayOf(side(left, top), side(left, bottom), side(right, top), side(right, bottom))
        return sides.min() <= 0 && sides.max() >= 0
    }

    private fun ScreenNode.beforeDragSelection(continuing: Boolean): ScreenNode {
        // 按住可能改变所选状态，拖动续段仍校验其他属性。
        return if (continuing && action is ScreenAction.Drag && action.x in bounds.left until bounds.right &&
            action.y in bounds.top until bounds.bottom) copy(selected = false) else this
    }

    private fun ScreenBounds.contains(area: ScreenBounds) =
        area.left >= left && area.right <= right && area.top >= top && area.bottom <= bottom

    private fun stale(): Nothing = throw ScreenOperationException("SCREEN_STALE_REFERENCE")
}

internal fun overlaps(a: ScreenBounds, b: ScreenBounds): Boolean =
    a.left < b.right && a.right > b.left && a.top < b.bottom && a.bottom > b.top
