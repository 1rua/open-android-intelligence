package com.openandroidintelligence.mobile.conversations

import android.util.Log
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface MirrorOlderRead {
    data class Cached(val page: TimelinePage) : MirrorOlderRead
    data class Remote(val cursor: String) : MirrorOlderRead
}

/** 围住历史读取的提交阶段，在同一个事务内记录分页边界和预缓存新鲜度。 */
internal class MirrorProgressiveHistory(
    private val mirror: EncryptedConversationMirror,
    private val documents: SqliteConversationRecords,
    private val windows: MirrorHistoryWindows,
    private val turnFileChanges: MirrorTurnFileChanges,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun loadRecentWindow(id: String, online: Boolean): TimelinePage? = withContext(ioDispatcher) {
        mirror.readWindow(id) {
            val window = readLocalTimelineRecord(true) { windows.load(id) }
            if (window != null) return@readWindow mirror.projectHistorySlice(id, windows.recentSlice(id, window, online), recent = true)
            if (!mirror.hasLocalWindowRows(id)) return@readWindow null
            mirror.projectHistorySlice(id, MirrorHistorySlice(emptyList(), TimelinePage(emptyList(), null, hasCompleteHistory = false)), recent = true)
        }
    }

    suspend fun loadOlderWindow(id: String, cursor: String): TimelinePage? = readOlderWindow(id) { window ->
        mirror.projectHistorySlice(id, windows.olderSlice(id, window, cursor, online = false), recent = false)
    }

    suspend fun resolveOnlineOlderWindow(id: String, cursor: String): MirrorOlderRead? = readOlderWindow(id) { window ->
        val remote = windows.remoteCursorAtGap(id, window, cursor)
        if (remote != null) return@readOlderWindow MirrorOlderRead.Remote(remote)
        val slice = windows.olderSlice(id, window, cursor, online = true)
        MirrorOlderRead.Cached(mirror.projectHistorySlice(id, slice, recent = false))
    }

    private suspend fun <T> readOlderWindow(id: String, read: (MirrorHistoryWindow) -> T): T? = withContext(ioDispatcher) {
        mirror.readWindow(id) {
            val window = readLocalTimelineRecord(true) { windows.load(id) } ?: return@readWindow null
            read(window)
        }
    }

    suspend fun beginRecentWindow(id: String, stillCurrent: () -> Boolean): MirrorRecentRead =
        writeWindow(stillCurrent) {
            checkHistoryTarget(id)
            MirrorRecentRead(turnFileChanges.reserveVersion(), knownUpdatedAt(id))
        }

    suspend fun commitRecentWindow(
        id: String, read: MirrorRecentRead, page: TimelinePage, allowCodexRecovery: Boolean, stillCurrent: () -> Boolean,
    ): Pair<TimelinePage, Boolean> = try {
        writeWindow(stillCurrent) { saveRecentWindow(id, read, page) } to true
    } catch (failure: MirrorRecordCorruptionException) {
        if (!allowCodexRecovery) throw failure
        Log.w("ConversationMirror", "MIRROR_RECENT_WINDOW_FALLBACK ${failure.javaClass.simpleName}")
        writeWindow(stillCurrent) {
            checkHistoryTarget(id)
            documents.recoverCodexTimeline(id, page, failure, ::decodeMessage)
        } to false
    }

    private fun saveRecentWindow(id: String, read: MirrorRecentRead, page: TimelinePage): TimelinePage {
        checkHistoryTarget(id)
        val previous = windows.load(id)
        val window = if ((previous?.lastRecentReadVersion ?: 0L) > read.version) checkNotNull(previous) else {
            val liveIds = documents.retainLiveRows(id, previous?.liveIds.orEmpty(), page)
            val updated = previous.replaceRecent(page, read.version, read.updatedAt.takeIf { liveIds.isEmpty() }).copy(liveIds = liveIds)
            mirror.patchHistoryPage(id, page, updated, read.version)
            updated
        }
        val slice = windows.recentSlice(id, window, online = true)
        val accepted = window.lastRecentReadVersion == read.version
        val checked = if (accepted) slice.copy(metadata = slice.metadata.copy(
            projectionRetractions = page.projectionRetractions, executionEvents = page.executionEvents,
        )) else slice
        val visible = mirror.projectHistorySlice(id, checked, recent = true)
        // 空闲回执只属于本次远端读取，不能从磁盘读回或用于较旧结果。
        return visible.copy(idleGenerationRevision = page.idleGenerationRevision.takeIf { accepted })
    }

    suspend fun commitOlderWindow(
        id: String, cursor: String, page: TimelinePage, readVersion: Long, stillCurrent: () -> Boolean,
    ): TimelinePage = writeWindow(stillCurrent) {
        checkHistoryTarget(id)
        check(page.nextCursor != cursor) { "TIMELINE_CURSOR_CYCLE" }
        val previous = windows.load(id)
        val followsCurrent = previous?.remoteCursor == cursor
        val window = if (followsCurrent) previous?.withOlder(page) else null
        val canonical = mirror.patchHistoryPage(id, page, window, readVersion, preserveExistingRows = true)
        val slice = MirrorHistorySlice(canonical.messages.map { it.id }.distinct(), canonical.copy(idleGenerationRevision = null))
        mirror.projectHistorySlice(id, slice, recent = false)
    }

    /** 任务只读取已提交且属于本工作区的最近窗口状态。 */
    suspend fun isPrefetchCurrent(conversationId: String, updatedAt: Long): Boolean = withContext(ioDispatcher) {
        mirror.readWindow(conversationId) { isWindowCurrent(conversationId, updatedAt) } ?: false
    }

    private fun isWindowCurrent(id: String, updatedAt: Long): Boolean = updatedAt > 0L &&
        windows.read(id)?.cachedUpdatedAt?.let { it >= updatedAt } == true

    /** 已归档、已接收的消息才证明远端非空。未派发的本机草稿不能锁死新会话。 */
    suspend fun hasSavedHistory(id: String): Boolean = withContext(ioDispatcher) {
        mirror.readWindow(id) { hasSavedHistory(id, windows.load(id)) } ?: false
    }

    private fun hasSavedHistory(id: String, window: MirrorHistoryWindow?): Boolean {
        if (mirror.loadSendAtoms(id).any { !it.isDeleted && it.submissionState == LocalSubmissionState.ACCEPTED }) return true
        if (mirror.legacySent(id).any { !it.isDeleted }) return true
        if (window == null) return false
        val known = window.liveIds.asSequence() + window.coveredIds.asReversed() + window.cachedOlderSegments.asSequence().flatten()
        return known.any { key ->
            val row = documents.readTimelineRow(id, key) ?: return@any false
            !row.isDeleted && !mirror.isTombstoned(id, key) && !mirror.isProjectionRetracted(id, row)
        }
    }

    /** 写入最近页、目录摘要及更新时间在同一个加密事务中完成。 */
    suspend fun commitPrefetchedRecent(
        summary: ConversationSummary, page: TimelinePage, backend: String?, stillCurrent: () -> Boolean,
    ): Boolean = try {
        writeWindow(stillCurrent) {
            // 与写入共用一个事务，避免预取期间新落盘的消息被空页冲掉。
            val id = summary.id.value
            if (backend == "antigravity" && page.messages.isEmpty() && hasSavedHistory(id, windows.load(id))) {
                return@writeWindow false
            }
            savePrefetchedWindow(summary, page)
        }
    } catch (aborted: MirrorHistoryWriteAborted) {
        Log.d("ConversationMirror", aborted.message.orEmpty())
        false
    }

    private fun savePrefetchedWindow(summary: ConversationSummary, page: TimelinePage): Boolean {
        val id = summary.id.value
        checkHistoryTarget(id)
        if (!page.hasRecentHistory || summary.updatedAt <= 0L || isWindowCurrent(id, summary.updatedAt)) return false
        if (summary.updatedAt < (knownUpdatedAt(id) ?: 0L)) return false
        val previous = windows.load(id)
        val background = page.forMirrorPrefetch()
        val kept = previous?.prefetchedIds.orEmpty()
        val rows = background.messages.filter { row -> isPrefetchWritable(id, row, kept) }
        val liveIds = documents.retainLiveRows(id, previous?.liveIds.orEmpty(), background)
        if (liveIds.isNotEmpty()) return false
        val readVersion = turnFileChanges.reserveVersion()
        val window = previous.replaceRecent(background, readVersion, summary.updatedAt).copy(prefetchedIds = rows.mapTo(hashSetOf()) { it.id })
        val diffs = turnFileChanges.onlyUnknown(id, background.turnFileChanges)
        mirror.patchHistoryPage(id, background.copy(messages = rows, turnFileChanges = diffs), window, readVersion)
        savePrefetchSummary(summary)
        return true
    }

    private fun isPrefetchWritable(id: String, row: TimelineMessage, previousCacheIds: Set<String>): Boolean {
        check(row.conversationId?.value?.let { it == id } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
        val previous = documents.readTimelineRow(id, row.id) ?: return true
        return row.isDeleted || (row.id in previousCacheIds && previous.contentRevision == null)
    }

    private suspend fun <T> writeWindow(stillCurrent: () -> Boolean, action: () -> T): T = withContext(ioDispatcher) {
        val coroutine = currentCoroutineContext()
        synchronized(mirror) {
            documents.transaction {
                coroutine.ensureActive()
                if (!stillCurrent()) throw MirrorHistoryWriteAborted()
                val result = action()
                coroutine.ensureActive()
                if (!stillCurrent()) throw MirrorHistoryWriteAborted()
                result
            }
        }
    }

    private fun checkHistoryTarget(id: String) {
        if (mirror.isConversationDeleted(id)) throw MirrorHistoryWriteAborted()
    }

    private fun knownUpdatedAt(id: String): Long? {
        val record = documents.readThreadRecord(id)
        val authority = record?.let { try { JsonFields.long(JsonFields.obj(Json.parse(it.decodeToString())), "updatedAt") } finally { it.fill(0) } }
        return listOfNotNull(authority, prefetchSummary(id)?.updatedAt).maxOrNull()
    }

    private fun savePrefetchSummary(summary: ConversationSummary) {
        val title = ContextInjectionFilter.sanitizeTitleText(summary.title)
        val bytes = Json.canonical(Json.of(mapOf("id" to summary.id.value, "title" to title,
            "updatedAt" to summary.updatedAt, "archived" to summary.archived))).toByteArray()
        try { documents.write("prefetch-summary:${summary.id.value}", bytes) } finally { bytes.fill(0) }
    }

    fun prefetchSummaries(): List<ConversationSummary> = documents.keys("prefetch-summary")
        .mapNotNull { prefetchSummary(it.removePrefix("prefetch-summary:")) }

    private fun prefetchSummary(id: String): ConversationSummary? = documents.read("prefetch-summary:$id")?.let { bytes ->
        try {
            val record = JsonFields.obj(Json.parse(bytes.decodeToString())) ?: throw MirrorRecordCorruptionException()
            check(JsonFields.string(record, "id") == id) { "MIRROR_SCOPE_MISMATCH" }
            ConversationSummary(ConversationId(id), JsonFields.string(record, "title") ?: "",
                JsonFields.long(record, "updatedAt") ?: 0L, JsonFields.bool(record, "archived") == true)
        } finally {
            bytes.fill(0)
        }
    }
}
