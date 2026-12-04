package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.ConversationHistoryFailureException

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

internal fun WorkbenchUiState.withHistoryReadFailure(cause: Throwable): WorkbenchUiState {
    val failure = WorkbenchHistoryFailure.fromCause(cause)
    if (failure != null) {
        val hasCachedRows = (timeline as? Loadable.Ready)?.value?.isNotEmpty() == true
        return if (hasCachedRows) copy(notice = failure.noticeCode)
        else copy(timeline = Loadable.Failed(failure.name), notice = notice.withoutHistoryReadNotice())
    }
    val code = errorCodeOf(cause)
    return if (timeline.isTimelinePublished()) copy(notice = "HISTORY_SYNC_FAILED:$code")
    else copy(timeline = Loadable.Failed(code))
}

internal fun String?.withoutHistoryReadNotice(): String? = takeUnless { WorkbenchHistoryFailure.fromNotice(it) != null }

internal fun Loadable<*>.canShowStandaloneHistoryDiff(): Boolean =
    this == Loadable.Empty || (this is Loadable.Failed && WorkbenchHistoryFailure.fromCode(code) != null)
