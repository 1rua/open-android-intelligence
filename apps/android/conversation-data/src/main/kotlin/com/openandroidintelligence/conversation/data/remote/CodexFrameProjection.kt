package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.projectCodexTurnDiff(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (backend != "codex" || RemoteBodyVisibility.isHidden(params)) return emptyList()
    val id = params.nonBlankText("turnId") ?: currentTurn(source) ?: return emptyList()
    val turnId = resolveGeneration(id)
    if (source.historical && turnId in liveTurnDiffs) return emptyList()
    val summary = readCodexTurnDiff(params) ?: return emptyList()
    turnFileChanges[turnId] = summary
    if (source.historical) return emptyList()
    liveTurnDiffs += turnId
    return listOf(VerifiedConversationEvent.TurnFileChangesUpdated(
        source.id("turn-diff:$turnId:${nextRevision()}"), source.time, ConversationId(sessionId), turnId, summary,
    ))
}

private fun RemoteTimelineProjection.allowsCodexQuickControl(params: JsonValue, source: Source): Boolean =
    backend == "codex" && source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)

internal fun RemoteTimelineProjection.projectCodexTurnPlan(params: JsonValue, source: Source) {
    if (!allowsCodexQuickControl(params, source)) return
    params.array("plan")?.let { quickControl.codexTasks(it, source.quickControlReplay) }
}

/** 与时间线共用会话和可见性校验，仅用实时通知刷新载体快照。 */
internal fun codexLivePermission(frame: JsonValue, thread: String): String? {
    if (frame.text("method") != "thread/settings/updated") return null
    val params = frame.at("params") ?: return null
    if (!matchesTimelineNativeSession(params, thread) || RemoteBodyVisibility.isHidden(params)) return null
    return codexPermissionPreset(params)
}

internal fun RemoteTimelineProjection.projectCodexThreadSettings(params: JsonValue, source: Source) {
    if (!allowsCodexQuickControl(params, source)) return
    codexPermissionPreset(params)?.let { quickControl.codexPermission(it, source.quickControlReplay) }
}

internal fun RemoteTimelineProjection.projectTurnStarted(params: JsonValue, source: Source) {
    val id = params.at("turn")?.text("id") ?: params.text("turnId") ?: return
    userEchoes.openCodexTurn(id, source.historical)
    if (source.historical) historicalTurnId = id
    else if (terminal(id) == null) confirmGeneration(id)
}

internal fun RemoteTimelineProjection.projectCodexThreadStatus(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (backend != "codex" || params.text("threadId") != nativeSessionId) return emptyList()
    val status = params.at("status") ?: return emptyList()
    if (status.text("type") !in setOf("systemError", "failed")) return emptyList()
    val id = params.nonBlankText("turnId") ?: return emptyList()
    val failure = remoteConversationFailure(if (params.at("error") != null) params else status)
    return projectCodexFailure(id, "turn-system-error:$id", failure, source)
}

internal fun RemoteTimelineProjection.projectCodexError(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (backend != "codex" || params.flag("willRetry") != false || params.text("threadId") != nativeSessionId) return emptyList()
    val id = params.nonBlankText("turnId") ?: return emptyList()
    return projectCodexFailure(id, "turn-error:$id", remoteConversationFailure(params), source)
}

private fun RemoteTimelineProjection.projectCodexFailure(
    turnId: String,
    eventId: String,
    failure: ConversationFailure?,
    source: Source,
): List<VerifiedConversationEvent> {
    val diagnostic = recordTerminal(turnId, GenerationState.FAILED, source, failure)
    if (source.historical || generationId != turnId) return diagnostic
    return finalizeStreaming(eventId, source) + diagnostic
}

internal fun RemoteTimelineProjection.projectCodexTurnCompleted(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val turn = params.at("turn")
    val terminalId = turn?.text("id") ?: params.text("turnId") ?: currentTurn(source)
    val toolUpdates = projectCodexTurnToolSnapshot(params, turn, terminalId, source)
    val state = codexTimelineTerminalState(turn)
    val failure = if (state == GenerationState.FAILED) turn?.let(::remoteConversationFailure) else null
    val diagnostic = terminalId?.let { recordTerminal(it, state, source, failure) }.orEmpty()
    return toolUpdates + settleCodexCompletedTurn(terminalId, source) + diagnostic
}

private fun RemoteTimelineProjection.projectCodexTurnToolSnapshot(
    params: JsonValue,
    turn: JsonValue?,
    terminalId: String?,
    source: Source,
): List<VerifiedConversationEvent> {
    if (backend != "codex" || turn == null || RemoteBodyVisibility.isHidden(params)) return emptyList()
    if (RemoteBodyVisibility.isHidden(turn) || turn.text("threadId")?.let { it != nativeSessionId } == true) return emptyList()
    val id = turn.nonBlankText("id") ?: params.nonBlankText("turnId") ?: terminalId.takeIf { source.historical }
        ?: return emptyList()
    return inToolTurn(id) { codexTurnToolResults(turn, id, source) }
}

private fun RemoteTimelineProjection.settleCodexCompletedTurn(id: String?, source: Source): List<VerifiedConversationEvent> {
    if (source.historical) return settleHistoricalCodexTurn(id, source)
    if (id == null) return emptyList()
    // 冷打开可能错过 turn/started，已对齐的历史工具仍应随原生轮结束。
    val settled = if (id in historicalTurnAliases.values) settleHistoricalRunningTools(id, source) else emptyList()
    if (resolveGeneration(id) != generationId) return settled
    return settled + finalizeStreaming("turn-end:${++liveSequence}", source)
}

private fun RemoteTimelineProjection.settleHistoricalCodexTurn(id: String?, source: Source): List<VerifiedConversationEvent> {
    val settled = if (id != null) settleHistoricalRunningTools(id, source) else emptyList()
    if (id == null || id == historicalTurnId) historicalTurnId = null
    return settled
}

internal fun RemoteTimelineProjection.projectCodexAgentDelta(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
    val id = params.requiredText("itemId")
    if (id in hiddenCodexItems || rows[id]?.hasConfirmedFinalBody == true) return emptyList()
    val buffer = codexAgentMessages.getOrPut(id) { StringBuilder() }
    buffer.append(params.text("delta").orEmpty())
    val turn = params.text("turnId") ?: currentTurn(source)
    return upsertCodexAgentText(id, buffer.toString(), source, turn, streaming = true)
}

internal fun RemoteTimelineProjection.projectCodexReasoningDelta(params: JsonValue, source: Source, summary: Boolean): List<VerifiedConversationEvent> {
    if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
    val id = params.requiredText("itemId")
    if (id in hiddenCodexItems) return emptyList()
    val content = codexContent.getOrPut(id) { AssistantContent() }
    val part = if (summary) "summary:${params.number("summaryIndex") ?: 0}" else "content:${params.number("contentIndex") ?: 0}"
    content.append(part, "reasoning", params.text("delta").orEmpty())
    return upsertContent(id, content, source, explicitGeneration = params.text("turnId") ?: currentTurn(source))
}

internal fun RemoteTimelineProjection.projectCodexItem(params: JsonValue, source: Source, completed: Boolean): List<VerifiedConversationEvent> {
    val item = params.at("item") ?: return emptyList()
    if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(item)) {
        observeHiddenCodexUser(params, item, source)
        return hideCodexItem(item, source)
    }
    if (item.nonBlankText("id") in hiddenCodexItems) return emptyList()
    if (isHiddenProtocolToolPayload(item)) {
        extractToolCallId(item, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
        return emptyList()
    }
    val turn = params.nonBlankText("turnId") ?: item.nonBlankText("turnId") ?: currentTurn(source)
    return projectVisibleCodexItem(params, item, source, completed, turn)
}

private fun RemoteTimelineProjection.observeHiddenCodexUser(params: JsonValue, item: JsonValue, source: Source) {
    if (item.text("type") != "userMessage") return
    val id = item.nonBlankText("id") ?: return
    val turn = params.nonBlankText("turnId") ?: item.nonBlankText("turnId") ?: currentTurn(source)
    userEchoes.observeCodex(turn, id, null, source.historical)
}

private fun RemoteTimelineProjection.hideCodexItem(item: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val id = item.nonBlankText("id") ?: return emptyList()
    codexAgentMessages.remove(id)
    codexContent.remove(id)
    val events = hideTimelineRow(id, source, mayBeArchived = true)
    return hiddenCodexItems.remember(id, live = backend == "codex" && !source.historical, events = events)
}

private fun RemoteTimelineProjection.projectVisibleCodexItem(
    params: JsonValue,
    item: JsonValue,
    source: Source,
    completed: Boolean,
    turn: String?,
): List<VerifiedConversationEvent> = when (item.text("type")) {
    "agentMessage" -> projectCodexAgentItem(params, item, source, completed, turn)
    "userMessage" -> projectCodexUserItem(params, item, turn, source, completed)
    "reasoning", "plan" -> projectCodexReasoningItem(params, item, source, completed, turn)
    in CODEX_TOOL_ITEM_TYPES -> codexToolItem(item, completed, source, explicitTurn(params) ?: turn, params)
    else -> emptyList()
}

private fun RemoteTimelineProjection.projectCodexUserItem(
    params: JsonValue, item: JsonValue, turn: String?, source: Source, completed: Boolean,
): List<VerifiedConversationEvent> {
    val events = upsert(item, "user", false, null, source, turn)
    val id = item.nonBlankText("id") ?: return events
    val nativeBlocks = item.array("content")
    val canLinkLocalBody = !source.historical && nativeBlocks != null && item.canLinkLocalCodexBody(params, nativeBlocks)
    val blocks = nativeBlocks ?: item.array("input").orEmpty()
    userEchoes.observeCodex(turn, id, blocks, source.historical, canLinkLocalBody)
    return if (!source.historical && (completed || canLinkLocalBody)) events + matchCodexUserEcho() else events
}

private fun RemoteTimelineProjection.projectCodexAgentItem(
    params: JsonValue, item: JsonValue, source: Source, completed: Boolean, turn: String?,
): List<VerifiedConversationEvent> {
    val id = item.requiredText("id")
    if (!allowsCodexItemBody(params, item)) return hideCodexItem(item, source)
    if (completed) codexAgentMessages.remove(id)
    return upsertCodexAgentText(id, item.text("text").orEmpty(), source, turn, !completed, item.timelineReplyPhase())
}

private fun RemoteTimelineProjection.upsertCodexAgentText(
    id: String,
    text: String,
    source: Source,
    turn: String?,
    streaming: Boolean,
    phase: ReplyPhase = ReplyPhase.UNKNOWN,
): List<VerifiedConversationEvent> =
    upsert(obj("id" to id, "phase" to phase.wirePhase(), "content" to listOf(obj("type" to "text", "text" to text))),
        "assistant", streaming, null, source, turn)

private fun RemoteTimelineProjection.projectCodexReasoningItem(
    params: JsonValue,
    item: JsonValue,
    source: Source,
    completed: Boolean,
    turn: String?,
): List<VerifiedConversationEvent> {
    val id = item.requiredText("id")
    if (!allowsCodexItemBody(params, item)) return hideCodexItem(item, source)
    val completeText = codexItemText(item)
    val content = if (completeText != null) replaceCodexReasoning(id, completeText)
        else codexContent.getOrPut(id) { AssistantContent() }
    if (completed) content.finish()
    return upsertContent(id, content, source, streaming = !completed, explicitGeneration = turn)
}

private fun RemoteTimelineProjection.replaceCodexReasoning(id: String, text: String): AssistantContent {
    // 权威快照替换增量内容时继承首个思考块的 key，避免步骤身份改变。
    val key = codexContent[id]?.firstReasoningKey() ?: "content:0"
    val replacement = AssistantContent()
    replacement.append(key, "reasoning", text)
    codexContent[id] = replacement
    return replacement
}
