package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID

/** 每个仓储实例只持有一个 Endpoint，原生消息 ID 无需通过字符串猜测后端。 */
internal class RemoteTimelineProjection(private val sessionId: String, private val nativeSessionId: String = RemoteLocalIds.decode(sessionId),
    private val clock: () -> Long = System::currentTimeMillis,
    private val mediaReference: ((String, JsonValue, RemoteMediaRevision) -> MessagePart.Attachment?)? = null,
    private val persistentMessageSequence: Boolean = true,
    private val matchStartedGenerationToSubmission: Boolean = true,
    private val backend: String = "harness",
    private val allocateRevision: (() -> Long)? = null,
) {
    val rows = linkedMapOf<String, TimelineMessage>()
    var generationId: String? = null
        private set
    var generationState = GenerationState.IDLE
        private set
    var clientRequestId: String? = null
        private set
    var terminalGeneration: Pair<String, GenerationState>? = null
        private set
    private var revision = 0L
    private fun nextRevision(): Long = (allocateRevision?.invoke() ?: (revision + 1L)).also { revision = it }
    private var lastSeq: Long? = null
    private val quickControl = RemoteQuickControlProjection(nativeSessionId)
    val projectedQuickControl = quickControl.snapshot
    private val turnFileChanges = mutableMapOf<String, TurnFileChangeSummary>()
    private val liveTurnDiffs = mutableSetOf<String>()

    fun authoritativeTurnFileChanges(): Map<String, TurnFileChangeSummary> = turnFileChanges.toMap()

    data class TerminalReceipt(
        val generationId: String,
        val state: GenerationState,
        val occurredAt: Long,
        val failure: ConversationFailure? = null,
    )
    private val terminals = mutableMapOf<String, TerminalReceipt>()
    private val failureRowIds = mutableMapOf<String, String>()
    // 临时提交身份只能升级为本轮真实身份，不能在下一轮重新指向当前任务。
    private val generationAliases = mutableMapOf<String, String>()
    // 仅标识 beginTurn 建立的本地等待窗口，不授权使用通知中的原生身份。
    var submittedGenerationId: String? = null
        private set
    fun resolveGeneration(id: String): String = generationAliases[id] ?: id
    fun isUnconfirmedGeneration(id: String): Boolean = generationAliases[id] == id
    fun bindSubmittedGeneration(localId: String, nativeId: String) {
        val previous = generationAliases[localId]
        check(previous == null || previous == localId || previous == nativeId) { "REMOTE_GENERATION_MISMATCH" }
        generationAliases[localId] = nativeId
        terminals[localId]?.let { receipt -> terminals.putIfAbsent(nativeId, receipt.copy(generationId = nativeId)) }
        failureRowIds[localId]?.let { failureRowIds.putIfAbsent(nativeId, it) }
        if (localId != nativeId) {
            val previousDiff = turnFileChanges.remove(localId)
            val wasLiveDiff = liveTurnDiffs.remove(localId)
            if (previousDiff != null && (nativeId !in turnFileChanges || wasLiveDiff && nativeId !in liveTurnDiffs)) {
                turnFileChanges[nativeId] = previousDiff
                if (wasLiveDiff) liveTurnDiffs += nativeId
            }
        }
        if (generationId == localId) confirmGeneration(nativeId)
    }
    fun cancellationGeneration(expectedId: String): String? {
        val resolved = resolveGeneration(expectedId)
        return resolved.takeIf {
            it == generationId && terminals[it] == null && generationState in setOf(
                GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.OUTCOME_UNKNOWN)
        }
    }
    fun terminal(id: String): TerminalReceipt? = terminals[id] ?: terminals[resolveGeneration(id)]
    private data class Source(
        val historical: Boolean,
        val time: Long,
        val historyRead: Long? = null,
        val catchUpReplay: Boolean = false,
        val projectQuickControl: Boolean = true,
    ) {
        val quickControlReplay: Boolean get() = historical || catchUpReplay
        val presentationOrigin: StreamPresentationOrigin =
            if (historical || catchUpReplay) StreamPresentationOrigin.SNAPSHOT else StreamPresentationOrigin.LIVE

        fun id(value: String) = if (historical) "history:$value" else value
    }
    private sealed class ContentBlock {
        abstract val kind: String
        class Text(val text: StringBuilder = StringBuilder(), var complete: Boolean = false) : ContentBlock() {
            override val kind: String = "text"
        }
        class Reasoning(val text: StringBuilder = StringBuilder(), var complete: Boolean = false) : ContentBlock() {
            override val kind: String = "reasoning"
        }
        class Tool(var step: NativeExecutionStep, var complete: Boolean = false) : ContentBlock() {
            override val kind: String = "tool_call"
        }
        class PendingTool(val orderSequence: Long) : ContentBlock() {
            override val kind: String = "tool_call"
            var name: String? = null
            val arguments = StringBuilder()
        }
    }
    private class AssistantContent {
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
    private val attempts = mutableMapOf<String, AssistantContent>()
    private val attemptNextIndices = mutableMapOf<String, Long>()
    private val attemptTurns = mutableMapOf<String, String>()
    private val hiddenAttempts = mutableSetOf<String>()
    private val liveContent = mutableMapOf<String, AssistantContent>()
    private val codexContent = mutableMapOf<String, AssistantContent>()
    private val codexAgentMessages = mutableMapOf<String, StringBuilder>()
    private val hiddenCodexItems = mutableSetOf<String>()
    /** 记录行首先来自历史还是实时；无 seq 的实时流也不能被迟到历史回写。 */
    private val rowHistorical = mutableMapOf<String, Boolean>()
    private val rowSequences = mutableMapOf<String, Long>()
    private val rowOrderSequences = mutableMapOf<String, Long>()
    private data class PendingToolResult(
        val output: String?,
        val failed: Boolean,
        val status: NativeExecutionStatus,
        val occurredAt: Long,
        val fileChanges: List<FileChangeEntry>,
    )
    private var toolTurn: String? = null
    private val knownTools = TurnToolRecords<NativeExecutionStep>()
    private val toolOwnerMessageId = TurnToolRecords<String>()
    private val toolGenerationByCallId = TurnToolRecords<String>()
    /** 记录 Codex 等后端历史数字 turn 序号与原生 turnId 的等价关系，避免活跃回合收尾失配。 */
    private val historicalTurnAliases = mutableMapOf<String, String>()
    /** 记录已过滤的内部协议工具调用 ID，防止其后续结果或增量残留在缓冲或时间线中。 */
    private val hiddenToolCallIds = TurnToolRecords<Unit>()
    private val toolCallAliases = TurnToolRecords<String>()
    private val codexFileChanges = TurnToolRecords<JsonValue.JArray>()
    /** 乱序结果等到同轮同调用的开始事件后才进入时间线。 */
    private val pendingResults = TurnToolRecords<PendingToolResult>()
    private val unclaimedAcpResults = mutableMapOf<String, PendingToolResult>()
    private var nextOrderSequence = 0L

    private inline fun <T> inToolTurn(turn: String?, action: () -> T): T {
        val previous = toolTurn
        toolTurn = turn
        return try { action() } finally { toolTurn = previous }
    }

    /** 保留原生 callId，并在存取时核对轮次。历史别名确立后，访问同轮的唯一记录。 */
    private inner class TurnToolRecords<T> {
        private val byCall = mutableMapOf<String, MutableMap<String?, T>>()

        private fun key(records: Map<String?, T>): String? {
            val turn = toolTurn
            if (turn in records) return turn
            if (turn == null) return records.keys.singleOrNull()
            return records.keys.firstOrNull { it != null && matchesTurnIdentity(it, turn) } ?: turn
        }

        operator fun get(id: String): T? = byCall[id]?.let { it[key(it)] }
        operator fun set(id: String, value: T) {
            val records = byCall.getOrPut(id, ::linkedMapOf)
            records[key(records)] = value
        }
        operator fun contains(id: String): Boolean = get(id) != null
        fun putIfAbsent(id: String, value: T) { if (get(id) == null) set(id, value) }
        fun getValue(id: String): T = requireNotNull(get(id))
        fun remove(id: String): T? = byCall[id]?.let { it.remove(key(it)) }
        fun removeValues(value: T) { byCall.values.forEach { it.values.removeAll { stored -> stored == value } } }
        fun replaceValues(transform: (T) -> T) { byCall.values.forEach { it.replaceAll { _, value -> transform(value) } } }
    }

    /** 查询工具调用当前绑定的宿主消息行 ID，供历史分页收集归属行。 */
    fun ownerMessageIdForTool(callId: String, turn: String? = null): String? = inToolTurn(turn) {
        ToolCallPairing.normalizeCallId(callId)?.let { toolOwnerMessageId[canonicalToolId(it)] }
    }

    private fun canonicalToolId(id: String): String = toolCallAliases[id] ?: id

    private fun bindCodexToolIds(itemId: String, callId: String): Boolean {
        val itemKey = canonicalToolId(itemId)
        val callKey = canonicalToolId(callId)
        if (itemKey == callKey) return true
        if (toolCallAliases[itemId] != null || (itemKey in knownTools && callKey in knownTools)) return false
        // 用最先展示的键继续更新；两个 ID 同帧到达时优先使用协议的 callId。
        val canonical = if (itemKey in knownTools) itemKey else callKey
        val previous = if (canonical == itemKey) callKey else itemKey
        toolCallAliases[itemId] = canonical
        toolCallAliases[callId] = canonical
        pendingResults.remove(previous)?.let { incoming ->
            val current = pendingResults[canonical]
            if (current == null || !ToolCallPairing.isTerminalStatus(current.status) || ToolCallPairing.isTerminalStatus(incoming.status)) {
                bufferPendingToolResult(canonical, incoming.output, incoming.failed, incoming.status, incoming.occurredAt,
                    fileChanges = incoming.fileChanges)
            }
        }
        codexFileChanges.remove(previous)?.let { codexFileChanges.putIfAbsent(canonical, it) }
        return true
    }

    private fun isNumericTurnId(turnId: String?): Boolean =
        !turnId.isNullOrEmpty() && turnId.all(Char::isDigit)

    private fun canonicalHistoricalTurnId(turnId: String?): String? {
        val trimmed = turnId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return historicalTurnAliases[trimmed] ?: trimmed
    }

    private fun matchesTurnIdentity(candidate: String?, target: String?): Boolean {
        val c = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val t = target?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (c == t) return true
        val rc = resolveGeneration(canonicalHistoricalTurnId(c) ?: c)
        val rt = resolveGeneration(canonicalHistoricalTurnId(t) ?: t)
        return rc == rt
    }

    private fun alignHistoricalTurnWithActive(openTurn: String?, activeGen: String?) {
        val active = activeGen?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (isNumericTurnId(openTurn) && !isNumericTurnId(active)) {
            historicalTurnAliases.putIfAbsent(requireNotNull(openTurn), active)
        }
    }

    private fun alignCodexHistoryRows(source: Source): List<VerifiedConversationEvent.TimelineUpsert> {
        if (historicalTurnAliases.isEmpty()) return emptyList()
        // 保留原消息和工具顺序，只把同一轮的历史行迁到原生身份，供实时终答归组。
        toolGenerationByCallId.replaceValues { turn -> historicalTurnAliases[turn] ?: turn }
        return rows.entries.mapNotNull { entry ->
            if (rowHistorical[entry.key] != true) return@mapNotNull null
            val row = entry.value
            val nativeTurn = historicalTurnAliases[row.generationId] ?: return@mapNotNull null
            val aligned = row.copy(generationId = nativeTurn, contentRevision = nextRevision())
            entry.setValue(aligned)
            VerifiedConversationEvent.TimelineUpsert(
                source.id("align-codex-turn:${row.id}:$revision"), source.time, revision, aligned,
                presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
            )
        }
    }

    private fun bufferPendingToolResult(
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
        val mergedStatus = when {
            failed || existing?.failed == true -> NativeExecutionStatus.FAILED
            ToolCallPairing.isTerminalStatus(status) -> status
            existing != null && ToolCallPairing.isTerminalStatus(existing.status) -> existing.status
            else -> status
        }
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

    private fun applyBufferedResultToCall(step: NativeExecutionStep): NativeExecutionStep {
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
    private var historicalTurnId: String? = null
    private var lastHistoricalNumberedTurn: Long? = null
    private data class NumberedTurnEnd(
        val number: Long, val state: GenerationState, val occurredAt: Long, val failure: ConversationFailure? = null,
    )
    private var historicalNumberedTurnEnd: NumberedTurnEnd? = null
    private var lastHistoricalTimestamp = 0L
    private val userRequestsByItem = mutableMapOf<String, ClientMessageId>()

    private fun allocateOrder(explicitSeq: Long? = null, historical: Boolean = false): Long {
        if (explicitSeq != null && historical) {
            if (explicitSeq > nextOrderSequence) nextOrderSequence = explicitSeq
            return explicitSeq
        }
        val allocated = if (explicitSeq != null && explicitSeq > nextOrderSequence) {
            explicitSeq
        } else {
            nextOrderSequence + 1L
        }
        nextOrderSequence = allocated
        return allocated
    }

    /** 只有提交回执指向具体用户条目时才认领回声。同轮还可能包含来自其他客户端的插话。 */
    fun bindUserRequest(itemId: String, clientId: ClientMessageId): List<VerifiedConversationEvent> {
        if (itemId in hiddenCodexItems) return emptyList()
        val existing = rows[itemId]
        if (existing != null && (existing.sender != "user" ||
                (existing.clientMessageId != null && existing.clientMessageId != clientId))) return emptyList()
        if (userRequestsByItem.putIfAbsent(itemId, clientId) != null) return emptyList()
        return listOfNotNull(
            userEchoAccepted(itemId, clientId, clock()),
            existing?.copy(clientMessageId = clientId, contentRevision = nextRevision())?.let {
                rows[itemId] = it
                VerifiedConversationEvent.TimelineUpsert("request-identity:$itemId:$revision", clock(), revision, it)
            },
        )
    }

    private fun userEchoAccepted(id: String, clientId: ClientMessageId, time: Long) =
        VerifiedConversationEvent.MessageAccepted("user-accepted:${clientId.value}", time, id, clientId.value, ConversationId(sessionId))

    private var acpContent = AssistantContent()
    private var acpTurnHadContent = false
    private var acpMessageId: String? = null
    private var acpMessageTimestamp: Long = 0L
    private var acpMessageOrder: Long? = null
    private var lastAcpHistoricalUserId: String? = null
    private val acpUserContent = mutableMapOf<String, MutableList<JsonValue>>()
    private var liveSequence = 0L
    private val acpProjectionId by lazy { UUID.randomUUID().toString() }

    private fun nextAcpId(prefix: String): String = "$prefix:$acpProjectionId:${++liveSequence}"

    private fun resetAcpTurnContent() {
        acpMessageId = null
        acpMessageTimestamp = 0L
        acpMessageOrder = null
        acpContent = AssistantContent()
        acpTurnHadContent = false
    }

    private fun flushTrailingHistoricalAcpTurn(source: Source): List<VerifiedConversationEvent> {
        val previousId = acpMessageId?.takeIf { it.startsWith("history-acp:") } ?: return emptyList()
        val previousContent = acpContent
        val previousTime = acpMessageTimestamp
        val previousOrder = acpMessageOrder
        previousContent.finish(terminalToolsAsUnknown = true)
        resetAcpTurnContent()
        return upsertContent(
            id = previousId,
            content = previousContent,
            source = source,
            streaming = false,
            messageTimestamp = previousTime,
            explicitOrder = previousOrder,
        )
    }

    /**
     * 历史批次读取完成后收口尾部历史 ACP 轮次与历史临时回合状态，避免串入后续实时流或跳过 catchUp；
     * 若远端或快照标明 [activeGenerationId] 仍处于活跃执行中，则跳过该回合的 `RUNNING -> UNKNOWN` 收尾，避免刷新误报「未返回结果」。
     */
    fun finishHistoricalReplay(
        historyRead: Long? = null,
        activeGenerationId: String? = null,
        inferTrailingActiveTurnAlias: Boolean = true,
        latestTurnNumber: Long? = null,
    ): List<VerifiedConversationEvent> {
        val source = Source(historical = true, time = lastHistoricalTimestamp, historyRead = historyRead)
        val reportedActiveGen = activeGenerationId?.trim()?.takeIf { it.isNotEmpty() }
        // Codex 分页可能截去 turn/start，只能用日志末轮的编号和结束记录核对 Host 的活跃轮次。
        val endedTurn = historicalNumberedTurnEnd
        val openNumberedTurn = lastHistoricalNumberedTurn?.takeUnless { it == endedTurn?.number }
        val openTurn = historicalTurnId ?: openNumberedTurn?.toString().takeUnless { inferTrailingActiveTurnAlias }
        val codexTailMatches = !inferTrailingActiveTurnAlias && latestTurnNumber != null &&
            openNumberedTurn == latestTurnNumber && openTurn == latestTurnNumber.toString()
        if (inferTrailingActiveTurnAlias || codexTailMatches) {
            alignHistoricalTurnWithActive(openTurn, reportedActiveGen)
        }
        val aligned = alignCodexHistoryRows(source)
        val activeGen = reportedActiveGen?.takeUnless { !inferTrailingActiveTurnAlias && terminal(it) != null }
        // 冷打开时由已核对的首屏绑定轮次，实时终态若已先到，应一并完成该轮的流式消息。
        val recoveredTerminal = if (codexTailMatches && generationId == null && reportedActiveGen != null &&
            matchesTurnIdentity(openTurn, reportedActiveGen)
        ) {
            confirmGeneration(reportedActiveGen)
            terminal(reportedActiveGen)
        } else null
        // 最新页已收录当前轮的结束事实，可弥补断线期间遗漏的实时终态。
        val historicalTerminal = if (!inferTrailingActiveTurnAlias && reportedActiveGen == null &&
            endedTurn != null && endedTurn.number == latestTurnNumber
        ) {
            generationId?.takeIf { matchesTurnIdentity(endedTurn.number.toString(), it) && terminal(it) == null }
                ?.let { rememberTerminal(it, endedTurn.state, endedTurn.occurredAt, endedTurn.failure) }
        } else null
        val skipAcpFlush = activeGen != null &&
            acpMessageId?.startsWith("history-acp:") == true &&
            (matchesTurnIdentity(rows[acpMessageId]?.generationId, activeGen) ||
                matchesTurnIdentity(historicalTurnId, activeGen))
        val flushed = if (skipAcpFlush) emptyList() else flushTrailingHistoricalAcpTurn(source)
        val settled = openTurn
            ?.takeUnless { turnId -> activeGen != null && matchesTurnIdentity(turnId, activeGen) }
            ?.let { settleHistoricalRunningTools(it, source, activeGenerationId = activeGen) }
            .orEmpty()
        historicalTurnId = null
        lastHistoricalNumberedTurn = null
        historicalNumberedTurnEnd = null
        lastAcpHistoricalUserId = null
        val finalized = (recoveredTerminal ?: historicalTerminal)?.let { receipt ->
            finalizeStreaming("codex-recovered-terminal:${receipt.generationId}", source.copy(time = receipt.occurredAt))
        }.orEmpty()
        return aligned + flushed + settled + finalized
    }

    private fun ensureAcpAssistantMessage(source: Source): String {
        if (!source.historical && acpMessageId?.startsWith("history-acp:") == true) {
            flushTrailingHistoricalAcpTurn(Source(historical = true, time = acpMessageTimestamp))
        }
        if (acpMessageId == null) {
            if (!source.historical) ensureAcpLiveGeneration()
            acpMessageId = nextAcpId(if (source.historical) "history-acp" else "remote-acp-stream")
            acpMessageTimestamp = source.time
            acpMessageOrder = allocateOrder(null, historical = source.historical)
        }
        return requireNotNull(acpMessageId)
    }

    private fun ensureAcpLiveGeneration(): String {
        val active = generationId
        if (active != null && terminal(active) == null) return active
        return nextAcpId("acp-turn").also { generationId = it }
    }

    fun beginTurn(localRequestId: String) {
        generationAliases.putIfAbsent(localRequestId, localRequestId)
        submittedGenerationId = localRequestId
        generationId = localRequestId
        generationState = GenerationState.QUEUED
        resetAcpTurnContent()
    }
    fun confirmGeneration(id: String) {
        val previous = generationId
        if (previous != id && previous != submittedGenerationId) submittedGenerationId = null
        // 只有本地 request 身份等待远端回执时才做身份迁移；新一轮真实 turn
        // 不能继承上一轮已经记录的终态。
        if (matchStartedGenerationToSubmission && previous != null && isUnconfirmedGeneration(previous) && previous != id) {
            generationAliases[previous] = id
            terminals[previous]?.let { receipt ->
                terminals.putIfAbsent(id, receipt.copy(generationId = id))
            }
        }
        generationId = id
        terminals[id]?.let { receipt ->
            terminalGeneration = id to receipt.state
            generationState = receipt.state
        } ?: run { generationState = GenerationState.RUNNING }
    }
    private fun recordTerminal(
        id: String, state: GenerationState, source: Source, failure: ConversationFailure? = null,
    ): List<VerifiedConversationEvent> {
        val identity = resolveGeneration(id)
        val receipt = if (source.historical) {
            val existing = terminals[identity]
            if (existing?.state == GenerationState.FAILED && state == GenerationState.FAILED && failure != null) {
                existing.copy(failure = existing.failure?.let { mergeConversationFailures(failure, it) } ?: failure)
                    .also { terminals[identity] = it }
            } else existing ?: TerminalReceipt(identity, state, source.time, failure)
        } else rememberTerminal(identity, state, source.time, failure)
        return if (receipt.state == GenerationState.FAILED) failureRow(receipt.generationId, receipt.failure, source) else emptyList()
    }

    private fun rememberTerminal(id: String, state: GenerationState, occurredAt: Long, failure: ConversationFailure? = null): TerminalReceipt {
        val previous = terminals[id]
        val receipt = when {
            previous == null -> TerminalReceipt(id, state, occurredAt, failure)
            previous.state == GenerationState.FAILED && state == GenerationState.FAILED && failure != null ->
                previous.copy(failure = mergeConversationFailures(previous.failure, failure))
            else -> previous
        }
        terminals[id] = receipt
        terminalGeneration = id to receipt.state
        if (id == generationId) generationState = receipt.state
        return receipt
    }

    private fun failureRow(id: String, failure: ConversationFailure?, source: Source): List<VerifiedConversationEvent> {
        val rowId = failureRowIds.getOrPut(id) { "remote-failure:$id" }
        val previous = rows[rowId]
        val detail = failure ?: previous?.failure ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
        if (previous?.failure == detail && previous.generationId == id) {
            return if (source.historical) listOf(VerifiedConversationEvent.TimelineUpsert(
                source.id(rowId), source.time, previous.contentRevision ?: 0L, previous,
            )) else emptyList()
        }
        val revision = nextRevision()
        val row = TimelineMessage(
            rowId, "assistant", emptyList(), previous?.timestamp ?: source.time,
            state = AgentMessageStatus.FAILED.wireValue, conversationId = ConversationId(sessionId),
            generationId = id, contentRevision = revision, failure = detail,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            orderSequence = previous?.orderSequence ?: allocateOrder(historical = source.historical),
        )
        rows[rowId] = row
        return listOf(VerifiedConversationEvent.TimelineUpsert(
            source.id("$rowId:$revision"), source.time, revision, row, presentationOrigin = source.presentationOrigin,
        ))
    }

    fun finishSubmission(id: String, state: GenerationState, failure: ConversationFailure?, occurredAt: Long): List<VerifiedConversationEvent> {
        val source = Source(false, occurredAt)
        val events = recordTerminal(id, state, source, failure)
        return if (resolveGeneration(id) == generationId) finalizeStreaming("submission-end:$id", source) + events else events
    }
    fun markUnknown() { generationState = GenerationState.OUTCOME_UNKNOWN }
    fun markApprovalRequested() {
        if (generationId?.let(::terminal) == null) generationState = GenerationState.RUNNING
    }

    fun accept(
        value: JsonValue,
        history: Boolean = false,
        historyRead: Long? = null,
        historyOrigin: RemoteHistoryOrigin = RemoteHistoryOrigin.DEFAULT,
        projectQuickControl: Boolean = true,
    ): List<VerifiedConversationEvent> {
        return accept(value, history, clock(), historyRead, historyOrigin = historyOrigin, projectQuickControl = projectQuickControl)
    }

    private fun accept(
        value: JsonValue,
        history: Boolean,
        receivedAt: Long,
        historyRead: Long? = null,
        catchUpReplay: Boolean = false,
        historyOrigin: RemoteHistoryOrigin = RemoteHistoryOrigin.DEFAULT,
        projectQuickControl: Boolean = true,
    ): List<VerifiedConversationEvent> {
        if (!history) terminalGeneration = null
        val source = Source(history, if (history) 0 else receivedAt, historyRead, catchUpReplay, projectQuickControl)
        if (value.text("type") == "snapshot") {
            if (backend == "harness" && source.projectQuickControl && !RemoteBodyVisibility.isHidden(value)) {
                (value.at("projections") ?: value.at("snapshot")?.at("projections"))?.at("values")?.let { values ->
                    quickControl.harnessSnapshot(values, source.quickControlReplay)
                }
            }
            val events = value.array("records").orEmpty().flatMap {
                accept(it, history = true, receivedAt, historyRead, projectQuickControl = projectQuickControl)
            }.toMutableList()
            val streamSnapshot = value.at("assistantStream")
            val activeAttempt = streamSnapshot?.at("activeAttempt")
            val activeAttemptTurn = activeAttempt?.let { attempt ->
                attempt.nonBlankText("turnId") ?: attempt.number("turn")?.toString()
            }
            val streamActiveTurn = activeAttemptTurn ?: streamSnapshot?.let { snapshot ->
                snapshot.array("entries")?.mapNotNull { entry ->
                    entry.nonBlankText("turnId") ?: entry.number("turn")?.toString()
                }?.lastOrNull()
                    ?: snapshot.at("message")?.let { msg ->
                        msg.nonBlankText("turnId") ?: msg.number("turn")?.toString()
                    }
            }
            val hasActiveStream = streamSnapshot != null && (
                activeAttempt != null ||
                    streamSnapshot.array("entries")?.isNotEmpty() == true ||
                    streamSnapshot.at("message") != null
            )
            val snapshotActiveTurn = value.nonBlankText("activeGenerationId")
                ?: value.nonBlankText("activeTurnId")
                ?: streamActiveTurn
                ?: if (hasActiveStream) historicalTurnId else null
            events += finishHistoricalReplay(historyRead = historyRead, activeGenerationId = snapshotActiveTurn)
            value.number("cursor")?.let { cursor -> if (lastSeq == null || cursor > lastSeq!!) lastSeq = cursor }
            streamSnapshot?.let { snapshot ->
                val allowed = RemoteBodyVisibility.allowsAssistantBody(value) && RemoteBodyVisibility.allowsAssistantBody(snapshot)
                snapshot.array("entries")?.forEach { entry ->
                    events += inToolTurn(explicitTurn(entry) ?: snapshotActiveTurn) {
                        assistantSnapshot(entry, Source(true, 0, historyRead, projectQuickControl = projectQuickControl), allowed)
                    }
                }
                snapshot.at("message")?.let { message ->
                    val source = Source(true, 0, historyRead, projectQuickControl = projectQuickControl)
                    if (allowed) {
                        events += inToolTurn(explicitTurn(message) ?: snapshotActiveTurn) {
                            upsert(message, "assistant", true, null, source, toolTurn)
                        }
                    } else {
                        message.nonBlankText("id")?.let { events += hideTimelineRow(it, source) }
                    }
                }
                activeAttempt?.let { attempt ->
                    events += inToolTurn(activeAttemptTurn ?: snapshotActiveTurn) {
                        assistantActiveAttempt(
                            activeAttempt = attempt,
                            source = source,
                            fallbackTurn = snapshotActiveTurn,
                            allowsEnvelope = allowed,
                        )
                    }
                }
            }
            return events
        }
        if (value.text("type") == "assistant-stream") {
            val frame = value.at("frame") ?: return emptyList()
            val turn = explicitTurn(frame) ?: attemptTurns[frame.text("attemptId")] ?: generationId
            if (!history && turn?.let(::terminal)?.state == GenerationState.FAILED) return emptyList()
            return inToolTurn(turn) { assistantStream(frame, source, value) }
        }
        val wrappedEvent = value.at("event")
        if (value.text("type") == "event" || wrappedEvent != null) {
            val event = wrappedEvent ?: value
            val seq = event.number("seq")
            if (!history && seq != null && lastSeq != null) {
                if (seq <= lastSeq!!) return emptyList()
                if (seq != lastSeq!! + 1) throw RemoteSessionException("REMOTE_HISTORY_GAP")
            }
            if (seq != null && !history) lastSeq = seq
            val eventTime = event.number("time")?.takeIf { it > 0 }
            val effectiveTime = if (history) {
                if (eventTime != null) {
                    lastHistoricalTimestamp = eventTime
                    eventTime
                } else {
                    lastHistoricalTimestamp
                }
            } else {
                eventTime ?: source.time
            }
            val turn = event.at("data")?.let(::explicitTurn) ?: if (history) historicalTurnId else generationId
            val durableSource = source.copy(time = effectiveTime)
            if (RemoteBodyVisibility.isHidden(value) || RemoteBodyVisibility.isHidden(event)) {
                val data = event.at("data")
                return (data?.at("message") ?: data)?.nonBlankText("id")
                    ?.let { hideTimelineRow(it, durableSource, mayBeArchived = true) }.orEmpty()
            }
            // 来源由客户端读取路径确定，消息角色与来源由 Host 归档消息自身声明。
            val acpArchive = history && historyOrigin == RemoteHistoryOrigin.ACP_SESSION_HISTORY &&
                value.text("type") == "event" && wrappedEvent != null && seq != null && seq >= 0L &&
                event.text("surfaceOp") == "append" && !RemoteBodyVisibility.declaresBodySource(value) &&
                !RemoteBodyVisibility.declaresBodySource(event)
            return inToolTurn(turn) { durable(event, durableSource, acpArchive) }
        }
        value.text("method")?.let { method ->
            val params = value.at("params") ?: obj()
            if (RemoteBodyVisibility.isHidden(value) ||
                params.text("threadId")?.let { it != nativeSessionId } == true ||
                params.text("sessionId")?.let { it != nativeSessionId } == true) return emptyList()
            val update = params.at("update") ?: params
            val explicit = explicitTurn(params) ?: params.at("item")?.let(::explicitTurn) ?: explicitTurn(update)
            val active = if (history) historicalTurnId else generationId
            val acpKind = (update.text("sessionUpdate") ?: update.text("type")).takeIf { method == "session/update" }
            if (!history && (explicit ?: active)?.let(::terminal)?.state == GenerationState.FAILED &&
                (method.endsWith("/delta") || acpKind in setOf("agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought", "tool_call"))
            ) return emptyList()
            val priorCallTurn = if (explicit == null && acpKind == "tool_call_update") {
                // 旧 ACP 的更新不带轮次。只有此前已收到且仍唯一的调用才能回写旧轮次。
                extractToolCallId(update)?.takeUnless { inToolTurn(active) { it in knownTools } }?.let { id ->
                    inToolTurn(null) { toolGenerationByCallId[id] }
                }
            } else null
            val acpCallId = if (acpKind == "tool_call" || acpKind == "tool_call_update") {
                if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(update)) return emptyList()
                extractToolCallId(update)
            } else null
            if (!history && explicit == null && acpCallId != null && acpKind == "tool_call_update" &&
                priorCallTurn == null && (active == null || terminal(active) != null) &&
                !inToolTurn(active) { acpCallId in knownTools }) {
                // 没有正在执行的回合时，结果等到同 ID 的开始帧到达再认领。
                bufferAcpToolUpdate(update, acpCallId, source, unclaimed = true)
                return emptyList()
            }
            val acpCallTurn = if (!history && explicit == null && acpKind == "tool_call" && acpCallId != null) {
                ensureAcpLiveGeneration()
            } else null
            val turn = explicit ?: priorCallTurn ?: acpCallTurn ?: active
            return inToolTurn(turn) { nativeFrame(method, params, source) }
        }
        return emptyList()
    }

    private fun explicitTurn(value: JsonValue): String? =
        value.nonBlankText("turnId") ?: value.number("turn")?.toString() ?: value.at("turn")?.nonBlankText("id")

    private fun bufferAcpToolUpdate(update: JsonValue, callId: String, source: Source, unclaimed: Boolean = false) {
        val failed = isToolResultFailed(update)
        val status = when {
            failed -> NativeExecutionStatus.FAILED
            isToolBlockCompleted(update) -> NativeExecutionStatus.COMPLETED
            else -> NativeExecutionStatus.RUNNING
        }
        bufferPendingToolResult(callId, extractToolOutput(update), failed, status, source.time, unclaimedAcp = unclaimed,
            fileChanges = RemoteFileChangeExtractor.toolChanges(update, extractToolName(update, allowGenericFallback = false), toolArgumentsNode(update), callId))
    }

    private fun durable(event: JsonValue, source: Source, acpArchive: Boolean): List<VerifiedConversationEvent> {
        val data = event.at("data") ?: obj()
        val id = "event:${event.number("seq") ?: ++liveSequence}"
        val time = source.time
        val numberedTurn = data.number("turn")
        val turn = data.text("turnId") ?: numberedTurn?.toString()
        val type = event.text("type")
        if (source.historical && numberedTurn != null) lastHistoricalNumberedTurn = numberedTurn
        when (type) {
            "turn/start" -> if (source.historical) {
                historicalTurnId = turn ?: id
            } else {
                confirmGeneration(turn ?: id)
                clientRequestId = null
            }
            "turn/end" -> {
                val terminal = when (data.at("reason")?.text("kind")) {
                    "error" -> GenerationState.FAILED
                    "cancelled", "interrupted" -> GenerationState.CANCELLED
                    else -> GenerationState.COMPLETED
                }
                val reason = data.at("reason")
                val failure = if (terminal == GenerationState.FAILED) reason?.let { remoteConversationFailure(it) } else null
                if (source.historical) {
                    (numberedTurn ?: lastHistoricalNumberedTurn)?.let {
                        historicalNumberedTurnEnd = NumberedTurnEnd(it, terminal, source.time, failure)
                    }
                    val endedTurn = turn ?: historicalTurnId
                    val settled = if (endedTurn != null) settleHistoricalRunningTools(endedTurn, source) else emptyList()
                    if (turn == null || turn == historicalTurnId) historicalTurnId = null
                    val diagnosticIdentity = data.nonBlankText("nativeTurnId") ?: historicalTurnAliases[endedTurn] ?: endedTurn
                    return settled + (diagnosticIdentity?.let { recordTerminal(it, terminal, source, failure) } ?: emptyList())
                }
                val terminalId = turn ?: generationId ?: return emptyList()
                val diagnostic = recordTerminal(terminalId, terminal, source, failure)
                return if (resolveGeneration(terminalId) != generationId) diagnostic else finalizeStreaming(id, source) + diagnostic
            }
            "user/message" -> {
                val message = data.at("message") ?: data
                if (isToolResultMessage(message)) return upsert(data, "user", false, event.number("seq"), source,
                    turn ?: if (source.historical) historicalTurnId else generationId)
                val humanSource = RemoteBodyVisibility.sourceKind(message) ?: RemoteBodyVisibility.sourceKind(data)
                if (RemoteBodyVisibility.isHidden(data) || RemoteBodyVisibility.isHidden(message)) {
                    return message.nonBlankText("id")?.let { hideTimelineRow(it, source, mayBeArchived = true) }.orEmpty()
                }
                if (backend == "harness" && humanSource != "user") {
                    return message.nonBlankText("id")?.let { hideTimelineRow(it, source) }.orEmpty()
                }
                val request = if (backend == "harness" && humanSource == "user") {
                    (message.at("source") ?: data.at("source"))?.nonBlankText("rpcId")
                } else null
                if (!source.historical && request != null) clientRequestId = request
                return upsert(data, "user", false, event.number("seq"), source,
                    turn ?: if (source.historical) historicalTurnId else generationId,
                    inheritsHumanSource = backend == "harness" && humanSource == "user",
                    confirmedClientId = request?.let(::ClientMessageId),
                    inheritsAcpArchiveText = acpArchive && data.at("message") == null &&
                        message.matchesAcpArchiveMessage(role = "user", sourceKind = "user") &&
                        RemoteBodyVisibility.allowsUserBlock(message, inheritsHumanSource = false))
            }
            "assistant/message" -> return upsert(data, "assistant", false, event.number("seq"), source,
                turn ?: if (source.historical) historicalTurnId else generationId,
                requireAssistantBlockSource = source.historical && backend != "harness",
                inheritsAcpArchiveText = acpArchive &&
                    data.at("message")?.matchesAcpArchiveMessage(role = "assistant", sourceKind = "model") == true)
            "tool/call", "tool_start", "tool_call" -> {
                if (isHiddenProtocolToolPayload(data)) {
                    extractToolCallId(data, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                    return emptyList()
                }
                if (!source.historical) attempts.values.forEach { it.finishTrailingReasoning() }
                return execution(data, id, source, completed = false, explicitSeq = event.number("seq"), explicitTurn = turn, isBareResult = false)
            }
            "tool/result", "tool_result" -> {
                if (isHiddenProtocolToolPayload(data)) return emptyList()
                return execution(data, id, source, completed = true, explicitSeq = event.number("seq"), explicitTurn = turn, isBareResult = true)
            }
            "session/title", "title/changed" -> data.text("title")?.let { rawTitle ->
                val cleanTitle = ContextInjectionFilter.sanitizeTitleText(rawTitle)
                if (cleanTitle.isEmpty()) return emptyList()
                return listOf(VerifiedConversationEvent.TitleUpdated(source.id(id), time, ConversationId(sessionId), cleanTitle))
            }
        }
        return emptyList()
    }

    private fun JsonValue.matchesAcpArchiveMessage(role: String, sourceKind: String): Boolean {
        val source = at("source") ?: return false
        if (text("role") != role || source.text("kind") != sourceKind || array("content") == null) return false
        if (role == "assistant" && source.text("provider") != backend) return false
        val archiveSessionId = nativeSessionId.removePrefix("$backend:")
        val prefix = "$backend-history:$archiveSessionId:"
        val id = text("id") ?: return false
        // Host 截断旧轮次时会重排事件序号，但仍保留原归档消息 ID。
        return id.startsWith(prefix) && id.substring(prefix.length).toLongOrNull()?.let { it >= 0L } == true
    }

    /** Host 聚合的普通文本块只有类型与正文。有扩展字段的块仍走各自的来源校验。 */
    private fun JsonValue.isPlainAcpArchiveText(): Boolean =
        this is JsonValue.JObject && fields.size == 2 && text("type") == "text" && text("text") != null

    /** 统一判定 Codex / 原生协议的内部条目（如 `contextCompaction`、`codex.compaction`、`hookPrompt`），实时与历史入口共用。 */
    private fun isHiddenProtocolToolPayload(value: JsonValue): Boolean {
        val candidates = listOfNotNull(
            value.nonBlankText("type"),
            value.nonBlankText("kind"),
            value.nonBlankText("itemType"),
            value.nonBlankText("item_type"),
            value.nonBlankText("name"),
            value.nonBlankText("toolName"),
            value.nonBlankText("tool_name"),
            value.nonBlankText("tool"),
            value.at("item")?.nonBlankText("type"),
            value.at("item")?.nonBlankText("name"),
            value.at("toolCall")?.nonBlankText("name"),
            value.at("toolCall")?.nonBlankText("type"),
            value.at("tool_call")?.nonBlankText("name"),
            value.at("function")?.nonBlankText("name"),
        )
        return candidates.any { ContextInjectionFilter.isHiddenProtocolItemType(it) }
    }

    private fun applyAssistantSnapshotBlock(
        index: Int,
        block: JsonValue,
        content: AssistantContent,
        rowId: String,
        snapGen: String?,
        source: Source,
        ownerUpdates: MutableList<VerifiedConversationEvent>,
    ) {
        if (RemoteBodyVisibility.isHidden(block, toolResult = block.text("type") in TOOL_RESULT_BLOCK_TYPES)) {
            content.hide(index.toString())
            return
        }
        val kind = block.text("type") ?: return
        if (kind in ASSISTANT_BODY_BLOCK_TYPES && !content.acceptsBody(index.toString(), block)) return
        when (kind) {
            "text" -> content.append(index.toString(), "text", block.text("text").orEmpty())
            "reasoning", "thinking", "thought" -> {
                val thoughtText = block.text("text")
                    ?: block.text("thinking")
                    ?: block.text("thought")
                    ?: block.text("reasoning")
                    ?: ""
                content.append(index.toString(), "reasoning", thoughtText)
                if (block.flag("complete") == true) content.finish(index.toString())
            }
            in TOOL_USE_BLOCK_TYPES -> {
                if (isHiddenProtocolToolPayload(block)) {
                    extractToolCallId(block, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                    return
                }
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
            in TOOL_RESULT_BLOCK_TYPES -> {
                if (isHiddenProtocolToolPayload(block)) return
                applyToolResultBlockToContent(block, content, rowId, source)?.let { ownerUpdates += it }
            }
        }
    }

    private fun applyToolCallDeltaToContent(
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

    private fun applyAssistantStreamChunk(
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
        val isBody = type in ASSISTANT_BODY_DELTA_TYPES ||
            (type == "block-start" && (chunk.text("blockType") ?: "text") in ASSISTANT_BODY_BLOCK_TYPES)
        if (isBody && !content.acceptsBody(index, chunk, *envelopes)) return false
        when (type) {
            "block-start" -> {
                val blockType = chunk.text("blockType") ?: "text"
                if (blockType in TOOL_USE_BLOCK_TYPES) {
                    if (isHiddenProtocolToolPayload(chunk)) {
                        extractToolCallId(chunk, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                        return false
                    }
                    val callId = extractToolCallId(chunk, allowRecordIdFallback = true)
                        ?: explicitIndex?.let(content::callIdForIndex)
                    if (callId == null) {
                        return applyToolCallDeltaToContent(content, rowId, explicitIndex, null,
                            extractToolName(chunk, allowGenericFallback = false), "", activeGen, source)
                    }
                    val toolKey = explicitIndex ?: "tool:$callId"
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
                } else {
                    content.start(index, if (blockType in setOf("thinking", "thought")) "reasoning" else blockType)
                }
            }
            "text-delta" -> content.append(index, "text", chunk.text("text") ?: chunk.text("delta").orEmpty())
            "reasoning-delta", "thinking-delta", "thought-delta" -> content.append(
                index,
                "reasoning",
                chunk.text("text") ?: chunk.text("thinking") ?: chunk.text("delta").orEmpty(),
            )
            "tool-call-delta", "tool_call_delta", "tool_delta", "tool-call", "tool_call", "tool_start" -> {
                if (isHiddenProtocolToolPayload(chunk)) {
                    extractToolCallId(chunk, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                    return false
                }
                val callId = extractToolCallId(chunk, allowRecordIdFallback = true)
                val toolName = extractToolName(chunk, allowGenericFallback = false)
                val delta = chunk.text("argumentsDelta") ?: chunk.text("delta") ?: chunk.text("text") ?: ""
                return applyToolCallDeltaToContent(content, rowId, explicitIndex, callId, toolName, delta, activeGen, source)
            }
            "block-end" -> content.finish(index)
            in TOOL_RESULT_BLOCK_TYPES -> {
                if (isHiddenProtocolToolPayload(chunk)) return false
                applyToolResultBlockToContent(chunk, content, rowId, source)?.let { ownerUpdates += it }
            }
            else -> return false
        }
        return true
    }

    private fun assistantSnapshot(entry: JsonValue, source: Source, allowsEnvelope: Boolean): List<VerifiedConversationEvent> {
        val attempt = entry.requiredText("attemptId")
        val rowId = "remote-stream:$attempt"
        if (!allowsEnvelope || !RemoteBodyVisibility.allowsAssistantBody(entry) ||
            entry.at("message")?.let { !RemoteBodyVisibility.allowsAssistantBody(it) } == true) {
            hiddenAttempts += attempt
            return hideTimelineRow(rowId, source)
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
        entry.number("nextIndex")?.let { attemptNextIndices[attempt] = it } ?: attemptNextIndices.remove(attempt)
        return ownerUpdates + upsertContent(rowId, content, source, explicitGeneration = snapGen)
    }

    /** 从 DSH `session/follow` 开场快照的 `assistantStream.activeAttempt` 恢复活跃尝试、已收分片与工具调用状态。 */
    private fun assistantActiveAttempt(
        activeAttempt: JsonValue,
        source: Source,
        fallbackTurn: String?,
        allowsEnvelope: Boolean,
    ): List<VerifiedConversationEvent> {
        val attemptId = activeAttempt.nonBlankText("attemptId") ?: return emptyList()
        val rowId = "remote-stream:$attemptId"
        val attemptTurn = activeAttempt.nonBlankText("turnId")
            ?: activeAttempt.number("turn")?.toString()
            ?: fallbackTurn
            ?: generationId
        val content = AssistantContent()
        if (!allowsEnvelope || !RemoteBodyVisibility.allowsAssistantBody(activeAttempt)) {
            hiddenAttempts += attemptId
            return hideTimelineRow(rowId, source)
        }
        val ownerUpdates = mutableListOf<VerifiedConversationEvent>()

        val streamItems = activeAttempt.array("stream") ?: activeAttempt.array("chunks") ?: emptyList()
        streamItems.forEachIndexed { itemIdx, item ->
            val itemType = item.text("type") ?: return@forEachIndexed
            val payload = item.at("data") ?: item
            val innerChunk = item.at("chunk") ?: payload.at("chunk")
            val blockIndex = innerChunk?.number("index") ?: payload.number("index")
            if (RemoteBodyVisibility.isHidden(item) || RemoteBodyVisibility.isHidden(payload)) {
                blockIndex?.let { content.hide(it.toString()) }
                return@forEachIndexed
            }
            if (blockIndex != null && content.isHidden(blockIndex.toString())) return@forEachIndexed
            when (itemType) {
                "chunk" -> {
                    if (innerChunk != null) applyAssistantStreamChunk(innerChunk, content, rowId, attemptTurn, source, ownerUpdates, item, payload)
                }
                "text-chunks", "chunkrow/text-chunks" -> {
                    val idx = (payload.number("index") ?: item.number("index"))?.toString() ?: "0"
                    if (!content.acceptsBody(idx, item, payload)) return@forEachIndexed
                    val texts = payload.array("texts")?.mapNotNull { (it as? JsonValue.JString)?.value }
                        ?: listOfNotNull(payload.text("text"))
                    texts.forEach { text -> content.append(idx, "text", text) }
                }
                "reasoning-chunks", "chunkrow/reasoning-chunks", "thinking-chunks", "thought-chunks" -> {
                    val idx = (payload.number("index") ?: item.number("index"))?.toString() ?: "0"
                    if (!content.acceptsBody(idx, item, payload)) return@forEachIndexed
                    val texts = payload.array("texts")?.mapNotNull { (it as? JsonValue.JString)?.value }
                        ?: listOfNotNull(payload.text("text") ?: payload.text("thinking"))
                    texts.forEach { text -> content.append(idx, "reasoning", text) }
                }
                "tool-call-chunks", "chunkrow/tool-call-chunks" -> {
                    if (isHiddenProtocolToolPayload(payload)) {
                        extractToolCallId(payload, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                        return@forEachIndexed
                    }
                    val idx = (payload.number("index") ?: item.number("index"))?.toString() ?: itemIdx.toString()
                    val callId = extractToolCallId(payload, allowRecordIdFallback = true)
                    val toolName = extractToolName(payload, allowGenericFallback = false)
                    val argsList = (payload.array("args") ?: payload.array("deltas") ?: payload.array("argumentsDeltas"))
                        ?.mapNotNull { (it as? JsonValue.JString)?.value }
                        ?: listOfNotNull(payload.text("argumentsDelta") ?: payload.text("delta"))
                    if (argsList.isEmpty()) {
                        applyToolCallDeltaToContent(content, rowId, idx, callId, toolName, "", attemptTurn, source)
                    } else {
                        argsList.forEach { argDelta ->
                            applyToolCallDeltaToContent(content, rowId, idx, callId, toolName, argDelta, attemptTurn, source)
                        }
                    }
                }
                "block-start", "text-delta", "reasoning-delta", "thinking-delta", "thought-delta",
                "tool-call-delta", "tool_call_delta", "tool_delta", "tool-call", "tool_call", "tool_start", "block-end" -> {
                    applyAssistantStreamChunk(item, content, rowId, attemptTurn, source, ownerUpdates)
                }
                else -> {
                    applyAssistantSnapshotBlock(itemIdx, item, content, rowId, attemptTurn, source, ownerUpdates)
                }
            }
        }
        activeAttempt.array("content")?.forEachIndexed { idx, block ->
            applyAssistantSnapshotBlock(idx, block, content, rowId, attemptTurn, source, ownerUpdates)
        }

        attempts[attemptId] = content
        attemptTurn?.let { attemptTurns[attemptId] = it }
        activeAttempt.number("nextIndex")?.let { attemptNextIndices[attemptId] = it } ?: attemptNextIndices.remove(attemptId)
        if (!source.historical) {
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
        return ownerUpdates + upsertContent(
            rowId, content, source,
            streaming = true,
            explicitGeneration = attemptTurn,
            presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        )
    }

    private fun assistantStream(frame: JsonValue, source: Source, envelope: JsonValue): List<VerifiedConversationEvent> {
        val attempt = frame.nonBlankText("attemptId") ?: return emptyList()
        val rowId = "remote-stream:$attempt"
        val hiddenFrame = RemoteBodyVisibility.isHidden(envelope) || RemoteBodyVisibility.isHidden(frame)
        if (frame.text("type") == "start" &&
            (!RemoteBodyVisibility.allowsAssistantBody(envelope) || !RemoteBodyVisibility.allowsAssistantBody(frame))) {
            hiddenAttempts += attempt
        }
        if (attempt in hiddenAttempts) {
            if (frame.text("type") == "end") hiddenAttempts.remove(attempt)
            return hideTimelineRow(rowId, source)
        }
        when (frame.text("type")) {
            "start" -> {
                attempts[attempt] = AssistantContent()
                toolTurn?.let { attemptTurns[attempt] = it }
                frame.number("nextIndex")?.let { attemptNextIndices[attempt] = it } ?: attemptNextIndices.remove(attempt)
                if (!source.historical) {
                    generationId = toolTurn ?: generationId
                    generationState = terminals[generationId]?.state ?: GenerationState.RUNNING
                }
            }
            "chunk" -> {
                val chunk = frame.at("chunk") ?: return emptyList()
                val content = attempts[attempt] ?: throw RemoteSessionException("REMOTE_ASSISTANT_STREAM_GAP")
                val frameIndex = frame.number("index")
                if (frameIndex != null) {
                    val expectedIndex = attemptNextIndices[attempt]
                    if (expectedIndex != null) {
                        if (frameIndex < expectedIndex) return emptyList()
                        if (frameIndex > expectedIndex) throw RemoteSessionException("REMOTE_ASSISTANT_STREAM_GAP")
                    }
                    attemptNextIndices[attempt] = frameIndex + 1L
                }
                val activeGen = toolTurn
                val ownerUpdates = mutableListOf<VerifiedConversationEvent>()
                val handled = if (hiddenFrame) chunk.number("index")?.let { content.hide(it.toString()) } == true
                    else applyAssistantStreamChunk(chunk, content, rowId, activeGen, source, ownerUpdates, envelope, frame)
                if (!handled && ownerUpdates.isEmpty()) return emptyList()
                return ownerUpdates + upsertContent(rowId, content, source, explicitGeneration = activeGen)
            }
            "end" -> {
                attempts.remove(attempt)
                attemptTurns.remove(attempt)
                attemptNextIndices.remove(attempt)
                liveContent.remove(rowId)
                rowHistorical.remove(rowId)
                rows.remove(rowId)
                // 清理指向已墓碑化流式草稿行的 owner 映射，避免后续 tool/result 命中已删除行而落入孤立分支。
                toolOwnerMessageId.removeValues(rowId)
                return listOf(VerifiedConversationEvent.TimelineTombstoned(source.id("stream-end:${nextRevision()}"), source.time,
                    rowId, revision, ConversationId(sessionId), projectionOnly = true))
            }
        }
        return emptyList()
    }

    private fun nativeFrame(method: String, params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (params.text("threadId")?.let { it != nativeSessionId } == true || params.text("sessionId")?.let { it != nativeSessionId } == true) return emptyList()
        when (method) {
            "turn/diff/updated" -> if (backend == "codex" && !RemoteBodyVisibility.isHidden(params)) {
                val id = params.nonBlankText("turnId") ?: (if (source.historical) historicalTurnId else generationId)
                    ?: return emptyList()
                val turnId = resolveGeneration(id)
                if (source.historical && turnId in liveTurnDiffs) return emptyList()
                val diff = params.text("diff").orEmpty()
                val files = TurnFileChangeAggregator.parseUnifiedDiff(diff)
                if (diff.isNotBlank() && files.isEmpty()) return emptyList()
                val summary = TurnFileChangeAggregator.aggregateEntries(files, authoritativeTurnDiff = true)
                    ?: TurnFileChangeSummary(emptyList(), null, null, authoritativeTurnDiff = true)
                turnFileChanges[turnId] = summary
                if (!source.historical) {
                    liveTurnDiffs += turnId
                    return listOf(VerifiedConversationEvent.TurnFileChangesUpdated(
                        source.id("turn-diff:$turnId:${nextRevision()}"), source.time, ConversationId(sessionId), turnId, summary,
                    ))
                }
            }
            "turn/plan/updated" -> if (backend == "codex" && source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)) {
                params.array("plan")?.let { quickControl.codexTasks(it, source.quickControlReplay) }
            }
            "thread/settings/updated" -> if (backend == "codex" && source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)) {
                codexPermissionPreset(params)?.let { quickControl.codexPermission(it, source.quickControlReplay) }
            }
            "turn/started" -> {
                val startedTurnId = params.at("turn")?.text("id") ?: params.text("turnId")
                if (source.historical) {
                    if (startedTurnId != null) historicalTurnId = startedTurnId
                } else {
                    startedTurnId?.takeUnless { terminal(it) != null }?.let(::confirmGeneration)
                }
            }
            "thread/status/changed" -> {
                if (backend != "codex" || params.text("threadId") != nativeSessionId || params.at("status")?.text("type") !in setOf("systemError", "failed")) return emptyList()
                val turnId = params.nonBlankText("turnId") ?: return emptyList()
                val failure = remoteConversationFailure(if (params.at("error") != null) params else params.at("status") ?: params)
                val diagnostic = recordTerminal(turnId, GenerationState.FAILED, source, failure)
                return if (!source.historical && generationId == turnId) finalizeStreaming("turn-system-error:$turnId", source) + diagnostic else diagnostic
            }
            "error" -> {
                if (backend != "codex" || params.flag("willRetry") != false || params.text("threadId") != nativeSessionId) return emptyList()
                val turnId = params.nonBlankText("turnId") ?: return emptyList()
                val diagnostic = recordTerminal(turnId, GenerationState.FAILED, source, remoteConversationFailure(params))
                if (!source.historical && turnId == generationId) return finalizeStreaming("turn-error:$turnId", source) + diagnostic
                return diagnostic
            }
            "turn/completed" -> {
                val turn = params.at("turn")
                val terminalId = turn?.text("id") ?: params.text("turnId") ?: if (source.historical) historicalTurnId else generationId
                val snapshotTurnId = (turn?.nonBlankText("id") ?: params.nonBlankText("turnId")
                    ?: terminalId.takeIf { source.historical })?.takeIf {
                    backend == "codex" && !RemoteBodyVisibility.isHidden(params)
                }
                val toolUpdates = if (snapshotTurnId != null && turn != null && !RemoteBodyVisibility.isHidden(turn) &&
                    turn.text("threadId")?.let { it != nativeSessionId } != true
                ) {
                    inToolTurn(snapshotTurnId) { codexTurnToolResults(turn, snapshotTurnId, source) }
                } else emptyList()
                val terminal = when (turn?.text("status")) {
                    "failed" -> GenerationState.FAILED
                    "interrupted", "cancelled" -> GenerationState.CANCELLED
                    else -> GenerationState.COMPLETED
                }
                val failure = if (terminal == GenerationState.FAILED) turn?.let { remoteConversationFailure(it) } else null
                val diagnostic = terminalId?.let { recordTerminal(it, terminal, source, failure) } ?: emptyList()
                if (source.historical) {
                    val settled = if (terminalId != null) settleHistoricalRunningTools(terminalId, source) else emptyList()
                    if (terminalId == null || terminalId == historicalTurnId) historicalTurnId = null
                    return toolUpdates + settled + diagnostic
                }
                // 冷打开可能错过 turn/started；已对齐的历史工具仍应随原生轮结束。
                val settled = if (terminalId != null && terminalId in historicalTurnAliases.values) {
                    settleHistoricalRunningTools(terminalId, source)
                } else emptyList()
                val updates = toolUpdates + settled
                if (terminalId == null || resolveGeneration(terminalId) != generationId) return updates + diagnostic
                return updates + finalizeStreaming("turn-end:${++liveSequence}", source) + diagnostic
            }
            "item/agentMessage/delta" -> {
                if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
                val id = params.requiredText("itemId")
                if (id in hiddenCodexItems) return emptyList()
                val buffer = codexAgentMessages.getOrPut(id) { StringBuilder() }
                buffer.append(params.text("delta").orEmpty())
                val turnGen = params.text("turnId") ?: if (source.historical) historicalTurnId else generationId
                return upsert(obj("id" to id, "content" to listOf(obj("type" to "text", "text" to buffer.toString()))), "assistant", true, null, source, turnGen)
            }
            "item/reasoning/summaryTextDelta", "item/reasoning/textDelta", "item/plan/delta" -> {
                if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
                val id = params.requiredText("itemId")
                if (id in hiddenCodexItems) return emptyList()
                val content = codexContent.getOrPut(id) { AssistantContent() }
                val part = if (method.endsWith("summaryTextDelta")) "summary:${params.number("summaryIndex") ?: 0}"
                    else "content:${params.number("contentIndex") ?: 0}"
                content.append(part, "reasoning", params.text("delta").orEmpty())
                val turnGen = params.text("turnId") ?: if (source.historical) historicalTurnId else generationId
                return upsertContent(id, content, source, explicitGeneration = turnGen)
            }
            "item/commandExecution/outputDelta", "item/fileChange/outputDelta", "item/mcpToolCall/progress",
            "item/fileChange/patchUpdated" -> return codexToolProgress(method, params, source)
            "item/started", "item/completed" -> {
                val item = params.at("item") ?: return emptyList()
                if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(item)) {
                    val id = item.nonBlankText("id") ?: return emptyList()
                    hiddenCodexItems += id
                    codexAgentMessages.remove(id)
                    codexContent.remove(id)
                    return hideTimelineRow(id, source, mayBeArchived = true)
                }
                if (item.nonBlankText("id") in hiddenCodexItems) return emptyList()
                val turnGen = params.nonBlankText("turnId") ?: item.nonBlankText("turnId") ?: if (source.historical) historicalTurnId else generationId
                val itemType = item.text("type")
                if (isHiddenProtocolToolPayload(item)) {
                    extractToolCallId(item, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                    return emptyList()
                }
                return when (itemType) {
                    "agentMessage" -> {
                        val itemId = item.requiredText("id")
                        if (!RemoteBodyVisibility.allowsAssistantBody(params) || !RemoteBodyVisibility.allowsAssistantBody(item)) {
                            hiddenCodexItems += itemId
                            codexAgentMessages.remove(itemId)
                            return hideTimelineRow(itemId, source)
                        }
                        if (method == "item/completed") {
                            codexAgentMessages.remove(itemId)
                        }
                        upsert(obj("id" to itemId, "content" to listOf(obj("type" to "text", "text" to (item.text("text") ?: "")))), "assistant", method == "item/started", null, source, turnGen)
                    }
                    "userMessage" -> upsert(item, "user", false, null, source, turnGen)
                    "reasoning", "plan" -> {
                        val id = item.requiredText("id")
                        if (!RemoteBodyVisibility.allowsAssistantBody(params) || !RemoteBodyVisibility.allowsAssistantBody(item)) {
                            hiddenCodexItems += id
                            codexContent.remove(id)
                            return hideTimelineRow(id, source)
                        }
                        val completeText = codexItemText(item)
                        val existingKey = codexContent[id]?.firstReasoningKey() ?: "content:0"
                        val content = if (completeText != null) {
                            // 完整条目是该 item 的权威快照，替换增量内容并继承原思考块 key，避免 UI stepKey 突变。
                            AssistantContent().also { snapshot ->
                                snapshot.append(existingKey, "reasoning", completeText)
                                codexContent[id] = snapshot
                            }
                        } else codexContent.getOrPut(id) { AssistantContent() }
                        if (method == "item/completed") content.finish()
                        upsertContent(id, content, source, method == "item/started", explicitGeneration = turnGen)
                    }
                    in CODEX_TOOL_ITEM_TYPES ->
                        codexToolItem(item, method == "item/completed", source, explicitTurn(params) ?: turnGen, params)
                    else -> emptyList()
                }
            }
            "cursor/update_todos" -> if (source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)) {
                quickControl.acpTasks(params.at("update") ?: params, source.quickControlReplay)
            }
            "session/update" -> {
                val update = params.at("update") ?: params
                when (update.text("sessionUpdate") ?: update.text("type")) {
                    "plan", "cursor/update_todos" -> if (source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)) {
                        quickControl.acpTasks(update, source.quickControlReplay)
                    }
                    "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought" -> {
                        val content = update.at("content")
                        if (!RemoteBodyVisibility.allowsAssistantBody(params) || !RemoteBodyVisibility.allowsAssistantBody(update) ||
                            (content != null && !RemoteBodyVisibility.allowsAssistantBody(content))) return emptyList()
                        if (content != null && content.text("type") != "text" && content !is JsonValue.JString) return emptyList()
                        val textDelta = content?.text("text") ?: (content as? JsonValue.JString)?.value
                            ?: update.text("delta") ?: update.text("text") ?: return emptyList()
                        val msgId = ensureAcpAssistantMessage(source)
                        val kind = if ((update.text("sessionUpdate") ?: update.text("type")) in setOf("agent_thought_chunk", "agent_thought")) "reasoning" else "text"
                        acpContent.append(kind, textDelta)
                        acpTurnHadContent = true
                        if (!source.historical) generationState = GenerationState.RUNNING
                        return upsertContent(
                            id = msgId,
                            content = acpContent,
                            source = source,
                            streaming = !source.historical,
                            messageTimestamp = acpMessageTimestamp,
                            explicitOrder = acpMessageOrder,
                        )
                    }
                    "user_message_chunk" -> {
                        if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(update)) return emptyList()
                        val messageId = update.text("messageId")?.takeIf { it.isNotBlank() }
                        val finalizedEvents = if (source.historical && acpTurnHadContent && acpMessageId != null &&
                            (messageId == null || messageId != lastAcpHistoricalUserId)) {
                            val previousId = requireNotNull(acpMessageId)
                            val previousContent = acpContent
                            val previousTime = acpMessageTimestamp
                            val previousOrder = acpMessageOrder
                            previousContent.finish(terminalToolsAsUnknown = true)
                            resetAcpTurnContent()
                            upsertContent(
                                id = previousId,
                                content = previousContent,
                                source = source,
                                streaming = false,
                                messageTimestamp = previousTime,
                                explicitOrder = previousOrder,
                            )
                        } else emptyList()
                        if (source.historical) lastAcpHistoricalUserId = messageId
                        val chunk = visibleAcpUserBlock(params, update) ?: return finalizedEvents
                        // 只合并后端明确标为同一消息的分片；旧协议缺少身份时不能猜测消息边界。
                        val id = messageId?.let { "remote-acp-user:message:$it" } ?: nextAcpId("remote-acp-user")
                        // ACP 无轮次 ID 的流以新用户输入为下一轮边界，同一条用户消息的迟到分片不能重开上一轮。
                        if (!source.historical && generationState == GenerationState.FAILED && id !in rows) {
                            ensureAcpLiveGeneration()
                            generationState = GenerationState.RUNNING
                        }
                        val content = if (messageId != null) {
                            acpUserContent.getOrPut(id) { mutableListOf() }.apply { add(chunk) }
                        } else listOf(chunk)
                        return finalizedEvents + upsert(obj("id" to id, "content" to content), "user", false, null, source,
                            messageTimestamp = rows[id]?.timestamp?.takeIf { it > 0L } ?: source.time)
                    }
                    "tool_call", "tool_call_update" -> {
                        if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(update)) return emptyList()
                        val updateKind = update.text("sessionUpdate") ?: update.text("type")
                        val isUpdate = updateKind == "tool_call_update"
                        val extractedId = extractToolCallId(update, allowRecordIdFallback = true)
                        val statusText = update.text("status")?.lowercase()
                        val completed = isToolBlockCompleted(update) || statusText in TERMINAL_TOOL_STATUSES
                        val activeGen = toolTurn
                        if (isUpdate) {
                            val canonicalId = extractedId ?: return emptyList()
                            val existing = knownTools[canonicalId]
                            if (existing != null) {
                                val updated = parseToolBlockStep(
                                    block = update,
                                    fallbackId = canonicalId,
                                    completed = completed,
                                    source = source,
                                    sourceMessageId = existing.sourceMessageId,
                                    orderSeq = existing.orderSequence ?: allocateOrder(null, historical = source.historical),
                                )
                                knownTools[canonicalId] = updated
                                val ownerId = toolOwnerMessageId[canonicalId]
                                if (ownerId != null && ownerId != acpMessageId) {
                                    return listOfNotNull(applyToolUpdateToOwnerRow(updated, source))
                                }
                                val msgId = ownerId ?: ensureAcpAssistantMessage(source)
                                val merged = acpContent.upsertTool(updated)
                                knownTools[merged.stepId] = merged
                                toolOwnerMessageId[merged.stepId] = msgId
                                if (activeGen != null) toolGenerationByCallId.putIfAbsent(merged.stepId, activeGen)
                                acpTurnHadContent = true
                                if (!source.historical) generationState = GenerationState.RUNNING
                                return upsertContent(
                                    id = msgId,
                                    content = acpContent,
                                    source = source,
                                    streaming = !source.historical,
                                    messageTimestamp = acpMessageTimestamp,
                                    explicitOrder = acpMessageOrder,
                                )
                            }
                            if (ToolCallPairing.isPlaceholderToolName(extractToolName(update, allowGenericFallback = false))) {
                                // 尚未收到对应 tool_call 且缺少真实工具定义的裸 tool_call_update：先按 ID 缓冲，绝不造孤立 [tool] 卡。
                                bufferAcpToolUpdate(update, canonicalId, source)
                                return emptyList()
                            }
                        }
                        val eventId = extractedId ?: return emptyList()
                        if (!isUpdate && !source.historical) {
                            unclaimedAcpResults.remove(eventId)?.let { pending ->
                                bufferPendingToolResult(eventId, pending.output, pending.failed, pending.status, pending.occurredAt,
                                    fileChanges = pending.fileChanges)
                            }
                        }
                        val msgId = ensureAcpAssistantMessage(source)
                        val rawStep = applyBufferedResultToCall(
                            parseToolBlockStep(
                                block = update,
                                fallbackId = eventId,
                                completed = completed,
                                source = source,
                                sourceMessageId = msgId,
                                orderSeq = knownTools[eventId]?.orderSequence ?: allocateOrder(null, historical = source.historical),
                            ),
                        )
                        val merged = acpContent.upsertTool(rawStep)
                        knownTools[merged.stepId] = merged
                        toolOwnerMessageId[merged.stepId] = msgId
                        if (activeGen != null) toolGenerationByCallId.putIfAbsent(merged.stepId, activeGen)
                        acpTurnHadContent = true
                        if (!source.historical) generationState = GenerationState.RUNNING
                        return upsertContent(
                            id = msgId,
                            content = acpContent,
                            source = source,
                            streaming = !source.historical,
                            messageTimestamp = acpMessageTimestamp,
                            explicitOrder = acpMessageOrder,
                        )
                    }
                    "session_info_update" -> update.text("title")?.let { rawTitle ->
                        val cleanTitle = ContextInjectionFilter.sanitizeTitleText(rawTitle)
                        if (cleanTitle.isEmpty()) return emptyList()
                        return listOf(VerifiedConversationEvent.TitleUpdated(source.id("title:${nextRevision()}"), source.time, ConversationId(sessionId), cleanTitle))
                    }
                    "prompt_completed", "prompt_failed" -> {
                        val recovered = recoverAcpCatchUp(update.array("catchUp").orEmpty(), source)
                        val stopReason = update.text("stopReason")
                        val state = when {
                            update.text("sessionUpdate") == "prompt_failed" || stopReason == "error" -> GenerationState.FAILED
                            stopReason == "cancelled" -> GenerationState.CANCELLED
                            stopReason in setOf("end_turn", "max_tokens", "max_turn_requests", "refusal") -> GenerationState.COMPLETED
                            else -> GenerationState.OUTCOME_UNKNOWN
                        }
                        val failure = if (state == GenerationState.FAILED) remoteConversationFailure(update) else null
                        val explicitId = update.nonBlankText("turnId") ?: params.nonBlankText("turnId")
                        if (source.historical) {
                            val ended = explicitId ?: acpMessageId ?: historicalTurnId
                            return recovered + finalizeStreaming("turn-end:${++liveSequence}", source) +
                                (ended?.let { recordTerminal(it, state, source, failure) } ?: emptyList())
                        }
                        val previousGeneration = generationId
                        val request = update.nonBlankText("clientRequestId")?.let { "request:$it" }
                        if (explicitId != null && request != null && request == submittedGenerationId && request == previousGeneration) {
                            bindSubmittedGeneration(request, explicitId)
                        }
                        val terminalId = explicitId ?: generationId ?: acpMessageId ?: nextAcpId("acp-turn")
                        if (generationId == null) generationId = terminalId
                        val diagnostic = recordTerminal(terminalId, state, source, failure)
                        if (resolveGeneration(terminalId) != generationId) return recovered + diagnostic
                        unclaimedAcpResults.clear()
                        return recovered + finalizeStreaming("turn-end:${++liveSequence}", source, previousGeneration) + diagnostic
                    }
                }
            }
        }
        return emptyList()
    }

    private fun identifiedAcpUserChunk(frame: JsonValue): Pair<String, JsonValue>? {
        if (frame.text("method") != "session/update") return null
        val params = frame.at("params") ?: return null
        if (params.text("threadId")?.let { it != nativeSessionId } == true || params.text("sessionId")?.let { it != nativeSessionId } == true) return null
        val update = params.at("update") ?: params
        if ((update.text("sessionUpdate") ?: update.text("type")) != "user_message_chunk") return null
        val messageId = update.text("messageId")?.takeIf { it.isNotBlank() } ?: return null
        val content = visibleAcpUserBlock(params, update) ?: return null
        return "remote-acp-user:message:$messageId" to content
    }

    private fun visibleAcpUserBlock(params: JsonValue, update: JsonValue): JsonValue? {
        if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(update)) return null
        return update.at("content")?.takeIf { RemoteBodyVisibility.allowsUserBlock(it, inheritsHumanSource = false) }
    }

    private fun hideTimelineRow(
        id: String,
        source: Source,
        mayBeArchived: Boolean = false,
        retractLiveBody: Boolean = false,
    ): List<VerifiedConversationEvent> {
        if (source.historical && rowHistorical[id] == false && !retractLiveBody) return emptyList()
        liveContent.remove(id)
        // 历史分页和带原生消息身份的明确隐藏帧都可能指向当前投影尚未加载的存档。
        if (rows.remove(id) == null && !source.historical && !mayBeArchived) return emptyList()
        rowHistorical.remove(id)
        return listOf(VerifiedConversationEvent.TimelineTombstoned(
            source.id("hide-message:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
            projectionOnly = true,
        ))
    }

    private fun codexFrameItemId(params: JsonValue): String? =
        params.nonBlankText("itemId") ?: params.nonBlankText("item_id")

    private fun codexToolEventId(turnId: String?, id: String, phase: String, revision: Long): String =
        "codex-tool:$sessionId:${turnId.orEmpty()}:$phase:$id:$revision"

    private fun codexToolProgress(method: String, params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (RemoteBodyVisibility.isHidden(params)) return emptyList()
        val turnId = explicitTurn(params) ?: if (source.historical) historicalTurnId else generationId
        if (!source.historical && turnId?.let(::terminal) != null) return emptyList()
        val itemId = codexFrameItemId(params)
        if (itemId in hiddenCodexItems) return emptyList()
        val explicitCallId = extractToolCallId(params, allowRecordIdFallback = false)
        if (itemId != null && explicitCallId != null && !bindCodexToolIds(itemId, explicitCallId)) return emptyList()
        val callId = (explicitCallId ?: itemId)?.let(::canonicalToolId) ?: return emptyList()
        if (callId in hiddenToolCallIds) return emptyList()
        val existing = knownTools[callId]
        val pending = pendingResults[callId]
        if (existing?.status?.let(ToolCallPairing::isTerminalStatus) == true ||
            pending?.status?.let(ToolCallPairing::isTerminalStatus) == true
        ) return emptyList()

        val updated = if (method == "item/fileChange/patchUpdated") {
            val changes = params.at("changes") as? JsonValue.JArray ?: return emptyList()
            codexFileChanges[callId] = changes
            existing?.copy(
                arguments = Json.canonical(changes),
                fileChanges = RemoteFileChangeExtractor.codexChanges(changes.items, existing.stepId),
                revision = nextRevision(),
            ) ?: return emptyList()
        } else {
            val delta = params.text("delta") ?: params.text("message") ?: params.text("text") ?: return emptyList()
            if (delta.isEmpty()) return emptyList()
            val previous = (existing?.output ?: pending?.output).orEmpty()
            val separator = if (method == "item/mcpToolCall/progress" && previous.isNotEmpty()) "\n" else ""
            val output = previous + separator + delta
            if (existing == null) {
                bufferPendingToolResult(callId, output, failed = false, status = NativeExecutionStatus.RUNNING, occurredAt = source.time)
                return emptyList()
            }
            existing.copy(output = output, revision = nextRevision())
        }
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

    private fun codexTurnToolResults(turn: JsonValue, turnId: String, source: Source): List<VerifiedConversationEvent> {
        val items = turn.array("items").orEmpty().filter { item ->
            item.text("type") in CODEX_TOOL_ITEM_TYPES && !isHiddenCodexToolItem(item) &&
                (!source.historical || item.text("type") == "fileChange" || item.text("type") in CODEX_TEAM_ITEM_TYPES ||
                    item.text("type") in CODEX_FUNCTION_CALL_TYPES && item.text("name") == "apply_patch") &&
                explicitTurn(item)?.let { !matchesTurnIdentity(it, turnId) } != true
        }
        val resultIds = items.asSequence().filter { it.text("type") in CODEX_FUNCTION_RESULT_TYPES }
            .flatMap { item ->
                (extractToolCallIdsForDurableEvent("tool/result", item) +
                    listOfNotNull(codexFrameItemId(item)?.takeUnless { it == item.nonBlankText("id") })).asSequence()
            }.map(::canonicalToolId).filterNot { it in hiddenToolCallIds }.toSet()
        return items.flatMap { item ->
            val type = item.text("type")
            val running = item.text("status")?.lowercase() in NON_TERMINAL_TOOL_STATUSES
            val bareResult = type in CODEX_FUNCTION_RESULT_TYPES
            val completed = !running && (bareResult || isToolBlockCompleted(item) ||
                (type == "dynamicToolCall" && item.flag("success") != null))
            val ids = listOfNotNull(extractToolCallId(item, allowRecordIdFallback = false), item.nonBlankText("id"))
                .map(::canonicalToolId)
            val paired = type in CODEX_FUNCTION_CALL_TYPES && ids.any { id ->
                id in resultIds || pendingResults[id]?.status?.let(ToolCallPairing::isTerminalStatus) == true
            }
            // 终帧可以补漏收的调用或更新文件列表。无完成依据时由既有回合终态显示为未知。
            val fileSnapshot = type == "fileChange" && item.array("changes") != null
            val runningSnapshot = running && !bareResult && ids.none { it in knownTools }
            if (completed || paired || runningSnapshot || fileSnapshot) {
                codexToolItem(item, completed, source, turnId)
            } else {
                projectCodexTeam(item, source)
                emptyList()
            }
        }
    }

    private fun isHiddenCodexToolItem(item: JsonValue): Boolean =
        item.nonBlankText("id") in hiddenCodexItems || RemoteBodyVisibility.isHidden(item) || isHiddenProtocolToolPayload(item)

    private fun codexFileChangeSummary(changes: JsonValue.JArray): String? = changes.items.mapNotNull { change ->
        val path = change.nonBlankText("path") ?: return@mapNotNull null
        val kind = change.nonBlankText("kind") ?: change.at("kind")?.nonBlankText("type")
        listOfNotNull(kind, path).joinToString(" ")
    }.joinToString("\n").takeIf { it.isNotEmpty() }

    private fun codexToolItem(
        item: JsonValue,
        completed: Boolean,
        source: Source,
        turnId: String?,
        params: JsonValue? = null,
    ): List<VerifiedConversationEvent> {
        if (item !is JsonValue.JObject || isHiddenCodexToolItem(item)) return emptyList()
        val type = item.text("type")
        val bareResult = type in CODEX_FUNCTION_RESULT_TYPES
        val itemId = item.nonBlankText("id")
        val frameItemId = params?.let(::codexFrameItemId)
        val referenceId = if (bareResult) (codexFrameItemId(item) ?: frameItemId)?.takeUnless { it == itemId }
            else itemId ?: frameItemId
        if (itemId in hiddenCodexItems || referenceId in hiddenCodexItems) return emptyList()
        val itemCallId = extractToolCallId(item, allowRecordIdFallback = false)
        val resultCallId = if (bareResult) extractToolCallIdsForDurableEvent("tool/result", item).singleOrNull() else null
        val callId = resultCallId ?: itemCallId ?: params?.let { extractToolCallId(it, allowRecordIdFallback = false) }
        if (referenceId != null && callId != null && !bindCodexToolIds(referenceId, callId)) return emptyList()
        // 独立结果项的 id 标识结果本身。只用明确的调用或条目引用配对。
        val pairingId = callId ?: referenceId
        if (!bareResult && pairingId == null) return emptyList()
        projectCodexTeam(item, source)
        val overrides = buildMap {
            if (itemCallId == null && pairingId != null && (bareResult || callId != null)) put("callId", JsonValue.JString(pairingId))
            if (!bareResult && itemId == null && referenceId != null) put("id", JsonValue.JString(referenceId))
            if (type == "dynamicToolCall" && item.flag("success") == false ||
                type == "mcpToolCall" && item.at("result")?.flag("isError") == true
            ) put("isError", JsonValue.JBool(true))
            if (type == "fileChange" && pairingId != null) {
                val canonical = canonicalToolId(pairingId)
                val itemChanges = item.at("changes") as? JsonValue.JArray
                val changes = itemChanges ?: codexFileChanges[canonical]
                if (itemChanges == null && changes != null) put("changes", changes)
                if (completed) {
                    codexFileChanges.remove(canonical)
                    if (changes != null && extractToolOutput(item, includeDataField = true) == null &&
                        knownTools[canonical]?.output.isNullOrEmpty() && pendingResults[canonical]?.output.isNullOrEmpty()
                    ) codexFileChangeSummary(changes)?.let { put("output", JsonValue.JString(it)) }
                }
            }
        }
        val normalized = if (overrides.isEmpty()) item else JsonValue.JObject((item.fields.toMap() + overrides).toList())
        val identity = itemId ?: pairingId ?: "result"
        // 独立结果可以在内容块里携带配对键，由通用结果解析继续处理。
        val eventId = if (source.historical) identity else
            codexToolEventId(turnId, identity, if (completed) "completed" else "started", nextRevision())
        val settled = when {
            bareResult -> true
            type in CODEX_FUNCTION_CALL_TYPES -> isToolBlockCompleted(normalized)
            else -> completed
        }
        return execution(normalized, eventId, source, completed = settled, explicitTurn = turnId, isBareResult = bareResult)
    }

    private fun projectCodexTeam(item: JsonValue, source: Source) {
        if (backend == "codex" && source.projectQuickControl && item.text("type") in CODEX_TEAM_ITEM_TYPES) {
            quickControl.codexTeam(item, source.quickControlReplay)
        }
    }

    private fun isAcpToolCatchUpFrame(frame: JsonValue): Boolean {
        if (frame.text("method") != "session/update") return false
        val params = frame.at("params") ?: return false
        if (params.text("threadId")?.let { it != nativeSessionId } == true || params.text("sessionId")?.let { it != nativeSessionId } == true) return false
        val update = params.at("update") ?: params
        val kind = update.text("sessionUpdate") ?: update.text("type")
        if (kind == "tool_call_update") return true
        if (kind == "tool_call") {
            val callId = extractToolCallId(update, allowRecordIdFallback = true)
            return callId == null || callId !in knownTools || isToolBlockCompleted(update)
        }
        return false
    }

    private fun recoverAcpCatchUp(frames: List<JsonValue>, source: Source): List<VerifiedConversationEvent> {
        val flushedHistory = if (!source.historical && acpMessageId?.startsWith("history-acp:") == true) {
            flushTrailingHistoricalAcpTurn(Source(historical = true, time = acpMessageTimestamp))
        } else emptyList()
        val users = linkedMapOf<String, MutableList<JsonValue>>()
        frames.forEach { frame -> identifiedAcpUserChunk(frame)?.let { (id, chunk) ->
            users.getOrPut(id) { mutableListOf() }.add(chunk)
        } }
        val recoverOtherContent = !acpTurnHadContent
        if (recoverOtherContent && frames.isNotEmpty()) resetAcpTurnContent()
        // 补帧沿用原事件的事实投影，只把展示来源标为快照。
        val catchUpSource = source.copy(catchUpReplay = true)
        return flushedHistory + frames.flatMap { frame ->
            val user = identifiedAcpUserChunk(frame)
            if (user != null) {
                val (id, _) = user
                val snapshot = users.remove(id) ?: return@flatMap emptyList()
                val known = acpUserContent[id].orEmpty()
                // 补帧可能被截断；仅在按顺序包含全部已收分片时替换，避免丢失已知正文。
                var included = 0
                snapshot.forEach { chunk -> if (included < known.size && chunk == known[included]) included++ }
                if (included != known.size) return@flatMap emptyList()
                acpUserContent[id] = snapshot
                upsert(obj("id" to id, "content" to snapshot), "user", false, null, catchUpSource,
                    messageTimestamp = rows[id]?.timestamp?.takeIf { it > 0L } ?: source.time)
            } else if (recoverOtherContent || isAcpToolCatchUpFrame(frame) || frame.isAcpTaskUpdate()) {
                // 即使本轮已收到部分正文/工具开始帧，仍须回放补帧中的 tool_call_update 与终态工具结果，防止误判为未返回结果。
                accept(frame, source.historical, source.time, catchUpReplay = true, projectQuickControl = source.projectQuickControl)
            } else emptyList()
        }
    }

    private fun finalizeStreaming(
        eventId: String,
        source: Source,
        previousGeneration: String? = generationId,
    ): List<VerifiedConversationEvent> {
        resetAcpTurnContent()
        return rows.values.filter {
            it.state == "STREAMING" && (it.generationId == generationId || it.generationId == previousGeneration)
        }.mapNotNull { message ->
            val content = liveContent.remove(message.id)
            val completed = generationState == GenerationState.COMPLETED
            content?.finish(completeReasoningAndText = completed, terminalToolsAsUnknown = true)
            val rawCandidateParts = content?.toRawParts() ?: (message.rawParts ?: message.parts)
            val role = ContextInjectionFilter.contentSanitizationRole(message.sender)
            val rawTimelineSteps = content?.toTimelineSteps(streaming = !completed)
            val rawReasoning = rawTimelineSteps?.toMessageReasonings()
            val sanitized = ContextInjectionFilter.sanitizeParts(
                parts = rawCandidateParts,
                role = role,
                streaming = !completed,
                reasoning = rawReasoning.orEmpty(),
                timelineSteps = rawTimelineSteps.orEmpty(),
            )
            val newParts = sanitized.parts
            val newTimelineSteps = if (rawTimelineSteps != null) {
                sanitized.timelineSteps
            } else {
                val settledSteps = message.timelineSteps.map { step ->
                    when (step) {
                        is ExecutionTimelineStep.ThinkingStep ->
                            if (completed) step.copy(complete = true) else step
                        is ExecutionTimelineStep.ToolCallStep ->
                            if (step.step.status == NativeExecutionStatus.RUNNING) {
                                step.copy(step = step.step.copy(status = NativeExecutionStatus.UNKNOWN))
                            } else step
                    }
                }
                ContextInjectionFilter.rebaseTimelineStepsOnProjection(
                    message = message.copy(timelineSteps = settledSteps),
                    targetParts = newParts,
                    role = role,
                    streaming = !completed,
                )
            }
            val newReasoning = if (rawReasoning != null) {
                sanitized.reasoning
            } else if (newTimelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }) {
                newTimelineSteps.filterIsInstance<ExecutionTimelineStep.ThinkingStep>()
                    .map { MessageReasoning(it.stepId, it.text, it.bodyOffset, it.complete) }
            } else {
                val completedReasoning = message.reasoning.map { if (completed) it.copy(complete = true) else it }
                ContextInjectionFilter.rebaseReasoningOnProjection(
                    message = message.copy(reasoning = completedReasoning),
                    targetParts = newParts,
                    role = role,
                    streaming = !completed,
                )
            }
            val newExecutionSteps = mergeDerivedExecutionSteps(
                timelineSteps = newTimelineSteps,
                existingSteps = message.executionSteps.map { step ->
                    if (step.status == NativeExecutionStatus.RUNNING) step.copy(status = NativeExecutionStatus.UNKNOWN) else step
                },
            )
            val sanitizedText = newParts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
            val hasAttachments = newParts.any { it is MessagePart.Attachment }
            val hasSteps = newExecutionSteps.isNotEmpty() || newTimelineSteps.any { it is ExecutionTimelineStep.ToolCallStep }
            val hasReasoning = newReasoning.isNotEmpty() || newTimelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }
            if (ContextInjectionFilter.shouldDropMessage(
                    text = sanitizedText,
                    hasAttachments = hasAttachments,
                    hasSteps = hasSteps,
                    hasReasoning = hasReasoning,
                    isMeta = message.isMeta,
                    sender = message.sender,
                    visibility = message.visibility,
                    messageType = message.messageType,
                )
            ) {
                rows.remove(message.id)
                return@mapNotNull null
            }
            val confirmed = message.copy(
                state = "CONFIRMED",
                contentRevision = nextRevision(),
                parts = newParts,
                reasoning = newReasoning,
                executionSteps = newExecutionSteps,
                timelineSteps = newTimelineSteps,
                generationId = message.generationId ?: generationId,
                rawParts = null,
            )
            rows[message.id] = confirmed
            VerifiedConversationEvent.TimelineUpsert(source.id("$eventId:${message.id}"), source.time, revision, confirmed)
        }
    }

    private fun upsertContent(
        id: String,
        content: AssistantContent,
        source: Source,
        streaming: Boolean = true,
        messageTimestamp: Long = source.time,
        explicitOrder: Long? = null,
        explicitGeneration: String? = null,
        presentationOrigin: StreamPresentationOrigin =
            if (streaming) source.presentationOrigin else StreamPresentationOrigin.SNAPSHOT,
    ): List<VerifiedConversationEvent> {
        if (streaming) liveContent[id] = content else liveContent.remove(id)
        val previous = rows[id]
        val rowOrder = explicitOrder ?: rowOrderSequences.getOrPut(id) { allocateOrder(null, historical = source.historical) }
        val effectiveTimestamp = previous?.timestamp?.takeIf { it > 0L } ?: messageTimestamp
        val rawCandidateParts = content.toRawParts()
        val rawTimelineSteps = content.toTimelineSteps(streaming = streaming)
        val rawReasoning = rawTimelineSteps.toMessageReasonings()
        val sanitizedResult = ContextInjectionFilter.sanitizeParts(
            parts = rawCandidateParts,
            role = ContextInjectionFilter.SenderRole.ASSISTANT,
            streaming = streaming,
            reasoning = rawReasoning,
            timelineSteps = rawTimelineSteps,
        )
        val parts = sanitizedResult.parts
        val timelineSteps = sanitizedResult.timelineSteps
        val reasoningList = sanitizedResult.reasoning
        val previouslyDerivedIds = previous?.timelineSteps.orEmpty()
            .filterIsInstance<ExecutionTimelineStep.ToolCallStep>().mapTo(hashSetOf()) { it.stepId }
        val executionSteps = mergeDerivedExecutionSteps(timelineSteps,
            previous?.executionSteps.orEmpty().filterNot { it.stepId in previouslyDerivedIds })
        val hasAttachments = parts.any { it is MessagePart.Attachment }
        val hasSteps = executionSteps.isNotEmpty() || timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep }
        val hasReasoning = reasoningList.isNotEmpty() || timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }
        val sanitizedText = parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
        if (ContextInjectionFilter.shouldDropMessage(
                text = sanitizedText,
                hasAttachments = hasAttachments,
                hasSteps = hasSteps,
                hasReasoning = hasReasoning,
                isMeta = false,
                sender = "assistant",
                visibility = null,
                messageType = null,
            )
        ) {
            val hadRow = rows.containsKey(id)
            rows.remove(id)
            rowHistorical.remove(id)
            rowSequences.remove(id)
            return if (hadRow) {
                listOf(VerifiedConversationEvent.TimelineTombstoned(
                    eventId = source.id("empty-tombstone:$id:${nextRevision()}"),
                    occurredAt = source.time,
                    messageId = id,
                    revision = revision,
                    conversationId = ConversationId(sessionId),
                    projectionOnly = true,
                ))
            } else emptyList()
        }
        val nativeGeneration = previous?.generationId ?: explicitGeneration ?: if (source.historical) historicalTurnId ?: generationId else generationId
        val row = TimelineMessage(
            id = id,
            sender = "assistant",
            parts = parts,
            timestamp = effectiveTimestamp,
            state = if (streaming) "STREAMING" else "CONFIRMED",
            conversationId = ConversationId(sessionId),
            clientMessageId = previous?.clientMessageId,
            contentRevision = nextRevision(),
            generationId = nativeGeneration,
            executionSteps = executionSteps,
            localPlaceholder = id.startsWith("remote-stream:") || id.startsWith("remote-acp-stream:"),
            reasoning = reasoningList,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            timelineSteps = timelineSteps,
            orderSequence = rowOrder,
        )
        rows[id] = row
        rowHistorical[id] = source.historical
        return listOf(VerifiedConversationEvent.TimelineUpsert(
            source.id("message:$id:$revision"),
            source.time,
            revision,
            row,
            presentationOrigin,
        ))
    }

    private data class ExtractedMessageContent(
        val parts: List<MessagePart>,
        val timelineSteps: List<ExecutionTimelineStep>,
        val updatedOwnerEvents: List<VerifiedConversationEvent>,
    )

    private fun extractMessageBlocks(
        blocks: List<JsonValue>,
        extraToolCalls: List<JsonValue>,
        streaming: Boolean,
        mediaRevision: RemoteMediaRevision,
        rowId: String,
        rowOrder: Long,
        rowGeneration: String?,
        source: Source,
    ): ExtractedMessageContent {
        val parts = mutableListOf<MessagePart>()
        val steps = mutableListOf<ExecutionTimelineStep>()
        val ownerUpdates = mutableListOf<VerifiedConversationEvent>()
        var offset = 0

        fun recordToolUseStep(block: JsonValue, fallbackId: String, orderIndex: Int) {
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
            knownTools[merged.stepId] = merged
            toolOwnerMessageId[merged.stepId] = rowId
            if (rowGeneration != null) toolGenerationByCallId[merged.stepId] = rowGeneration
            if (!rowId.startsWith("history-tool:") && oldOwner?.startsWith("history-tool:") == true) {
                val tempToolRowId = oldOwner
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

        blocks.forEachIndexed { index, block ->
            if (block is JsonValue.JString) {
                parts += MessagePart.Text(block.value)
                offset += block.value.length
                return@forEachIndexed
            }
            // 协议块级内部元数据/隐藏标记/非展示块类型直接跳过，防止混入用户或助手正文。
            if (RemoteBodyVisibility.isHidden(block, toolResult = block.text("type") in TOOL_RESULT_BLOCK_TYPES)) {
                return@forEachIndexed
            }
            when (block.text("type")) {
                in TEXT_BLOCK_TYPES -> {
                    val value = block.text("text").orEmpty()
                    parts += MessagePart.Text(value)
                    offset += value.length
                }
                in ATTACHMENT_BLOCK_TYPES -> {
                    val attachment = if (mediaReference != null) {
                        mediaReference.invoke(sessionId, block, mediaRevision)
                    } else {
                        val ref = block.text("id") ?: block.text("path") ?: block.text("url") ?: block.at("source")?.text("url")
                        ref?.let { MessagePart.Attachment(AttachmentDraftId(RemoteLocalIds.encode(it)), block.text("name").orEmpty(), block.text("mimeType").orEmpty()) }
                    }
                    if (attachment != null) parts += attachment
                }
                "reasoning", "thinking", "thought" -> {
                    val thoughtText = block.text("text")
                        ?: block.text("thinking")
                        ?: block.text("thought")
                        ?: block.text("reasoning")
                        ?: ""
                    steps += ExecutionTimelineStep.ThinkingStep(
                        stepId = block.text("id") ?: "reasoning:$index",
                        text = thoughtText,
                        bodyOffset = offset,
                        complete = !streaming || block.flag("complete") == true,
                        orderIndex = index,
                    )
                }
                in TOOL_USE_BLOCK_TYPES -> {
                    if (isHiddenProtocolToolPayload(block)) {
                        extractToolCallId(block, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
                        return@forEachIndexed
                    }
                    recordToolUseStep(block, fallbackId = "$rowId:tool:$index", orderIndex = index)
                }
                in TOOL_RESULT_BLOCK_TYPES -> {
                    if (isHiddenProtocolToolPayload(block)) return@forEachIndexed
                    val callId = extractToolCallId(block, allowRecordIdFallback = false) ?: return@forEachIndexed
                    if (callId in hiddenToolCallIds) return@forEachIndexed
                    val resultOutput = extractToolOutput(block, includeDataField = true)
                    val isFailed = isToolResultFailed(block)
                    val resultStatus = if (isFailed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
                    val existingIdx = steps.indexOfFirst { it is ExecutionTimelineStep.ToolCallStep && it.stepId == callId }
                    if (existingIdx >= 0) {
                        val old = steps[existingIdx] as ExecutionTimelineStep.ToolCallStep
                        val updated = mergeExecutionStep(
                            old.step,
                            old.step.copy(
                                output = resultOutput,
                                status = resultStatus,
                                revision = nextRevision(),
                            ),
                        )
                        knownTools[callId] = updated
                        steps[existingIdx] = old.copy(step = updated)
                    } else {
                        val previous = knownTools[callId]
                        if (previous != null) {
                            val updatedStep = mergeExecutionStep(
                                previous,
                                previous.copy(
                                    output = resultOutput,
                                    status = resultStatus,
                                    revision = nextRevision(),
                                ),
                            )
                            knownTools[callId] = updatedStep
                            applyToolUpdateToOwnerRow(updatedStep, source)?.let { ownerUpdates += it }
                        } else {
                            // 乱序/孤立 tool_result 块先按 callId 缓冲，等待对应调用到达再合并，绝不凭空造 [tool] 卡片。
                            bufferPendingToolResult(
                                callId = callId,
                                output = resultOutput,
                                failed = isFailed,
                                status = resultStatus,
                                occurredAt = source.time,
                            )
                        }
                    }
                }
            }
        }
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

    private fun upsert(value: JsonValue, fallbackRole: String, streaming: Boolean, seq: Long?, source: Source,
        messageGeneration: String? = generationId, messageTimestamp: Long = source.time,
        inheritsHumanSource: Boolean = false, confirmedClientId: ClientMessageId? = null,
        requireAssistantBlockSource: Boolean = false, inheritsAcpArchiveText: Boolean = false): List<VerifiedConversationEvent> {
        val message = value.at("message") ?: value
        val metadataObj = message.at("metadata") ?: value.at("metadata")
        // 显式保留协议层声明的发送者（含明确空字符串），并将 user/assistant 别名归一为标准角色，防止缺失发送者误默认归类为 assistant 或无法匹配本地原子
        val explicitSenderPresent = firstPresentText(
            message.text("sender"),
            message.text("role"),
            message.at("author")?.text("role"),
            message.at("author")?.text("sender"),
            value.text("sender"),
            value.text("role"),
            metadataObj?.text("role"),
            metadataObj?.text("sender"),
        )
        val role = ContextInjectionFilter.canonicalSender(explicitSenderPresent ?: fallbackRole)
        val nativeId = message.nonBlankText("id")
        val id = nativeId ?: seq?.let { "event-message:$it" } ?: throw RemoteSessionException("REMOTE_MESSAGE_ID_MISSING")
        if (persistentMessageSequence && seq != null && rowSequences[id]?.let { it > seq } == true) return emptyList()
        if (source.historical && source.historyRead == null && rowHistorical[id] == false) return emptyList()
        if (seq != null) rowSequences[id] = seq

        val rowOrder = if (seq != null) {
            rowOrderSequences[id]?.takeIf { !source.historical }
                ?: allocateOrder(seq, historical = source.historical).also { rowOrderSequences[id] = it }
        } else {
            rowOrderSequences.getOrPut(id) { allocateOrder(null, historical = source.historical) }
        }

        val blocks = message.array("content") ?: message.array("input").orEmpty()
        val visibility = firstNonBlankText(
            message.text("visibility"),
            message.text("displayVisibility"),
            value.text("visibility"),
            metadataObj?.text("visibility"),
        )
        val messageType = firstNonBlankText(
            message.text("messageType"),
            message.text("message_type"),
            message.text("kind"),
            message.text("type"),
            value.text("messageType"),
            value.text("message_type"),
            metadataObj?.text("messageType"),
            metadataObj?.text("message_type"),
            metadataObj?.text("kind"),
        )
        val isToolResultMessage = isToolResultMessage(message, role, messageType)
        if ((!isToolResultMessage && role != fallbackRole) || RemoteBodyVisibility.isHidden(value, isToolResultMessage) ||
            RemoteBodyVisibility.isHidden(message, isToolResultMessage)) {
            return hideTimelineRow(id, source, mayBeArchived = nativeId != null)
        }
        if (role == "assistant" && !isToolResultMessage &&
            (!RemoteBodyVisibility.allowsAssistantBody(value) || !RemoteBodyVisibility.allowsAssistantBody(message))) {
            return hideTimelineRow(id, source)
        }
        val clientId = confirmedClientId ?: userRequestsByItem[id] ?: rows[id]?.clientMessageId
        fun inheritsArchiveText(block: JsonValue): Boolean = inheritsAcpArchiveText && block.isPlainAcpArchiveText()
        fun hasVerifiedAssistantBlockSource(block: JsonValue): Boolean =
            RemoteBodyVisibility.hasAssistantBlockSource(block) || inheritsArchiveText(block)

        val visibleBlocks = when {
            role == "user" && !isToolResultMessage -> {
                val hasUserEnvelope = (RemoteBodyVisibility.sourceKind(message) ?: RemoteBodyVisibility.sourceKind(value)) == "user"
                blocks.filter { block ->
                    // Codex 历史把用户来源放在消息外层，结构化附件仍须经过独立媒体校验。
                    val hasStructuredUserAttachment = hasUserEnvelope && block.text("type") in ATTACHMENT_BLOCK_TYPES &&
                        block.at("attachment")?.nonBlankText("attachmentId") != null
                    RemoteBodyVisibility.allowsUserBlock(block, inheritsHumanSource || hasStructuredUserAttachment || inheritsArchiveText(block))
                }
            }
            requireAssistantBlockSource && !isToolResultMessage -> blocks.filter { block ->
                val type = block.text("type")
                type in TOOL_USE_BLOCK_TYPES || type in TOOL_RESULT_BLOCK_TYPES || type in ATTACHMENT_BLOCK_TYPES ||
                    hasVerifiedAssistantBlockSource(block)
            }
            role == "assistant" -> blocks.filter { block ->
                block.text("type") !in ASSISTANT_BODY_BLOCK_TYPES || RemoteBodyVisibility.allowsAssistantBody(block)
            }
            else -> blocks
        }
        val allowsTextFallback = blocks.isEmpty() && (role != "user" || inheritsHumanSource) && !requireAssistantBlockSource
        val extraToolCalls = if (role == "assistant") message.array("tool_calls") ?: message.array("toolCalls").orEmpty() else emptyList()
        val extracted = extractMessageBlocks(
            blocks = visibleBlocks,
            extraToolCalls = extraToolCalls,
            streaming = streaming,
            mediaRevision = RemoteMediaRevision(id, seq, source.historical, source.historyRead),
            rowId = id,
            rowOrder = rowOrder,
            rowGeneration = messageGeneration,
            source = source,
        )
        val topLevelToolUpdates = mutableListOf<VerifiedConversationEvent>()
        if (isToolResultMessage) {
            val topCallId = extractToolCallId(message, allowRecordIdFallback = false)
                ?: extractToolCallId(value, allowRecordIdFallback = false)
            if (topCallId != null) {
                val topOutput = extractToolOutput(message, includeDataField = true)
                    ?: extractToolOutput(value, includeDataField = false)
                    ?: extracted.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }.takeIf { it.isNotEmpty() }
                val isFailed = isToolResultFailed(message) || isToolResultFailed(value)
                val resultStatus = if (isFailed) NativeExecutionStatus.FAILED else NativeExecutionStatus.COMPLETED
                val existingTool = knownTools[topCallId]
                if (existingTool != null) {
                    val updated = mergeExecutionStep(
                        existingTool,
                        existingTool.copy(
                            output = topOutput,
                            status = resultStatus,
                            revision = nextRevision(),
                        ),
                    )
                    knownTools[topCallId] = updated
                    applyToolUpdateToOwnerRow(updated, source)?.let { topLevelToolUpdates += it }
                } else {
                    bufferPendingToolResult(
                        callId = topCallId,
                        output = topOutput,
                        failed = isFailed,
                        status = resultStatus,
                        occurredAt = source.time,
                    )
                }
            }
        }
        if (isToolResultMessage) return extracted.updatedOwnerEvents + topLevelToolUpdates

        val previous = rows[id]
        val rawCandidateParts = extracted.parts
            .ifEmpty {
                message.text("text")?.takeIf { allowsTextFallback }?.let { raw -> listOf(MessagePart.Text(raw)) }
                    .orEmpty()
            }
        val rawTimelineSteps = extracted.timelineSteps
        val rawReasoning = rawTimelineSteps.toMessageReasonings()
        val sanitizedResult = ContextInjectionFilter.sanitizeParts(
            parts = rawCandidateParts,
            role = ContextInjectionFilter.contentSanitizationRole(role),
            streaming = streaming,
            reasoning = rawReasoning,
            timelineSteps = rawTimelineSteps,
        )
        val executionSteps = mergeDerivedExecutionSteps(sanitizedResult.timelineSteps, previous?.executionSteps.orEmpty())
        val hasExplicitlyHiddenBody = requireAssistantBlockSource && role == "assistant" && blocks.any { block ->
            block.text("type") in ASSISTANT_BODY_BLOCK_TYPES && RemoteBodyVisibility.isHidden(block)
        }
        // 有正文块缺证时保留已验证正文。若明确撤下部分正文且无法逐块对齐，只展示本帧验证通过的内容。
        val hasUnverifiedBody = requireAssistantBlockSource && role == "assistant" && !hasExplicitlyHiddenBody && (
            rawCandidateParts.none { it is MessagePart.Text } || blocks.any { block ->
                block.text("type") in TEXT_BLOCK_TYPES && !block.text("text").isNullOrEmpty() &&
                    RemoteBodyVisibility.allowsAssistantBody(block) && !hasVerifiedAssistantBlockSource(block)
            }
        )
        val candidate = TimelineMessage(
            id, role, sanitizedResult.parts, previous?.timestamp?.takeIf { it > 0L } ?: messageTimestamp,
            if (streaming) "STREAMING" else "CONFIRMED", ConversationId(sessionId),
            clientMessageId = clientId,
            generationId = if (role == "user" && source.historical) previous?.generationId ?: messageGeneration else messageGeneration,
            executionSteps = executionSteps,
            localPlaceholder = id.startsWith("remote-stream:") || id.startsWith("remote-acp-stream:"),
            reasoning = sanitizedResult.reasoning,
            visibility = visibility,
            messageType = messageType,
            timelineSteps = sanitizedResult.timelineSteps,
            orderSequence = rowOrder,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            hasUnverifiedBody = hasUnverifiedBody,
        ).retainingVerifiedBody(previous)
        val hasAttachments = candidate.parts.any { it is MessagePart.Attachment }
        val hasSteps = candidate.hasExecutionSteps
        val sanitizedText = candidate.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

        if (ContextInjectionFilter.shouldDropMessage(
                text = sanitizedText,
                hasAttachments = hasAttachments,
                hasSteps = hasSteps,
                hasReasoning = candidate.hasReasoningSteps,
                isMeta = false,
                sender = role,
                visibility = visibility,
                messageType = messageType,
            )) {
            if (hasExplicitlyHiddenBody) {
                // 带读取代次的快照若明确撤回正文，已实时投影的同一原生消息也须撤下。
                return extracted.updatedOwnerEvents + topLevelToolUpdates + hideTimelineRow(
                    id, source, mayBeArchived = nativeId != null, retractLiveBody = source.historyRead != null,
                )
            }
            if (role == "user" || hasUnverifiedBody) {
                return listOfNotNull(confirmedClientId?.takeUnless { source.historical }
                    ?.let { userEchoAccepted(id, it, source.time) })
            }
            val hadRow = rows.containsKey(id)
            rows.remove(id)
            rowHistorical.remove(id)
            rowSequences.remove(id)
            return extracted.updatedOwnerEvents + topLevelToolUpdates + if (hadRow) {
                listOf(VerifiedConversationEvent.TimelineTombstoned(
                    eventId = source.id("empty-tombstone:$id:${nextRevision()}"),
                    occurredAt = source.time,
                    messageId = id,
                    revision = revision,
                    conversationId = ConversationId(sessionId),
                    projectionOnly = true,
                ))
            } else emptyList()
        }

        val row = candidate.copy(contentRevision = nextRevision())
        rows[id] = row
        rowHistorical[id] = source.historical
        // 先呈现持久行再撤下已被接管的临时工具行，期间由同轮同调用键去重。
        val replacedRows = extracted.updatedOwnerEvents.filterIsInstance<VerifiedConversationEvent.TimelineTombstoned>()
        return extracted.updatedOwnerEvents.filterNot { it is VerifiedConversationEvent.TimelineTombstoned } +
            topLevelToolUpdates + VerifiedConversationEvent.TimelineUpsert(
            source.id("message:$id:$revision"),
            source.time,
            revision,
            row,
            presentationOrigin = if (streaming || hasSteps) source.presentationOrigin else StreamPresentationOrigin.SNAPSHOT,
        ) + replacedRows
    }

    private fun isToolResultMessage(
        value: JsonValue,
        role: String? = value.text("role") ?: value.text("sender"),
        kind: String? = value.text("messageType") ?: value.text("message_type") ?: value.text("kind") ?: value.text("type"),
    ): Boolean = role?.lowercase() in setOf("tool", "tool_result") ||
        kind?.lowercase()?.replace('-', '_') in setOf(
            "tool_result", "toolresult", "function_result", "functionresult", "function_response", "functionresponse",
            "function_call_output", "functioncalloutput",
        )

    private fun contentText(value: JsonValue): String = value.array("content").orEmpty().mapNotNull {
        if (it.text("type") == "text" && RemoteBodyVisibility.allowsAssistantBody(it)) it.text("text") else null
    }.joinToString("")

    /** 与固定上游的 itemText/textArray 一致，完整正文优先于摘要。 */
    private fun codexItemText(item: JsonValue): String? {
        item.text("text")?.let { return it }
        item.text("content")?.let { return it }
        item.text("summary")?.let { return it }
        val content = item.array("content") ?: item.array("input")
        content?.filter(RemoteBodyVisibility::allowsAssistantBody)
            ?.mapNotNull { part -> (part as? JsonValue.JString)?.value ?: part.text("text") ?: part.text("content") }
            ?.takeIf { it.isNotEmpty() }?.let { return it.joinToString("\n") }
        return item.array("summary")?.takeIf { parts -> parts.all { it is JsonValue.JString } }
            ?.joinToString("\n") { (it as JsonValue.JString).value }
    }

    private fun extractToolValue(value: JsonValue, key: String): JsonValue? {
        val target = if (key.contains('.')) {
            val parts = key.split('.')
            var current: JsonValue? = value
            for (part in parts) {
                current = current?.at(part)
                if (current == null) break
            }
            current ?: value.at(key)
        } else {
            value.at(key)
        }
        return target?.takeUnless { it is JsonValue.JNull }
    }

    private fun extractToolString(value: JsonValue, vararg keys: String): String? {
        for (key in keys) {
            val target = extractToolValue(value, key) ?: continue
            val result = when (target) {
                is JsonValue.JString -> target.value
                is JsonValue.JObject, is JsonValue.JArray -> Json.canonical(target)
                is JsonValue.JNumber -> target.raw
                is JsonValue.JBool -> if (target.value) "true" else "false"
                is JsonValue.JNull -> null
            }
            if (result != null) return result
        }
        return null
    }

    private fun toolArgumentsNode(block: JsonValue): JsonValue? = TOOL_ARGUMENT_KEYS.firstNotNullOfOrNull { key ->
        extractToolValue(block, key)
    }

    private fun toolArgumentsObject(value: JsonValue?): JsonValue.JObject? = when (value) {
        is JsonValue.JObject -> value
        is JsonValue.JString -> try { Json.parse(value.value) as? JsonValue.JObject } catch (_: IllegalArgumentException) { null }
        else -> null
    }

    // extractToolCallId 已提升为同包顶层 internal 辅助函数，供 RemoteConversationRepository 复用。

    private fun extractToolName(value: JsonValue, allowGenericFallback: Boolean = true): String {
        val mcpServer = value.nonBlankText("server")
        val mcpTool = value.nonBlankText("tool")
        if (mcpServer != null && mcpTool != null) return "$mcpServer: $mcpTool"
        val primary = extractToolString(
            value,
            "toolName",
            "tool_name",
            "name",
            "tool",
            "title",
            "function.name",
            "toolCall.name",
            "toolCall.title",
            "tool_call.name",
        )?.trim()?.takeUnless { ToolCallPairing.isPlaceholderToolName(it) }
        if (primary != null) return primary
        val rawType = extractToolString(value, "kind", "type")?.trim()?.takeIf { it.isNotEmpty() }
        if (rawType != null && rawType !in GENERIC_TOOL_WRAPPER_TYPES && !ToolCallPairing.isPlaceholderToolName(rawType)) {
            return rawType
        }
        return if (allowGenericFallback) "tool" else ""
    }

    private fun formatTextContentNode(node: JsonValue): String? = when (node) {
        is JsonValue.JString -> node.value.takeIf { it.isNotEmpty() }
        is JsonValue.JObject -> {
            val type = node.text("type")?.lowercase()
            when {
                type in setOf("text", "input_text", "output_text", "inputtext", "outputtext") ->
                    (node.text("text") ?: node.text("value"))?.takeIf { it.isNotEmpty() }
                type in setOf("error-text", "error_text") ->
                    (node.text("value") ?: node.text("text"))?.takeIf { it.isNotEmpty() }
                type == "diff" -> node.nonBlankText("path") ?: "File change"
                type == "content" -> node.at("content")?.let(::formatTextContentNode)
                else -> null
            }
        }
        else -> null
    }

    private fun formatToolOutputValue(target: JsonValue): String? = when (target) {
        is JsonValue.JString -> target.value.takeIf { it.isNotEmpty() }
        is JsonValue.JArray -> {
            val visible = target.items.filterNot(::isHiddenToolDiff)
            if (visible.isEmpty()) {
                null
            } else {
                val extractedTexts = visible.map(::formatTextContentNode)
                if (extractedTexts.all { it != null }) {
                    extractedTexts.filterNotNull().joinToString("\n").takeIf { it.isNotEmpty() }
                } else {
                    Json.canonical(JsonValue.JArray(visible))
                }
            }
        }
        is JsonValue.JObject -> if (isHiddenToolDiff(target)) null else {
            formatTextContentNode(target)
                ?: extractMcpContentEnvelopeText(target)
                ?: Json.canonical(target)
        }
        is JsonValue.JNumber -> target.raw
        is JsonValue.JBool -> if (target.value) "true" else "false"
        is JsonValue.JNull -> null
    }

    private fun isHiddenToolDiff(node: JsonValue): Boolean = node.isToolDiffNode() && RemoteBodyVisibility.isHidden(node)

    private fun extractMcpContentEnvelopeText(obj: JsonValue.JObject): String? {
        val wrapperKeys = setOf("content", "contentItems", "content_items", "isError", "is_error", "type")
        if (obj.fields.isEmpty() || !obj.fields.all { (key, _) -> key in wrapperKeys }) return null
        val contentArray = (obj.at("contentItems") ?: obj.at("content_items") ?: obj.at("content")) as? JsonValue.JArray
            ?: return null
        if (contentArray.items.isEmpty()) return null
        val extractedTexts = contentArray.items.map(::formatTextContentNode)
        if (!extractedTexts.all { it != null }) return null
        return extractedTexts.filterNotNull().joinToString("\n").takeIf { it.isNotEmpty() }
    }

    private fun extractToolOutput(block: JsonValue, includeDataField: Boolean = false): String? {
        val outputKeys = arrayOf(
            "rawOutput",
            "raw_output",
            "aggregatedOutput",
            "aggregated_output",
            "formattedOutput",
            "formatted_output",
            "output",
            "result",
            "contentItems",
            "content_items",
            "content",
            "response",
            "error",
            "text",
            "value",
        )
        for (key in outputKeys) {
            val target = extractToolValue(block, key) ?: continue
            val formatted = formatToolOutputValue(target)
            if (formatted != null) return formatted
        }
        val stdout = extractToolValue(block, "stdout")?.let(::formatToolOutputValue)
        val stderr = extractToolValue(block, "stderr")?.let(::formatToolOutputValue)
        val combinedStd = when {
            stdout != null && stderr != null -> "$stdout\n$stderr"
            stdout != null -> stdout
            stderr != null -> stderr
            else -> null
        }
        if (combinedStd != null) return combinedStd
        if (includeDataField) {
            extractToolValue(block, "data")?.let(::formatToolOutputValue)?.let { return it }
        }
        return null
    }

    private fun isToolResultFailed(block: JsonValue): Boolean {
        if (block.flag("isError") == true || block.flag("is_error") == true) return true
        val status = block.text("status")?.lowercase()
        if (status in FAILED_TOOL_STATUSES) return true
        val exitCode = block.number("exitCode") ?: block.number("exit_code")
        if (exitCode != null && exitCode != 0L) return true
        val errorVal = block.at("error")
        if (errorVal != null && errorVal !is JsonValue.JNull) {
            when (errorVal) {
                is JsonValue.JBool -> if (errorVal.value) return true
                is JsonValue.JString -> if (errorVal.value.isNotBlank()) return true
                else -> return true
            }
        }
        return false
    }

    private fun isToolBlockCompleted(block: JsonValue): Boolean {
        val status = block.text("status")?.lowercase()
        if (status in TERMINAL_TOOL_STATUSES) return true
        if (isToolResultFailed(block)) return true
        if (status in NON_TERMINAL_TOOL_STATUSES) return false
        return extractToolOutput(block) != null
    }

    private fun parseToolBlockStep(
        block: JsonValue,
        fallbackId: String,
        completed: Boolean,
        source: Source,
        sourceMessageId: String?,
        orderSeq: Long,
    ): NativeExecutionStep {
        val id = (extractToolCallId(block, allowRecordIdFallback = true)
            ?: ToolCallPairing.normalizeCallId(fallbackId)
            ?: fallbackId).let(::canonicalToolId)
        val previous = knownTools[id]
        val extractedName = extractToolName(block, allowGenericFallback = false)
        val toolName = ToolCallPairing.chooseToolName(previous?.toolName, extractedName).asToolDisplayName()
        val rawArgs = extractToolString(block, *TOOL_ARGUMENT_KEYS)
        val arguments = ToolCallPairing.chooseArguments(previous?.arguments.orEmpty(), rawArgs.orEmpty())
        val output = ToolCallPairing.chooseOutput(previous?.output, extractToolOutput(block, includeDataField = completed))
        val rawStatus = block.text("status")?.lowercase()
        val isFailed = isToolResultFailed(block)
        val status = when {
            isFailed -> NativeExecutionStatus.FAILED
            completed || rawStatus in SUCCEEDED_TOOL_STATUSES -> NativeExecutionStatus.COMPLETED
            previous != null && ToolCallPairing.isTerminalStatus(previous.status) -> previous.status
            else -> NativeExecutionStatus.RUNNING
        }
        val input = toolArgumentsNode(block)
        val codexChanges = block.array("changes").takeIf { block.text("type") == "fileChange" }
        val files = if (codexChanges != null) {
            RemoteFileChangeExtractor.codexChanges(codexChanges, id)
        } else {
            val extracted = RemoteFileChangeExtractor.toolChanges(block, toolName, input, id)
            keepConfirmedFileEvidence(previous?.fileChanges.orEmpty(), extracted)
        }
        if (backend == "harness" && source.projectQuickControl && toolName.lowercase() in HARNESS_TODO_TOOLS &&
            status != NativeExecutionStatus.FAILED && !TurnFileChangeAggregator.isExcludedStatus(rawStatus)
        ) {
            toolArgumentsObject(input)?.let { quickControl.harnessToolTodos(it, source.quickControlReplay) }
        }
        if (backend == "codex" && source.projectQuickControl && toolName == "codex.subagent") {
            toolArgumentsObject(input)?.let { quickControl.codexTeam(it, source.quickControlReplay) }
        }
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
        return previous?.let { mergeExecutionStep(it, step) } ?: step
    }

    private fun applyToolResultBlockToContent(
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

    private fun applyToolUpdateToOwnerRow(step: NativeExecutionStep, source: Source): VerifiedConversationEvent.TimelineUpsert? {
        val ownerId = toolOwnerMessageId[step.stepId] ?: return null
        // 同步回写活跃流式缓冲，防止后续增量分片覆盖已完成/失败的工具结果。
        liveContent[ownerId]?.upsertTool(step)
        if (ownerId == acpMessageId) acpContent.upsertTool(step)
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

    private fun settleHistoricalRunningTools(
        turnId: String,
        source: Source,
        activeGenerationId: String? = null,
    ): List<VerifiedConversationEvent.TimelineUpsert> {
        val settledEvents = mutableListOf<VerifiedConversationEvent.TimelineUpsert>()
        rows.entries.toList().forEach { (id, row) ->
            if (!matchesTurnIdentity(row.generationId, turnId)) return@forEach
            if (activeGenerationId != null && matchesTurnIdentity(row.generationId, activeGenerationId)) return@forEach
            fun isProtectedActiveStep(stepId: String): Boolean = inToolTurn(row.generationId) {
                activeGenerationId != null && matchesTurnIdentity(toolGenerationByCallId[stepId], activeGenerationId)
            }
            val hasRunning = row.executionSteps.any { it.status == NativeExecutionStatus.RUNNING && !isProtectedActiveStep(it.stepId) } ||
                row.timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep && it.step.status == NativeExecutionStatus.RUNNING && !isProtectedActiveStep(it.step.stepId) }
            if (!hasRunning) return@forEach
            val settledTimeline = row.timelineSteps.map { item ->
                if (item is ExecutionTimelineStep.ToolCallStep && item.step.status == NativeExecutionStatus.RUNNING && !isProtectedActiveStep(item.step.stepId)) {
                    val settledStep = item.step.copy(status = NativeExecutionStatus.UNKNOWN, revision = nextRevision())
                    inToolTurn(row.generationId) { knownTools[settledStep.stepId] = settledStep }
                    item.copy(step = settledStep)
                } else item
            }
            val settledExec = row.executionSteps.map { step ->
                if (step.status == NativeExecutionStatus.RUNNING && !isProtectedActiveStep(step.stepId)) {
                    val settledStep = inToolTurn(row.generationId) {
                        knownTools[step.stepId]?.takeIf { it.status == NativeExecutionStatus.UNKNOWN }
                            ?: step.copy(status = NativeExecutionStatus.UNKNOWN, revision = nextRevision()).also { knownTools[it.stepId] = it }
                    }
                    settledStep
                } else step
            }
            val updatedRow = row.copy(
                contentRevision = nextRevision(),
                timelineSteps = settledTimeline,
                executionSteps = settledExec,
            )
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

    private fun applyPairedBareToolResult(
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

    private fun execution(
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
        if (isBareResult) {
            val messageNode = value.at("message")
            val contentBlocks = (messageNode?.array("content") ?: value.array("content")).orEmpty()
            val resultBlocks = contentBlocks.filter { it.text("type") in TOOL_RESULT_BLOCK_TYPES }
            val outerCallId = extractToolCallId(value, allowRecordIdFallback = false)
                ?: messageNode?.let { extractToolCallId(it, allowRecordIdFallback = false) }
            if (resultBlocks.isNotEmpty()) {
                val events = mutableListOf<VerifiedConversationEvent>()
                resultBlocks.forEachIndexed { idx, block ->
                    if (isHiddenProtocolToolPayload(block)) return@forEachIndexed
                    val blockCallId = extractToolCallId(block, allowRecordIdFallback = false)
                        ?: outerCallId.takeIf { resultBlocks.size == 1 }
                        ?: return@forEachIndexed
                    val blockOutput = extractToolOutput(block, includeDataField = true)
                        ?: if (resultBlocks.size == 1) {
                            extractToolOutput(value, includeDataField = true)
                                ?: messageNode?.let { extractToolOutput(it, includeDataField = true) }
                        } else null
                    val blockFailed = isToolResultFailed(block) ||
                        (resultBlocks.size == 1 && (isToolResultFailed(value) || messageNode?.let(::isToolResultFailed) == true))
                    val blockToolName = extractToolName(block, allowGenericFallback = false)
                        .ifBlank { if (resultBlocks.size == 1) extractToolName(value, allowGenericFallback = false) else "" }
                    val blockEventId = if (resultBlocks.size == 1) eventId else "$eventId:$idx"
                    events += applyPairedBareToolResult(
                        rawCallId = blockCallId,
                        toolName = blockToolName,
                        resultOutput = blockOutput,
                        isFailed = blockFailed,
                        eventId = blockEventId,
                        source = source,
                        explicitTurn = explicitTurn,
                    )
                }
                return events
            }
            // Issue #250：裸工具结果必须严格按明确配对 ID 回写原卡；缺少配对 ID 时直接丢弃，绝不回退事件 ID 创建新卡。
            val callId = outerCallId ?: return emptyList()
            val resultOutput = extractToolOutput(value, includeDataField = true)
                ?: messageNode?.let { extractToolOutput(it, includeDataField = true) }
            val isFailed = isToolResultFailed(value) || (messageNode?.let(::isToolResultFailed) == true)
            val toolName = extractToolName(value, allowGenericFallback = false)
                .ifBlank { messageNode?.let { extractToolName(it, allowGenericFallback = false) }.orEmpty() }
            return applyPairedBareToolResult(
                rawCallId = callId,
                toolName = toolName,
                resultOutput = resultOutput,
                isFailed = isFailed,
                eventId = eventId,
                source = source,
                explicitTurn = explicitTurn,
            )
        }
        val id = extractToolCallId(value, allowRecordIdFallback = true)?.let(::canonicalToolId) ?: return emptyList()
        if (id in hiddenToolCallIds) return emptyList()
        val previous = knownTools[id]
        val orderSeq = previous?.orderSequence ?: allocateOrder(explicitSeq, historical = source.historical)
        val parsed = applyBufferedResultToCall(
            parseToolBlockStep(
                block = value,
                fallbackId = eventId,
                completed = completed,
                source = source,
                sourceMessageId = previous?.sourceMessageId,
                orderSeq = orderSeq,
            ),
        )
        val merged = previous?.let { mergeExecutionStep(it, parsed) } ?: parsed
        knownTools[id] = merged
        val existingGen = toolGenerationByCallId[id]
        val hasAuthoritativeNativeGen = existingGen != null &&
            !ToolCallPairing.isProvisionalGenerationId(existingGen) &&
            !isNumericTurnId(existingGen)
        val recordedTurn = explicitTurn ?: historicalTurnId.takeIf { source.historical }
        if (hasAuthoritativeNativeGen) alignHistoricalTurnWithActive(recordedTurn, existingGen)
        val mappedExplicitTurn = canonicalHistoricalTurnId(explicitTurn)
        val mappedHistoricalTurn = canonicalHistoricalTurnId(historicalTurnId)
        val resolvedTurn = when {
            hasAuthoritativeNativeGen -> existingGen
            mappedExplicitTurn != null -> mappedExplicitTurn
            existingGen != null -> existingGen
            else -> if (source.historical) mappedHistoricalTurn else generationId
        }
        if (resolvedTurn != null) toolGenerationByCallId[id] = resolvedTurn
        val events = mutableListOf<VerifiedConversationEvent>()
        val ownerUpdate = applyToolUpdateToOwnerRow(merged, source)
        if (ownerUpdate != null) {
            events += ownerUpdate
            return events
        } else if (source.historical) {
            val baseId = "history-tool:$id"
            val rowId = if (toolTurn != null && rows[baseId]?.generationId?.let { !matchesTurnIdentity(it, toolTurn) } == true) {
                "history-tool:${toolTurn?.length}:$toolTurn:$id"
            } else baseId
            val existingRow = rows[rowId]
            val rowOrder = existingRow?.orderSequence ?: merged.orderSequence ?: orderSeq
            val rowTime = existingRow?.timestamp?.takeIf { it > 0L } ?: merged.occurredAt ?: source.time
            val existingRowGen = existingRow?.generationId
            val turnGen = when {
                hasAuthoritativeNativeGen -> existingGen!!
                existingRowGen != null && !isNumericTurnId(existingRowGen) -> existingRowGen
                resolvedTurn != null -> resolvedTurn
                else -> existingRowGen ?: mappedExplicitTurn ?: mappedHistoricalTurn ?: "history-turn:$sessionId"
            }
            val rowStep = merged.copy(sourceMessageId = rowId, orderSequence = rowOrder, occurredAt = rowTime)
            knownTools[id] = rowStep
            toolOwnerMessageId[id] = rowId
            toolGenerationByCallId[id] = turnGen
            val row = TimelineMessage(
                id = rowId,
                sender = "assistant",
                parts = emptyList(),
                timestamp = rowTime,
                state = "CONFIRMED",
                conversationId = ConversationId(sessionId),
                contentRevision = nextRevision(),
                generationId = turnGen,
                executionSteps = listOf(rowStep),
                timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(rowStep, bodyOffset = 0, orderIndex = 0)),
                orderSequence = rowOrder,
            )
            rows[rowId] = row
            rowHistorical[rowId] = true
            rowOrderSequences[rowId] = rowOrder
            events += VerifiedConversationEvent.TimelineUpsert(
                eventId = source.id("history-tool:$id:$revision"),
                occurredAt = source.time,
                revision = revision,
                message = row,
                presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
            )
            return events
        }
        val eventGeneration = toolGenerationByCallId[id] ?: mappedExplicitTurn ?: generationId ?: "remote-execution:$sessionId"
        events += VerifiedConversationEvent.ExecutionStepsUpdated(
            source.id(eventId), source.time, ConversationId(sessionId),
            eventGeneration, nextRevision(), listOf(knownTools.getValue(id)),
            presentationOrigin = source.presentationOrigin,
        )
        return events
    }

    private fun firstPresentText(vararg candidates: String?): String? {
        for (candidate in candidates) {
            if (candidate != null) return candidate.trim()
        }
        return null
    }

    private fun firstNonBlankText(vararg candidates: String?): String? {
        for (candidate in candidates) {
            val trimmed = candidate?.trim()
            if (!trimmed.isNullOrEmpty()) return trimmed
        }
        return null
    }

}

private val ATTACHMENT_BLOCK_TYPES = setOf("image", "file")
private val TEXT_BLOCK_TYPES = setOf("text", "input_text", "output_text")
private val ASSISTANT_BODY_BLOCK_TYPES = TEXT_BLOCK_TYPES + setOf("reasoning", "thinking", "thought")
private val ASSISTANT_BODY_DELTA_TYPES = setOf("text-delta", "reasoning-delta", "thinking-delta", "thought-delta")

private val TOOL_USE_BLOCK_TYPES = setOf(
    "tool_use",
    "tool_call",
    "toolCall",
    "tool-call",
    "function_call",
    "functionCall",
)

/** 固定版 Codex ThreadItem 中能够提供可见执行步骤的类型。 */
private val CODEX_EXECUTION_ITEM_TYPES = setOf(
    "commandExecution", "mcpToolCall", "dynamicToolCall", "fileChange", "collabAgentToolCall",
    "subAgentActivity", "webSearch", "imageView", "imageGeneration", "sleep", "enteredReviewMode", "exitedReviewMode",
)

private val CODEX_FUNCTION_CALL_TYPES = setOf("functionCall", "function_call")
private val CODEX_FUNCTION_RESULT_TYPES = setOf("functionCallOutput", "function_call_output")
private val CODEX_TOOL_ITEM_TYPES = CODEX_EXECUTION_ITEM_TYPES + CODEX_FUNCTION_CALL_TYPES + CODEX_FUNCTION_RESULT_TYPES
private val CODEX_TEAM_ITEM_TYPES = setOf("collabAgentToolCall", "subAgentActivity")
private val HARNESS_TODO_TOOLS = setOf("todo_write", "todowrite")

private val TOOL_ARGUMENT_KEYS = arrayOf(
    "arguments", "rawInput", "raw_input", "input", "args", "command", "parameters", "params", "function.arguments", "changes",
)

private val TOOL_RESULT_BLOCK_TYPES = setOf(
    "tool_result",
    "toolResult",
    "tool-result",
    "function_response",
    "functionResponse",
)

private val FAILED_TOOL_STATUSES = setOf(
    "failed",
    "error",
    "declined",
    "rejected",
    "denied",
    "cancelled",
    "canceled",
)

private val SUCCEEDED_TOOL_STATUSES = setOf(
    "completed",
    "done",
    "succeeded",
    "success",
)

private val TERMINAL_TOOL_STATUSES = FAILED_TOOL_STATUSES + SUCCEEDED_TOOL_STATUSES

private val NON_TERMINAL_TOOL_STATUSES = setOf(
    "running",
    "in_progress",
    "inprogress",
    "pending",
    "queued",
    "started",
    "executing",
    "calling",
)

private val GENERIC_TOOL_WRAPPER_TYPES = setOf(
    "tool",
    "result",
    "tool_use",
    "tool_call",
    "toolCall",
    "tool_start",
    "tool_delta",
    "tool_call_update",
    "tool-call",
    "tool-call-delta",
    "tool_call_delta",
    "block-start",
    "block_start",
    "tool_result",
    "toolResult",
    "tool-result",
    "function",
    "function_call",
    "functionCall",
    "function_call_output",
    "functionCallOutput",
    "function_response",
    "functionResponse",
)

/**
 * 全后端唯一的工具调用 ID 提取器（DSH / Claude Code / Codex / OpenCode / Hermes ACP / OpenAI 兼容格式）：
 * - 按显式调用 ID 键优先级读取并跳过空白串（修复 `text(key)` 空串短路 `?:` 的漏配缺陷）；
 * - 递归读取嵌套 `toolCall`/`tool_call`/`call`/`toolUse`/`result`/`item`/`data` 节点；
 * - 仅非独立结果帧（[allowRecordIdFallback] 为 true）才允许回退到顶层 `id` / `item.id`。
 */
internal fun extractToolCallId(value: JsonValue, allowRecordIdFallback: Boolean = true): String? {
    fun pickDirect(node: JsonValue): String? =
        ToolCallPairing.normalizeCallId(node.nonBlankText("callId"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("callID"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("toolCallId"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("tool_call_id"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("call_id"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("tool_use_id"))
            ?: ToolCallPairing.normalizeCallId(node.nonBlankText("toolUseId"))

    pickDirect(value)?.let { return it }

    val nestedKeys = arrayOf("toolCall", "tool_call", "call", "toolUse", "tool_use", "result", "item", "data")
    for (nestedKey in nestedKeys) {
        val nested = value.at(nestedKey) ?: continue
        pickDirect(nested)?.let { return it }
        ToolCallPairing.normalizeCallId(nested.nonBlankText("stepId"))?.let { return it }
        if (nestedKey in setOf("toolCall", "tool_call", "call", "toolUse", "tool_use")) {
            ToolCallPairing.normalizeCallId(nested.nonBlankText("id"))?.let { return it }
        }
    }

    ToolCallPairing.normalizeCallId(value.nonBlankText("stepId"))?.let { return it }

    if (allowRecordIdFallback) {
        ToolCallPairing.normalizeCallId(value.nonBlankText("id"))?.let { return it }
        value.at("item")?.nonBlankText("id")?.let { ToolCallPairing.normalizeCallId(it) }?.let { return it }
    }
    return null
}

/**
 * 提取持久事件 `tool/call` / `tool/result` 中关联的全部工具调用 ID（支持 Codex `dsh/sessionHistory`
 * 将 `tool-result` 块写入 `data.message.content` 的信封形态），供历史分页收集归属消息行复用。
 */
internal fun extractToolCallIdsForDurableEvent(eventType: String?, data: JsonValue): List<String> {
    if (eventType == "tool/call") {
        return listOfNotNull(extractToolCallId(data, allowRecordIdFallback = true))
    }
    if (eventType == "tool/result") {
        val messageNode = data.at("message")
        val blocks = (messageNode?.array("content") ?: data.array("content")).orEmpty()
            .filter { it.text("type") in TOOL_RESULT_BLOCK_TYPES }
        val outer = extractToolCallId(data, allowRecordIdFallback = false)
            ?: messageNode?.let { extractToolCallId(it, allowRecordIdFallback = false) }
        if (blocks.isNotEmpty()) {
            val ids = blocks.mapNotNull { block ->
                extractToolCallId(block, allowRecordIdFallback = false) ?: outer.takeIf { blocks.size == 1 }
            }.distinct()
            if (ids.isNotEmpty()) return ids
        }
        return listOfNotNull(outer)
    }
    return emptyList()
}

private fun mergeExecutionStep(existing: NativeExecutionStep, incoming: NativeExecutionStep): NativeExecutionStep {
    val merged = existing.mergeWith(incoming)
    // Codex 的空 changes 数组是明确的预览撤回；其他工具的缺省列表仍沿用通用合并规则。
    return if (incoming.toolName == "fileChange" && incoming.arguments == "[]" &&
        (!ToolCallPairing.isTerminalStatus(existing.status) || ToolCallPairing.isTerminalStatus(incoming.status))
    ) merged.copy(fileChanges = emptyList()) else merged
}

private fun keepConfirmedFileEvidence(previous: List<FileChangeEntry>, incoming: List<FileChangeEntry>): List<FileChangeEntry> {
    if (previous.isEmpty()) return incoming
    return incoming.map { entry ->
        if (entry.hasFileDiffEvidence()) entry else previous.firstOrNull {
            it.path == entry.path && it.oldPath == entry.oldPath && it.hasFileDiffEvidence()
        } ?: entry
    }
}

private fun FileChangeEntry.hasFileDiffEvidence(): Boolean =
    unifiedDiff != null || oldText != null || newText != null || addedLines != null || removedLines != null

private fun String.asToolDisplayName(): String = takeUnless(ToolCallPairing::isPlaceholderToolName).orEmpty()

private fun mergeDerivedExecutionSteps(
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
