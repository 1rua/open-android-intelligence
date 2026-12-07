package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.gateway.schema.JsonValue

/** 实时、历史和补帧共用的投影来源与事件标识。 */
internal data class RemoteTimelineSource(
    val historical: Boolean,
    val time: Long,
    val historyRead: Long? = null,
    val catchUpReplay: Boolean = false,
    val projectQuickControl: Boolean = true,
) {
    val quickControlReplay: Boolean get() = historical || catchUpReplay
    val presentationOrigin: StreamPresentationOrigin =
        if (historical || catchUpReplay) StreamPresentationOrigin.SNAPSHOT else StreamPresentationOrigin.LIVE

    fun id(value: String) = if (historical) "history:$value" else value
}

/** 读取助手流快照中的可见性与轮次线索。 */
internal class RemoteTimelineStreamSnapshot(val envelope: JsonValue) {
    private val stream = envelope.at("assistantStream")
    val entries: List<JsonValue> = stream?.array("entries").orEmpty()
    val message: JsonValue? = stream?.at("message")
    val activeAttempt: JsonValue? = stream?.at("activeAttempt")
    val activeAttemptTurn: String? = activeAttempt?.snapshotTurnId()
    val allowsEnvelope: Boolean
        get() = stream != null &&
            RemoteBodyVisibility.allowsAssistantBody(envelope) && RemoteBodyVisibility.allowsAssistantBody(stream)

    private val streamActiveTurn = activeAttemptTurn ?: lastEntryTurn() ?: message?.snapshotTurnId()
    private val hasActiveStream = activeAttempt != null || entries.isNotEmpty() || message != null

    fun activeTurn(historicalTurnId: String?): String? =
        envelope.nonBlankText("activeGenerationId")
            ?: envelope.nonBlankText("activeTurnId")
            ?: streamActiveTurn
            ?: historicalTurnId.takeIf { hasActiveStream }

    private fun lastEntryTurn(): String? {
        var turn: String? = null
        for (entry in entries) {
            turn = entry.snapshotTurnId() ?: turn
        }
        return turn
    }
}

private fun JsonValue.snapshotTurnId(): String? =
    nonBlankText("turnId") ?: number("turn")?.toString()

internal fun isAcpArchivedTimelineEvent(
    envelope: JsonValue,
    wrappedEvent: JsonValue?,
    event: JsonValue,
    seq: Long?,
    historical: Boolean,
    historyOrigin: RemoteHistoryOrigin,
): Boolean {
    // 来源由客户端读取路径确定，消息角色与来源由 Host 归档消息自身声明。
    return historical && historyOrigin == RemoteHistoryOrigin.ACP_SESSION_HISTORY &&
        envelope.text("type") == "event" && wrappedEvent != null &&
        seq != null && seq >= 0L && event.text("surfaceOp") == "append" &&
        !RemoteBodyVisibility.declaresBodySource(envelope) && !RemoteBodyVisibility.declaresBodySource(event)
}
