package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal const val MIRROR_HISTORY_WINDOW_SIZE = 50
internal const val MIRROR_HISTORY_CURSOR_PREFIX = "mirror-history:"

/** 已缓存的连续历史与首屏候选均按宿主消息顺序记录。正文仍使用原有的分条记录。 */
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
    val offlineIds: List<String> = coveredIds,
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

    fun withOlder(page: TimelinePage): MirrorHistoryWindow = copy(
        coveredIds = (page.messageIds() + coveredIds).distinct(),
        offlineIds = mergeOfflineOlder(page.messageIds()),
        remoteCursor = page.nextCursor,
        snapshotRevision = page.snapshotRevision ?: snapshotRevision,
        hasCompleteHistory = page.reachesStart(),
    )

    private fun mergeOfflineOlder(older: List<String>): List<String> {
        val bound = coveredIds.firstOrNull()
        val cachedPrefix = offlineIds.takeWhile { it != bound }
        val overlap = older.firstOrNull()?.let(cachedPrefix::indexOf) ?: -1
        return (cachedPrefix.take(overlap.coerceAtLeast(0)) + older + coveredIds).distinct()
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
            "offlineIds" to window.offlineIds,
            "liveIds" to window.liveIds,
            "prefetchedIds" to window.prefetchedIds.toList(),
        ))).toByteArray()
        try { documents.write("history-window:$id", bytes) } finally { bytes.fill(0) }
    }

    fun load(id: String): MirrorHistoryWindow? = read(id) ?: legacy(id)

    fun includeLive(id: String, messageId: String, isNewTail: (String?) -> Boolean) {
        val window = read(id) ?: return
        val known = messageId in window.coveredIds || messageId in window.liveIds
        if (!known && !isNewTail(window.liveIds.lastOrNull() ?: window.recentIds.lastOrNull())) return
        if (known && window.cachedUpdatedAt == null) return
        val liveIds = if (known) window.liveIds else (window.liveIds + messageId).takeLast(MIRROR_HISTORY_WINDOW_SIZE)
        // 新行可在离线重开时恢复，已存在的行只刷新缓存命中状态。
        save(id, window.copy(liveIds = liveIds, cachedUpdatedAt = null))
    }

    fun recentSlice(id: String, window: MirrorHistoryWindow, online: Boolean): MirrorHistorySlice {
        val ids = if (online) window.coveredIds else window.offlineIds
        val start = (ids.size - window.recentIds.size).coerceAtLeast(0)
        val next = nextCursor(id, window, ids, start, online)
        val rows = (window.recentIds + window.liveIds).distinct()
        return MirrorHistorySlice(rows, window.metadata(rows, next, start == 0))
    }

    fun olderSlice(id: String, window: MirrorHistoryWindow, cursor: String, online: Boolean): MirrorHistorySlice {
        val anchor = cursorAnchor(id, cursor)
        val connectedEnd = if (online) indexBefore(window.coveredIds, anchor) else -1
        val continuesConnected = connectedEnd > 0
        val ids = if (continuesConnected) window.coveredIds else window.offlineIds
        val end = if (continuesConnected) connectedEnd else indexBefore(ids, anchor)
        check(end > 0) { "CURSOR_EXPIRED" }
        var start = (end - MIRROR_HISTORY_WINDOW_SIZE).coerceAtLeast(0)
        if (start > 0) {
            val candidates = window.earlierTurnStartIds.toSet()
            val boundary = (start until end).firstOrNull { ids[it] in candidates }
            if (boundary != null) start = boundary
        }
        val next = nextCursor(id, window, ids, start, continuesConnected)
        val rows = ids.subList(start, end)
        return MirrorHistorySlice(rows, window.metadata(rows, next, start == 0 && ids == window.coveredIds))
    }

    /** 旧记录只有完整性字段与消息索引，按相同的分条读取路径惰性打开。 */
    fun legacy(id: String): MirrorHistoryWindow? = documents.readTimelineIndex(id)?.let { doc ->
        val ids = JsonFields.strings(doc, "recordIndex")
        val complete = JsonFields.bool(doc, "hasCompleteHistory") == true
        MirrorHistoryWindow(ids, ids.takeLast(MIRROR_HISTORY_WINDOW_SIZE), null, JsonFields.long(doc, "revision"),
            hasCompleteHistory = complete, hasRecentHistory = complete)
    }

    private fun nextCursor(id: String, window: MirrorHistoryWindow, ids: List<String>, start: Int, online: Boolean): String? = when {
        start > 0 -> localPrefix(id) + (ids.getOrNull(start)?.let { "row:$it" } ?: "end")
        online -> window.remoteCursor
        else -> null
    }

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
        offlineIds = JsonFields.strings(doc, "offlineIds").ifEmpty { JsonFields.strings(doc, "coveredIds") },
        liveIds = JsonFields.strings(doc, "liveIds"),
        prefetchedIds = JsonFields.strings(doc, "prefetchedIds").toSet(),
    )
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
    val prefix = continuation?.coveredIds.orEmpty()
    return MirrorHistoryWindow(
        coveredIds = (prefix + recent).distinct(), recentIds = recent,
        offlineIds = if (page.reachesStart()) recent else (this?.offlinePrefix(recent.firstOrNull()).orEmpty() + recent).distinct(),
        remoteCursor = if (continuation != null) continuation.remoteCursor else page.nextCursor,
        snapshotRevision = page.snapshotRevision,
        hasCompleteHistory = page.reachesStart() || continuation?.hasCompleteHistory == true,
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

private fun MirrorHistoryWindow.offlinePrefix(firstId: String?): List<String> {
    val overlap = offlineIds.indexOf(firstId ?: return emptyList())
    return offlineIds.take(overlap.coerceAtLeast(0))
}

private fun TimelinePage.reachesStart() = hasCompleteHistory && nextCursor == null

private fun TimelinePage.messageIds() = messages.map { it.id }.distinct()
