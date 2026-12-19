package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.durable(event: JsonValue, source: Source, acpArchive: Boolean): List<VerifiedConversationEvent> {
    val data = event.at("data") ?: obj()
    val seq = event.number("seq")
    val id = "event:${seq ?: ++liveSequence}"
    val turn = explicitTurn(data)
    rememberNumberedTurn(data, source)
    return when (val type = event.text("type")) {
        "turn/start" -> startDurableTurn(turn ?: id, source)
        "turn/end" -> durableTurnEnd(data, turn, id, source)
        "user/message" -> durableUserMessage(data, seq, turn, source, acpArchive)
        "assistant/message" -> durableAssistantMessage(data, seq, turn, source, acpArchive)
        else -> durableNonMessage(type, data, id, seq, turn, source)
    }
}

private fun RemoteTimelineProjection.rememberNumberedTurn(data: JsonValue, source: Source) {
    if (source.historical) data.number("turn")?.let { lastHistoricalNumberedTurn = it }
}

private fun RemoteTimelineProjection.startDurableTurn(id: String, source: Source): List<VerifiedConversationEvent> {
    if (source.historical) {
        historicalTurnId = id
    } else {
        confirmGeneration(id)
        clientRequestId = null
    }
    return emptyList()
}

private fun RemoteTimelineProjection.durableAssistantMessage(
    data: JsonValue, seq: Long?, turn: String?, source: Source, acpArchive: Boolean,
): List<VerifiedConversationEvent> = upsert(data, "assistant", false, seq, source, turn ?: currentTurn(source),
    requireAssistantBlockSource = source.historical && backend != "harness",
    inheritsAcpArchiveText = acpArchive &&
        data.at("message")?.matchesAcpArchiveMessage("assistant", "model", backend, nativeSessionId) == true)

private fun RemoteTimelineProjection.durableNonMessage(
    type: String?, data: JsonValue, id: String, seq: Long?, turn: String?, source: Source,
): List<VerifiedConversationEvent> = when (type) {
    in DURABLE_TOOL_CALL_TYPES -> durableToolCall(data, id, seq, turn, source)
    "tool/result", "tool_result" -> if (isHiddenProtocolToolPayload(data)) emptyList()
        else execution(data, id, source, completed = true, explicitSeq = seq, explicitTurn = turn, isBareResult = true)
    "session/title", "title/changed" -> durableTitle(data, id, source)
    else -> emptyList()
}

private fun RemoteTimelineProjection.durableToolCall(
    data: JsonValue, id: String, seq: Long?, turn: String?, source: Source,
): List<VerifiedConversationEvent> {
    if (isHiddenProtocolToolPayload(data)) {
        extractToolCallId(data, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
        return emptyList()
    }
    if (!source.historical) attempts.values.forEach { it.finishTrailingReasoning() }
    return execution(data, id, source, completed = false, explicitSeq = seq, explicitTurn = turn, isBareResult = false)
}

private fun RemoteTimelineProjection.durableTitle(data: JsonValue, id: String, source: Source): List<VerifiedConversationEvent> {
    val title = data.text("title")?.let(ContextInjectionFilter::sanitizeTitleText)?.takeIf(String::isNotEmpty)
        ?: return emptyList()
    return listOf(VerifiedConversationEvent.TitleUpdated(source.id(id), source.time, ConversationId(sessionId), title))
}

private fun RemoteTimelineProjection.durableTurnEnd(data: JsonValue, turn: String?, id: String, source: Source): List<VerifiedConversationEvent> {
    val reason = data.at("reason")
    val terminal = when (reason?.normalizedTurnEndKind()) {
        "error" -> GenerationState.FAILED
        "cancelled", "interrupted" -> GenerationState.CANCELLED
        else -> GenerationState.COMPLETED
    }
    val failure = if (terminal == GenerationState.FAILED) reason?.let(::remoteConversationFailure) else null
    if (source.historical) return endDurableHistoryTurn(data.number("turn"), turn, terminal, source, failure)
    val terminalId = canonicalTimelineTurn(turn) ?: generationId ?: return emptyList()
    val diagnostic = recordTerminal(terminalId, terminal, source, failure)
    return if (resolveGeneration(terminalId) != generationId) diagnostic else finalizeStreaming(id, source) + diagnostic
}

private fun RemoteTimelineProjection.endDurableHistoryTurn(
    number: Long?, turn: String?, terminal: GenerationState, source: Source, failure: ConversationFailure?,
): List<VerifiedConversationEvent> {
    (number ?: lastHistoricalNumberedTurn)?.let {
        rememberHistoricalTurnEnd(NumberedTurnEnd(it, terminal, source.time, failure), number)
    }
    val ended = turn ?: historicalTurnId
    val settled = ended?.let { settleHistoricalRunningTools(it, source) }.orEmpty()
    if (turn == null || turn == historicalTurnId) historicalTurnId = null
    return settled + canonicalTimelineTurn(ended)?.let { recordTerminal(it, terminal, source, failure) }.orEmpty()
}

private fun RemoteTimelineProjection.durableUserMessage(
    data: JsonValue, seq: Long?, turn: String?, source: Source, acpArchive: Boolean,
): List<VerifiedConversationEvent> {
    val message = data.at("message") ?: data
    val messageTurn = turn ?: currentTurn(source)
    if (message.isTimelineToolResult()) return upsert(data, "user", false, seq, source, messageTurn)
    val humanSource = data.hasDurableHumanSource(message)
    if (RemoteBodyVisibility.isHidden(data) || RemoteBodyVisibility.isHidden(message)) {
        return hideDurableUser(message, source, mayBeArchived = true)
    }
    if (backend == "harness" && !humanSource) return hideDurableUser(message, source, mayBeArchived = false)
    val request = durableUserRequest(data, message, humanSource, source)
    return upsert(data, "user", false, seq, source, messageTurn,
        inheritsHumanSource = backend == "harness" && humanSource,
        confirmedClientId = request,
        inheritsAcpArchiveText = acpArchive && isAcpArchiveUser(data, message))
}

private fun RemoteTimelineProjection.durableUserRequest(
    data: JsonValue, message: JsonValue, humanSource: Boolean, source: Source,
): ClientMessageId? {
    if (backend != "harness" || !humanSource) return null
    val request = (message.at("source") ?: data.at("source"))?.nonBlankText("rpcId") ?: return null
    if (!source.historical) clientRequestId = request
    return ClientMessageId(request)
}

private fun RemoteTimelineProjection.hideDurableUser(message: JsonValue, source: Source, mayBeArchived: Boolean): List<VerifiedConversationEvent> =
    message.nonBlankText("id")?.let { hideTimelineRow(it, source, mayBeArchived = mayBeArchived) }.orEmpty()

private fun RemoteTimelineProjection.isAcpArchiveUser(data: JsonValue, message: JsonValue): Boolean =
    data.at("message") == null && message.matchesAcpArchiveMessage("user", "user", backend, nativeSessionId) &&
        RemoteBodyVisibility.allowsUserBlock(message, inheritsHumanSource = false)
