package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal data class ExtractedMessageContent(
    val parts: List<MessagePart>,
    val timelineSteps: List<ExecutionTimelineStep>,
    val updatedOwnerEvents: List<VerifiedConversationEvent>,
)

internal fun RemoteTimelineProjection.extractMessageBlocks(
    blocks: List<JsonValue>,
    extraToolCalls: List<JsonValue>,
    streaming: Boolean,
    mediaRevision: RemoteMediaRevision,
    rowId: String,
    rowOrder: Long,
    rowGeneration: String?,
    source: Source,
): ExtractedMessageContent =
    MessageBlocks(this, blocks, extraToolCalls, streaming, mediaRevision, rowId, rowOrder, rowGeneration, source).read()

/** 同一条消息的正文偏移、调用步骤和归属修正共同累积，按原始块顺序提交。 */
private class MessageBlocks(
    private val projection: RemoteTimelineProjection,
    private val blocks: List<JsonValue>, private val extraToolCalls: List<JsonValue>,
    private val streaming: Boolean, private val mediaRevision: RemoteMediaRevision, private val rowId: String,
    private val rowOrder: Long, private val rowGeneration: String?, private val source: Source,
) {
    private val parts = mutableListOf<MessagePart>()
    private val steps = mutableListOf<ExecutionTimelineStep>()
    private val ownerUpdates = mutableListOf<VerifiedConversationEvent>()
    private var offset = 0

    fun read(): ExtractedMessageContent {
        blocks.forEachIndexed(::readBlock)
        // 兼容 OpenAI / Hermes 风格顶层 `tool_calls` 数组，将其投影为同宿主消息的有序工具调用步骤。
        extraToolCalls.forEachIndexed { tcIndex, tcBlock ->
            recordToolUseStep(
                block = tcBlock,
                fallbackId = "$rowId:tool_call:$tcIndex",
                orderIndex = blocks.size + tcIndex,
            )
        }
        return ExtractedMessageContent(parts, steps, ownerUpdates)
    }

    private fun readBlock(index: Int, block: JsonValue) {
        if (block is JsonValue.JString) return appendText(block.value)
        val type = block.text("type")
        if (RemoteBodyVisibility.isHidden(block, toolResult = type in TOOL_RESULT_BLOCK_TYPES)) return
        when (type) {
            in TEXT_BLOCK_TYPES -> appendText(block.text("text").orEmpty())
            in ATTACHMENT_BLOCK_TYPES -> appendAttachment(block)
            "reasoning", "thinking", "thought" -> appendReasoning(index, block)
            in TOOL_USE_BLOCK_TYPES -> readTool(index, block)
            in TOOL_RESULT_BLOCK_TYPES -> readResult(block)
        }
    }

    private fun appendText(value: String) {
        parts += MessagePart.Text(value)
        offset += value.length
    }

    private fun appendAttachment(block: JsonValue) = with(projection) {
        val attachment = if (mediaReference != null) {
            mediaReference.invoke(sessionId, block, mediaRevision)
        } else {
            val ref = block.text("id") ?: block.text("path") ?: block.text("url") ?: block.at("source")?.text("url")
            ref?.let { MessagePart.Attachment(AttachmentDraftId(RemoteLocalIds.encode(it)), block.text("name").orEmpty(), block.text("mimeType").orEmpty()) }
        }
        if (attachment != null) parts += attachment
    }

    private fun appendReasoning(index: Int, block: JsonValue) {
        val thoughtText = projection.thoughtText(block)
        steps += ExecutionTimelineStep.ThinkingStep(
            stepId = block.text("id") ?: "reasoning:$index",
            text = thoughtText,
            bodyOffset = offset,
            complete = !streaming || block.flag("complete") == true,
            orderIndex = index,
        )
    }

    private fun readTool(index: Int, block: JsonValue) {
        if (projection.rememberHiddenTool(block)) return
        recordToolUseStep(block, fallbackId = "$rowId:tool:$index", orderIndex = index)
    }

    private fun recordToolUseStep(block: JsonValue, fallbackId: String, orderIndex: Int): Unit = with(projection) {
        if (extractToolCallId(block, allowRecordIdFallback = true) == null) return
        val parsed = applyBufferedResultToCall(
            parseToolBlockStep(
                block = block,
                fallbackId = fallbackId,
                completed = isToolBlockCompleted(block),
                source = source,
                sourceMessageId = rowId,
                orderSeq = rowOrder,
            ),
        )
        val merged = knownTools[parsed.stepId]?.let { mergeExecutionStep(it, parsed) } ?: parsed
        val oldOwner = toolOwnerMessageId[merged.stepId]
        if (keepDecisionToolOwner(merged, source, blocks, extraToolCalls)?.let(ownerUpdates::add) == true) return
        knownTools[merged.stepId] = merged
        toolOwnerMessageId[merged.stepId] = rowId
        if (rowGeneration != null) toolGenerationByCallId[merged.stepId] = rowGeneration
        revokeStandalone(oldOwner)
        val existingIdx = steps.indexOfFirst { it is ExecutionTimelineStep.ToolCallStep && it.stepId == merged.stepId }
        if (existingIdx >= 0) {
            val old = steps[existingIdx] as ExecutionTimelineStep.ToolCallStep
            steps[existingIdx] = old.copy(step = merged)
        } else {
            steps += ExecutionTimelineStep.ToolCallStep(
                step = merged,
                bodyOffset = offset,
                orderIndex = orderIndex,
            )
        }
    }

    private fun revokeStandalone(oldOwner: String?) = with(projection) {
        standaloneToolRowToReplace(rowId, oldOwner)?.let { tempToolRowId ->
            if (rows.remove(tempToolRowId) != null) {
                rowHistorical.remove(tempToolRowId)
                rowOrderSequences.remove(tempToolRowId)
                ownerUpdates += VerifiedConversationEvent.TimelineTombstoned(
                    eventId = source.id("claim-tool-tombstone:$tempToolRowId:${nextRevision()}"),
                    occurredAt = source.time,
                    messageId = tempToolRowId,
                    revision = revision,
                    conversationId = ConversationId(sessionId),
                    projectionOnly = true,
                )
            }
        }
    }

    private fun visibleResultId(block: JsonValue): String? = with(projection) {
        if (isHiddenProtocolToolPayload(block)) return@with null
        extractToolCallId(block, allowRecordIdFallback = false)?.takeUnless { it in hiddenToolCallIds }
    }

    private fun readResult(block: JsonValue): Unit = with(projection) {
        val callId = visibleResultId(block) ?: return
        val output = extractToolOutput(block, includeDataField = true)
        val failed = isToolResultFailed(block)
        val status = if (failed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
        val index = steps.indexOfFirst { it is ExecutionTimelineStep.ToolCallStep && it.stepId == callId }
        val local = steps.getOrNull(index) as? ExecutionTimelineStep.ToolCallStep
        val previous = local?.step ?: knownTools[callId]
        if (previous == null) {
            // 先收到结果时等待同轮调用，禁止生成无来源的工具行。
            bufferPendingToolResult(callId, output, failed, status, source.time)
            return
        }
        val merged = mergeExecutionStep(previous, previous.copy(output = output, status = status, revision = nextRevision()))
        knownTools[callId] = merged
        if (local != null) steps[index] = local.copy(step = merged)
        else applyToolUpdateToOwnerRow(merged, source)?.let { ownerUpdates += it }
    }
}
