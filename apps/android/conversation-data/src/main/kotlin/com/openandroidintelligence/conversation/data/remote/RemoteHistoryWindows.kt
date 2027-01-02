package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocolException
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val HISTORY_PAGE_SIZE = 50
private const val HISTORY_MAX_PAGES = 3
private const val HISTORY_SUPPLEMENT_BUDGET_MS = 5_000L
private const val MAX_SAFE_SEQUENCE = 9_007_199_254_740_991L

/** 两种读取用途共用边界检测，预缓存的投影仅在任务内使用。 */
suspend fun RemoteSessionCarrier.readRecentHistoryForCache(
    conversationId: String,
    workspace: RemoteWorkspace? = null,
): TimelinePage {
    val sessionId = RemoteLocalIds.decode(conversationId)
    val history = RemoteHistoryWindows(this, workspace?.endpoint?.key?.workspaceId).recent(sessionId)
    val media = workspace?.let { RemoteAuthenticatedMediaSource(this, it) { true }.apply { confirmSession(sessionId) } }
    try {
        return withContext(Dispatchers.Default) {
            val projection = RemoteTimelineProjection(conversationId,
                mediaReference = media?.let { it::accept }, persistentMessageSequence = backend == "harness",
                matchStartedGenerationToSubmission = false, backend = backend)
            projection.replayTimelinePage(history, media?.beginHistoryRead(), null, backend != "codex").page
        }
    } finally {
        media?.close()
    }
}

internal class RemoteHistoryWindows(
    private val carrier: RemoteSessionCarrier,
    private val workspaceId: String?,
) {
    private data class LocalHistory(val sessionId: String, val page: RemoteHistoryPage, val turns: RemoteHistoryTurns)
    @Volatile private var localHistory: LocalHistory? = null
    @Volatile private var expired: String? = null
    private val paged get() = carrier.backend == "harness" || carrier.backend == "codex"

    suspend fun recent(sessionId: String, retainHarnessEvidence: Boolean = false): RemoteHistoryPage = withContext(Dispatchers.Default) {
        val first = read(sessionId)
        if (!paged) return@withContext indexLocal(sessionId, first).let { history ->
            history.page.recentSlice(sessionId, history.turns, history.page.records.size.coerceAtMost(HISTORY_PAGE_SIZE))
        }
        var accepted = first
        var indexed = RemoteHistoryTurns(accepted.records)
        val includePrevious = first.needsPreviousTurn()
        withTimeoutOrNull(HISTORY_SUPPLEMENT_BUDGET_MS) {
            repeat(HISTORY_MAX_PAGES - 1) {
                if (indexed.required(includePrevious) != null || accepted.nextCursor == null) return@withTimeoutOrNull
                val bound = boundary(sessionId, accepted, 0) ?: return@withTimeoutOrNull
                val previous = readSupplement(sessionId, bound) ?: return@withTimeoutOrNull
                accepted = accepted.prepend(previous)
                indexed = RemoteHistoryTurns(accepted.records)
            }
        }
        accepted.recentSlice(sessionId, indexed, first.records.size, retainHarnessEvidence)
    }

    suspend fun older(sessionId: String, token: String): RemoteHistoryPage = withContext(Dispatchers.Default) {
        val expected = parseWindowCursor(token, scopeId(sessionId))
        if (!paged) return@withContext olderLocal(sessionId, expected)
        try {
            val page = if (expired == token) recoverRemoteOlder(sessionId, expected) else readOlderWindow(sessionId, expected)
            if (expired == token) expired = null
            page
        } catch (failure: RemoteRpcException) {
            if (failure.code == "CURSOR_EXPIRED") expired = token
            throw failure
        } catch (failure: RemoteSessionException) {
            if (failure.code == "CURSOR_EXPIRED") expired = token
            throw failure
        }
    }

    private suspend fun readOlderWindow(sessionId: String, expected: WindowCursor): RemoteHistoryPage {
        var accepted = readPreceding(sessionId, expected)
        withTimeoutOrNull(HISTORY_SUPPLEMENT_BUDGET_MS) {
            repeat(HISTORY_MAX_PAGES - 1) {
                if (accepted.nextCursor == null || RemoteHistoryTurns(accepted.records).turns.any { it.hasQuestionAndAnswer }) return@withTimeoutOrNull
                val bound = boundary(sessionId, accepted, 0) ?: return@withTimeoutOrNull
                val previous = readSupplement(sessionId, bound) ?: return@withTimeoutOrNull
                accepted = accepted.prepend(previous)
            }
        }
        return accepted.olderSlice(sessionId)
    }

    private suspend fun recoverRemoteOlder(sessionId: String, expected: WindowCursor): RemoteHistoryPage =
        withTimeoutOrNull(HISTORY_SUPPLEMENT_BUDGET_MS) {
            val revision = read(sessionId).revision ?: expiredCursor()
            readPreceding(sessionId, expected.copy(through = revision)).olderSlice(sessionId)
        } ?: expiredCursor()

    private fun RemoteHistoryPage.olderSlice(sessionId: String): RemoteHistoryPage {
        val start = if (nextCursor == null) 0 else RemoteHistoryTurns(records).turns.firstOrNull { it.hasUser }?.start ?: 0
        return window(sessionId, start)
    }

    private suspend fun olderLocal(sessionId: String, cursor: WindowCursor): RemoteHistoryPage {
        val stored = localHistory?.takeIf { it.sessionId == sessionId } ?: indexLocal(sessionId, read(sessionId))
        val records = stored.page.records
        val hint = cursor.position.toInt().takeIf { cursor.position <= Int.MAX_VALUE }
        val before = hint?.takeIf { records.getOrNull(it)?.anchorDigest() == cursor.anchor }
            ?: records.indices.filter { records[it].anchorDigest() == cursor.anchor }.singleOrNull() ?: expiredCursor()
        val start = stored.turns.turns.lastOrNull { it.start < before }?.start ?: 0
        val selected = stored.page.slice(start, before)
        return selected.copy(nextCursor = stored.page.encodeBoundary(sessionId, start).takeIf { start > 0 },
            windowStartReached = start == 0 && stored.page.provesHistoryStart(sessionId))
    }

    private fun indexLocal(sessionId: String, page: RemoteHistoryPage): LocalHistory =
        LocalHistory(sessionId, page, RemoteHistoryTurns(page.records)).also { localHistory = it }


    private suspend fun read(sessionId: String, cursor: String? = null): RemoteHistoryPage =
        carrier.readTimelineHistory(sessionId, PageRequest(cursor, HISTORY_PAGE_SIZE)).also {
            if (!it.historyAvailable) throw RemoteSessionException("REMOTE_HISTORY_NOT_RETURNED")
        }

    private suspend fun readSupplement(sessionId: String, cursor: WindowCursor): RemoteHistoryPage? = try {
        readPreceding(sessionId, cursor)
    } catch (failure: IOException) {
        GatewayLog.w("RemoteHistoryWindow", "SUPPLEMENT_IO_FAILED:${failure.javaClass.simpleName}")
        null
    } catch (failure: RemoteRpcException) {
        if (failure.code in recoverableSupplementFailures) null else throw failure
    } catch (failure: RemoteSessionException) {
        if (failure.code in recoverableSupplementFailures) null else throw failure
    }

    private suspend fun readPreceding(sessionId: String, cursor: WindowCursor): RemoteHistoryPage {
        val through = cursor.through ?: expiredCursor()
        if (cursor.position > through || cursor.position >= MAX_SAFE_SEQUENCE) expiredCursor()
        val wire = Json.canonical(obj("throughSeq" to through, "beforeSeq" to cursor.position + 1))
        val overlap = read(sessionId, wire)
        overlap.records.lastOrNull()?.takeIf {
            it.historyEvent().number("seq") == cursor.position && it.anchorDigest() == cursor.anchor
        } ?: expiredCursor()
        val older = overlap.slice(0, overlap.records.lastIndex)
        if (older.records.isEmpty() && overlap.nextCursor != null || older.records.any {
                (it.historyEvent().number("seq") ?: cursor.position) >= cursor.position
            }
        ) expiredCursor()
        return older.copy(revision = through, activeGenerationId = null, activityKnown = false)
    }

    private fun RemoteHistoryPage.recentSlice(
        sessionId: String, indexed: RemoteHistoryTurns, firstSize: Int, retainHarnessEvidence: Boolean = false,
    ): RemoteHistoryPage {
        val complete = indexed.required(needsPreviousTurn())
        val required = complete ?: indexed.turns.lastOrNull { it.hasUser }
        val first = records.size - firstSize
        val candidates = indexed.turns.filter { it.start >= first && it.start < (required?.start ?: 0) && it.hasQuestionAndAnswer }
        val start = if (complete == null && nextCursor != null) 0
        else candidates.firstOrNull()?.start ?: required?.start ?: 0
        return window(sessionId, start).copy(
            windowRecentTurnStartId = required?.userId,
            windowEarlierTurnStartIds = candidates.mapNotNull { it.userId },
            windowHarnessEvidence = croppedHarnessEvidence(start, retainHarnessEvidence),
        )
    }

    private fun RemoteHistoryPage.croppedHarnessEvidence(start: Int, retain: Boolean): List<JsonValue> {
        if (!retain || carrier.backend != "harness" || !activityKnown || start == 0) return emptyList()
        return records.subList(0, start).filter { record ->
            record.historyEvent().text("type") in harnessEvidenceKinds
        }
    }

    private fun RemoteHistoryPage.window(sessionId: String, start: Int): RemoteHistoryPage {
        val more = start > 0 || nextCursor != null
        return slice(start, records.size).copy(
            nextCursor = if (more) encodeBoundary(sessionId, start) else null,
            windowStartReached = !more && provesHistoryStart(sessionId),
        )
    }

    private fun RemoteHistoryPage.provesHistoryStart(sessionId: String): Boolean {
        if (paged || records.isEmpty()) return true
        if (records.firstOrNull()?.historyEvent()?.number("seq") != 0L) return false
        val order = AcpFoldedHistoryOrder(carrier.backend, sessionId)
        val firstMessage = records.firstNotNullOfOrNull { row -> row.historyEvent().historyMessageSequence(order) }
        return firstMessage?.let { (counter, position) -> counter == position } == true
    }

    private fun RemoteHistoryPage.encodeBoundary(sessionId: String, start: Int): String? =
        boundary(sessionId, this, start)?.encode()

    private fun boundary(sessionId: String, page: RemoteHistoryPage, start: Int): WindowCursor? {
        val record = page.records.getOrNull(start) ?: return null
        val key = if (paged) record.historyEvent().number("seq") ?: expiredCursor() else start.toLong()
        return WindowCursor(scopeId(sessionId), key, page.revision.takeIf { paged }, record.anchorDigest())
    }

    private fun scopeId(id: String): String = carrier.channel.scope.let { scope ->
        digest(Json.canonical(Json.of(listOf(scope.origin, scope.accountId, scope.hostDeviceId, carrier.backend, workspaceId, id))))
    }

    private companion object {
        val harnessEvidenceKinds = setOf("turn/end", "assistant/message")
        val recoverableSupplementFailures = setOf("CURSOR_EXPIRED", "RPC_TIMEOUT", "TRANSPORT_CLOSED", "REMOTE_CHANNEL_CLOSED")
    }
}

private data class WindowCursor(val owner: String, val position: Long, val through: Long?, val anchor: String) {
    fun encode(): String = Json.canonical(obj("owner" to owner, "at" to position, "head" to through, "key" to anchor))
}

private fun parseWindowCursor(token: String, owner: String): WindowCursor {
    if (token.length > 320) expiredCursor()
    val parsed = try { RemoteWireJson.parse(token) } catch (failure: RemoteProtocolException) { expiredCursor(failure) }
    if (parsed.text("owner") != owner) expiredCursor()
    val position = parsed.safeSequence("at") ?: expiredCursor()
    val anchor = parsed.nonBlankText("key")?.takeIf { it.length == 64 } ?: expiredCursor()
    if (position !in 0..MAX_SAFE_SEQUENCE) expiredCursor()
    return WindowCursor(owner, position, parsed.safeSequence("head"), anchor)
}

private fun expiredCursor(cause: Exception? = null): Nothing = throw RemoteSessionException("CURSOR_EXPIRED").apply {
    if (cause != null) initCause(cause)
}
private fun JsonValue.anchorDigest(): String = digest(historyAnchor())
private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.encodeToByteArray()).joinToString("") { byte -> "%02x".format(byte) }

private fun JsonValue.safeSequence(name: String): Long? = try {
    number(name)
} catch (failure: ArithmeticException) {
    expiredCursor(failure)
}

// 旧 ACP Host 会为当前快照合成结束记录，但不报告实际是否生成中。保留上一轮覆盖这种情况。
private fun RemoteHistoryPage.needsPreviousTurn() = windowActivity ?:
    (activeGenerationId != null || origin == RemoteHistoryOrigin.ACP_SESSION_HISTORY && !activityKnown)

private fun RemoteHistoryPage.slice(start: Int, end: Int): RemoteHistoryPage = copy(
    records = records.subList(start, end),
    codexArchiveFallbackRecords = codexArchiveFallbackRecords.filterKeys { it in start until end }.mapKeys { it.key - start },
)

private fun RemoteHistoryPage.prepend(older: RemoteHistoryPage): RemoteHistoryPage = copy(
    records = older.records + records,
    nextCursor = older.nextCursor,
    codexArchiveFallbackRecords = older.codexArchiveFallbackRecords + codexArchiveFallbackRecords.mapKeys { it.key + older.records.size },
)
