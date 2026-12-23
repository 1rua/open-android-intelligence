package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.assistantSnapshot(entry: JsonValue, source: Source, allowsEnvelope: Boolean): List<VerifiedConversationEvent> {
    val attempt = entry.requiredText("attemptId")
    val rowId = "remote-stream:$attempt"
    if (!allowsEnvelope || !visibleSnapshot(entry)) {
        hiddenAttempts += attempt
        return hideHarnessAttempt(attempt, source)
    }
    val content = AssistantContent()
    val snapGen = entry.nonBlankText("turnId") ?: entry.number("turn")?.toString() ?: generationId
    val ownerUpdates = mutableListOf<VerifiedConversationEvent>()
    entry.array("content")?.forEachIndexed { index, block ->
        applyAssistantSnapshotBlock(index, block, content, rowId, snapGen, source, ownerUpdates)
    }
    if (entry.array("content") == null) content.append("text", entry.text("text") ?: entry.at("message")?.let(::contentText).orEmpty())
    attempts[attempt] = content
    snapGen?.let { attemptTurns[attempt] = it }
    setNextIndex(entry, attempt)
    return ownerUpdates + projectHarnessAttempt(attempt, content, source, snapGen)
}

private fun RemoteTimelineProjection.visibleSnapshot(entry: JsonValue) =
    RemoteBodyVisibility.allowsAssistantBody(entry) &&
        entry.at("message")?.let { !RemoteBodyVisibility.allowsAssistantBody(it) } != true

    /** 从 DSH `session/follow` 开场快照的 `assistantStream.activeAttempt` 恢复活跃尝试、已收分片与工具调用状态。 */
internal fun RemoteTimelineProjection.assistantActiveAttempt(
    activeAttempt: JsonValue,
    source: Source,
    fallbackTurn: String?,
    allowsEnvelope: Boolean,
): List<VerifiedConversationEvent> {
    val attemptId = activeAttempt.nonBlankText("attemptId") ?: return emptyList()
    val rowId = "remote-stream:$attemptId"
    val attemptTurn = snapshotTurn(activeAttempt, fallbackTurn)
    val content = AssistantContent()
    if (!allowsEnvelope || !RemoteBodyVisibility.allowsAssistantBody(activeAttempt)) {
        hiddenAttempts += attemptId
        return hideHarnessAttempt(attemptId, source)
    }
    val ownerUpdates = mutableListOf<VerifiedConversationEvent>()

    replayStreamItems(activeAttempt, source, content, rowId, attemptTurn, ownerUpdates)
    activeAttempt.array("content")?.forEachIndexed { idx, block ->
        applyAssistantSnapshotBlock(idx, block, content, rowId, attemptTurn, source, ownerUpdates)
    }

    attempts[attemptId] = content
    attemptTurn?.let { attemptTurns[attemptId] = it }
    setNextIndex(activeAttempt, attemptId)
    if (!source.historical) resumeAttemptTurn(attemptTurn)
    return ownerUpdates + projectHarnessAttempt(attemptId, content, source.copy(catchUpReplay = true), attemptTurn)
}

private fun RemoteTimelineProjection.snapshotTurn(entry: JsonValue, fallback: String?) =
    entry.nonBlankText("turnId") ?: entry.number("turn")?.toString() ?: fallback ?: generationId

private fun RemoteTimelineProjection.setNextIndex(entry: JsonValue, attempt: String) {
    entry.number("nextIndex")?.let { attemptNextIndices[attempt] = it } ?: attemptNextIndices.remove(attempt)
}

private fun RemoteTimelineProjection.resumeAttemptTurn(attemptTurn: String?) {
    if (attemptTurn != null) {
        if (generationId == null || isUnconfirmedGeneration(generationId!!)) {
            confirmGeneration(attemptTurn)
        } else {
            generationId = attemptTurn
            generationState = terminals[attemptTurn]?.state ?: GenerationState.RUNNING
        }
    } else if (generationState == GenerationState.IDLE) {
        generationState = GenerationState.RUNNING
    }
}

private fun RemoteTimelineProjection.replayStreamItems(
    activeAttempt: JsonValue, source: Source, content: AssistantContent, rowId: String, attemptTurn: String?,
    ownerUpdates: MutableList<VerifiedConversationEvent>,
) {
    val streamItems = activeAttempt.array("stream") ?: activeAttempt.array("chunks") ?: emptyList()
    streamItems.forEachIndexed { itemIdx, item ->
        val itemType = item.text("type") ?: return@forEachIndexed
        val payload = item.at("data") ?: item
        replayItem(itemType, item, payload, itemIdx, source, content, rowId, attemptTurn, ownerUpdates)
    }
}

private fun RemoteTimelineProjection.replayItem(
    itemType: String, item: JsonValue, payload: JsonValue, itemIdx: Int, source: Source, content: AssistantContent,
    rowId: String, attemptTurn: String?, ownerUpdates: MutableList<VerifiedConversationEvent>,
) {
        val inner = item.at("chunk") ?: payload.at("chunk")
        if (!visibleStreamItem(item, payload, inner, content)) return
        when (itemType) {
            "chunk" -> if (inner != null) applyAssistantStreamChunk(inner, content, rowId, attemptTurn, source, ownerUpdates, item, payload)
            "text-chunks", "chunkrow/text-chunks" -> appendTextChunks(item, payload, content, "text")
            "reasoning-chunks", "chunkrow/reasoning-chunks", "thinking-chunks", "thought-chunks" ->
                appendTextChunks(item, payload, content, "reasoning")
            "tool-call-chunks", "chunkrow/tool-call-chunks" ->
                appendToolChunks(item, payload, itemIdx, content, rowId, attemptTurn, source)
            "block-start", "text-delta", "reasoning-delta", "thinking-delta", "thought-delta",
            "tool-call-delta", "tool_call_delta", "tool_delta", "tool-call", "tool_call", "tool_start", "block-end" -> {
                applyAssistantStreamChunk(item, content, rowId, attemptTurn, source, ownerUpdates)
            }
            else -> {
                applyAssistantSnapshotBlock(itemIdx, item, content, rowId, attemptTurn, source, ownerUpdates)
            }
        }
}

private fun RemoteTimelineProjection.visibleStreamItem(item: JsonValue, payload: JsonValue, inner: JsonValue?, content: AssistantContent): Boolean {
    val index = inner?.number("index") ?: payload.number("index")
    if (RemoteBodyVisibility.isHidden(item) || RemoteBodyVisibility.isHidden(payload)) {
        index?.let { content.hide(it.toString()) }
        return false
    }
    return index == null || !content.isHidden(index.toString())
}

private fun RemoteTimelineProjection.appendTextChunks(item: JsonValue, payload: JsonValue, content: AssistantContent, kind: String) {
    val index = (payload.number("index") ?: item.number("index"))?.toString() ?: "0"
    if (!content.acceptsBody(index, item, payload)) return
    val texts = payload.array("texts")?.mapNotNull { (it as? JsonValue.JString)?.value }
        ?: listOfNotNull(payload.text("text") ?: payload.text("thinking")?.takeIf { kind == "reasoning" })
    texts.forEach { text -> content.append(index, kind, text) }
}

private fun RemoteTimelineProjection.appendToolChunks(
    item: JsonValue, payload: JsonValue, itemIdx: Int, content: AssistantContent, rowId: String,
    attemptTurn: String?, source: Source,
) {
    if (rememberHiddenTool(payload)) return
    val idx = (payload.number("index") ?: item.number("index"))?.toString() ?: itemIdx.toString()
    val callId = extractToolCallId(payload, allowRecordIdFallback = true)
    val toolName = extractToolName(payload, allowGenericFallback = false)
    val deltas = toolArgumentDeltas(payload).ifEmpty { listOf("") }
    deltas.forEach { applyToolCallDeltaToContent(content, rowId, idx, callId, toolName, it, attemptTurn, source) }
}

private fun RemoteTimelineProjection.toolArgumentDeltas(payload: JsonValue) =
    (payload.array("args") ?: payload.array("deltas") ?: payload.array("argumentsDeltas"))
        ?.mapNotNull { (it as? JsonValue.JString)?.value }
        ?: listOfNotNull(payload.text("argumentsDelta") ?: payload.text("delta"))

internal fun RemoteTimelineProjection.assistantStream(frame: JsonValue, source: Source, envelope: JsonValue): List<VerifiedConversationEvent> {
    val attempt = frame.nonBlankText("attemptId") ?: return emptyList()

    val hiddenFrame = RemoteBodyVisibility.isHidden(envelope) || RemoteBodyVisibility.isHidden(frame)
    if (hiddenAttemptStart(frame, envelope)) {
        hiddenAttempts += attempt
    }
    if (attempt in hiddenAttempts) {
        if (frame.text("type") == "end") hiddenAttempts.remove(attempt)
        return hideHarnessAttempt(attempt, source)
    }
    when (frame.text("type")) {
        "start" -> startAttempt(attempt, frame, source)
        "chunk" -> return appendAttempt(attempt, frame, source, envelope, hiddenFrame)
        "end" -> return retractAssistantAttempt(attempt, source)
    }
    return emptyList()
}

private fun RemoteTimelineProjection.startAttempt(attempt: String, frame: JsonValue, source: Source) {
    attempts[attempt] = AssistantContent()
    toolTurn?.let { attemptTurns[attempt] = it }
    setNextIndex(frame, attempt)
    if (!source.historical) {
        generationId = toolTurn ?: generationId
        generationState = terminals[generationId]?.state ?: GenerationState.RUNNING
    }
}

private fun RemoteTimelineProjection.appendAttempt(
    attempt: String, frame: JsonValue, source: Source, envelope: JsonValue, hiddenFrame: Boolean,
): List<VerifiedConversationEvent> {
    val rowId = "remote-stream:$attempt"
    val chunk = frame.at("chunk") ?: return emptyList()
    val content = attempts[attempt] ?: throw RemoteSessionException("REMOTE_ASSISTANT_STREAM_GAP")
    if (!claimChunkIndex(attempt, frame)) return emptyList()
    val activeGen = toolTurn
    val ownerUpdates = mutableListOf<VerifiedConversationEvent>()
    val handled = if (hiddenFrame) chunk.number("index")?.let { content.hide(it.toString()) } == true
        else applyAssistantStreamChunk(chunk, content, rowId, activeGen, source, ownerUpdates, envelope, frame)
    if (!handled && ownerUpdates.isEmpty()) return emptyList()
    return ownerUpdates + projectHarnessAttempt(attempt, content, source, activeGen)
}

private fun RemoteTimelineProjection.claimChunkIndex(attempt: String, frame: JsonValue): Boolean {
    val index = frame.number("index") ?: return true
    val expected = attemptNextIndices[attempt]
    if (expected != null && index < expected) return false
    if (expected != null && index > expected) throw RemoteSessionException("REMOTE_ASSISTANT_STREAM_GAP")
    attemptNextIndices[attempt] = index + 1L
    return true
}

private fun RemoteTimelineProjection.hiddenAttemptStart(frame: JsonValue, envelope: JsonValue) =
    frame.text("type") == "start" &&
        (!RemoteBodyVisibility.allowsAssistantBody(envelope) || !RemoteBodyVisibility.allowsAssistantBody(frame))

private fun RemoteTimelineProjection.hideHarnessAttempt(attempt: String, source: Source): List<VerifiedConversationEvent> =
    harnessAttemptSegments.rowIds(attempt).flatMap {
        hideTimelineRow(it, source, mayBeArchived = harnessAttemptSegments.restoredRow(attempt, it) != null)
    }

private fun RemoteTimelineProjection.projectHarnessAttempt(
    attempt: String, content: AssistantContent, source: Source, turn: String?,
): List<VerifiedConversationEvent> {
    val sections = harnessAttemptSegments.sections(attempt, content)
    val tail = harnessAttemptSegments.tail(attempt)
    return sections.flatMap { (id, section) ->
        if (sections.size > 1) section.bindToolSource(id).forEach { step ->
            knownTools[step.stepId] = step
            toolOwnerMessageId[step.stepId] = id
        }
        val previous = rows[id]
        if (previous == null && harnessAttemptSegments.restoredRow(attempt, id) == null && !section.hasBlocks()) return@flatMap emptyList()
        val phase = ReplyPhase.PROGRESS.takeIf { id != tail }
        val position = harnessReplyAttempts.position(attempt, section.blockKeys())
        val events = upsertContent(id, section, source, explicitGeneration = turn, phase = phase, attemptPosition = position)
        if (sections.size == 1) events else events.withoutUnchangedHarnessSegment(previous)
    }
}

internal fun RemoteTimelineProjection.retractAssistantAttempt(
    attempt: String, source: Source, keepFrozen: Boolean = false,
): List<VerifiedConversationEvent.TimelineTombstoned> {
    val ids = if (keepFrozen) listOf(harnessAttemptSegments.tail(attempt)) else harnessAttemptSegments.rowIds(attempt)
    harnessAttemptSegments.clear(attempt)
    attempts.remove(attempt)
    attemptTurns.remove(attempt)
    attemptNextIndices.remove(attempt)
    return ids.map { rowId ->
        liveContent.remove(rowId)
        rowHistorical.remove(rowId)
        rows.remove(rowId)
        toolOwnerMessageId.removeValues(rowId)
        decisionToolRows.remove(rowId)
        VerifiedConversationEvent.TimelineTombstoned(source.id("stream-end:${nextRevision()}"), source.time,
            rowId, revision, ConversationId(sessionId), projectionOnly = true)
    }
}

internal fun RemoteTimelineProjection.replaceHarnessAttempt(
    attempt: String, archive: VerifiedConversationEvent.TimelineUpsert, source: Source,
): List<VerifiedConversationEvent> {
    val current = archive.currentHarnessArchive(rows) ?: return emptyList()
    val preceding = harnessAttemptSegments.preceding(attempt, rows)
    harnessAttemptSegments.rememberArchive(current.message.id, preceding)
    val tail = rows[harnessAttemptSegments.tail(attempt)]
    val suffix = harnessAttemptSegments.omitArchivedPrefix(current.message)
    val kept = tail?.let { transferHarnessReplyTools(it, suffix).inheritDecisionBoundary(it) } ?: suffix
    val retraction = retractAssistantAttempt(attempt, source, keepFrozen = true).single()
    return listOf(harnessReplyAttempts.rememberReplacement(current.replacingHarnessAttempt(kept, retraction)
        .also { rows[it.message.id] = it.message }))
}

private fun RemoteTimelineProjection.transferHarnessReplyTools(previous: TimelineMessage, target: TimelineMessage): TimelineMessage =
    inToolTurn(previous.generationId ?: target.generationId) {
        val owned = previous.executionSteps.map { it.stepId }.filter { toolOwnerMessageId[it] == previous.id }.toSet()
        owned.forEach { id ->
            toolOwnerMessageId[id] = target.id
            knownTools[id]?.let { knownTools[id] = it.copy(sourceMessageId = target.id) }
        }
        target.mergeHarnessReplyTools(previous, owned)
    }
