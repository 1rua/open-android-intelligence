package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineProjection.PendingToolResult

private fun RemoteTimelineProjection.codexToolEventId(turnId: String?, id: String, phase: String, revision: Long): String =
    "codex-tool:$sessionId:${turnId.orEmpty()}:$phase:$id:$revision"

internal fun RemoteTimelineProjection.codexToolProgress(method: String, params: JsonValue, source: Source): List<VerifiedConversationEvent> {
    if (RemoteBodyVisibility.isHidden(params)) return emptyList()
    val turnId = explicitTurn(params) ?: if (source.historical) historicalTurnId else generationId
    if (!source.historical && turnId?.let(::terminal) != null) return emptyList()
    val callId = codexProgressCall(params) ?: return emptyList()
    val existing = knownTools[callId]
    val pending = pendingResults[callId]
    if (existing?.status?.let(ToolCallPairing::isTerminalStatus) == true ||
        pending?.status?.let(ToolCallPairing::isTerminalStatus) == true
    ) return emptyList()
    val updated = applyProgress(method, params, callId, source, existing, pending) ?: return emptyList()
    return publishToolProgress(updated, callId, turnId, source)
}

private fun RemoteTimelineProjection.publishToolProgress(
    updated: NativeExecutionStep, callId: String, turnId: String?, source: Source,
): List<VerifiedConversationEvent> {
    knownTools[callId] = updated
    applyToolUpdateToOwnerRow(updated, source)?.let { return listOf(it) }
    if (source.historical) return emptyList()
    return listOf(VerifiedConversationEvent.ExecutionStepsUpdated(
        eventId = codexToolEventId(turnId, callId, "progress", revision),
        occurredAt = source.time,
        conversationId = ConversationId(sessionId),
        generationId = toolGenerationByCallId[callId] ?: turnId ?: "remote-execution:$sessionId",
        executionRevision = revision,
        steps = listOf(updated),
        presentationOrigin = source.presentationOrigin,
    ))
}

private fun RemoteTimelineProjection.codexProgressCall(params: JsonValue): String? {
    val itemId = codexFrameItemId(params)
    if (itemId in hiddenCodexItems) return null
    val explicitCallId = extractToolCallId(params, allowRecordIdFallback = false)
    if (itemId != null && explicitCallId != null && !bindCodexToolIds(itemId, explicitCallId)) return null
    val callId = (explicitCallId ?: itemId)?.let(::canonicalToolId) ?: return null
    if (callId in hiddenToolCallIds) return null
    return callId
}

private fun RemoteTimelineProjection.applyProgress(
    method: String, params: JsonValue, callId: String, source: Source,
    existing: NativeExecutionStep?, pending: PendingToolResult?,
): NativeExecutionStep? {
    if (method != "item/fileChange/patchUpdated") return appendProgress(method, params, callId, source, existing, pending)
    val changes = params.at("changes") as? JsonValue.JArray ?: return null
    codexFileChanges[callId] = changes
    return existing?.copy(
        arguments = Json.canonical(changes),
        fileChanges = RemoteFileChangeExtractor.codexChanges(changes.items, existing.stepId),
        revision = nextRevision(),
    )
}

private fun RemoteTimelineProjection.appendProgress(
    method: String, params: JsonValue, callId: String, source: Source,
    existing: NativeExecutionStep?, pending: PendingToolResult?,
): NativeExecutionStep? {
    val delta = params.text("delta") ?: params.text("message") ?: params.text("text") ?: return null
    if (delta.isEmpty()) return null
    val previous = (existing?.output ?: pending?.output).orEmpty()
    val separator = if (method == "item/mcpToolCall/progress" && previous.isNotEmpty()) "\n" else ""
    val output = previous + separator + delta
    if (existing == null) {
        bufferPendingToolResult(callId, output, failed = false, status = NativeExecutionStatus.RUNNING, occurredAt = source.time)
        return null
    }
    return existing.copy(output = output, revision = nextRevision())
}

internal fun RemoteTimelineProjection.codexTurnToolResults(turn: JsonValue, turnId: String, source: Source): List<VerifiedConversationEvent> {
    val items = turn.array("items").orEmpty().filter { item ->
        acceptsCodexTurnToolItem(item, source.historical) && !isHiddenCodexToolItem(item) &&
            explicitTurn(item)?.let { matchesTurnIdentity(it, turnId) } != false
    }
    val resultIds = codexSnapshotResultIds(items)
    return items.flatMap { item -> projectCodexTurnToolItem(item, resultIds, turnId, source) }
}

private fun RemoteTimelineProjection.codexSnapshotResultIds(items: List<JsonValue>): Set<String> = items.asSequence()
    .filter { it.text("type") in CODEX_FUNCTION_RESULT_TYPES }
    .flatMap(::codexSnapshotResultCallIds)
    .map(::canonicalToolId)
    .filterNot { it in hiddenToolCallIds }
    .toSet()

private fun RemoteTimelineProjection.projectCodexTurnToolItem(
    item: JsonValue,
    resultIds: Set<String>,
    turnId: String,
    source: Source,
): List<VerifiedConversationEvent> {
    val type = item.text("type")
    val running = item.text("status")?.lowercase() in NON_TERMINAL_TOOL_STATUSES
    val bareResult = type in CODEX_FUNCTION_RESULT_TYPES
    val completed = !running && isCompletedCodexSnapshotTool(item, type, bareResult)
    val ids = listOfNotNull(extractToolCallId(item, allowRecordIdFallback = false), item.nonBlankText("id"))
        .map(::canonicalToolId)
    // 终帧可补漏收的调用和文件列表，没有完成依据的步骤仍按回合终态收尾。
    val paired = type in CODEX_FUNCTION_CALL_TYPES && hasSettledCodexFunctionResult(ids, resultIds)
    val fileSnapshot = type == "fileChange" && item.array("changes") != null
    val runningSnapshot = running && !bareResult && ids.none { it in knownTools }
    if (completed || paired || runningSnapshot || fileSnapshot) return codexToolItem(item, completed, source, turnId)
    projectCodexTeam(item, source)
    return emptyList()
}

private fun RemoteTimelineProjection.hasSettledCodexFunctionResult(ids: List<String>, resultIds: Set<String>): Boolean = ids.any { id ->
    id in resultIds || pendingResults[id]?.status?.let(ToolCallPairing::isTerminalStatus) == true
}

private fun RemoteTimelineProjection.isHiddenCodexToolItem(item: JsonValue): Boolean =
    item.nonBlankText("id") in hiddenCodexItems || RemoteBodyVisibility.isHidden(item) || isHiddenProtocolToolPayload(item)

internal fun RemoteTimelineProjection.codexToolItem(
    item: JsonValue,
    completed: Boolean,
    source: Source,
    turnId: String?,
    params: JsonValue? = null,
): List<VerifiedConversationEvent> {
    if (item !is JsonValue.JObject || isHiddenCodexToolItem(item)) return emptyList()
    val type = item.text("type")
    val bareResult = type in CODEX_FUNCTION_RESULT_TYPES
    val ids = codexToolIdentity(item, bareResult, params) ?: return emptyList()
    projectCodexTeam(item, source)
    val normalized = normalizeTool(item, ids, completed)
    val identity = ids.itemId ?: ids.pairingId ?: "result"
    // 独立结果可以在内容块里携带配对键，由通用结果解析继续处理。
    val eventId = if (source.historical) identity else
        codexToolEventId(turnId, identity, if (completed) "completed" else "started", nextRevision())
    val settled = codexToolSettled(bareResult, type, normalized, completed)
    return execution(normalized, eventId, source, completed = settled, explicitTurn = turnId, isBareResult = bareResult)
}

private data class ToolIdentity(
    val itemId: String?, val referenceId: String?, val itemCallId: String?, val callId: String?, val bareResult: Boolean,
) {
    val pairingId get() = callId ?: referenceId
fun RemoteTimelineProjection.needsCallId() = itemCallId == null && (bareResult || callId != null)
}

private fun RemoteTimelineProjection.codexToolIdentity(item: JsonValue, bareResult: Boolean, params: JsonValue?): ToolIdentity? {
    val itemId = item.nonBlankText("id")
    val frameItemId = params?.let(::codexFrameItemId)
    val referenceId = if (bareResult) (codexFrameItemId(item) ?: frameItemId)?.takeUnless { it == itemId }
        else itemId ?: frameItemId
    if (itemId in hiddenCodexItems || referenceId in hiddenCodexItems) return null
    return resolveToolCall(item, params, itemId, referenceId, bareResult)
}

private fun RemoteTimelineProjection.resolveToolCall(
    item: JsonValue, params: JsonValue?, itemId: String?, referenceId: String?, bareResult: Boolean,
): ToolIdentity? {
    val itemCallId = extractToolCallId(item, allowRecordIdFallback = false)
    val resultCallId = explicitResultId(item, bareResult)
    val callId = resultCallId ?: itemCallId ?: params?.let { extractToolCallId(it, allowRecordIdFallback = false) }
    if (referenceId != null && callId != null && !bindCodexToolIds(referenceId, callId)) return null
    // 独立结果项的 id 标识结果本身。只用明确的调用或条目引用配对。
    val pairingId = callId ?: referenceId
    if (!bareResult && pairingId == null) return null
    return ToolIdentity(itemId, referenceId, itemCallId, callId, bareResult)
}

private fun RemoteTimelineProjection.normalizeTool(item: JsonValue.JObject, ids: ToolIdentity, completed: Boolean): JsonValue.JObject {
    val type = item.text("type")
    val pairingId = ids.pairingId
    val overrides = mutableMapOf<String, JsonValue>()
    if (pairingId != null && ids.needsCallId()) {
        overrides["callId"] = JsonValue.JString(pairingId)
    }
    if (!ids.bareResult && ids.itemId == null && ids.referenceId != null) overrides["id"] = JsonValue.JString(ids.referenceId)
    if (failedCodexTool(item, type)) overrides["isError"] = JsonValue.JBool(true)
    if (type == "fileChange" && pairingId != null) mergeFileChanges(item, pairingId, completed, overrides)
    return if (overrides.isEmpty()) item else JsonValue.JObject((item.fields.toMap() + overrides).toList())
}

private fun RemoteTimelineProjection.failedCodexTool(item: JsonValue, type: String?) =
    type == "dynamicToolCall" && item.flag("success") == false ||
        type == "mcpToolCall" && item.at("result")?.flag("isError") == true

private fun RemoteTimelineProjection.mergeFileChanges(
    item: JsonValue, pairingId: String, completed: Boolean, overrides: MutableMap<String, JsonValue>,
) {
    val canonical = canonicalToolId(pairingId)
    val itemChanges = item.at("changes") as? JsonValue.JArray
    val changes = itemChanges ?: codexFileChanges[canonical]
    if (itemChanges == null && changes != null) overrides["changes"] = changes
    if (!completed) return
    codexFileChanges.remove(canonical)
    if (changes != null && lacksToolOutput(item, canonical)) {
        codexFileChangeSummary(changes)?.let { overrides["output"] = JsonValue.JString(it) }
    }
}

private fun RemoteTimelineProjection.lacksToolOutput(item: JsonValue, canonical: String) =
    extractToolOutput(item, includeDataField = true) == null &&
        knownTools[canonical]?.output.isNullOrEmpty() && pendingResults[canonical]?.output.isNullOrEmpty()

private fun RemoteTimelineProjection.codexToolSettled(bare: Boolean, type: String?, item: JsonValue, completed: Boolean): Boolean = when {
    bare -> true
    type in CODEX_FUNCTION_CALL_TYPES -> isToolBlockCompleted(item)
    else -> completed
}

private fun RemoteTimelineProjection.explicitResultId(item: JsonValue, bare: Boolean): String? =
    if (bare) extractToolCallIdsForDurableEvent("tool/result", item).singleOrNull() else null

private fun RemoteTimelineProjection.projectCodexTeam(item: JsonValue, source: Source) {
    if (backend == "codex" && source.projectQuickControl && item.text("type") in CODEX_TEAM_ITEM_TYPES) {
        quickControl.codexTeam(item, source.quickControlReplay)
    }
}
