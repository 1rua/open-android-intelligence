package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.data.remote.RemoteTimelineProjection.PendingToolResult
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.remote.question.withoutSecretQuestionOutput

internal fun RemoteTimelineProjection.bindSubmittedGeneration(localId: String, nativeId: String) {
    val previous = generationAliases[localId]
    check(previous == null || previous == localId || previous == nativeId) { "REMOTE_GENERATION_MISMATCH" }
    generationAliases[localId] = nativeId
    terminals[localId]?.let { receipt -> terminals.putIfAbsent(nativeId, receipt.copy(generationId = nativeId)) }
    failureRowIds[localId]?.let { failureRowIds.putIfAbsent(nativeId, it) }
    moveSubmittedTurnDiff(localId, nativeId)
    if (generationId == localId) confirmGeneration(nativeId)
}

private fun RemoteTimelineProjection.moveSubmittedTurnDiff(localId: String, nativeId: String) {
    if (localId == nativeId) return
    val previousDiff = turnFileChanges.remove(localId)
    val wasLiveDiff = liveTurnDiffs.remove(localId)
    if (previousDiff == null || (nativeId in turnFileChanges && (!wasLiveDiff || nativeId in liveTurnDiffs))) return
    turnFileChanges[nativeId] = previousDiff
    if (wasLiveDiff) liveTurnDiffs += nativeId
}

internal fun RemoteTimelineProjection.canonicalToolId(id: String): String = toolCallAliases[id] ?: id

internal fun RemoteTimelineProjection.bindCodexToolIds(itemId: String, callId: String): Boolean {
    val itemKey = canonicalToolId(itemId)
    val callKey = canonicalToolId(callId)
    if (itemKey == callKey) return true
    if (toolCallAliases[itemId] != null || (itemKey in knownTools && callKey in knownTools)) return false
    // 用最先展示的键继续更新；两个 ID 同帧到达时优先使用协议的 callId。
    val canonical = if (itemKey in knownTools) itemKey else callKey
    val previous = if (canonical == itemKey) callKey else itemKey
    toolCallAliases[itemId] = canonical
    toolCallAliases[callId] = canonical
    mergePendingResult(previous, canonical)
    codexFileChanges.remove(previous)?.let { codexFileChanges.putIfAbsent(canonical, it) }
    return true
}

private fun RemoteTimelineProjection.mergePendingResult(previous: String, canonical: String) {
    pendingResults.remove(previous)?.let { incoming ->
        val current = pendingResults[canonical]
        if (current == null || !ToolCallPairing.isTerminalStatus(current.status) || ToolCallPairing.isTerminalStatus(incoming.status)) {
            bufferPendingToolResult(canonical, incoming.output, incoming.failed, incoming.status, incoming.occurredAt,
                fileChanges = incoming.fileChanges)
        }
    }
}

internal fun RemoteTimelineProjection.canonicalHistoricalTurnId(turnId: String?): String? {
    val trimmed = turnId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return historicalTurnAliases[trimmed] ?: trimmed
}

internal fun RemoteTimelineProjection.alignHistoricalTurnWithActive(openTurn: String?, activeGen: String?) {
    val active = activeGen?.trim()?.takeIf { it.isNotEmpty() } ?: return
    if (isNumericTurnId(openTurn) && !isNumericTurnId(active) && active !in historicalTurnAliases.values) {
        historicalTurnAliases.putIfAbsent(requireNotNull(openTurn), active)
    }
}

internal fun RemoteTimelineProjection.alignTimelineRowIdentities(source: Source): List<VerifiedConversationEvent.TimelineUpsert> {
    // 保留原消息和工具顺序，只把同一轮的历史行迁到原生身份，供实时终答归组。
    toolGenerationByCallId.replaceValues { turn -> canonicalTimelineTurn(turn) ?: turn }
    return rows.entries.mapNotNull { entry ->
        val row = entry.value
        val nativeTurn = canonicalTimelineTurn(row.generationId) ?: return@mapNotNull null
        if (nativeTurn == row.generationId) return@mapNotNull null
        val aligned = row.copy(generationId = nativeTurn, contentRevision = nextRevision())
        entry.setValue(aligned)
        VerifiedConversationEvent.TimelineUpsert(
            source.id("align-codex-turn:${row.id}:$revision"), source.time, revision, aligned,
            presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        )
    }
}

internal fun RemoteTimelineProjection.bufferPendingToolResult(
    callId: String,
    output: String?,
    failed: Boolean,
    status: NativeExecutionStatus,
    occurredAt: Long,
    unclaimedAcp: Boolean = false,
    fileChanges: List<FileChangeEntry> = emptyList(),
) {
    val canonical = ToolCallPairing.normalizeCallId(callId) ?: return
    val existing = if (unclaimedAcp) unclaimedAcpResults[canonical] else pendingResults[canonical]
    val mergedStatus = bufferedToolStatus(existing, status, failed)
    val result = PendingToolResult(
        output = ToolCallPairing.chooseOutput(existing?.output, output),
        failed = failed || existing?.failed == true,
        status = mergedStatus,
        occurredAt = existing?.occurredAt?.takeIf { it > 0L } ?: occurredAt,
        fileChanges = keepConfirmedFileEvidence(existing?.fileChanges.orEmpty(), fileChanges)
            .ifEmpty { existing?.fileChanges.orEmpty() },
    )
    if (unclaimedAcp) unclaimedAcpResults[canonical] = result else pendingResults[canonical] = result
}

private fun RemoteTimelineProjection.bufferedToolStatus(
    existing: PendingToolResult?, status: NativeExecutionStatus, failed: Boolean,
): NativeExecutionStatus = when {
    failed || existing?.failed == true -> NativeExecutionStatus.FAILED
    ToolCallPairing.isTerminalStatus(status) -> status
    existing != null && ToolCallPairing.isTerminalStatus(existing.status) -> existing.status
    else -> status
}

internal fun RemoteTimelineProjection.applyBufferedResultToCall(step: NativeExecutionStep): NativeExecutionStep =
    withBufferedResult(step).withoutSecretQuestionOutput()

private fun RemoteTimelineProjection.withBufferedResult(step: NativeExecutionStep): NativeExecutionStep {
    val canonical = ToolCallPairing.normalizeCallId(step.stepId) ?: return step
    val pending = pendingResults.remove(canonical) ?: return step
    val pendingStatus = if (pending.failed) NativeExecutionStatus.FAILED else pending.status
    val pendingTerminal = ToolCallPairing.isTerminalStatus(pendingStatus)
    val stepTerminal = ToolCallPairing.isTerminalStatus(step.status)
    if (!pendingTerminal) {
        // 缓冲内容来自先到的非终态增量（如 Codex outputDelta）：作为较早基线合并，终态帧带完整输出时优先保留终态输出。
        val deltaBaseline = step.copy(
            output = pending.output,
            status = pendingStatus,
            occurredAt = pending.occurredAt.takeIf { it > 0L } ?: step.occurredAt,
            fileChanges = pending.fileChanges,
        )
        return mergeExecutionStep(deltaBaseline, step)
    }
    if (stepTerminal) {
        val resolvedStatus = if (pending.failed || step.status == NativeExecutionStatus.FAILED) {
            NativeExecutionStatus.FAILED
        } else {
            step.status
        }
        return step.copy(
            output = ToolCallPairing.chooseOutput(pending.output, step.output),
            status = resolvedStatus,
            occurredAt = pending.occurredAt.takeIf { it > 0L } ?: step.occurredAt,
            fileChanges = keepConfirmedFileEvidence(pending.fileChanges, step.fileChanges).ifEmpty { pending.fileChanges },
        )
    }
    return mergeExecutionStep(
        step,
        step.copy(
            output = pending.output,
            status = pendingStatus,
            revision = nextRevision(),
            fileChanges = pending.fileChanges,
        ),
    )
}
