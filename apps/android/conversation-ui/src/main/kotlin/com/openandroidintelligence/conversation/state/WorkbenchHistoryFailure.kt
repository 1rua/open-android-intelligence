package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalTimelineFailure

private const val LOCAL_HISTORY_FAILURE_NOTICE_PREFIX = "LOCAL_HISTORY_FAILED:"

internal enum class WorkbenchHistoryFailure {
    REMOTE_HISTORY_NOT_RETURNED,
    LOCAL_HISTORY_UNAVAILABLE,
    PI_HISTORY_BAD_FORMAT,
    PI_HISTORY_TRANSPORT,
    PI_UPSTREAM_ERROR,
    HERMES_UPSTREAM_ERROR,
    OPENCODE_UPSTREAM_ERROR,
    CURSOR_SESSION_OWNED,
    PI_HISTORY_REJECTED;

    val isAgentFailure get() = this == PI_UPSTREAM_ERROR || this == HERMES_UPSTREAM_ERROR ||
        this == OPENCODE_UPSTREAM_ERROR || this == CURSOR_SESSION_OWNED

    val noticeCode: String get() = "HISTORY_SYNC_FAILED:$name"

    companion object {
        private val invalidHistoryCodes = setOf("REMOTE_INVALID_RESPONSE", "REMOTE_INVALID_TRANSFER", "INVALID_WIRE_JSON")

        fun fromCode(code: String): WorkbenchHistoryFailure? = entries.firstOrNull { it.name == code }

        fun fromNotice(notice: String?): WorkbenchHistoryFailure? = entries.firstOrNull { it.noticeCode == notice }

        fun fromCause(cause: Throwable): WorkbenchHistoryFailure? {
            fromCode(cause.message.orEmpty())?.let { return it }
            if (cause is LocalTimelineFailure) return LOCAL_HISTORY_UNAVAILABLE
            // Pi 历史使用专用异常，连接提示取决于已确认的错误来源。
            val failure = (cause as? ConversationHistoryFailureException)?.failure ?: return null
            return when (failure.origin) {
                ConversationFailureOrigin.LOCAL -> PI_HISTORY_BAD_FORMAT.takeIf { failure.code in invalidHistoryCodes }
                ConversationFailureOrigin.LOCAL_TRANSPORT -> PI_HISTORY_TRANSPORT
                ConversationFailureOrigin.REMOTE ->
                    fromCode(failure.code.orEmpty())?.takeIf { it.isAgentFailure } ?: PI_HISTORY_REJECTED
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
        return copy(timeline = historyReadFailure(failure.name), notice = notice.withoutHistoryReadNotice())
    }
    val code = errorCodeOf(cause)
    return if (timeline.isTimelinePublished()) copy(notice = "HISTORY_SYNC_FAILED:$code")
    else copy(timeline = historyReadFailure(code))
}

private fun historyReadFailure(code: String) = Loadable.Failed(code, isHistoryReadFailure = true)

internal fun WorkbenchUiState.withLocalHistoryRestoreFailure(cause: Throwable): WorkbenchUiState {
    val code = WorkbenchHistoryFailure.fromCause(cause)?.name ?: errorCodeOf(cause)
    val failureNotice = "$LOCAL_HISTORY_FAILURE_NOTICE_PREFIX$code"
    if (timeline.isTimelinePublished()) return copy(notice = failureNotice)
    // 本地恢复同时读取发送记录和时间线，由专用异常识别已确认的时间线损坏。
    if (cause is LocalTimelineFailure) {
        return copy(
            historyHydrated = false,
            timeline = historyReadFailure(code),
            notice = notice.withoutHistoryReadNotice()?.takeUnless { it.startsWith(LOCAL_HISTORY_FAILURE_NOTICE_PREFIX) },
        )
    }
    return copy(historyHydrated = false, timeline = Loadable.Failed(code), notice = failureNotice)
}

internal fun canShowLocalHistory(cacheIsReady: Boolean, offline: Boolean, rows: List<TimelineEntry>): Boolean =
    cacheIsReady || (offline && rows.isNotEmpty())

internal fun WorkbenchUiState.withRestoredLocalHistory(
    rows: List<TimelineEntry>,
    publishHistory: Boolean,
    offlineWithoutHistory: Boolean,
    showingFallback: Boolean,
    generationFromHistory: (Boolean) -> GenerationState,
): WorkbenchUiState {
    val restoredTimeline = when {
        publishHistory -> if (rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)
        offlineWithoutHistory -> historyReadFailure(WorkbenchHistoryFailure.LOCAL_HISTORY_UNAVAILABLE.name)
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

internal fun WorkbenchUiState.withStaticIncompleteHistory(
    showingFallback: Boolean,
    receivedLiveUpdate: (String) -> Boolean,
): WorkbenchUiState {
    if (!showingFallback) return this
    val rows = (timeline as? Loadable.Ready)?.value ?: return this
    val turnInProgress = generation.keepsFallbackStream()
    val trackedTurn = generationSnapshot?.takeIf {
        it.conversationId == activeThreadId && it.state.keepsFallbackStream()
    }?.generationId
    fun shouldSettle(row: TimelineEntry): Boolean =
        row.isStreaming && !(turnInProgress && row.hasFallbackStreamEvidence(trackedTurn, receivedLiveUpdate))
    if (rows.none(::shouldSettle)) return this
    return copy(timeline = Loadable.Ready(rows.map { row ->
        if (shouldSettle(row)) row.copy(isStreaming = false) else row
    }))
}

// 执行过程由独立状态收敛。消息正文须有当前轮次身份或同一消息的实时更新事实。
private fun TimelineEntry.hasFallbackStreamEvidence(trackedTurn: String?, receivedLiveUpdate: (String) -> Boolean): Boolean =
    executionFact || (trackedTurn != null && generationId == trackedTurn) || receivedLiveUpdate(key)

private fun GenerationState.keepsFallbackStream(): Boolean = isTurnProgress() || this == GenerationState.CANCEL_REQUESTED

internal fun String?.withoutHistoryReadNotice(): String? = takeUnless { WorkbenchHistoryFailure.fromNotice(it) != null }

internal fun Loadable<*>.canShowStandaloneHistoryDiff(): Boolean =
    this == Loadable.Empty || (this is Loadable.Failed && WorkbenchHistoryFailure.fromCode(code) != null)
