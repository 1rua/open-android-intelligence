package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.GenerationState

internal enum class WorkbenchHistoryFailure {
    REMOTE_HISTORY_NOT_RETURNED,
    PI_HISTORY_BAD_FORMAT,
    PI_HISTORY_TRANSPORT,
    PI_HISTORY_REJECTED;

    val noticeCode: String get() = "HISTORY_SYNC_FAILED:$name"

    companion object {
        private val invalidHistoryCodes = setOf("REMOTE_INVALID_RESPONSE", "REMOTE_INVALID_TRANSFER", "INVALID_WIRE_JSON")

        fun fromCode(code: String): WorkbenchHistoryFailure? = entries.firstOrNull { it.name == code }

        fun fromNotice(notice: String?): WorkbenchHistoryFailure? = entries.firstOrNull { it.noticeCode == notice }

        fun fromCause(cause: Throwable): WorkbenchHistoryFailure? {
            if (cause.message == REMOTE_HISTORY_NOT_RETURNED.name) return REMOTE_HISTORY_NOT_RETURNED
            // Pi 历史使用专用异常，连接提示取决于已确认的错误来源。
            val failure = (cause as? ConversationHistoryFailureException)?.failure ?: return null
            return when (failure.origin) {
                ConversationFailureOrigin.LOCAL -> PI_HISTORY_BAD_FORMAT.takeIf { failure.code in invalidHistoryCodes }
                ConversationFailureOrigin.LOCAL_TRANSPORT -> PI_HISTORY_TRANSPORT
                ConversationFailureOrigin.REMOTE -> PI_HISTORY_REJECTED
                ConversationFailureOrigin.UNKNOWN -> null
            }
        }
    }
}

internal fun WorkbenchUiState.withHistoryReadFailure(
    cause: Throwable,
    revealLocalRows: () -> List<TimelineEntry>,
): WorkbenchUiState {
    val failure = WorkbenchHistoryFailure.fromCause(cause)
    if (failure != null) {
        val hasCachedRows = (timeline as? Loadable.Ready)?.value?.isNotEmpty() == true
        if (hasCachedRows) return copy(notice = failure.noticeCode)
        val localRows = revealLocalRows()
        if (localRows.isNotEmpty()) {
            return copy(timeline = Loadable.Ready(localRows), notice = failure.noticeCode, timelineDataSource = "local")
        }
        return copy(timeline = Loadable.Failed(failure.name), notice = notice.withoutHistoryReadNotice())
    }
    val code = errorCodeOf(cause)
    return if (timeline.isTimelinePublished()) copy(notice = "HISTORY_SYNC_FAILED:$code")
    else copy(timeline = Loadable.Failed(code))
}

internal fun canShowLocalHistory(cacheIsComplete: Boolean, offline: Boolean, rows: List<TimelineEntry>): Boolean =
    cacheIsComplete || (offline && rows.isNotEmpty())

internal fun WorkbenchUiState.withRestoredLocalHistory(
    rows: List<TimelineEntry>,
    publishHistory: Boolean,
    offlineWithoutHistory: Boolean,
    showingFallback: Boolean,
    generationFromHistory: (Boolean) -> GenerationState,
): WorkbenchUiState {
    val restoredTimeline = when {
        publishHistory -> if (rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)
        offlineWithoutHistory -> Loadable.Failed("LOCAL_HISTORY_UNAVAILABLE")
        else -> timeline
    }
    val restoreStreaming = publishHistory && !showingFallback && rows.any(TimelineEntry::isStreaming)
    return copy(
        historyHydrated = true,
        generation = generationFromHistory(restoreStreaming),
        timelineDataSource = timelineDataSource ?: "local".takeIf { publishHistory },
        timeline = restoredTimeline,
        notice = notice?.takeUnless { it.startsWith("LOCAL_HISTORY_LOADING:") },
    )
}

internal fun WorkbenchUiState.withStaticIncompleteHistory(showingFallback: Boolean): WorkbenchUiState {
    if (!showingFallback || generation.isTurnProgress() || generation == GenerationState.CANCEL_REQUESTED) return this
    val rows = (timeline as? Loadable.Ready)?.value ?: return this
    if (rows.none(TimelineEntry::isStreaming)) return this
    // 缓存里的旧流式正文照常展示，生成中的光标由当前轮次的事实决定。
    return copy(timeline = Loadable.Ready(rows.map { row ->
        if (row.isStreaming) row.copy(isStreaming = false) else row
    }))
}

internal fun String?.withoutHistoryReadNotice(): String? = takeUnless { WorkbenchHistoryFailure.fromNotice(it) != null }

internal fun Loadable<*>.canShowStandaloneHistoryDiff(): Boolean =
    this == Loadable.Empty || (this is Loadable.Failed && WorkbenchHistoryFailure.fromCode(code) != null)
