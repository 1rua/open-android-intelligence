package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.applyAssistantSnapshotBlock(
    index: Int,
    block: JsonValue,
    content: AssistantContent,
    rowId: String,
    snapGen: String?,
    source: Source,
    ownerUpdates: MutableList<VerifiedConversationEvent>,
) {
    val kind = visibleSnapshotType(index, block, content) ?: return
    when (kind) {
        "text" -> content.append(index.toString(), "text", block.text("text").orEmpty())
        "reasoning", "thinking", "thought" -> {
            content.append(index.toString(), "reasoning", thoughtText(block))
            if (block.flag("complete") == true) content.finish(index.toString())
        }
        in TOOL_USE_BLOCK_TYPES -> {
            applySnapshotTool(block, index, content, rowId, snapGen, source)
        }
        in TOOL_RESULT_BLOCK_TYPES -> {
            if (isHiddenProtocolToolPayload(block)) return
            applyToolResultBlockToContent(block, content, rowId, source)?.let { ownerUpdates += it }
        }
    }
}

internal fun RemoteTimelineProjection.thoughtText(block: JsonValue): String =
    block.text("text") ?: block.text("thinking") ?: block.text("thought") ?: block.text("reasoning").orEmpty()

internal fun RemoteTimelineProjection.rememberHiddenTool(block: JsonValue): Boolean {
    if (!isHiddenProtocolToolPayload(block)) return false
    extractToolCallId(block, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
    return true
}

private fun RemoteTimelineProjection.applySnapshotTool(
    block: JsonValue, index: Int, content: AssistantContent, rowId: String, snapGen: String?, source: Source,
) {
    if (rememberHiddenTool(block)) return
    val callId = extractToolCallId(block, allowRecordIdFallback = true) ?: return
    val step = applyBufferedResultToCall(
        parseToolBlockStep(
            block = block,
            fallbackId = callId,
            completed = isToolBlockCompleted(block),
            source = source,
            sourceMessageId = rowId,
            orderSeq = allocateOrder(null, historical = source.historical),
        ),
    )
    content.rememberToolIndex(index.toString(), callId)
    val merged = content.upsertTool(step, key = index.toString())
    knownTools[merged.stepId] = merged
    toolOwnerMessageId[merged.stepId] = rowId
    if (snapGen != null) toolGenerationByCallId.putIfAbsent(merged.stepId, snapGen)
}

private fun RemoteTimelineProjection.visibleSnapshotType(index: Int, block: JsonValue, content: AssistantContent): String? {
    if (RemoteBodyVisibility.isHidden(block, toolResult = block.text("type") in TOOL_RESULT_BLOCK_TYPES)) {
        content.hide(index.toString())
        return null
    }
    val kind = block.text("type") ?: return null
    return kind.takeUnless { it in ASSISTANT_BODY_BLOCK_TYPES && !content.acceptsBody(index.toString(), block) }
}

internal fun RemoteTimelineProjection.applyToolCallDeltaToContent(
    content: AssistantContent,
    rowId: String,
    index: String?,
    callId: String?,
    toolName: String?,
    delta: String,
    activeGen: String?,
    source: Source,
): Boolean {
    val id = callId ?: index?.let(content::callIdForIndex)
    val key = index ?: id?.let { "tool:$it" } ?: return false
    if (id == null) {
        content.bufferToolDelta(key, toolName, delta) { allocateOrder(null, historical = source.historical) }
        return false
    }
    content.rememberToolIndex(key, id)
    val updatedRaw = content.appendToolDelta(
        key = key,
        callId = id,
        name = toolName,
        argumentsDelta = delta,
        revision = nextRevision(),
        occurredAt = source.time,
        allocateOrderSeq = {
            knownTools[id]?.orderSequence ?: allocateOrder(null, historical = source.historical)
        },
        sourceMessageId = rowId,
    )
    val withPending = applyBufferedResultToCall(updatedRaw)
    val previous = knownTools[id]
    val canonical = previous?.let { mergeExecutionStep(it, withPending) } ?: withPending
    val updated = content.upsertTool(canonical, key = key)
    knownTools[updated.stepId] = updated
    toolOwnerMessageId[updated.stepId] = rowId
    if (activeGen != null) toolGenerationByCallId.putIfAbsent(updated.stepId, activeGen)
    return true
}

internal fun RemoteTimelineProjection.applyAssistantStreamChunk(
    chunk: JsonValue,
    content: AssistantContent,
    rowId: String,
    activeGen: String?,
    source: Source,
    ownerUpdates: MutableList<VerifiedConversationEvent>,
    vararg envelopes: JsonValue,
): Boolean {
    val explicitIndex = chunk.number("index")?.toString()
    val index = explicitIndex ?: "0"
    if (RemoteBodyVisibility.isHidden(chunk, toolResult = chunk.text("type") in TOOL_RESULT_BLOCK_TYPES)) {
        return explicitIndex?.let(content::hide) == true
    }
    if (explicitIndex != null && content.isHidden(index)) return false
    val type = chunk.text("type")
    if (!acceptsBodyChunk(content, index, type, chunk, envelopes)) return false
    return applyVisibleChunk(type, chunk, explicitIndex, content, rowId, activeGen, source, ownerUpdates)
}

private fun RemoteTimelineProjection.acceptsBodyChunk(
    content: AssistantContent, index: String, type: String?, chunk: JsonValue, envelopes: Array<out JsonValue>,
): Boolean {
    val isBody = type in ASSISTANT_BODY_DELTA_TYPES ||
        (type == "block-start" && (chunk.text("blockType") ?: "text") in ASSISTANT_BODY_BLOCK_TYPES)
    return !isBody || content.acceptsBody(index, chunk, *envelopes)
}

private fun RemoteTimelineProjection.applyVisibleChunk(
    type: String?, chunk: JsonValue, explicitIndex: String?, content: AssistantContent, rowId: String,
    activeGen: String?, source: Source, ownerUpdates: MutableList<VerifiedConversationEvent>,
): Boolean {
    val index = explicitIndex ?: "0"
    when (type) {
        "block-start" -> return startBlock(content, chunk, explicitIndex, rowId, activeGen, source)
        "text-delta" -> content.append(index, "text", chunk.text("text") ?: chunk.text("delta").orEmpty())
        "reasoning-delta", "thinking-delta", "thought-delta" -> appendReasoning(content, index, chunk)
        "tool-call-delta", "tool_call_delta", "tool_delta", "tool-call", "tool_call", "tool_start" ->
            return appendToolDelta(chunk, content, rowId, explicitIndex, activeGen, source)
        "block-end" -> content.finish(index)
        in TOOL_RESULT_BLOCK_TYPES -> return applyToolResult(chunk, content, rowId, source, ownerUpdates)
        else -> return false
    }
    return true
}

internal fun RemoteTimelineProjection.appendReasoning(content: AssistantContent, index: String, chunk: JsonValue) {
    content.append(index, "reasoning", chunk.text("text") ?: chunk.text("thinking") ?: chunk.text("delta").orEmpty())
}

private fun RemoteTimelineProjection.applyToolResult(
    chunk: JsonValue, content: AssistantContent, rowId: String, source: Source,
    ownerUpdates: MutableList<VerifiedConversationEvent>,
): Boolean {
    if (isHiddenProtocolToolPayload(chunk)) return false
    applyToolResultBlockToContent(chunk, content, rowId, source)?.let { ownerUpdates += it }
    return true
}

private fun RemoteTimelineProjection.appendToolDelta(
    chunk: JsonValue, content: AssistantContent, rowId: String, explicitIndex: String?, activeGen: String?, source: Source,
): Boolean {
    if (rememberHiddenTool(chunk)) return false
    val callId = extractToolCallId(chunk, allowRecordIdFallback = true)
    val toolName = extractToolName(chunk, allowGenericFallback = false)
    val delta = chunk.text("argumentsDelta") ?: chunk.text("delta") ?: chunk.text("text") ?: ""
    return applyToolCallDeltaToContent(content, rowId, explicitIndex, callId, toolName, delta, activeGen, source)
}

private fun RemoteTimelineProjection.startBlock(
    content: AssistantContent, chunk: JsonValue, explicitIndex: String?, rowId: String, activeGen: String?, source: Source,
): Boolean {
    val blockType = chunk.text("blockType") ?: "text"
    if (blockType !in TOOL_USE_BLOCK_TYPES) {
        content.start(explicitIndex ?: "0", if (blockType in setOf("thinking", "thought")) "reasoning" else blockType)
        return true
    }
    if (rememberHiddenTool(chunk)) return false
    val callId = extractToolCallId(chunk, allowRecordIdFallback = true)
        ?: explicitIndex?.let(content::callIdForIndex)
    if (callId == null) {
        return applyToolCallDeltaToContent(content, rowId, explicitIndex, null,
            extractToolName(chunk, allowGenericFallback = false), "", activeGen, source)
    }
    startTool(content, chunk, explicitIndex ?: "tool:$callId", callId, rowId, activeGen, source)
    return true
}

private fun RemoteTimelineProjection.startTool(
    content: AssistantContent, chunk: JsonValue, toolKey: String, callId: String,
    rowId: String, activeGen: String?, source: Source,
) {
    content.rememberToolIndex(toolKey, callId)
    val (name, delta) = content.pendingToolPayload(toolKey)
    val step = applyBufferedResultToCall(
        parseToolBlockStep(
            block = chunk,
            fallbackId = callId,
            completed = false,
            source = source,
            sourceMessageId = rowId,
            orderSeq = knownTools[callId]?.orderSequence ?: allocateOrder(null, historical = source.historical),
        ),
    ).let { parsed ->
        parsed.copy(toolName = ToolCallPairing.chooseToolName(name, parsed.toolName).asToolDisplayName(),
            arguments = parsed.arguments.ifEmpty { delta })
    }
    val merged = content.upsertTool(step, key = toolKey)
    knownTools[merged.stepId] = merged
    toolOwnerMessageId[merged.stepId] = rowId
    if (activeGen != null) toolGenerationByCallId.putIfAbsent(merged.stepId, activeGen)
}
