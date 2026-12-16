package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary

private suspend fun ConversationRepository.readFullTimelineSnapshot(conversationId: String): TimelinePage {
    val snapshot = TimelineSnapshot()
    val cursors = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = timeline(conversationId, PageRequest(cursor, 100))
        snapshot.merge(page)
        cursor = page.nextCursor
        check(cursor == null || cursors.add(cursor)) { "TIMELINE_CURSOR_CYCLE" }
    } while (cursor != null)
    return snapshot.complete { isIdleGenerationReceiptCurrent(conversationId, it) }
}

/** 包装后的原生历史错误携带独立错误码，分页同步仍能辨认游标过期。 */
internal fun Throwable.isExpiredTimelineCursor(): Boolean = when (this) {
    is ConversationHistoryFailureException -> failure.code == "CURSOR_EXPIRED"
    else -> message.orEmpty().contains("CURSOR_EXPIRED")
}

private class TimelineSnapshot {
    private val messages = linkedMapOf<String, TimelineMessage>()
    private val deletedMessageIds = linkedSetOf<String>()
    private val projectionRetractions = linkedMapOf<String, Long>()
    private val executionEvents = linkedMapOf<String, VerifiedConversationEvent.ExecutionStepsUpdated>()
    private val turnFileChanges = linkedMapOf<String, TurnFileChangeSummary>()
    private var revision: Long? = null
    private var idleGenerationRevision: Long? = null
    private var hasCompleteHistory = true

    fun merge(page: TimelinePage) {
        check(revision == null || page.snapshotRevision == revision) { "CURSOR_EXPIRED" }
        revision = page.snapshotRevision
        idleGenerationRevision = page.idleGenerationRevision
        hasCompleteHistory = hasCompleteHistory && page.hasCompleteHistory
        page.messages.forEach { messages[it.id] = it }
        deletedMessageIds.addAll(page.deletedMessageIds)
        page.projectionRetractions.forEach { (id, hiddenRevision) ->
            projectionRetractions[id] = maxOf(projectionRetractions[id] ?: -1L, hiddenRevision)
        }
        page.executionEvents.forEach { executionEvents[it.eventId] = it }
        mergeTurnFileChanges(page.turnFileChanges)
        page.messages.filter { it.isDeleted }.forEach { deletedMessageIds.add(it.id) }
    }

    private fun mergeTurnFileChanges(summaries: Map<String, TurnFileChangeSummary>) {
        summaries.forEach { (generationId, summary) ->
            if (summary.authoritativeTurnDiff || turnFileChanges[generationId]?.authoritativeTurnDiff != true) {
                turnFileChanges[generationId] = summary
            }
        }
    }

    fun complete(isIdleReceiptCurrent: (Long) -> Boolean): TimelinePage {
        val idleReceiptIsCurrent = idleGenerationRevision?.let(isIdleReceiptCurrent) == true
        val completeMessages = messages.values.map { message ->
            if (idleReceiptIsCurrent && message.sender == "assistant" && message.state == "STREAMING") {
                message.copy(state = "CONFIRMED")
            } else {
                message
            }
        }
        val retainedRetractions = projectionRetractions.filter { (id, hiddenRevision) ->
            val row = messages[id]
            id !in deletedMessageIds && (row?.bodyVisibilityRevision ?: -1L) <= hiddenRevision
        }
        return TimelinePage(
            messages = completeMessages,
            nextCursor = null,
            snapshotRevision = revision,
            deletedMessageIds = deletedMessageIds,
            idleGenerationRevision = idleGenerationRevision,
            projectionRetractions = retainedRetractions,
            hasCompleteHistory = hasCompleteHistory,
            turnFileChanges = turnFileChanges,
            executionEvents = executionEvents.values.toList(),
        )
    }
}

/** 顺序读取完整时间轴，分页快照失效时从首页重读。 */
suspend fun ConversationRepository.completeTimeline(conversationId: String): TimelinePage {
    repeat(3) { attempt ->
        val snapshot = runCatching { readFullTimelineSnapshot(conversationId) }
        val cause = snapshot.exceptionOrNull() ?: return snapshot.getOrThrow()
        if (cause is kotlinx.coroutines.CancellationException || cause !is Exception ||
            attempt == 2 || !cause.isExpiredTimelineCursor()
        ) {
            throw cause
        }
    }
    error("TIMELINE_RESYNC_FAILED")
}
