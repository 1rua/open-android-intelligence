package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.projectAcpTasks(update: JsonValue, source: Source) {
    if (source.projectQuickControl) quickControl.acpTasks(update, source.quickControlReplay)
}

internal fun RemoteTimelineProjection.projectAcpAssistantDelta(
    kind: String, text: String, source: Source, messageId: String?,
): List<VerifiedConversationEvent> {
    val boundary = finishAcpUserPrefix(source)
    // 已归档的工具保留原位置和迟到结果。后续正文另起同轮消息，不增加决策边界。
    if (!source.historical && rows[liveAcpMessage?.id]?.historySequence != null) liveAcpMessage = null
    val message = ensureAcpAssistantMessage(source)
    if (kind == "text") message.textMessageIds += messageId
    message.content.append(kind, text)
    return boundary + upsertAcpAssistantContent(message, source)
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
    val id = messageId?.let { "remote-acp-user:message:$it" }
    val turn = when {
        source.quickControlReplay || explicitTurn != null -> toolTurn
        id != null && id in rows -> rows[id]?.generationId
        else -> ensureAcpLiveGeneration()
    }
    return finalized + inToolTurn(turn) { appendAcpUser(id, chunk, source, explicitTurn) }
}

private fun RemoteTimelineProjection.appendAcpUser(
    id: String?, chunk: JsonValue, source: Source, explicitTurn: String?,
): List<VerifiedConversationEvent> {
    if (id == null) {
        val input = acpDeviceFragments.accept(chunk, source, toolTurn)
        return projectBufferedUsers(input)
    }
    // 分片缓冲只由当前投影追加，待回放输入和本次事件都使用不可变快照。
    val content = acpUserContent.getOrPut(id) { mutableListOf() }.apply { add(chunk) }.toList()
    if (acpDeviceFragments.waitForSource(id, content, source, toolTurn)) return emptyList()
    return projectUserBlocks(id, content, source, explicitTurn)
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
    val echo = if (source.historical) AcpEchoMatch.NONE else userEchoes.observeAcp(toolTurn, id, content)
    val newUser = id !in rows || liveAcpMessage?.pendingEchoId == id
    val events = upsertAcpUserContent(id, content, source)
    if (!newUser || source.quickControlReplay || events.none { it is VerifiedConversationEvent.TimelineUpsert }) return events
    return splitAcpOnUserMessage(id, echo, explicitTurn, source) + events
}

private fun RemoteTimelineProjection.splitAcpOnUserMessage(
    id: String, echo: AcpEchoMatch, turn: String?, source: Source,
): List<VerifiedConversationEvent> {
    val message = liveAcpMessage ?: return emptyList()
    val currentRow = rows[message.id] ?: return emptyList()
    if (turn != null && !matchesTurnIdentity(currentRow.generationId, turn)) return emptyList()
    if (echo == AcpEchoMatch.NONE) return freezeAcpExecutionSegment(source.time)
    message.pendingEchoId = id.takeIf { echo == AcpEchoMatch.PREFIX }
    return emptyList()
}

/** 下一次工具调用或助手发言开始时，仍未拼成原稿的短输入按真实插话分段。 */
private fun RemoteTimelineProjection.finishAcpUserPrefix(source: Source): List<VerifiedConversationEvent> {
    val message = liveAcpMessage ?: return emptyList()
    if (source.quickControlReplay || message.pendingEchoId == null) return emptyList()
    if (!matchesTurnIdentity(rows[message.id]?.generationId, toolTurn)) return emptyList()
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
    return finishAcpUserPrefix(source) + projectAcpToolCall(id, update, completed, source)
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
    val state = acpTimelineTerminalState(update)
    val failure = if (state == GenerationState.FAILED) remoteConversationFailure(update) else null
    val frames = update.array("catchUp").orEmpty()
    if (source.historical) {
        val recovered = recoverAcpCatchUp(frames, source)
        val pending = projectBufferedUsers(acpDeviceFragments.finish(source))
        val ended = explicitId ?: historicalAcpMessage?.id ?: historicalTurnId
        val finalized = flushTrailingHistoricalAcpTurn(source)
        return recovered + pending + finalized + ended?.let { recordTerminal(it, state, source, failure) }.orEmpty()
    }
    // 同一轮的补帧只接收一次，迟到的失败详情仍可更新原轮的诊断。
    val prior = explicitId?.let(::terminal)
    if (prior != null) return replayKnownAcpTerminal(prior, state, failure, source)
    // 终态可能早于派发回执。先核对请求，让同轮补帧能接上原始回复和用户回显。
    val previousGeneration = generationId
    if (!prepareLiveAcpTerminal(explicitId, update, previousGeneration)) return emptyList()
    val recovered = recoverAcpCatchUp(frames, source)
    return recovered + finishLiveAcpTurn(explicitId, previousGeneration, state, failure, source)
}

private fun RemoteTimelineProjection.replayKnownAcpTerminal(
    prior: RemoteTimelineProjection.TerminalReceipt, state: GenerationState, failure: ConversationFailure?, source: Source,
): List<VerifiedConversationEvent> =
    if (prior.state == GenerationState.FAILED && state == prior.state && failure != null) {
        recordTerminal(prior.generationId, state, source, failure)
    } else emptyList()

private fun RemoteTimelineProjection.finishLiveAcpTurn(
    explicitId: String?,
    previousGeneration: String?,
    state: GenerationState,
    failure: ConversationFailure?,
    source: Source,
): List<VerifiedConversationEvent> {
    val id = explicitId ?: generationId ?: liveAcpMessage?.id ?: nextAcpId("acp-turn")
    val active = generationId
    if (active == null) generationId = id
    else if (resolveGeneration(id) != active) {
        // 新接管的会话可能由补帧本身开启临时轮次，不能让它留在生成中。
        if (!canAdoptAcpTurn(active, id)) return recordTerminal(id, state, source, failure)
        bindSubmittedGeneration(active, id)
    }
    // 旧用户输入先于失败终态显示，不能把刚刚确认归属的原稿当作新一轮问题。
    val pending = projectBufferedUsers(acpDeviceFragments.finish(source))
    val boundary = finishAcpUserPrefix(source)
    val echo = userEchoes.finishAcp(id, previousGeneration)?.let { bindUserRequest(it.first, it.second) }.orEmpty()
    val diagnostic = recordTerminal(id, state, source, failure)
    unclaimedAcpResults.clear()
    return pending + boundary + echo + finalizeStreaming("turn-end:${++liveSequence}", source, previousGeneration) + diagnostic
}

private fun RemoteTimelineProjection.prepareLiveAcpTerminal(explicitId: String?, update: JsonValue, previousGeneration: String?): Boolean {
    if (previousGeneration == null) return true
    val request = update.nonBlankText("clientRequestId")
    val submitted = submittedGenerationId?.takeIf { resolveGeneration(it) == previousGeneration }
    // 无轮次终态会继承当前轮次。明确属于其他请求的通知及其补帧不能结算本机提交。
    if (submitted != null && request != null && !userEchoes.matchesAcpRequest(submitted, request)) {
        return explicitId != null && !matchesTurnIdentity(explicitId, previousGeneration)
    }
    if (explicitId == null) return true
    val matchesRequest = previousGeneration == submitted && request != null
    bindLiveAcpTurnRequest(previousGeneration, explicitId, matchesRequest)
    return true
}

private fun RemoteTimelineProjection.bindLiveAcpTurnRequest(previousGeneration: String, explicitId: String, matchesRequest: Boolean) {
    // ACP 接管后的首帧可能只有问卷，首个未结算的终态才携带 Host 的轮次 ID。
    if (matchesRequest || canAdoptAcpTurn(previousGeneration, explicitId)) {
        bindSubmittedGeneration(previousGeneration, explicitId)
        if (matchesRequest) userEchoes.bindAcpTurn(previousGeneration, explicitId)
    }
}

private fun RemoteTimelineProjection.canAdoptAcpTurn(previous: String, explicit: String): Boolean =
    isLocalAcpTurn(previous) && terminal(previous) == null && terminal(explicit) == null

private fun RemoteTimelineProjection.isLocalAcpTurn(id: String?): Boolean =
    id?.startsWith("acp-turn:$projectionId:") == true

private fun RemoteTimelineProjection.isAcpToolCatchUpFrame(frame: JsonValue): Boolean {
    val (_, update) = frame.acpSessionUpdate(nativeSessionId) ?: return false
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
    val suffix = if (recoverOtherContent || source.historical) emptyList() else recoverAcpTextSuffix(frames, catchUpSource)
    val replayed = frames.flatMap { replayAcpCatchUpFrame(it, users, recoverOtherContent, catchUpSource) }
    // 终态可能迟于下一轮到达。本批用户分片须随补帧一起结算。
    return flushedHistory + suffix + replayed + projectBufferedUsers(acpDeviceFragments.finish(catchUpSource, recoverOtherContent))
}

/** 同轮纯正文流只补已收前缀后的内容。遇到工具、换轮或消息编号冲突时保留原有分段。 */
private fun RemoteTimelineProjection.recoverAcpTextSuffix(frames: List<JsonValue>, source: Source): List<VerifiedConversationEvent> {
    val message = liveAcpMessage ?: return emptyList()
    val row = rows[message.id] ?: return emptyList()
    if (!matchesTurnIdentity(row.generationId, toolTurn) || row.hasExecutionSteps || row.hasReasoningSteps) return emptyList()
    if (message.textMessageIds.size != 1) return emptyList()
    val id = message.textMessageIds.single()
    val snapshot = acpTextSnapshot(frames, id) ?: return emptyList()
    val missing = message.missingTextSuffix(snapshot) ?: return emptyList()
    return projectAcpAssistantDelta("text", missing, source, id)
}

private fun AcpAssistantMessage.missingTextSuffix(snapshot: String): String? {
    val known = content.toRawParts().filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
    if (known.isEmpty() || snapshot.length <= known.length || !snapshot.startsWith(known)) return null
    return snapshot.substring(known.length)
}

private fun RemoteTimelineProjection.acpTextSnapshot(frames: List<JsonValue>, id: String?): String? = buildString {
    for (frame in frames) {
        val (params, update) = sameTurnAcpFrame(frame) ?: return null
        when (acpTimelineUpdateKind(update)) {
            "user_message_chunk" -> if (isNotEmpty()) return null
            "agent_message_chunk", "agent_message" -> {
                if (update.nonBlankText("messageId") != id) return null
                append(visibleAcpAssistantText(params, update) ?: return null)
            }
            else -> return null
        }
    }
}

private fun RemoteTimelineProjection.sameTurnAcpFrame(frame: JsonValue): Pair<JsonValue, JsonValue>? {
    if (RemoteBodyVisibility.isHidden(frame)) return null
    val (params, update) = frame.acpSessionUpdate(nativeSessionId) ?: return null
    val turn = explicitNativeFrameTurn(params, update)
    return if (turn == null || matchesTurnIdentity(turn, toolTurn)) params to update else null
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
    if (id != null) return replayAcpUserSnapshot(frame, id, users.remove(id) ?: return emptyList(), source)
    // 即使实时正文已到达，仍需补收终态工具结果与任务更新。
    if (!(recoverOtherContent || isAcpToolCatchUpFrame(frame) || frame.isAcpTaskUpdate())) {
        return recoverPendingUser(frame, source)
    }
    // 补帧属于同一次历史读取，去重、前缀补全和实时行修正都依赖这个标识。
    return accept(frame, source.historical, source.time, historyRead = source.historyRead,
        catchUpReplay = source.catchUpReplay, projectQuickControl = source.projectQuickControl)
}

private fun RemoteTimelineProjection.replayAcpUserSnapshot(
    frame: JsonValue, id: String, snapshot: MutableList<JsonValue>, source: Source,
): List<VerifiedConversationEvent> {
    if (!includesKnownAcpUserChunks(snapshot, acpUserContent[id].orEmpty())) return emptyList()
    acpUserContent[id] = snapshot
    if (acpDeviceFragments.waitForSource(id, snapshot, source, toolTurn)) return emptyList()
    // 补帧可能是完整用户回显的唯一来源，同样使用派发凭据核对原请求。
    val explicitTurn = frame.acpSessionUpdate(nativeSessionId)?.let { (params, update) -> explicitNativeFrameTurn(params, update) }
    val turn = explicitTurn ?: rows[id]?.generationId ?: toolTurn
    return inToolTurn(turn) { projectUserBlocks(id, snapshot, source, explicitTurn) }
}

private fun RemoteTimelineProjection.recoverPendingUser(frame: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val (params, update) = frame.acpSessionUpdate(nativeSessionId) ?: return emptyList()
    if (RemoteBodyVisibility.isHidden(frame)) return emptyList()
    if (acpTimelineUpdateKind(update) != "user_message_chunk" || update.acpUserMessageId() != null) return emptyList()
    val block = visibleAcpUserBlock(params, update) ?: return emptyList()
    val turn = explicitNativeFrameTurn(params, update) ?: toolTurn
    return projectBufferedUsers(acpDeviceFragments.recoverKnown(block, source, turn))
}
