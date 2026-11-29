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
        buildSnapshot: () -> ScreenSnapshot,
    ) {
        // 派发前复核只用前台证明，无需重新编码会发给客户端的完整快照。
        val snapshot by lazy(LazyThreadSafetyMode.NONE, buildSnapshot)
    }

    fun observe(
        windows: List<ScreenTreeWindow>, display: ScreenDisplay, generation: Long,
        foregroundPackage: String?, activeWindowId: Int?,
        controlGeneration: Long? = null,
        foregroundGeneration: Long? = null,
        foregroundWindows: List<ScreenWindowState> = emptyList(),
        dragSelection: Map<String, Boolean> = emptyMap(),
    ): Observation {
        val out = ArrayList<ScreenNode>()
        var visited = 0
        var truncated = windows.size > MAX_WINDOWS
        var activeTreeComplete = false
        var windowComplete = true
        fun truncateWindow() { truncated = true; windowComplete = false }
        fun walk(node: ScreenTreeNode, windowId: Int, path: String, depth: Int, parent: String?) {
            if (visited >= MAX_VISITED || out.size >= MAX_NODES) { truncateWindow(); return }
            visited++
            val nodeId = "w$windowId:$path"
            val record = describe(node, nodeId, windowId, parent, depth)
            if (node.visible && record.bounds.right > record.bounds.left && record.bounds.bottom > record.bounds.top &&
                (record.text != null || record.description != null || record.resourceId != null ||
                    record.clickable || record.longClickable || record.scrollable || record.editable || record.password)) {
                out += record
            }
            if (depth >= MAX_DEPTH) { if (node.childCount > 0) truncateWindow(); return }
            // childCount itself can be enormous even when getChild returns null.
            val children = node.childCount.coerceAtMost(MAX_VISITED - visited)
            if (children < node.childCount) truncateWindow()
            for (index in 0 until children) {
                if (visited >= MAX_VISITED || out.size >= MAX_NODES) { truncateWindow(); return }
                val child = node.child(index)
                if (child == null) {
                    visited++
                    truncateWindow()
                    continue
                }
                try { walk(child, windowId, "$path.$index", depth + 1, nodeId) }
                finally { child.close() }
            }
        }
        for (window in windows.take(MAX_WINDOWS)) {
            if (visited >= MAX_VISITED || out.size >= MAX_NODES) { truncateWindow(); break }
            windowComplete = true
            walk(window.root, window.window.id, "0", 0, null)
            if (window.window.id == activeWindowId) activeTreeComplete = windowComplete
        }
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
        val foregroundRevision = if (verifiedStatusBars.isNotEmpty()) {
            Json.sha256(Json.of(metadata + mapOf(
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
        } else null
        return Observation(display, out, foregroundRevision, verifiedStatusBars, speedWindows) {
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

    fun select(snapshot: ScreenSnapshot, query: ScreenReadQuery): ScreenSnapshot {
        val text = query.text
        val description = query.description
        val candidates = if (query.operation == "state") emptyList() else snapshot.nodes.filter { node ->
            node.depth <= query.maxDepth &&
                (text == null || node.text?.contains(text, ignoreCase = true) == true ||
                    node.description?.contains(text, ignoreCase = true) == true) &&
                (query.resourceId == null || node.resourceId == query.resourceId) &&
                (description == null || node.description?.contains(description, ignoreCase = true) == true)
        }
        val base = snapshot.copy(nodes = emptyList(), changed = query.previousHash?.let { it != snapshot.hash })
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
        val result = base.copy(nodes = selected, truncated = snapshot.truncated ||
            (query.operation != "state" && (selected.size < candidates.size || snapshot.nodes.any { it.depth > query.maxDepth })))
        if (encodedSize(result.toMap()) > query.maxBytes) throw ScreenOperationException("SCREEN_RESULT_TOO_LARGE")
        return result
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
