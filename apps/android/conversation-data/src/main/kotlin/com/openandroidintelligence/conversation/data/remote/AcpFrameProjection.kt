package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.projectAcpTasks(update: JsonValue, source: Source) {
    if (source.projectQuickControl) quickControl.acpTasks(update, source.quickControlReplay)
}

internal fun RemoteTimelineProjection.projectAcpAssistantDelta(kind: String, text: String, source: Source): List<VerifiedConversationEvent> {
    val message = ensureAcpAssistantMessage(source)
    message.content.append(kind, text)
    return upsertAcpAssistantContent(message, source)
}

private fun RemoteTimelineProjection.upsertAcpAssistantContent(message: AcpAssistantMessage, source: Source): List<VerifiedConversationEvent> {
    if (!source.historical) generationState = GenerationState.RUNNING
    return upsertContent(
        id = message.id,
        content = message.content,
        source = source,
        streaming = !source.historical,
        messageTimestamp = message.timestamp,
        explicitOrder = message.order,
        explicitGeneration = toolTurn,
    )
}

internal fun RemoteTimelineProjection.projectAcpUserChunk(params: JsonValue, update: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val messageId = update.acpUserMessageId()
    val finalized = beforeAcpUserChunk(messageId, source)
    val chunk = visibleAcpUserBlock(params, update) ?: return finalized
    val explicitTurn = explicitNativeFrameTurn(params, update)
    if (messageId == null) {
        val input = acpDeviceFragments.accept(chunk, source, toolTurn)
        return finalized + projectBufferedUsers(input)
    }
    val id = "remote-acp-user:message:$messageId"
    val content = acpUserContent.getOrPut(id) { mutableListOf() }.apply { add(chunk) }
    if (acpDeviceFragments.waitForSource(id, content, source, toolTurn)) return finalized
    return finalized + projectUserBlocks(id, content, source, explicitTurn)
}

internal fun RemoteTimelineProjection.projectBufferedUsers(inputs: List<AcpDeviceFragments.Input>) =
    inputs.flatMap { input ->
        inToolTurn(input.turn) {
            projectUserBlocks(input.id ?: nextAcpId("remote-acp-user"), input.blocks, input.source, input.turn)
        }
    }

private fun RemoteTimelineProjection.projectUserBlocks(
    id: String, content: List<JsonValue>, source: Source, explicitTurn: String?,
): List<VerifiedConversationEvent> {
    // 迟到的同 ID 用户分片不能重开上一轮。
    if (!source.quickControlReplay && generationState == GenerationState.FAILED && id !in rows) {
        ensureAcpLiveGeneration()
        generationState = GenerationState.RUNNING
    }
    if (!source.historical) userEchoes.observeAcp(toolTurn, id, content)
    val newUser = id !in rows
    val events = upsertAcpUserContent(id, content, source)
    return splitAcpOnUserMessage(newUser, events, explicitTurn, source) + events
}

private fun RemoteTimelineProjection.splitAcpOnUserMessage(
    newUser: Boolean, events: List<VerifiedConversationEvent>, turn: String?, source: Source,
): List<VerifiedConversationEvent> {
    if (!newUser || source.quickControlReplay || events.none { it is VerifiedConversationEvent.TimelineUpsert }) return emptyList()
    val currentRow = rows[liveAcpMessage?.id] ?: return emptyList()
    if (turn != null && !matchesTurnIdentity(currentRow.generationId, turn)) return emptyList()
    return freezeAcpExecutionSegment(source.time)
}

internal fun RemoteTimelineProjection.beforeAcpUserChunk(messageId: String?, source: Source): List<VerifiedConversationEvent> {
    if (!source.historical || (messageId != null && !acpHistoricalUserIds.add(messageId))) return emptyList()
    // 合法用户块在正文净化后也可能为空，始终将分界保存在前一段。
    return flushTrailingHistoricalAcpTurn(source, endsSegment = true)
}

private fun RemoteTimelineProjection.upsertAcpUserContent(id: String, content: List<JsonValue>, source: Source): List<VerifiedConversationEvent> =
    upsert(obj("id" to id, "content" to content), "user", false, null, source,
        messageGeneration = toolTurn ?: currentTurn(source),
        messageTimestamp = rows[id]?.timestamp?.takeIf { it > 0L } ?: source.time)

internal fun RemoteTimelineProjection.projectAcpTool(update: JsonValue, source: Source, isUpdate: Boolean): List<VerifiedConversationEvent> {
    val id = extractToolCallId(update, allowRecordIdFallback = true) ?: return emptyList()
    val completed = isToolBlockCompleted(update)
    val existing = knownTools[id]
    if (existing != null) return projectKnownAcpToolUpdate(id, update, existing, completed, source)
    if (isUpdate) {
        if (ToolCallPairing.isPlaceholderToolName(extractToolName(update, allowGenericFallback = false))) {
            // 缺少对应开始帧和真实工具定义的更新先按 ID 缓冲。
            bufferAcpToolUpdate(update, id, source)
            return emptyList()
        }
    } else if (!source.historical) {
        claimUnassignedAcpToolResult(id)
    }
    return projectAcpToolCall(id, update, completed, source)
}

private fun RemoteTimelineProjection.claimUnassignedAcpToolResult(id: String) {
    val pending = unclaimedAcpResults.remove(id) ?: return
    bufferPendingToolResult(id, pending.output, pending.failed, pending.status, pending.occurredAt, fileChanges = pending.fileChanges)
}

private fun RemoteTimelineProjection.projectKnownAcpToolUpdate(
    id: String,
    update: JsonValue,
    existing: NativeExecutionStep,
    completed: Boolean,
    source: Source,
): List<VerifiedConversationEvent> {
    val step = parseToolBlockStep(
        block = update,
        fallbackId = id,
        completed = completed,
        source = source,
        sourceMessageId = existing.sourceMessageId,
        orderSeq = existing.orderSequence ?: allocateOrder(null, historical = source.historical),
    )
    knownTools[id] = step
    val ownerId = toolOwnerMessageId[id]
    if (ownerId != null && ownerId != currentAcpMessage(source)?.id) return listOfNotNull(applyToolUpdateToOwnerRow(step, source))
    return upsertAcpTool(step, ensureAcpAssistantMessage(source), source)
}

private fun RemoteTimelineProjection.projectAcpToolCall(id: String, update: JsonValue, completed: Boolean, source: Source): List<VerifiedConversationEvent> {
    val message = ensureAcpAssistantMessage(source)
    val step = parseToolBlockStep(
        block = update,
        fallbackId = id,
        completed = completed,
        source = source,
        sourceMessageId = message.id,
        orderSeq = knownTools[id]?.orderSequence ?: allocateOrder(null, historical = source.historical),
    )
    return upsertAcpTool(applyBufferedResultToCall(step), message, source)
}

private fun RemoteTimelineProjection.upsertAcpTool(step: NativeExecutionStep, message: AcpAssistantMessage, source: Source): List<VerifiedConversationEvent> {
    val merged = message.content.upsertTool(step)
    knownTools[merged.stepId] = merged
    toolOwnerMessageId[merged.stepId] = message.id
    toolTurn?.let { toolGenerationByCallId.putIfAbsent(merged.stepId, it) }
    return upsertAcpAssistantContent(message, source)
}

internal fun RemoteTimelineProjection.projectAcpTitle(title: String, source: Source): List<VerifiedConversationEvent> =
    listOf(VerifiedConversationEvent.TitleUpdated(source.id("title:${nextRevision()}"), source.time, ConversationId(sessionId), title))

internal fun RemoteTimelineProjection.projectAcpTerminal(params: JsonValue, update: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val explicitId = update.nonBlankText("turnId") ?: params.nonBlankText("turnId")
    // 已结算的 Cursor 终态重放时，补帧仍属于旧轮正文，不能交给当前投影。
    if (backend == "cursor" && !source.historical && explicitId?.let(::terminal) != null) return emptyList()
    val recovered = recoverAcpCatchUp(update.array("catchUp").orEmpty(), source)
    val state = acpTimelineTerminalState(update)
    val failure = if (state == GenerationState.FAILED) remoteConversationFailure(update) else null
    if (source.historical) {
        val pending = projectBufferedUsers(acpDeviceFragments.finish(source))
        val ended = explicitId ?: historicalAcpMessage?.id ?: historicalTurnId
        val finalized = flushTrailingHistoricalAcpTurn(source)
        return recovered + pending + finalized + ended?.let { recordTerminal(it, state, source, failure) }.orEmpty()
    }
    return recovered + finishLiveAcpTurn(explicitId, update, state, failure, source)
}

private fun RemoteTimelineProjection.finishLiveAcpTurn(
    explicitId: String?,
    update: JsonValue,
    state: GenerationState,
    failure: ConversationFailure?,
    source: Source,
): List<VerifiedConversationEvent> {
    val previousGeneration = generationId
    bindLiveAcpTurnRequest(explicitId, update, previousGeneration)
    val id = explicitId ?: generationId ?: liveAcpMessage?.id ?: nextAcpId("acp-turn")
    if (generationId == null) generationId = id
    if (resolveGeneration(id) != generationId) return recordTerminal(id, state, source, failure)
    // 旧用户输入先于失败终态显示，不能把刚刚确认归属的原稿当作新一轮问题。
    val pending = projectBufferedUsers(acpDeviceFragments.finish(source))
    val diagnostic = recordTerminal(id, state, source, failure)
    unclaimedAcpResults.clear()
    return pending + finalizeStreaming("turn-end:${++liveSequence}", source, previousGeneration) + diagnostic
}

private fun RemoteTimelineProjection.bindLiveAcpTurnRequest(explicitId: String?, update: JsonValue, previousGeneration: String?) {
    if (explicitId == null || previousGeneration == null) return
    val request = update.nonBlankText("clientRequestId")?.let { "request:$it" }
    val matchesRequest = request == previousGeneration && request == submittedGenerationId
    // 接管后的正文没有轮次 ID，首个对应终态才携带 Host 的轮次 ID。
    if (matchesRequest || canAdoptCursorTurn(previousGeneration, explicitId)) {
        bindSubmittedGeneration(previousGeneration, explicitId)
    }
}

private fun RemoteTimelineProjection.canAdoptCursorTurn(previous: String, explicit: String): Boolean =
    backend == "cursor" && previous.startsWith("acp-turn:$acpProjectionId:") &&
        terminal(previous) == null && terminal(explicit) == null

private fun RemoteTimelineProjection.isAcpToolCatchUpFrame(frame: JsonValue): Boolean {
    if (frame.text("method") != "session/update") return false
    val params = frame.at("params") ?: return false
    if (!matchesTimelineNativeSession(params, nativeSessionId)) return false
    val update = params.at("update") ?: params
    val kind = acpTimelineUpdateKind(update)
    if (kind == "tool_call_update") return true
    if (kind != "tool_call") return false
    val callId = extractToolCallId(update, allowRecordIdFallback = true)
    return callId == null || callId !in knownTools || isToolBlockCompleted(update)
}

private fun RemoteTimelineProjection.recoverAcpCatchUp(frames: List<JsonValue>, source: Source): List<VerifiedConversationEvent> {
    val flushedHistory = if (source.historical) emptyList() else flushBeforeLiveAcpUpdate()
    val users = collectAcpUserChunks(frames)
    val recoverOtherContent = currentAcpMessage(source) == null && !hasLiveAcpExecutionSegment()
    // 补帧沿用原事件投影，只把展示来源标为快照。
    val catchUpSource = source.copy(catchUpReplay = true)
    val replayed = frames.flatMap { replayAcpCatchUpFrame(it, users, recoverOtherContent, catchUpSource) }
    // 终态可能迟于下一轮到达。本批用户分片须随补帧一起结算。
    return flushedHistory + replayed + projectBufferedUsers(acpDeviceFragments.finish(catchUpSource, recoverOtherContent))
}

private fun RemoteTimelineProjection.hasLiveAcpExecutionSegment(): Boolean = liveContent.keys.any { id ->
    id.startsWith("remote-acp-stream:") && matchesTurnIdentity(rows[id]?.generationId, generationId)
}

private fun RemoteTimelineProjection.collectAcpUserChunks(frames: List<JsonValue>): MutableMap<String, MutableList<JsonValue>> {
    val users = linkedMapOf<String, MutableList<JsonValue>>()
    for (frame in frames) {
        val (id, chunk) = identifiedAcpUserChunk(frame, nativeSessionId) ?: continue
        users.getOrPut(id) { mutableListOf() }.add(chunk)
    }
    return users
}

private fun RemoteTimelineProjection.replayAcpCatchUpFrame(
    frame: JsonValue,
    users: MutableMap<String, MutableList<JsonValue>>,
    recoverOtherContent: Boolean,
    source: Source,
): List<VerifiedConversationEvent> {
    val id = identifiedAcpUserChunk(frame, nativeSessionId)?.first
    if (id != null) {
        val snapshot = users.remove(id) ?: return emptyList()
        if (!includesKnownAcpUserChunks(snapshot, acpUserContent[id].orEmpty())) return emptyList()
        acpUserContent[id] = snapshot
        if (acpDeviceFragments.waitForSource(id, snapshot, source, toolTurn)) return emptyList()
        return upsertAcpUserContent(id, snapshot, source)
    }
    // 即使实时正文已到达，仍需补收终态工具结果与任务更新。
    if (!(recoverOtherContent || isAcpToolCatchUpFrame(frame) || frame.isAcpTaskUpdate())) {
        return recoverPendingUser(frame, source)
    }
    return accept(frame, source.historical, source.time, catchUpReplay = true, projectQuickControl = source.projectQuickControl)
}

private fun RemoteTimelineProjection.recoverPendingUser(frame: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (frame.text("method") != "session/update" || RemoteBodyVisibility.isHidden(frame)) return emptyList()
    val params = frame.at("params") ?: return emptyList()
    if (!matchesTimelineNativeSession(params, nativeSessionId)) return emptyList()
    val update = params.at("update") ?: params
    if (acpTimelineUpdateKind(update) != "user_message_chunk" || update.acpUserMessageId() != null) return emptyList()
    val block = visibleAcpUserBlock(params, update) ?: return emptyList()
    val turn = explicitNativeFrameTurn(params, update) ?: toolTurn
    return projectBufferedUsers(acpDeviceFragments.recoverKnown(block, source, turn))
}
