/*
 * Adapted from Hermes Relay ScreenReader.kt and ScreenHasher.kt,
 * commit da782a8d74eb6631ea2f097b3cc69c6452ec33de.
 * Copyright (c) 2026 Axiom Labs. MIT; see LICENSES/hermes-relay-MIT.txt.
 */
package com.openandroidintelligence.screen

import com.openandroidintelligence.control.*
import com.openandroidintelligence.gateway.schema.Json

/** Nodes are owned references: each child and every window root is closed exactly once. */
internal interface ScreenTreeNode : AutoCloseable {
    val text: String?
    val description: String?
    val resourceId: String?
    val className: String?
    val bounds: ScreenBounds
    val visible: Boolean
    val clickable: Boolean
    val longClickable: Boolean
    val scrollable: Boolean
    val editable: Boolean
    val focused: Boolean
    val selected: Boolean
    val checkedState: Int? get() = null
    val enabled: Boolean
    val password: Boolean
    val childCount: Int
    fun child(index: Int): ScreenTreeNode?
}

internal data class ScreenTreeWindow(
    val window: ScreenWindow,
    val root: ScreenTreeNode,
    val packageName: String? = null,
)

/** 只留窗口证据，不保留节点引用和正文。空子节点与主动停止遍历须分别处理。 */
internal enum class TreeGapCause { MISSING_CHILD, MAX_DEPTH, MAX_VISITED, MAX_NODES, MAX_WINDOWS }

internal data class ScreenTreeGap(
    val window: ScreenWindow, val packageName: String?, val rootBounds: ScreenBounds, val cause: TreeGapCause,
)

internal fun ScreenBounds.enclosing(other: ScreenBounds) = ScreenBounds(
    minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
)

/**
 * Relay's flat multi-window representation and per-child finally ownership are retained.
 * OAI additionally bounds visited containers, recursion, text bytes and response bytes.
 */
internal class ScreenTreeReader {
    companion object {
        const val MAX_WINDOWS = 16
        const val MAX_NODES = 512
        const val MAX_VISITED = 2048
        const val MAX_DEPTH = 32
        const val MAX_TEXT = 256
    }

    internal data class Observation(
        val snapshot: ScreenSnapshot,
        val generation: Long = 0,
        val windows: ObservedWindows? = null,
        val gaps: List<ScreenTreeGap> = emptyList(),
        val visibleBounds: Map<Int, ScreenBounds> = emptyMap(),
        val completeWindows: Set<Int> = emptySet(),
    )

    private fun ScreenNode.hasContent(): Boolean =
        text != null || description != null || resourceId != null ||
            clickable || longClickable || scrollable || editable || password || checkedState != null

    /** 每轮单独统计节点和窗口完整性，保留全局预算和每个窗口的局部截断标志。 */
    private inner class Walk(private val windows: List<ScreenTreeWindow>) {
        val out = ArrayList<ScreenNode>()
        val visibleBounds = mutableMapOf<Int, ScreenBounds>()
        val completeWindows = mutableSetOf<Int>()
        private var visited = 0
        val gaps = mutableListOf<ScreenTreeGap>()
        private var gap: TreeGapCause? = null
        private val exhausted get() = visited >= MAX_VISITED || out.size >= MAX_NODES

        private fun visitedLimit() {
            gap = if (out.size >= MAX_NODES) TreeGapCause.MAX_NODES else TreeGapCause.MAX_VISITED
        }

        fun read() {
            for ((index, window) in windows.withIndex()) {
                gap = null
                if (index >= MAX_WINDOWS) gap = TreeGapCause.MAX_WINDOWS
                else walk(window.root, window.window.id, "0", 0, null)
                val cause = gap
                if (cause == null) completeWindows += window.window.id
                else gaps += ScreenTreeGap(window.window, window.packageName, window.root.bounds, cause)
                if (index >= MAX_WINDOWS || gap == TreeGapCause.MAX_NODES || gap == TreeGapCause.MAX_VISITED) break
            }
        }

        private fun walk(node: ScreenTreeNode, windowId: Int, path: String, depth: Int, parent: String?) {
            if (exhausted) { visitedLimit(); return }
            visited++
            val nodeId = "w$windowId:$path"
            val record = describe(node, nodeId, windowId, parent, depth)
            if (node.visible && record.bounds.right > record.bounds.left && record.bounds.bottom > record.bounds.top) {
                // 没有文本和动作的容器也有可见像素。几何证明不能依赖导出的语义节点。
                visibleBounds[windowId] = visibleBounds[windowId]?.enclosing(record.bounds) ?: record.bounds
                if (record.hasContent()) out += record
            }
            if (depth >= MAX_DEPTH) { if (node.childCount > 0) gap = TreeGapCause.MAX_DEPTH; return }
            walkChildren(node, windowId, path, depth, nodeId)
        }

        private fun walkChildren(node: ScreenTreeNode, windowId: Int, path: String, depth: Int, nodeId: String) {
            // 即使每次取子节点都失败，也必须限制尝试次数。
            val children = node.childCount.coerceAtMost(MAX_VISITED - visited)
            if (children < node.childCount) gap = TreeGapCause.MAX_VISITED
            for (index in 0 until children) {
                if (exhausted) { visitedLimit(); return }
                val child = node.child(index)
                if (child == null) {
                    visited++
                    if (gap == null) gap = TreeGapCause.MISSING_CHILD
                    continue
                }
                try { walk(child, windowId, "$path.$index", depth + 1, nodeId) }
                finally { child.close() }
            }
        }
    }

    /** 读取内容的摘要反映所有已见变化，操控另按动作选择真正需要复核的目标。 */
    fun observe(
        windows: List<ScreenTreeWindow>, display: ScreenDisplay, generation: Long,
        foregroundPackage: String?, activeWindowId: Int?, observed: ObservedWindows? = null,
    ): Observation {
        val walk = Walk(windows).apply { read() }
        val screenWindows = windows.take(MAX_WINDOWS).map { it.window }
        val metadata = mapOf("display" to display.toMap(), "foregroundPackage" to foregroundPackage?.take(MAX_TEXT),
            "activeWindowId" to activeWindowId, "windows" to screenWindows.map { it.toMap() },
            "nodes" to walk.out.map { it.toMap() }, "truncated" to walk.gaps.isNotEmpty())
        val hash = Json.sha256(Json.of(metadata))
        val revision = Json.sha256(Json.of(listOf(hash, generation, observed?.targets?.map { it.packageName },
            walk.out.map { it.checkedState })))
        val snapshot = ScreenSnapshot(revision, hash, null, display, foregroundPackage?.take(MAX_TEXT), activeWindowId,
            screenWindows, walk.out, walk.gaps.isNotEmpty())
        return Observation(snapshot, generation, observed, walk.gaps, walk.visibleBounds, walk.completeWindows)
    }

    private fun ScreenNode.matches(query: ScreenReadQuery): Boolean {
        val filter = query.text
        val requiredDescription = query.description
        return depth <= query.maxDepth &&
            (filter == null || text?.contains(filter, ignoreCase = true) == true ||
                description?.contains(filter, ignoreCase = true) == true) &&
            (query.resourceId == null || resourceId == query.resourceId) &&
            (requiredDescription == null || description?.contains(requiredDescription, ignoreCase = true) == true)
    }

    fun select(snapshot: ScreenSnapshot, query: ScreenReadQuery): ScreenSnapshot {
        val candidates = if (query.operation == "state") emptyList() else snapshot.nodes.filter { it.matches(query) }
        val base = snapshot.copy(nodes = emptyList(), changed = query.previousHash?.let { it != snapshot.hash })
        val selected = selectWithinBudget(candidates, query, base)
        val result = base.copy(nodes = selected, truncated = snapshot.truncated ||
            (query.operation != "state" && (selected.size < candidates.size || snapshot.nodes.any { it.depth > query.maxDepth })))
        if (encodedSize(result.toMap()) > query.maxBytes) throw ScreenOperationException("SCREEN_RESULT_TOO_LARGE")
        return result
    }

    private fun selectWithinBudget(candidates: List<ScreenNode>, query: ScreenReadQuery, base: ScreenSnapshot): List<ScreenNode> {
        val limit = minOf(candidates.size, query.maxNodes)
        val selected = ArrayList<ScreenNode>(limit)
        var replyBytes = if (limit > 0) encodedSize(base.toMap()) else 0
        for (index in 0 until limit) {
            val node = candidates[index]
            // 空数组已计入元数据，每个节点只增加自身字节数和前面的逗号。
            val addedBytes = encodedSize(node.toMap()) + if (index == 0) 0 else 1
            if (replyBytes + addedBytes > query.maxBytes) break
            replyBytes += addedBytes
            selected += node
        }
        return selected
    }

    private fun encodedSize(fields: Map<String, Any?>) = Json.canonical(Json.of(fields)).toByteArray(Charsets.UTF_8).size

    internal fun describe(node: ScreenTreeNode, id: String, window: Int, parent: String?, depth: Int): ScreenNode =
        ScreenNode(id, window, parent, depth,
            if (node.password) null else node.text?.take(MAX_TEXT)?.takeIf { it.isNotBlank() },
            if (node.password) null else node.description?.take(MAX_TEXT)?.takeIf { it.isNotBlank() },
            node.resourceId?.take(MAX_TEXT), node.className?.take(MAX_TEXT), node.bounds,
            node.clickable, node.longClickable, node.scrollable, node.editable, node.focused, node.selected,
            node.enabled, node.password, node.checkedState)
}
