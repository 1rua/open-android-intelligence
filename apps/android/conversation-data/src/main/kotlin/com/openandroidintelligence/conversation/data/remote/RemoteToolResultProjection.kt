package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.projectTopLevelToolResult(
    message: JsonValue, envelope: JsonValue, parts: List<MessagePart>, source: Source,
): List<VerifiedConversationEvent> {
    val callId = extractToolCallId(message, allowRecordIdFallback = false)
        ?: extractToolCallId(envelope, allowRecordIdFallback = false) ?: return emptyList()
    val output = extractToolOutput(message, includeDataField = true)
        ?: extractToolOutput(envelope, includeDataField = false)
        ?: parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }.takeIf(String::isNotEmpty)
    val failed = isToolResultFailed(message) || isToolResultFailed(envelope)
    val status = if (failed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
    val existing = knownTools[callId]
    if (existing == null) {
        bufferPendingToolResult(callId, output, failed, status, source.time)
        return emptyList()
    }
    val updated = mergeExecutionStep(existing, existing.copy(output = output, status = status, revision = nextRevision()))
    knownTools[callId] = updated
    return listOfNotNull(applyToolUpdateToOwnerRow(updated, source))
}

internal fun RemoteTimelineProjection.parseToolBlockStep(
    block: JsonValue,
    fallbackId: String,
    completed: Boolean,
    source: Source,
    sourceMessageId: String?,
    orderSeq: Long,
): NativeExecutionStep {
    val id = canonicalToolId(extractToolCallId(block, allowRecordIdFallback = true)
        ?: ToolCallPairing.normalizeCallId(fallbackId) ?: fallbackId)
    val previous = knownTools[id]
    val extractedName = extractToolName(block, allowGenericFallback = false)
    val toolName = ToolCallPairing.chooseToolName(previous?.toolName, extractedName).asToolDisplayName()
    val arguments = ToolCallPairing.chooseArguments(previous?.arguments.orEmpty(), toolArgumentsText(block).orEmpty())
    val output = ToolCallPairing.chooseOutput(previous?.output, extractToolOutput(block, includeDataField = completed))
    val rawStatus = block.text("status")?.lowercase()
    val status = resolveTimelineToolStatus(block, completed, rawStatus, previous?.status)
    val input = toolArgumentsNode(block)
    val files = toolStepFileChanges(block, id, toolName, input, previous?.fileChanges.orEmpty())
    projectToolQuickControl(toolName, input, status, rawStatus, source)
    val step = NativeExecutionStep(
        stepId = id,
        eventId = fallbackId,
        toolName = toolName,
        arguments = arguments,
        output = output,
        status = status,
        revision = nextRevision(),
        sourceMessageId = NativeExecutionStep.resolveSourceMessageId(previous?.sourceMessageId, sourceMessageId),
        occurredAt = previous?.occurredAt?.takeIf { it > 0L } ?: source.time,
        orderSequence = previous?.orderSequence ?: orderSeq,
        fileChanges = files,
    )
    return if (previous == null) step else mergeExecutionStep(previous, step)
}

private fun RemoteTimelineProjection.projectToolQuickControl(
    toolName: String,
    input: JsonValue?,
    status: NativeExecutionStatus,
    rawStatus: String?,
    source: Source,
) {
    if (!source.projectQuickControl) return
    if (backend == "harness" && toolName.lowercase() in HARNESS_TODO_TOOLS &&
        status != NativeExecutionStatus.FAILED && !TurnFileChangeAggregator.isExcludedStatus(rawStatus)
    ) {
        toolArgumentsObject(input)?.let { quickControl.harnessToolTodos(it, source.quickControlReplay) }
    }
    if (backend == "codex" && toolName == "codex.subagent") {
        toolArgumentsObject(input)?.let { quickControl.codexTeam(it, source.quickControlReplay) }
    }
}

internal fun RemoteTimelineProjection.applyToolResultBlockToContent(
    block: JsonValue,
    content: AssistantContent,
    rowId: String,
    source: Source,
): VerifiedConversationEvent.TimelineUpsert? {
    val callId = extractToolCallId(block, allowRecordIdFallback = false) ?: return null
    val output = extractToolOutput(block, includeDataField = true)
    val isFailed = isToolResultFailed(block)
    val status = if (isFailed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
    val previous = knownTools[callId]
    if (previous == null) {
        bufferPendingToolResult(callId, output, isFailed, status, source.time)
        return null
    }
    val updated = mergeExecutionStep(
        previous,
        previous.copy(
            output = output,
            status = status,
            revision = nextRevision(),
        ),
    )
    knownTools[callId] = updated
    if (content.hasTool(callId) || toolOwnerMessageId[callId] == rowId) {
        val merged = content.upsertTool(updated)
        knownTools[callId] = merged
        return null
    }
    return applyToolUpdateToOwnerRow(updated, source)
}

internal fun RemoteTimelineProjection.applyToolUpdateToOwnerRow(step: NativeExecutionStep, source: Source): VerifiedConversationEvent.TimelineUpsert? {
    val ownerId = toolOwnerMessageId[step.stepId] ?: return null
    // 同步回写活跃流式缓冲，防止后续增量分片覆盖已完成/失败的工具结果。
    liveContent[ownerId]?.upsertTool(step)
    historicalAcpMessage?.takeIf { it.id == ownerId }?.content?.upsertTool(step)
    val ownerRow = rows[ownerId] ?: return null
    var changed = false
    val updatedTimelineSteps = ownerRow.timelineSteps.map { item ->
        if (item is ExecutionTimelineStep.ToolCallStep && item.stepId == step.stepId) {
            changed = true
            item.copy(step = mergeExecutionStep(item.step, step))
        } else item
    }
    val updatedExecSteps = if (ownerRow.executionSteps.any { it.stepId == step.stepId }) {
        changed = true
        ownerRow.executionSteps.map { old -> if (old.stepId == step.stepId) mergeExecutionStep(old, step) else old }
    } else {
        mergeDerivedExecutionSteps(updatedTimelineSteps, ownerRow.executionSteps)
    }
    if (!changed) return null
    val updatedRow = ownerRow.copy(
        contentRevision = nextRevision(),
        timelineSteps = updatedTimelineSteps,
        executionSteps = updatedExecSteps,
    )
    rows[ownerId] = updatedRow
    return VerifiedConversationEvent.TimelineUpsert(
        eventId = source.id("tool-owner-update:$ownerId:${step.stepId}:$revision"),
        occurredAt = source.time,
        revision = revision,
        message = updatedRow,
        presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
    )
}
