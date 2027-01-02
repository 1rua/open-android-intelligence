package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.data.remote.AssistantContentBlock as ContentBlock
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.gateway.schema.JsonValue

/** 按分片和工具第一次出现的位置维护流式正文。 */
internal class AssistantContent {
    private val blocks = linkedMapOf<String, ContentBlock>()
    private val toolIdsByIndex = mutableMapOf<String, String>()
    private val hiddenBlocks = mutableSetOf<String>()
    private val foreignBodyBlocks = mutableSetOf<String>()
    fun hide(key: String): Boolean {
        hiddenBlocks += key
        val removed = blocks.remove(key)
        val reservedTool = blocks.remove(reservedToolKey(key))
        return removed != null || reservedTool is ContentBlock.Tool
    }
    fun isHidden(key: String): Boolean = key in hiddenBlocks

    fun acceptsBody(key: String, vararg envelopes: JsonValue): Boolean {
        if (key in hiddenBlocks) return false
        if (envelopes.any { !RemoteBodyVisibility.allowsAssistantBody(it) }) {
            foreignBodyBlocks += key
            return false
        }
        if (envelopes.any(RemoteBodyVisibility::declaresBodySource)) foreignBodyBlocks.remove(key)
        return key !in foreignBodyBlocks
    }
    private fun normalizeKind(kind: String): String = when (kind) {
        "thinking", "thought" -> "reasoning"
        else -> kind
    }
    private fun matchesKind(block: ContentBlock, normalizedKind: String): Boolean = when (block) {
        is ContentBlock.Text -> normalizedKind == "text"
        is ContentBlock.Reasoning -> normalizedKind == "reasoning"
        is ContentBlock.Tool -> normalizedKind in TOOL_USE_BLOCK_TYPES
        is ContentBlock.PendingTool -> false
    }
    private fun findToolBlock(key: String, callId: String?): ContentBlock.Tool? {
        val normalizedId = ToolCallPairing.normalizeCallId(callId)
        if (normalizedId != null) {
            (blocks.values.firstOrNull { it is ContentBlock.Tool && it.step.stepId == normalizedId } as? ContentBlock.Tool)
                ?.let { return it }
        }
        val byKey = blocks[key] as? ContentBlock.Tool ?: return null
        if (normalizedId == null ||
            byKey.step.stepId == normalizedId ||
            byKey.step.stepId == key ||
            byKey.step.stepId.endsWith(":tool:$key")
        ) {
            return byKey
        }
        return null
    }
    fun hasTool(callId: String): Boolean {
        val normalizedId = ToolCallPairing.normalizeCallId(callId) ?: return false
        return blocks.values.any { it is ContentBlock.Tool && ToolCallPairing.normalizeCallId(it.step.stepId) == normalizedId }
    }
    private fun allocateInsertKey(preferredKey: String, prefix: String): String {
        if (preferredKey !in blocks) return preferredKey
        val candidate = "$prefix:$preferredKey"
        if (candidate !in blocks) return candidate
        return "$prefix:$preferredKey:${blocks.size}"
    }
    private fun reservedToolKey(key: String): String = "pending-tool:$key"

    private fun pendingTool(key: String): ContentBlock.PendingTool? =
        blocks[reservedToolKey(key)] as? ContentBlock.PendingTool

    fun firstReasoningKey(): String? =
        blocks.entries.firstOrNull { it.value is ContentBlock.Reasoning }?.key
    fun finishTrailingReasoning() {
        val last = blocks.values.lastOrNull()
        if (last is ContentBlock.Reasoning) last.complete = true
    }
    fun start(key: String, kind: String) {
        finishTrailingReasoning()
        val normalized = normalizeKind(kind)
        val existing = blocks[key]
        val targetKey = if (existing == null || matchesKind(existing, normalized)) {
            key
        } else {
            allocateInsertKey(key, normalized)
        }
        blocks.putIfAbsent(targetKey, when {
            normalized == "reasoning" -> ContentBlock.Reasoning()
            else -> ContentBlock.Text()
        })
    }
    fun append(key: String, kind: String, text: String) {
        val normalizedKind = normalizeKind(kind)
        val existing = blocks[key]
        val targetKey = when {
            existing == null -> {
                start(key, normalizedKind)
                key
            }
            matchesKind(existing, normalizedKind) -> key
            else -> {
                val scopedKey = "$normalizedKind:$key"
                val scopedExisting = blocks[scopedKey]
                if (scopedExisting == null) {
                    start(scopedKey, normalizedKind)
                    scopedKey
                } else if (matchesKind(scopedExisting, normalizedKind)) {
                    scopedKey
                } else {
                    val freshKey = allocateInsertKey(key, normalizedKind)
                    start(freshKey, normalizedKind)
                    freshKey
                }
            }
        }
        when (val block = blocks.getValue(targetKey)) {
            is ContentBlock.Text -> block.text.append(text)
            is ContentBlock.Reasoning -> block.text.append(text)
            is ContentBlock.Tool -> block.step = block.step.copy(arguments = block.step.arguments + text)
            is ContentBlock.PendingTool -> Unit
        }
    }
    fun append(kind: String, text: String) {
        val normalizedKind = normalizeKind(kind)
        val previous = blocks.entries.lastOrNull()
        val reusePrevious = when (val prev = previous?.value) {
            is ContentBlock.Text -> normalizedKind == "text" && !prev.complete
            is ContentBlock.Reasoning -> normalizedKind == "reasoning" && !prev.complete
            else -> false
        }
        val key = if (reusePrevious) requireNotNull(previous).key else "block:${blocks.size}"
        append(key, normalizedKind, text)
    }
    fun upsertTool(step: NativeExecutionStep, key: String = "tool:${step.stepId}"): NativeExecutionStep {
        val existing = findToolBlock(key, step.stepId)
        if (existing != null) {
            claimEarlierToolSlot(key, existing)
            val merged = mergeExecutionStep(existing.step, step)
            existing.step = merged
            if (merged.status == NativeExecutionStatus.COMPLETED || merged.status == NativeExecutionStatus.FAILED) {
                existing.complete = true
            }
            return merged
        }
        val pending = pendingTool(key)
        val insertKey = if (pending != null) {
            reservedToolKey(key)
        } else {
            finishTrailingReasoning()
            allocateInsertKey(key, "tool:${step.stepId}")
        }
        val positioned = if (pending != null) step.copy(orderSequence = pending.orderSequence) else step
        blocks[insertKey] = ContentBlock.Tool(
            step = positioned,
            complete = positioned.status == NativeExecutionStatus.COMPLETED || positioned.status == NativeExecutionStatus.FAILED,
        )
        return positioned
    }

    fun rememberToolIndex(key: String, callId: String) {
        toolIdsByIndex[key] = callId
    }

    fun callIdForIndex(key: String): String? = toolIdsByIndex[key]

    fun bufferToolDelta(key: String, name: String?, delta: String, allocateOrderSeq: () -> Long) {
        // 先记录到达位置。确认调用 ID 后原地补齐，此前不生成任何执行步骤。
        val pending = pendingTool(key) ?: ContentBlock.PendingTool(allocateOrderSeq()).also {
            finishTrailingReasoning()
            blocks[reservedToolKey(key)] = it
        }
        pending.arguments.append(delta)
        name?.takeIf(String::isNotBlank)?.let { pending.name = it }
    }

    fun pendingToolPayload(key: String): Pair<String?, String> =
        pendingTool(key)?.let { it.name to it.arguments.toString() } ?: (null to "")

    private fun claimEarlierToolSlot(key: String, existing: ContentBlock.Tool): Boolean {
        val pending = pendingTool(key) ?: return false
        val reservedKey = reservedToolKey(key)
        val currentOrder = existing.step.orderSequence
        if (currentOrder != null && currentOrder <= pending.orderSequence) {
            blocks.remove(reservedKey)
            return false
        }
        val currentKey = blocks.entries.first { it.value === existing }.key
        blocks.remove(currentKey)
        existing.step = existing.step.copy(orderSequence = pending.orderSequence)
        blocks[reservedKey] = existing
        return true
    }

    fun appendToolDelta(
        key: String,
        callId: String,
        name: String?,
        argumentsDelta: String,
        revision: Long,
        occurredAt: Long,
        allocateOrderSeq: () -> Long,
        sourceMessageId: String?,
    ): NativeExecutionStep {
        val pending = pendingTool(key)
        val resolvedName = name?.takeIf(String::isNotBlank) ?: pending?.name
        val bufferedArguments = pending?.arguments?.toString().orEmpty()
        val existing = blocks.values.filterIsInstance<ContentBlock.Tool>().firstOrNull { it.step.stepId == callId }
        if (existing != null) {
            val bufferArrivedFirst = claimEarlierToolSlot(key, existing)
            if (ToolCallPairing.isTerminalStatus(existing.step.status) && existing.step.toolName.isNotBlank()) return existing.step
            val existingArguments = existing.step.arguments.takeUnless {
                it == "{}" && (bufferedArguments.isNotEmpty() || argumentsDelta.isNotEmpty())
            }.orEmpty()
            val mergedArguments = if (bufferArrivedFirst) bufferedArguments + existingArguments else existingArguments + bufferedArguments
            val updated = existing.step.copy(
                toolName = ToolCallPairing.chooseToolName(existing.step.toolName, resolvedName).asToolDisplayName(),
                arguments = mergedArguments + argumentsDelta,
                revision = maxOf(existing.step.revision, revision),
            )
            existing.step = updated
            return updated
        }
        val created = NativeExecutionStep(
            stepId = callId,
            eventId = callId,
            toolName = resolvedName.orEmpty().asToolDisplayName(),
            arguments = bufferedArguments + argumentsDelta,
            status = NativeExecutionStatus.RUNNING,
            revision = revision,
            sourceMessageId = sourceMessageId,
            occurredAt = occurredAt,
            orderSequence = pending?.orderSequence ?: allocateOrderSeq(),
        )
        return upsertTool(created, key)
    }
    fun finish(key: String) {
        val target = blocks[reservedToolKey(key)]
            ?: blocks[key]
            ?: blocks["tool:$key"]
            ?: key.toIntOrNull()?.let { idx -> blocks.values.elementAtOrNull(idx) }
        when (target) {
            is ContentBlock.Text -> target.complete = true
            is ContentBlock.Reasoning -> target.complete = true
            is ContentBlock.Tool -> target.complete = true
            is ContentBlock.PendingTool, null -> Unit
        }
    }
    fun finish(completeReasoningAndText: Boolean = true, terminalToolsAsUnknown: Boolean = false) {
        blocks.values.forEach { block ->
            when (block) {
                is ContentBlock.Text -> if (completeReasoningAndText) block.complete = true
                is ContentBlock.Reasoning -> if (completeReasoningAndText) block.complete = true
                is ContentBlock.Tool -> {
                    block.complete = true
                    if (terminalToolsAsUnknown && block.step.status == NativeExecutionStatus.RUNNING) {
                        block.step = block.step.copy(status = NativeExecutionStatus.UNKNOWN)
                    }
                }
                is ContentBlock.PendingTool -> Unit
            }
        }
    }
    /** 用块身份切分同一次尝试。各段仍共享原分片与工具快照。 */
    fun bySection(sectionFor: (String) -> String): Map<String, AssistantContent> {
        val result = linkedMapOf<String, AssistantContent>()
        blocks.forEach { (key, block) ->
            result.getOrPut(sectionFor(key), ::AssistantContent).blocks[key] = block
        }
        return result
    }

    fun blockKeys(): Set<String> = blocks.keys

    fun hasBlocks(): Boolean = blocks.isNotEmpty()

    fun bindToolSource(rowId: String): List<NativeExecutionStep> =
        blocks.values.filterIsInstance<ContentBlock.Tool>().map { block ->
            block.step.copy(sourceMessageId = rowId).also { block.step = it }
        }

    fun toRawParts(): List<MessagePart> = blocks.values.mapNotNull { block ->
        if (block is ContentBlock.Text) MessagePart.Text(block.text.toString()) else null
    }
    fun toTimelineSteps(streaming: Boolean): List<ExecutionTimelineStep> {
        var offset = 0
        val result = mutableListOf<ExecutionTimelineStep>()
        blocks.entries.forEachIndexed { index, (id, block) ->
            when (block) {
                is ContentBlock.Text -> offset += block.text.length
                is ContentBlock.Reasoning -> result += ExecutionTimelineStep.ThinkingStep(
                    stepId = id,
                    text = block.text.toString(),
                    bodyOffset = offset,
                    complete = !streaming || block.complete,
                    orderIndex = index,
                )
                is ContentBlock.Tool -> result += ExecutionTimelineStep.ToolCallStep(
                    step = block.step,
                    bodyOffset = offset,
                    orderIndex = index,
                )
                is ContentBlock.PendingTool -> Unit
            }
        }
        return result
    }
}

internal fun assistantContentIsEmpty(
    parts: List<MessagePart>,
    steps: List<ExecutionTimelineStep>,
    executionSteps: List<NativeExecutionStep>,
    reasoning: List<MessageReasoning>,
): Boolean = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }.isBlank() &&
    parts.none { it is MessagePart.Attachment } && executionSteps.isEmpty() && steps.isEmpty() && reasoning.isEmpty()

/** 单条 ACP 聚合消息的位置与正文一起保存，实时流和历史各自维护当前段。 */
internal class AcpAssistantMessage(val id: String, val timestamp: Long, val order: Long) {
    // 补帧只可延续同一原生消息，不得把另一条正文拼到已有回答后面。
    val textMessageIds = mutableSetOf<String?>()
    // 只对当前助手段延后判定，决策或换轮结束该段时自动失效。
    var pendingEchoId: String? = null
    val content = AssistantContent()
}
