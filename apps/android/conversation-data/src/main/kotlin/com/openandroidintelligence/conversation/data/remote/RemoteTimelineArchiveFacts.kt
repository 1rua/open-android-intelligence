package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.gateway.schema.JsonValue

/** 只关联当前会话已校验且没有冲突的数字轮和原生轮。 */
internal fun List<JsonValue>.codexHistoryTurnAliases(): Map<String, String> {
    val evidence = mapNotNull(JsonValue::codexTurnEvidence).distinct()
    val numbers = evidence.groupingBy { it.first }.eachCount()
    val native = evidence.groupingBy { it.second }.eachCount()
    return evidence.filter { numbers[it.first] == 1 && native[it.second] == 1 }.toMap()
}

private fun JsonValue.codexTurnEvidence(): Pair<String, String>? {
    val event = historyEvent()
    val data = event.at("data") ?: return null
    if (listOf(this, event, data).any { RemoteBodyVisibility.isHidden(it) }) return null
    val number = data.number("turn")?.takeIf { it >= 0L } ?: return null
    val native = when (event.text("type")) {
        "turn/start", "turn/end" -> data.nonBlankText("nativeTurnId")
        "assistant/message" -> data.nonBlankText("codexTurnId")
        else -> null
    }?.takeUnless(::isNumericTurnId) ?: return null
    return number.toString() to native
}

internal fun JsonValue.visibleArchiveUserBlocks(event: JsonValue, data: JsonValue, message: JsonValue): List<JsonValue>? {
    if (RemoteBodyVisibility.sourceKind(message) != "user") return null
    if (listOf(this, event, data, message).any { RemoteBodyVisibility.isHidden(it) }) return null
    return message.array("content")
}

internal fun archiveSequence(seq: Long?, historical: Boolean, persistent: Boolean): Long? =
    seq?.takeIf { it >= 0 && (historical || persistent) }

internal fun JsonValue.timelineReplyPhase(): ReplyPhase = when (nonBlankText("phase")) {
    "commentary" -> ReplyPhase.PROGRESS
    "final_answer", "finalAnswer" -> ReplyPhase.FINAL
    else -> ReplyPhase.UNKNOWN
}

/** 同一原生条目的归档可以补齐顺序和阶段，保留原先已经核验的正文。 */
internal fun TimelineMessage.withArchiveTimelineFacts(record: JsonValue, generation: String?): TimelineMessage {
    val event = record.historyEvent()
    val data = event.at("data")
    val message = data?.at("message") ?: data
    val phase = message?.timelineReplyPhase()?.takeUnless { it == ReplyPhase.UNKNOWN }
        ?: data?.timelineReplyPhase() ?: ReplyPhase.UNKNOWN
    return copy(
        generationId = generation ?: generationId,
        replyPhase = replyPhase.mergeEvidence(phase),
        historySequence = minOf(
            historySequence ?: Long.MAX_VALUE,
            event.number("seq")?.takeIf { it >= 0 } ?: Long.MAX_VALUE,
        ).takeUnless { it == Long.MAX_VALUE },
    )
}

internal fun TimelineMessage.rejectsEarlierBody(incoming: ReplyPhase, streaming: Boolean): Boolean =
    state == "CONFIRMED" && replyPhase.rejectsEarlierBody(incoming, streaming)

internal fun ReplyPhase.wirePhase(): String? = when (this) {
    ReplyPhase.UNKNOWN -> null
    ReplyPhase.PROGRESS -> "commentary"
    ReplyPhase.FINAL -> "final_answer"
}

internal fun RemoteMessageFrame.replyPhase(): ReplyPhase =
    body.timelineReplyPhase().takeUnless { it == ReplyPhase.UNKNOWN } ?: envelope.timelineReplyPhase()

/** 归档可补充原轮次和位置。迟到播报不得改写已经确认的正文，显式撤回仍走可见性校验。 */
internal fun RemoteMessageFrame.retainsFinalBody(previous: TimelineMessage, streaming: Boolean): Boolean =
    role == "assistant" && !hasExplicitlyHiddenBody() && previous.rejectsEarlierBody(replyPhase(), streaming)

internal fun JsonValue.hasDurableHumanSource(message: JsonValue): Boolean =
    (RemoteBodyVisibility.sourceKind(message) ?: RemoteBodyVisibility.sourceKind(this)) == "user"

internal fun RemoteTimelineSource.archiveSequenceFor(previous: TimelineMessage?): Long? =
    previous?.historySequence ?: historySequence

internal fun JsonValue.matchesAcpArchiveMessage(role: String, sourceKind: String, backend: String, nativeSessionId: String): Boolean {
    val source = at("source") ?: return false
    if (text("role") != role || source.text("kind") != sourceKind || array("content") == null) return false
    if (role == "assistant" && source.text("provider") != backend) return false
    val archiveSessionId = nativeSessionId.removePrefix("$backend:")
    val prefix = "$backend-history:$archiveSessionId:"
    val id = text("id") ?: return false
    // Host 截断旧轮次时会重排事件序号，但仍保留原归档消息 ID。
    return id.startsWith(prefix) && id.substring(prefix.length).toLongOrNull()?.let { it >= 0L } == true
}
