package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.remote.question.withoutSecretQuestionOutput
import com.openandroidintelligence.gateway.schema.JsonValue

internal fun mergeExecutionStep(existing: NativeExecutionStep, incoming: NativeExecutionStep): NativeExecutionStep {
    val merged = existing.mergeWith(incoming).withoutSecretQuestionOutput()
    // Codex 的空 changes 数组是明确的预览撤回；其他工具的缺省列表仍沿用通用合并规则。
    return if (incoming.toolName == "fileChange" && incoming.arguments == "[]" &&
        (!ToolCallPairing.isTerminalStatus(existing.status) || ToolCallPairing.isTerminalStatus(incoming.status))
    ) merged.copy(fileChanges = emptyList()) else merged
}

internal fun mergeDerivedExecutionSteps(
    timelineSteps: List<ExecutionTimelineStep>,
    existingSteps: List<NativeExecutionStep>,
): List<NativeExecutionStep> {
    val merged = linkedMapOf<String, NativeExecutionStep>()
    timelineSteps.forEach { item ->
        if (item is ExecutionTimelineStep.ToolCallStep) {
            merged[item.step.stepId] = merged[item.step.stepId]?.let { mergeExecutionStep(it, item.step) } ?: item.step
        }
    }
    existingSteps.forEach { old ->
        if (old.stepId !in merged) {
            merged[old.stepId] = old
        }
    }
    return merged.values.toList()
}

internal data class RemoteDecisionBoundary(val anchorId: String?, val events: List<VerifiedConversationEvent>)

internal fun Collection<TimelineMessage>.latestVisibleDecisionRow(
    isInScope: (TimelineMessage) -> Boolean,
): TimelineMessage? = asSequence().filter(isInScope).maxByOrNull { it.orderSequence ?: Long.MIN_VALUE }

internal fun TimelineMessage.atDecisionBoundary(revision: Long? = contentRevision): TimelineMessage = copy(
    contentRevision = revision,
    endsExecutionSegment = true,
    replyPhase = if (sender == "assistant") replyPhase.mergeEvidence(ReplyPhase.PROGRESS) else replyPhase,
)

internal fun standaloneToolRowId(
    stepId: String, turn: String?, rows: Map<String, TimelineMessage>, matchesTurn: (String?, String?) -> Boolean,
): String {
    val baseId = "history-tool:$stepId"
    val previousTurn = rows[baseId]?.generationId ?: return baseId
    if (turn == null || matchesTurn(previousTurn, turn)) return baseId
    return "history-tool:${turn.length}:$turn:$stepId"
}

internal fun standaloneToolTimelineRow(
    id: String, step: NativeExecutionStep, previous: TimelineMessage?, conversationId: ConversationId,
    occurredAt: Long, revision: Long, resolvedTurn: String?, nativeTurn: String?,
): TimelineMessage {
    val order = previous?.orderSequence ?: requireNotNull(step.orderSequence)
    val time = previous?.timestamp?.takeIf { it > 0L } ?: step.occurredAt ?: occurredAt
    val rowStep = step.copy(sourceMessageId = id, orderSequence = order, occurredAt = time)
    return TimelineMessage(
        id = id,
        sender = "assistant",
        parts = emptyList(),
        timestamp = time,
        state = "CONFIRMED",
        conversationId = conversationId,
        contentRevision = revision,
        generationId = nativeTurn ?: previous?.generationId?.takeUnless(::isNumericTurnId) ?: resolvedTurn
            ?: previous?.generationId ?: "history-turn:${conversationId.value}",
        executionSteps = listOf(rowStep),
        timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(rowStep, bodyOffset = 0, orderIndex = 0)),
        orderSequence = order,
    ).retainingExecutionBoundary(previous)
}

internal fun TimelineMessage.inheritDecisionBoundary(previous: TimelineMessage): TimelineMessage =
    if (previous.endsExecutionSegment) atDecisionBoundary() else this

internal data class BareToolResult(
    val callId: String,
    val toolName: String,
    val output: String?,
    val failed: Boolean,
    val eventId: String,
)

internal fun readBareToolResults(value: JsonValue, eventId: String): List<BareToolResult> {
    val message = value.at("message")
    val content = (message?.array("content") ?: value.array("content")).orEmpty()
    val blocks = content.filter { it.text("type") in TOOL_RESULT_BLOCK_TYPES }
    val outer = readOuterBareToolResult(value, message, eventId)
    if (blocks.isEmpty()) {
        // 裸结果必须携带明确的配对 ID，事件本身的 ID 不能新建调用。
        if (outer.callId.isEmpty()) return emptyList()
        val name = outer.toolName.ifBlank { message?.let { extractToolName(it, allowGenericFallback = false) }.orEmpty() }
        return listOf(outer.copy(toolName = name))
    }
    return blocks.mapIndexedNotNull { index, block ->
        val single = blocks.size == 1
        readBareToolResultBlock(block, outer.takeIf { single }, if (single) eventId else "$eventId:$index")
    }
}

private fun readOuterBareToolResult(value: JsonValue, message: JsonValue?, eventId: String): BareToolResult {
    val callId = extractToolCallId(value, allowRecordIdFallback = false)
        ?: message?.let { extractToolCallId(it, allowRecordIdFallback = false) }
    val output = extractToolOutput(value, includeDataField = true)
        ?: message?.let { extractToolOutput(it, includeDataField = true) }
    val failed = isToolResultFailed(value) || message?.let(::isToolResultFailed) == true
    return BareToolResult(callId.orEmpty(), extractToolName(value, allowGenericFallback = false), output, failed, eventId)
}

private fun readBareToolResultBlock(block: JsonValue, fallback: BareToolResult?, eventId: String): BareToolResult? {
    if (isHiddenProtocolToolPayload(block)) return null
    val callId = extractToolCallId(block, allowRecordIdFallback = false)
        ?: fallback?.callId?.takeIf(String::isNotEmpty) ?: return null
    val output = extractToolOutput(block, includeDataField = true) ?: fallback?.output
    val failed = isToolResultFailed(block) || fallback?.failed == true
    val name = extractToolName(block, allowGenericFallback = false).ifBlank { fallback?.toolName.orEmpty() }
    return BareToolResult(callId, name, output, failed, eventId)
}

internal fun isAuthoritativeStandaloneToolTurn(turn: String): Boolean =
    !ToolCallPairing.isProvisionalGenerationId(turn) && !isNumericTurnId(turn)

internal fun standaloneToolRowToReplace(newOwner: String, oldOwner: String?): String? =
    oldOwner?.takeIf { !newOwner.startsWith("history-tool:") && it.startsWith("history-tool:") }

internal fun Collection<TimelineMessage>.hasIndependentToolBetween(
    first: TimelineMessage, archiveSequence: Long, sameTurn: (String?, String?) -> Boolean,
): Boolean {
    val firstSequence = first.historySequence ?: return false
    // 汇总消息晚于多个独立调用时，首个调用仍属于它原来的归档位置。
    return any { candidate ->
        val sequence = candidate.historySequence ?: return@any false
        sequence > firstSequence && sequence < archiveSequence && candidate.id.startsWith("history-tool:") &&
            sameTurn(candidate.generationId, first.generationId)
    }
}

/** 归档可能只为首个调用发布独立行，后续调用全部内嵌在同一条消息。 */
internal fun hasLaterEmbeddedCall(stepId: String, blocks: List<JsonValue>, extra: List<JsonValue>): Boolean {
    val calls = blocks.asSequence().filter { it.text("type") in TOOL_USE_BLOCK_TYPES } + extra.asSequence()
    val visible = calls.filterNot(::isHiddenProtocolToolPayload)
        .mapNotNull { extractToolCallId(it, allowRecordIdFallback = true) }
    return visible.dropWhile { it != stepId }.any { it != stepId }
}
