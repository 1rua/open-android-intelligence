package com.openandroidintelligence.mobile

import android.util.Log
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class RemotePrefetchPosition(
    val workspaceId: String,
    val pageCursor: String? = null,
    val afterSessionId: String? = null,
)

internal data class RemotePrefetchPage(val sessions: List<ConversationSummary>, val nextCursor: String?)

/** 每轮有界扫描。命中镜像不耗费读历史配额，但仍计入目录页预算。 */
internal class RemoteHistoryPrefetchBatch(
    private val now: () -> Long = System::currentTimeMillis,
    private val wait: suspend (Long) -> Unit = { delay(it) },
) {
    interface Source {
        suspend fun workspaceIds(): List<String>
        suspend fun list(workspaceId: String, cursor: String?): RemotePrefetchPage
        suspend fun isCurrent(workspaceId: String, summary: ConversationSummary): Boolean
        suspend fun cache(workspaceId: String, summary: ConversationSummary)
    }

    private class Budget(val cutoff: Long, val started: Long) {
        var pages = 0
        var attempts = 0
    }

    suspend fun run(
        source: Source,
        position: RemotePrefetchPosition?,
        stillCurrent: () -> Boolean,
        savePosition: (RemotePrefetchPosition?) -> Unit,
    ) {
        checkCurrent(stillCurrent)
        val started = now()
        val budget = Budget(started - RECENT_MILLIS, started)
        val workspaces = source.workspaceIds().distinct().sorted()
        val start = workspaces.indexOfFirst { it == position?.workspaceId }.coerceAtLeast(0)
        for (id in workspaces.drop(start)) {
            if (budget.pages >= MAX_PAGES || budget.attempts >= MAX_SESSIONS) break
            val resume = position?.takeIf { it.workspaceId == id } ?: RemotePrefetchPosition(id)
            val next = scanWorkspace(source, resume, budget, stillCurrent)
            checkCurrent(stillCurrent)
            savePosition(next ?: workspaces.getOrNull(workspaces.indexOf(id) + 1)?.let(::RemotePrefetchPosition))
            if (next != null) break
        }
        if (workspaces.isEmpty()) savePosition(null)
    }

    private suspend fun scanWorkspace(
        source: Source,
        start: RemotePrefetchPosition,
        budget: Budget,
        stillCurrent: () -> Boolean,
    ): RemotePrefetchPosition? {
        var position = start
        val seen = mutableSetOf<String?>()
        while (budget.pages < MAX_PAGES && seen.add(position.pageCursor)) {
            checkCurrent(stillCurrent)
            budget.pages++
            val page = readPage(source, position) ?: return null
            val next = cachePage(source, position, page, budget, stillCurrent)
            if (next != null) return next
            val cursor = page.nextCursor?.takeIf(String::isNotBlank) ?: return null
            position = RemotePrefetchPosition(start.workspaceId, cursor)
        }
        return position.takeUnless { it.pageCursor in seen }
    }

    private suspend fun readPage(source: Source, position: RemotePrefetchPosition): RemotePrefetchPage? = try {
        source.list(position.workspaceId, position.pageCursor)
    } catch (failure: RemoteSessionException) {
        if (position.pageCursor == null || failure.code != "CURSOR_EXPIRED") throw failure
        // 本轮让出目录预算，下一轮从仍可枚举的位置重新开始。
        Log.i(TAG, "HISTORY_PREFETCH_DIRECTORY_CURSOR_EXPIRED")
        null
    }

    private suspend fun cachePage(
        source: Source,
        position: RemotePrefetchPosition,
        page: RemotePrefetchPage,
        budget: Budget,
        stillCurrent: () -> Boolean,
    ): RemotePrefetchPosition? {
        val start = page.sessions.indexOfFirst { it.id.value == position.afterSessionId } + 1
        for ((index, summary) in page.sessions.withIndex().drop(start)) {
            checkCurrent(stillCurrent)
            if (summary.updatedAt !in budget.cutoff..budget.started) continue
            if (source.isCurrent(position.workspaceId, summary)) continue
            if (budget.attempts >= MAX_SESSIONS) {
                return position.copy(afterSessionId = page.sessions.getOrNull(index - 1)?.id?.value)
            }
            if (budget.attempts > 0) wait(INTERVAL_MILLIS)
            checkCurrent(stillCurrent)
            budget.attempts++
            cacheSession(source, position.workspaceId, summary)
        }
        return null
    }

    private suspend fun cacheSession(source: Source, workspaceId: String, summary: ConversationSummary) {
        try {
            source.cache(workspaceId, summary)
        } catch (failure: RemoteSessionException) {
            Log.i(TAG, "HISTORY_PREFETCH_SESSION_READ_FAILED:${failure.javaClass.simpleName}")
        } catch (failure: RemoteRpcException) {
            Log.i(TAG, "HISTORY_PREFETCH_SESSION_RPC_FAILED:${failure.javaClass.simpleName}")
        } catch (failure: ConversationHistoryFailureException) {
            Log.i(TAG, "HISTORY_PREFETCH_SESSION_HISTORY_FAILED:${failure.javaClass.simpleName}")
        } catch (failure: IOException) {
            Log.w(TAG, "HISTORY_PREFETCH_SESSION_IO_FAILED:${failure.javaClass.simpleName}")
        }
    }

    private suspend fun checkCurrent(stillCurrent: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!stillCurrent()) throw CancellationException("HISTORY_PREFETCH_SUPERSEDED")
    }

    companion object {
        const val INTERVAL_MILLIS = 3_000L
        const val BATCH_MILLIS = 180_000L
        const val PERIOD_MILLIS = 30 * 60_000L
        const val MAX_SESSIONS = 4
        private const val RECENT_MILLIS = 7 * 24 * 60 * 60_000L
        private const val MAX_PAGES = 12
        private const val TAG = "HistoryPrefetch"
    }
}
