package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.settleHistoricalRunningTools(
    turnId: String,
    source: Source,
    activeGenerationId: String? = null,
): List<VerifiedConversationEvent.TimelineUpsert> {
    val settledEvents = mutableListOf<VerifiedConversationEvent.TimelineUpsert>()
    rows.entries.toList().forEach { (id, row) ->
        if (!matchesTurnIdentity(row.generationId, turnId)) return@forEach
        if (activeGenerationId != null && matchesTurnIdentity(row.generationId, activeGenerationId)) return@forEach
        val updatedRow = settleToolRow(row, activeGenerationId) ?: return@forEach
        rows[id] = updatedRow
        settledEvents += VerifiedConversationEvent.TimelineUpsert(
            eventId = source.id("settle-history-tools:$id:$revision"),
            occurredAt = source.time,
            revision = revision,
            message = updatedRow,
            presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        )
    }
    return settledEvents
}

private fun RemoteTimelineProjection.settleToolRow(row: TimelineMessage, activeGenerationId: String?): TimelineMessage? {
    fun eligible(step: NativeExecutionStep): Boolean {
        if (step.status != NativeExecutionStatus.RUNNING) return false
        return inToolTurn(row.generationId) {
            activeGenerationId == null || !matchesTurnIdentity(toolGenerationByCallId[step.stepId], activeGenerationId)
        }
    }
    if (row.executionSteps.none(::eligible) &&
        row.timelineSteps.none { it is ExecutionTimelineStep.ToolCallStep && eligible(it.step) }) return null
    val settledTimeline = row.timelineSteps.map { item ->
        if (item is ExecutionTimelineStep.ToolCallStep && eligible(item.step)) {
            val settled = item.step.copy(status = NativeExecutionStatus.UNKNOWN, revision = nextRevision())
            inToolTurn(row.generationId) { knownTools[settled.stepId] = settled }
            item.copy(step = settled)
        } else item
    }
    val settledExec = row.executionSteps.map { step ->
        if (eligible(step)) settleRunningStep(step, row.generationId) else step
    }
    return row.copy(contentRevision = nextRevision(), timelineSteps = settledTimeline, executionSteps = settledExec)
}

private fun RemoteTimelineProjection.settleRunningStep(step: NativeExecutionStep, turn: String?): NativeExecutionStep = inToolTurn(turn) {
    knownTools[step.stepId]?.takeIf { it.status == NativeExecutionStatus.UNKNOWN }
        ?: step.copy(status = NativeExecutionStatus.UNKNOWN, revision = nextRevision()).also { knownTools[it.stepId] = it }
}

private fun RemoteTimelineProjection.applyPairedBareToolResult(
    rawCallId: String,
    toolName: String,
    resultOutput: String?,
    isFailed: Boolean,
    eventId: String,
    source: Source,
    explicitTurn: String?,
): List<VerifiedConversationEvent> {
    val callId = canonicalToolId(rawCallId)
    if (callId in hiddenToolCallIds) return emptyList()
    val previous = knownTools[callId]
    val resultStatus = if (isFailed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
    if (previous == null) {
        // 裸工具结果先于调用到达（或原调用缺失）：按 callId 缓冲等待配对，绝不凭空造孤立卡片。
        bufferPendingToolResult(
            callId = callId,
            output = resultOutput,
            failed = isFailed,
            status = resultStatus,
            occurredAt = source.time,
        )
        return emptyList()
    }
    val merged = mergeExecutionStep(
        previous,
        previous.copy(
            toolName = ToolCallPairing.chooseToolName(previous.toolName, toolName),
            output = resultOutput,
            status = resultStatus,
            revision = nextRevision(),
        ),
    )
    knownTools[callId] = merged
    val ownerUpdate = applyToolUpdateToOwnerRow(merged, source)
    if (ownerUpdate != null) return listOf(ownerUpdate)
    if (source.historical) return emptyList()
    return publishBareToolStep(callId, explicitTurn, eventId, source, merged)
}

private fun RemoteTimelineProjection.publishBareToolStep(
    callId: String, explicitTurn: String?, eventId: String, source: Source, merged: NativeExecutionStep,
): List<VerifiedConversationEvent> {
    val eventGeneration = toolGenerationByCallId[callId]
        ?: canonicalHistoricalTurnId(explicitTurn)
        ?: generationId
        ?: "remote-execution:$sessionId"
    return listOf(
        VerifiedConversationEvent.ExecutionStepsUpdated(
            eventId = source.id(eventId),
            occurredAt = source.time,
            conversationId = ConversationId(sessionId),
            generationId = eventGeneration,
            executionRevision = nextRevision(),
            steps = listOf(merged),
            presentationOrigin = source.presentationOrigin,
        ),
    )
}

internal fun RemoteTimelineProjection.execution(
    value: JsonValue,
    eventId: String,
    source: Source,
    completed: Boolean,
    explicitSeq: Long? = null,
    explicitTurn: String? = null,
    isBareResult: Boolean = false,
): List<VerifiedConversationEvent> {
    if (isHiddenProtocolToolPayload(value)) {
        if (!isBareResult) {
            extractToolCallId(value, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
        }
        return emptyList()
    }
    if (isBareResult) return readBareToolResults(value, eventId).flatMap { result ->
        applyPairedBareToolResult(result.callId, result.toolName, result.output, result.failed, result.eventId, source, explicitTurn)
    }
    val id = extractToolCallId(value, allowRecordIdFallback = true)?.let(::canonicalToolId) ?: return emptyList()
    if (id in hiddenToolCallIds) return emptyList()
    val previous = knownTools[id]
    val order = previous?.orderSequence ?: allocateOrder(explicitSeq, historical = source.historical)
    val parsed = applyBufferedResultToCall(parseToolBlockStep(value, eventId, completed, source, previous?.sourceMessageId, order))
    val merged = previous?.let { mergeExecutionStep(it, parsed) } ?: parsed
    return publishStandaloneTool(merged, eventId, source, explicitTurn)
}

private fun RemoteTimelineProjection.publishStandaloneTool(
    step: NativeExecutionStep, eventId: String, source: Source, explicitTurn: String?,
): List<VerifiedConversationEvent> {
    val id = step.stepId
    knownTools[id] = step
    val existing = toolGenerationByCallId[id]
    val native = existing?.takeIf(::isAuthoritativeStandaloneToolTurn)
    if (native != null) alignHistoricalTurnWithActive(explicitTurn ?: historicalTurnId.takeIf { source.historical }, native)
    val resolved = native ?: canonicalHistoricalTurnId(explicitTurn) ?: existing ?: standaloneToolFallbackTurn(source)
    if (resolved != null) toolGenerationByCallId[id] = resolved
    applyToolUpdateToOwnerRow(step, source)?.let { return listOf(it) }
    if (source.historical) return listOf(publishStandaloneToolRow(step, source, resolved, native))
    return listOf(VerifiedConversationEvent.ExecutionStepsUpdated(
        source.id(eventId), source.time, ConversationId(sessionId),
        resolved ?: "remote-execution:$sessionId", nextRevision(), listOf(step),
        presentationOrigin = source.presentationOrigin,
    ))
}

private fun RemoteTimelineProjection.standaloneToolFallbackTurn(source: Source): String? =
    if (source.historical) canonicalHistoricalTurnId(historicalTurnId) else generationId

internal fun RemoteTimelineProjection.keepDecisionToolOwner(
    step: NativeExecutionStep, source: Source, blocks: List<JsonValue>, extra: List<JsonValue>,
): VerifiedConversationEvent.TimelineUpsert? {
    val owner = toolOwnerMessageId[step.stepId] ?: return null
    if (owner !in decisionToolRows && !hasLaterHarnessTool(owner, source, step.stepId, blocks, extra)) return null
    val kept = step.copy(sourceMessageId = owner)
    knownTools[step.stepId] = kept
    return applyToolUpdateToOwnerRow(kept, source)
}

private fun RemoteTimelineProjection.hasLaterHarnessTool(
    owner: String, source: Source, stepId: String, blocks: List<JsonValue>, extra: List<JsonValue>,
): Boolean {
    val sequence = source.historySequence ?: return false
    if (backend != "harness" || !source.historical) return false
    val first = rows[owner]?.takeIf { owner.startsWith("history-tool:") } ?: return false
    return hasLaterEmbeddedCall(stepId, blocks, extra) ||
        rows.values.hasIndependentToolBetween(first, sequence, ::matchesTurnIdentity)
}

internal fun RemoteTimelineProjection.publishStandaloneToolRow(
    step: NativeExecutionStep, source: Source, resolvedTurn: String?, nativeTurn: String? = null,
): VerifiedConversationEvent.TimelineUpsert {
    val id = standaloneToolRowId(step.stepId, toolTurn, rows, ::matchesTurnIdentity)
    val row = standaloneToolTimelineRow(
        id, step, rows[id], ConversationId(sessionId), source.time, nextRevision(), resolvedTurn, nativeTurn,
    )
    rows[id] = row
    rowHistorical[id] = source.historical
    rowOrderSequences[id] = requireNotNull(row.orderSequence)
    knownTools[step.stepId] = row.executionSteps.single()
    toolOwnerMessageId[step.stepId] = id
    toolGenerationByCallId[step.stepId] = requireNotNull(row.generationId)
    val eventId = if (source.historical) "history-tool:${step.stepId}:$revision" else "$id:$revision"
    return VerifiedConversationEvent.TimelineUpsert(source.id(eventId), source.time, revision, row)
}
