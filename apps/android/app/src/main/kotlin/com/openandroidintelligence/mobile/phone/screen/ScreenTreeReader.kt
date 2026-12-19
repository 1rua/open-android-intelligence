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

    internal class Observation(
        val display: ScreenDisplay,
        val nodes: List<ScreenNode>,
        val foregroundRevision: String?,
        val verifiedStatusBarIds: Set<Int>,
        val networkSpeedWindowIds: Set<Int>,
        val gaps: List<ScreenTreeGap>,
        val visibleBounds: Map<Int, ScreenBounds>,
        buildSnapshot: () -> ScreenSnapshot,
    ) {
        // 派发前复核只用前台证明，无需重新编码会发给客户端的完整快照。
        val snapshot by lazy(LazyThreadSafetyMode.NONE, buildSnapshot)
    }

    private data class Traversal(val nodes: List<ScreenNode>, val gaps: List<ScreenTreeGap>, val activeTreeComplete: Boolean)

    private fun ScreenNode.hasContent(): Boolean =
        text != null || description != null || resourceId != null ||
            clickable || longClickable || scrollable || editable || password

    /** 每轮单独统计节点和窗口完整性，保留全局预算和每个窗口的局部截断标志。 */
    private inner class Walk(private val windows: List<ScreenTreeWindow>) {
        private val out = ArrayList<ScreenNode>()
        val visibleBounds = mutableMapOf<Int, ScreenBounds>()
        private var visited = 0
        private val gaps = mutableListOf<ScreenTreeGap>()
        private var gap: TreeGapCause? = null
        private val exhausted get() = visited >= MAX_VISITED || out.size >= MAX_NODES

        private fun visitedLimit() {
            gap = if (out.size >= MAX_NODES) TreeGapCause.MAX_NODES else TreeGapCause.MAX_VISITED
        }

        fun read(activeWindowId: Int?): Traversal {
            var activeTreeComplete = false
            for ((index, window) in windows.withIndex()) {
                gap = null
                if (index >= MAX_WINDOWS) gap = TreeGapCause.MAX_WINDOWS
                else walk(window.root, window.window.id, "0", 0, null)
                if (window.window.id == activeWindowId) activeTreeComplete = gap == null
                gap?.let { gaps += ScreenTreeGap(window.window, window.packageName, window.root.bounds, it) }
                if (index >= MAX_WINDOWS || gap == TreeGapCause.MAX_NODES || gap == TreeGapCause.MAX_VISITED) break
            }
            return Traversal(out, gaps, activeTreeComplete)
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

    fun observe(
        windows: List<ScreenTreeWindow>, display: ScreenDisplay, generation: Long,
        foregroundPackage: String?, activeWindowId: Int?,
        controlGeneration: Long? = null,
        foregroundGeneration: Long? = null,
        foregroundWindows: List<ScreenWindowState> = emptyList(),
        dragSelection: Map<String, Boolean> = emptyMap(),
    ): Observation {
        val walk = Walk(windows)
        val (out, gaps, activeTreeComplete) = walk.read(activeWindowId)
        val truncated = gaps.isNotEmpty()
        val nodeMaps = out.map { it.toMap() }
        val screenWindows = windows.take(MAX_WINDOWS).map { it.window }
        val metadata = mapOf("display" to display.toMap(), "foregroundPackage" to foregroundPackage?.take(MAX_TEXT),
            "activeWindowId" to activeWindowId, "windows" to screenWindows.map { it.toMap() },
            "nodes" to nodeMaps, "truncated" to truncated)
        // 业务树完整且窗口已核实时，操控修订才忽略网速数值。
        val verifiedGeneration = controlGeneration?.takeUnless { truncated }
        val speedWindows = if (verifiedGeneration == null) emptySet() else windows.filter {
            isStatusBarWindow(it.window.type, it.packageName, it.window.bounds, it.window.active, it.window.focused)
        }.mapNotNullTo(mutableSetOf()) { win ->
            win.window.id.takeIf { id -> out.any { it.windowId == id && it.isNetworkSpeedLabel() } }
        }
        val verifiedStatusBars = if (foregroundGeneration != null && activeTreeComplete && windows.size <= MAX_WINDOWS) {
            windows.filter { isVerifiedStatusBar(it.window, it.packageName, out) }.mapTo(mutableSetOf()) { it.window.id }
        } else emptySet()
        val foregroundRevision = foregroundRevision(metadata, out, nodeMaps, verifiedStatusBars,
            foregroundGeneration, foregroundWindows, dragSelection)
        return Observation(display, out, foregroundRevision, verifiedStatusBars, speedWindows, gaps, walk.visibleBounds) {
            val hash = Json.sha256(Json.of(metadata))
            val controlHash = if (speedWindows.isEmpty()) hash else {
                val nodes = out.mapIndexed { index, node ->
                    if (node.windowId in speedWindows && node.isNetworkSpeedLabel()) nodeMaps[index] + ("text" to null) else nodeMaps[index]
                }
                Json.sha256(Json.of(metadata + ("nodes" to nodes)))
            }
            val revision = Json.sha256(Json.of(mapOf("hash" to controlHash, "generation" to (verifiedGeneration ?: generation),
                "statusRecheck" to (verifiedGeneration != null))))
            ScreenSnapshot(revision, hash, null, display, foregroundPackage?.take(MAX_TEXT), activeWindowId,
                screenWindows, out, truncated, foregroundRevision)
        }
    }

    private fun foregroundRevision(
        metadata: Map<String, Any?>, out: List<ScreenNode>, nodeMaps: List<Map<String, Any?>>,
        verifiedStatusBars: Set<Int>, foregroundGeneration: Long?, foregroundWindows: List<ScreenWindowState>,
        dragSelection: Map<String, Boolean>,
    ): String? {
        if (verifiedStatusBars.isEmpty()) return null
        return Json.sha256(Json.of(metadata + mapOf(
            "nodes" to nodeMaps.mapIndexedNotNull { index, fields ->
                val node = out[index]
                if (node.windowId in verifiedStatusBars && node.isPassiveStatusPresentation()) return@mapIndexedNotNull null
                val previousSelection = dragSelection[node.nodeId]
                if (previousSelection == null || previousSelection == node.selected) fields else fields + ("selected" to previousSelection)
            },
            "statusBarIds" to verifiedStatusBars.sorted(),
            "targetWindows" to foregroundWindows.map {
                listOf(it.id, it.type, it.layer, it.active, it.focused, it.bounds.toMap(), it.packageName)
            },
            "foregroundGeneration" to foregroundGeneration,
        )))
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
            node.enabled, node.password)
}
