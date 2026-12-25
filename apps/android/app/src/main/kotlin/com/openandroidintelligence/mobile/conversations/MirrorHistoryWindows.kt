package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.inTimelineOrder
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal const val MIRROR_HISTORY_WINDOW_SIZE = 50
internal const val MIRROR_HISTORY_CURSOR_PREFIX = "mirror-history:"

/** 当前连续覆盖与首屏候选均按宿主消息顺序记录。正文仍使用原有的分条记录。 */
internal data class MirrorHistoryWindow(
    val coveredIds: List<String>,
    val recentIds: List<String>,
    val remoteCursor: String?,
    val snapshotRevision: Long?,
    val hasCompleteHistory: Boolean,
    val hasRecentHistory: Boolean,
    val recentTurnStartId: String? = null,
    val earlierTurnStartIds: List<String> = emptyList(),
    val lastRecentReadVersion: Long = 0,
    val cachedUpdatedAt: Long? = null,
    /** 独立保存的旧区段，按从旧到新排列；区段之间的连续性尚未核验。 */
    val cachedOlderSegments: List<List<String>> = emptyList(),
    val liveIds: List<String> = emptyList(),
    val prefetchedIds: Set<String> = emptySet(),
) {
    fun metadata(ids: List<String>, nextCursor: String?, reachedStart: Boolean) = TimelinePage(
        messages = emptyList(), nextCursor = nextCursor, snapshotRevision = snapshotRevision,
        hasCompleteHistory = hasCompleteHistory && reachedStart, hasRecentHistory = hasRecentHistory,
        recentTurnStartId = recentTurnStartId?.takeIf { it in ids },
        earlierTurnStartIds = earlierTurnStartIds.filter { it in ids },
    )

    fun checkpointIds(): List<String> {
        val start = recentTurnStartId?.let(recentIds::indexOf)?.coerceAtLeast(0) ?: 0
        return (recentIds.drop(start) + liveIds).distinct()
    }

    fun withOlder(page: TimelinePage): MirrorHistoryWindow {
        val known = coveredIds.toHashSet()
        val covered = page.messageIds().filterNot(known::contains) + coveredIds
        val complete = page.reachesStart()
        return copy(
            coveredIds = covered,
            cachedOlderSegments = if (complete) emptyList() else cachedBefore(covered),
            remoteCursor = page.nextCursor,
            snapshotRevision = page.snapshotRevision ?: snapshotRevision,
            hasCompleteHistory = complete,
        )
    }

    fun cachedSegments(): List<List<String>> = (cachedOlderSegments + listOf(coveredIds)).filter { it.isNotEmpty() }

    /** 保留当前覆盖之前的缓存。没有共同锚点时，原有区段保持独立。 */
    fun cachedBefore(covered: List<String>): List<List<String>> = buildList {
        val coveredSet = covered.toHashSet()
        for (segment in cachedSegments()) {
            val overlap = segment.indexOfFirst(coveredSet::contains)
            if (overlap < 0) {
                add(segment)
                continue
            }
            if (overlap > 0) add(segment.take(overlap))
            break
        }
    }
}

internal class MirrorHistoryWindows(private val documents: SqliteConversationRecords, private val scopeHash: String) {
    fun read(id: String): MirrorHistoryWindow? = documents.read("history-window:$id")?.let { bytes ->
        try { decode(JsonFields.obj(Json.parse(bytes.decodeToString())) ?: throw MirrorRecordCorruptionException()) }
        finally { bytes.fill(0) }
    }

    fun save(id: String, window: MirrorHistoryWindow) {
        val bytes = Json.canonical(Json.of(mapOf(
            "coveredIds" to window.coveredIds,
            "recentIds" to window.recentIds,
            "remoteCursor" to window.remoteCursor,
            "snapshotRevision" to window.snapshotRevision,
            "hasCompleteHistory" to window.hasCompleteHistory,
            "hasRecentHistory" to window.hasRecentHistory,
            "recentTurnStartId" to window.recentTurnStartId,
            "earlierTurnStartIds" to window.earlierTurnStartIds,
            "lastRecentReadVersion" to window.lastRecentReadVersion,
            "cachedUpdatedAt" to window.cachedUpdatedAt,
            "cachedOlderSegments" to window.cachedOlderSegments,
            "liveIds" to window.liveIds,
            "prefetchedIds" to window.prefetchedIds.toList(),
        ))).toByteArray()
        try { documents.write("history-window:$id", bytes) } finally { bytes.fill(0) }
    }

    fun load(id: String): MirrorHistoryWindow? = read(id) ?: legacy(id)

    fun includeLive(
        id: String, row: TimelineMessage, wasStored: Boolean, replacedIds: Set<String>, origin: StreamPresentationOrigin,
    ) {
        val window = read(id) ?: return trackFirstLiveRow(id, row, wasStored, origin)
        val liveIds = window.updatedLiveIds(row.id, replacedIds) { tailId ->
            val tail = tailId?.let { documents.readTimelineRow(id, it) }
            tail == null || (!wasStored && belongsToLiveTail(row, tail, origin))
        } ?: return
        if (liveIds == window.liveIds && window.cachedUpdatedAt == null) return
        save(id, window.copy(liveIds = liveIds, cachedUpdatedAt = null))
    }

    /** 第一次联网读到覆盖信息前，记录已经观察到的实时行。 */
    private fun trackFirstLiveRow(id: String, row: TimelineMessage, wasStored: Boolean, origin: StreamPresentationOrigin) {
        if (wasStored || !row.hasLivePosition(origin)) return
        val window = legacy(id) ?: return
        save(id, window.copy(coveredIds = window.coveredIds - row.id, recentIds = window.recentIds - row.id,
            liveIds = listOf(row.id)))
    }

    private fun belongsToLiveTail(row: TimelineMessage, tail: TimelineMessage, origin: StreamPresentationOrigin): Boolean {
        val history = row.historySequence
        val tailHistory = tail.historySequence
        if (history != null && tailHistory != null) return history >= tailHistory
        if (row.hasLivePosition(origin)) return true
        return row.timestamp >= tail.timestamp
    }

    private fun TimelineMessage.hasLivePosition(origin: StreamPresentationOrigin): Boolean =
        origin == StreamPresentationOrigin.LIVE || orderSequence != null && historySequence == null

    private fun MirrorHistoryWindow.updatedLiveIds(
        messageId: String, replacedIds: Set<String>, isNewTail: (String?) -> Boolean,
    ): List<String>? {
        if (messageId in liveIds || messageId in recentIds) return liveIds
        val replacesRecent = replacedIds.any { it in liveIds || it in recentIds }
        if (!replacesRecent && messageId in coveredIds) return liveIds
        if (isNewTail(liveIds.lastOrNull()) && isNewTail(recentIds.lastOrNull())) {
            return (liveIds + messageId).takeLast(MIRROR_HISTORY_WINDOW_SIZE)
        }
        // 保留撤回行的索引和原有尾行边界，避免无关旧消息进入首屏。
        return if (replacesRecent) listOf(messageId) + liveIds.takeLast(MIRROR_HISTORY_WINDOW_SIZE - 1) else null
    }

    fun recentSlice(id: String, window: MirrorHistoryWindow, online: Boolean): MirrorHistorySlice {
        val ids = window.coveredIds
        val start = (ids.size - window.recentIds.size).coerceAtLeast(0)
        val boundary = if (online) window.remoteCursor else cachedBoundary(id, window)
        val next = if (start > 0) localCursor(id, ids.getOrNull(start)) else boundary
        val rows = (window.recentIds + window.liveIds).distinct()
        return MirrorHistorySlice(rows, window.metadata(rows, next, next == null))
    }

    fun olderSlice(id: String, window: MirrorHistoryWindow, cursor: String, online: Boolean): MirrorHistorySlice {
        val anchor = cursorAnchor(id, cursor)
        val end = if (online) indexBefore(window.coveredIds, anchor) else -1
        if (end > 0) return sliceBefore(id, window, window.coveredIds, end, window.remoteCursor, connected = true)
        return cachedOlderSlice(id, window, anchor)
    }

    /** 从离线恢复时，跨区段的本地游标应先走当前远端边界。 */
    fun remoteCursorAtGap(id: String, window: MirrorHistoryWindow, cursor: String): String? {
        val remote = window.remoteCursor ?: return null
        val anchor = cursorAnchor(id, cursor)
        val end = indexBefore(window.coveredIds, anchor)
        if (end > 0) return null
        return remote.takeIf { end == 0 || window.cachedOlderSegments.any { indexBefore(it, anchor) >= 0 } }
    }

    private fun cachedOlderSlice(id: String, window: MirrorHistoryWindow, anchor: String): MirrorHistorySlice {
        val segments = window.cachedSegments()
        val anchored = segments.indexOfLast { indexBefore(it, anchor) >= 0 }
        check(anchored >= 0) { "CURSOR_EXPIRED" }
        val offset = indexBefore(segments[anchored], anchor)
        // 到达区段起点后，下一页从前一个区段的末尾读取。
        val index = if (offset > 0) anchored else anchored - 1
        check(index >= 0) { "CURSOR_EXPIRED" }
        val rows = segments[index]
        val end = if (index == anchored) offset else rows.size
        val boundary = if (index > 0) localCursor(id, rows.first()) else null
        return sliceBefore(id, window, rows, end, boundary, connected = index == 0 && rows == window.coveredIds)
    }

    private fun sliceBefore(
        id: String, window: MirrorHistoryWindow, ids: List<String>, end: Int, boundary: String?, connected: Boolean,
    ): MirrorHistorySlice {
        var start = (end - MIRROR_HISTORY_WINDOW_SIZE).coerceAtLeast(0)
        if (start > 0) {
            val candidates = window.earlierTurnStartIds.toSet()
            val turnStart = (start until end).firstOrNull { ids[it] in candidates }
            if (turnStart != null) start = turnStart
        }
        val rows = ids.subList(start, end)
        val next = if (start > 0) localCursor(id, rows.first()) else boundary
        return MirrorHistorySlice(rows, window.metadata(rows, next, start == 0 && connected))
    }

    /** 旧记录只有完整性字段与消息索引，按相同的分条读取路径惰性打开。 */
    fun legacy(id: String): MirrorHistoryWindow? = documents.readTimelineIndex(id)?.let { doc ->
        val ids = JsonFields.strings(doc, "recordIndex")
        val complete = JsonFields.bool(doc, "hasCompleteHistory") == true
        MirrorHistoryWindow(ids, ids.takeLast(MIRROR_HISTORY_WINDOW_SIZE), null, JsonFields.long(doc, "revision"),
            hasCompleteHistory = complete, hasRecentHistory = complete)
    }

    private fun cachedBoundary(id: String, window: MirrorHistoryWindow): String? =
        if (window.cachedOlderSegments.isEmpty()) null else localCursor(id, window.coveredIds.firstOrNull())

    private fun localCursor(id: String, anchor: String?): String = localPrefix(id) + (anchor?.let { "row:$it" } ?: "end")

    private fun cursorAnchor(id: String, cursor: String): String {
        val prefix = localPrefix(id)
        check(cursor.startsWith(prefix)) { "CURSOR_EXPIRED" }
        return cursor.removePrefix(prefix)
    }

    private fun indexBefore(ids: List<String>, anchor: String): Int =
        if (anchor == "end") ids.size else ids.indexOf(anchor.removePrefix("row:"))

    private fun localPrefix(id: String) = MIRROR_HISTORY_CURSOR_PREFIX + SqliteConversationRecords.digest("$scopeHash:$id") + ":"

    private fun decode(doc: JsonValue.JObject) = MirrorHistoryWindow(
        coveredIds = JsonFields.strings(doc, "coveredIds"),
        recentIds = JsonFields.strings(doc, "recentIds"),
        remoteCursor = JsonFields.string(doc, "remoteCursor"),
        snapshotRevision = JsonFields.long(doc, "snapshotRevision"),
        hasCompleteHistory = JsonFields.bool(doc, "hasCompleteHistory") == true,
        hasRecentHistory = JsonFields.bool(doc, "hasRecentHistory") == true,
        recentTurnStartId = JsonFields.string(doc, "recentTurnStartId"),
        earlierTurnStartIds = JsonFields.strings(doc, "earlierTurnStartIds"),
        lastRecentReadVersion = JsonFields.long(doc, "lastRecentReadVersion") ?: 0,
        cachedUpdatedAt = JsonFields.long(doc, "cachedUpdatedAt"),
        cachedOlderSegments = decodeCachedOlderSegments(doc),
        liveIds = JsonFields.strings(doc, "liveIds"),
        prefetchedIds = JsonFields.strings(doc, "prefetchedIds").toSet(),
    )

    private fun decodeCachedOlderSegments(doc: JsonValue.JObject): List<List<String>> {
        val saved = JsonFields.array(JsonFields.field(doc, "cachedOlderSegments"))
        if (saved != null) return saved.items.mapNotNull(JsonFields::array).map { segment ->
            segment.items.mapNotNull { (it as? JsonValue.JString)?.value }
        }.filter { it.isNotEmpty() }

        // 旧索引中，当前连续区段之前的行只用于离线阅读。
        val firstCovered = JsonFields.strings(doc, "coveredIds").firstOrNull()
        val prior = JsonFields.strings(doc, "offlineIds").takeWhile { it != firstCovered }
        return listOf(prior).filter { it.isNotEmpty() }
    }
}

internal data class MirrorHistorySlice(val ids: List<String>, val metadata: TimelinePage)

/** 可见性变化可能移除轮次首行，改用它之后仍可显示的第一行。 */
internal fun TimelinePage.withVisibleTurnStarts(orderedIds: List<String>): TimelinePage {
    val visible = messages.mapTo(hashSetOf()) { it.id }
    val start = recentTurnStartId?.let(orderedIds::indexOf)?.takeIf { it >= 0 }
    return copy(
        recentTurnStartId = start?.let { orderedIds.drop(it).firstOrNull(visible::contains) },
        earlierTurnStartIds = earlierTurnStartIds.filter(visible::contains),
    )
}

internal data class MirrorRecentRead(val version: Long, val updatedAt: Long?)

/** 回滚仅由本轮资格失效引发的写入，磁盘故障由调用方按原规则处理。 */
internal class MirrorHistoryWriteAborted : kotlinx.coroutines.CancellationException("MIRROR_HISTORY_WRITE_ABORTED")

internal fun MirrorHistoryWindow?.replaceRecent(page: TimelinePage, readVersion: Long, updatedAt: Long?): MirrorHistoryWindow {
    val recent = page.messageIds()
    val continuation = this?.continuationFor(page, recent.firstOrNull())
    val covered = (continuation?.coveredIds.orEmpty() + recent).distinct()
    val complete = page.reachesStart() || continuation?.hasCompleteHistory == true
    return MirrorHistoryWindow(
        coveredIds = covered, recentIds = recent,
        cachedOlderSegments = if (complete) emptyList() else this?.cachedBefore(covered).orEmpty(),
        remoteCursor = if (continuation != null) continuation.remoteCursor else page.nextCursor,
        snapshotRevision = page.snapshotRevision,
        hasCompleteHistory = complete,
        hasRecentHistory = page.hasRecentHistory,
        recentTurnStartId = page.recentTurnStartId, earlierTurnStartIds = page.earlierTurnStartIds,
        lastRecentReadVersion = readVersion, cachedUpdatedAt = updatedAt.takeIf { page.hasRecentHistory },
    )
}

private fun MirrorHistoryWindow.continuationFor(page: TimelinePage, firstId: String?): MirrorHistoryWindow? {
    if (page.reachesStart() || snapshotRevision == null || snapshotRevision != page.snapshotRevision) return null
    if (remoteCursor == null && !hasCompleteHistory) return null
    val overlap = coveredIds.indexOf(firstId ?: return null)
    if (overlap < 0) return null
    return copy(coveredIds = coveredIds.take(overlap))
}

private fun TimelinePage.reachesStart() = hasCompleteHistory && nextCursor == null

private fun TimelinePage.messageIds() = messages.inTimelineOrder().map { it.id }.distinct()

/** 只采信实际读取过的会话历史，窗口缺失不代表会话为空。 */
internal fun SqliteConversationRecords.submissionBoundary(id: String, window: MirrorHistoryWindow?): Long? {
    if (window == null || !window.hasRecentHistory) return null
    if (window.recentIds.isEmpty()) return (-1L).takeIf { window.hasCompleteHistory }
    // 归档行按序号升序保存。尾部可能还有实时增量，不能用它们覆盖已核实的发送边界。
    return window.recentIds.asReversed().firstNotNullOfOrNull { readTimelineRow(id, it)?.historySequence }
}
