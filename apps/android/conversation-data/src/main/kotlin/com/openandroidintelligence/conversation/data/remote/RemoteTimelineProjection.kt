package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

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
    val idleHistory = RemoteIdleHistory()
    var clientRequestId: String? = null
        private set
    var terminalGeneration: Pair<String, GenerationState>? = null
        private set
    private var revision = 0L
    internal fun nextRevision(): Long = (allocateRevision?.invoke() ?: (revision + 1L)).also { revision = it }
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
    private val generationAliases = mutableMapOf<String, String>()
    // 仅标识 beginTurn 建立的本地等待窗口，不授权使用通知中的原生身份。
    var submittedGenerationId: String? = null
        private set
    fun resolveGeneration(id: String): String = generationAliases[id] ?: id
    fun isUnconfirmedGeneration(id: String): Boolean = generationAliases[id] == id
    private fun bindSubmittedGeneration(localId: String, nativeId: String) {
        val previous = generationAliases[localId]
        check(previous == null || previous == localId || previous == nativeId) { "REMOTE_GENERATION_MISMATCH" }
        generationAliases[localId] = nativeId
        terminals[localId]?.let { receipt -> terminals.putIfAbsent(nativeId, receipt.copy(generationId = nativeId)) }
        failureRowIds[localId]?.let { failureRowIds.putIfAbsent(nativeId, it) }
        moveSubmittedTurnDiff(localId, nativeId)
        if (generationId == localId) confirmGeneration(nativeId)
    }

    private fun moveSubmittedTurnDiff(localId: String, nativeId: String) {
        if (localId == nativeId) return
        val previousDiff = turnFileChanges.remove(localId)
        val wasLiveDiff = liveTurnDiffs.remove(localId)
        if (previousDiff == null || (nativeId in turnFileChanges && (!wasLiveDiff || nativeId in liveTurnDiffs))) return
        turnFileChanges[nativeId] = previousDiff
        if (wasLiveDiff) liveTurnDiffs += nativeId
    }

    fun acceptPromptGeneration(localId: String, nativeId: String): Pair<List<VerifiedConversationEvent>, TerminalReceipt?> {
        // 先到且未附本地请求 ID 的终态已记录，直到受理回执建立同轮身份才完成正文投影。
        val earlyTerminal = terminal(nativeId)?.takeIf { generationId == localId && terminal(localId) == null }
        bindSubmittedGeneration(localId, nativeId)
        val aligned = alignTimelineRowIdentities(Source(false, clock()))
        if (earlyTerminal == null) return aligned to null
        unclaimedAcpResults.clear()
        val events = finalizeStreaming("turn-end:${++liveSequence}", Source(false, earlyTerminal.occurredAt), localId)
        return aligned + events to earlyTerminal
    }
    fun cancellationGeneration(expectedId: String): String? {
        val resolved = resolveGeneration(expectedId)
        return resolved.takeIf {
            it == generationId && terminals[it] == null && generationState in setOf(
                GenerationState.QUEUED, GenerationState.RUNNING, GenerationState.OUTCOME_UNKNOWN)
        }
    }
    fun terminal(id: String): TerminalReceipt? = terminals[id] ?: terminals[resolveGeneration(id)]
    private val attempts = mutableMapOf<String, AssistantContent>()
    private val attemptNextIndices = mutableMapOf<String, Long>()
    private val attemptTurns = mutableMapOf<String, String>()
    private val hiddenAttempts = mutableSetOf<String>()
    internal val harnessReplyAttempts = HarnessReplyAttempts(enabled = backend == "harness")
    private val liveContent = mutableMapOf<String, AssistantContent>()
    private val codexContent = mutableMapOf<String, AssistantContent>()
    private val codexAgentMessages = mutableMapOf<String, StringBuilder>()
    internal val codexArchivePagination = CodexArchivePagination()
    internal val hiddenCodexItems = CodexHiddenItems()
    private val rowHistorical = mutableMapOf<String, Boolean>()
    internal fun hasLiveTimelineRow(id: String): Boolean = rowHistorical[id] == false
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

    internal fun canonicalTimelineTurn(turn: String?): String? = canonicalHistoricalTurnId(turn)?.let(::resolveGeneration)

    internal fun verifyArchiveTurns(history: RemoteHistoryPage) {
        if (history.origin != RemoteHistoryOrigin.CODEX_SESSION_HISTORY) return
        for ((number, native) in history.records.codexHistoryTurnAliases()) {
            if (historicalTurnAliases.entries.any { (other, id) -> other != number && id == native }) continue
            historicalTurnAliases.putIfAbsent(number, native)
        }
    }

    internal fun observeArchivedUserEcho(record: JsonValue) {
        if (backend != "codex") return
        val event = record.historyEvent()
        val data = event.at("data") ?: return
        val turn = canonicalTimelineTurn(data.let(::explicitTurn) ?: historicalTurnId) ?: return
        when (event.text("type")) {
            "turn/start" -> userEchoes.openCodexTurn(turn, historical = true)
            "user/message" -> {
                val message = data.at("message") ?: data
                val item = message.nonBlankText("id") ?: return
                val blocks = record.visibleArchiveUserBlocks(event, data, message)
                userEchoes.observeCodex(turn, item, blocks, historical = true)
            }
        }
    }

    internal fun archiveTimelineFacts(row: TimelineMessage, record: JsonValue): TimelineMessage {
        val data = record.historyEvent().at("data")
        val turn = canonicalTimelineTurn(data?.let(::explicitTurn) ?: historicalTurnId)
        if (row.state == "STREAMING" && isNumericTurnId(turn) && row.generationId != turn) return row
        val generation = rowGeneration(row.id, turn, row)
        return row.withArchiveTimelineFacts(record, generation)
    }

    internal fun replaceAcpStreams(pageIds: Set<String>): List<VerifiedConversationEvent> {
        val source = Source(historical = true, time = lastHistoricalTimestamp)
        return rows.coveredAcpStreamRows(pageIds).flatMap { hideTimelineRow(it.id, source, retractLiveBody = true) }
    }

    private fun alignHistoricalTurnWithActive(openTurn: String?, activeGen: String?) {
        val active = activeGen?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (isNumericTurnId(openTurn) && !isNumericTurnId(active) && active !in historicalTurnAliases.values) {
            historicalTurnAliases.putIfAbsent(requireNotNull(openTurn), active)
        }
    }

    private fun alignTimelineRowIdentities(source: Source): List<VerifiedConversationEvent.TimelineUpsert> {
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
    private val historicalNumberedTurnEnds = HistoricalNumberedTurnEnds()
    private var lastHistoricalTimestamp = 0L
    internal val userEchoes = RemoteUserEchoes(backend)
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

    internal fun acceptUserEcho(turn: PendingTurn, item: String?): List<VerifiedConversationEvent> {
        val explicit = userEchoes.accept(turn.requestGeneration, turn.generation, item)
        return explicit?.let { bindUserRequest(it.first, it.second) } ?: matchCodexUserEcho()
    }

    internal fun matchCodexUserEcho(): List<VerifiedConversationEvent> =
        userEchoes.matchCodex(rows).flatMap { (item, client) -> bindUserRequest(item, client) }

    /** 每条回显只认领一次。 */
    private fun bindUserRequest(itemId: String, clientId: ClientMessageId): List<VerifiedConversationEvent> {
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
        return finishAcpContent(previousId, source)
    }

    private fun finishAcpContent(previousId: String, source: Source): List<VerifiedConversationEvent> {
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

    /** 收尾历史执行段，仍在运行的工具保留原状态。 */
    fun finishHistoricalReplay(
        historyRead: Long? = null,
        activeGenerationId: String? = null,
        inferTrailingActiveTurnAlias: Boolean = true,
        latestTurnNumber: Long? = null,
    ): FinishedHistoricalReplay {
        val source = Source(historical = true, time = lastHistoricalTimestamp, historyRead = historyRead)
        val reportedActive = activeGenerationId?.trim()?.takeIf { it.isNotEmpty() }
        val tail = historicalNumberedTurnEnds.finish(historicalTurnId, lastHistoricalNumberedTurn,
            latestTurnNumber.takeUnless { inferTrailingActiveTurnAlias }, inferTrailingActiveTurnAlias)
        if (inferTrailingActiveTurnAlias || tail.openCodexTurn) alignHistoricalTurnWithActive(tail.openTurn, reportedActive)
        val aligned = alignTimelineRowIdentities(source)
        val active = reportedActive?.takeUnless { !inferTrailingActiveTurnAlias && terminal(it) != null }
        val codexActive = reportedActive?.takeIf { tail.openCodexTurn && matchesTurnIdentity(tail.openTurn, it) }
        val receipt = recoverCodexHistoryTerminal(codexActive, reportedActive, tail)
        val trailing = finishHistoricalContent(tail.openTurn, active, source)
        val finalized = receipt?.let {
            finalizeStreaming("codex-recovered-terminal:${it.generationId}", source.copy(time = it.occurredAt))
        }.orEmpty()
        val ended = receipt?.let { RemoteFollowTurnEnd(it.generationId, submittedGenerationId, newTerminal = true) }
        return FinishedHistoricalReplay(aligned + trailing + finalized, ended, codexActive)
    }

    private fun recoverCodexHistoryTerminal(
        codexActive: String?, reportedActive: String?, tail: HistoricalTurnTail,
    ): TerminalReceipt? {
        // 冷打开时的实时终态可能先到，等首屏核对数字轮次后再完成正文。
        val id = generationId ?: return codexActive?.let {
            confirmGeneration(it)
            terminal(it)
        }
        if (terminal(id) != null || isUnconfirmedGeneration(id)) return null
        val ended = tail.matchingEnd(reportedActive, codexActive != null && codexActive != id) {
            matchesTurnIdentity(it, id)
        } ?: return null
        return rememberTerminal(id, ended.state, ended.occurredAt, ended.failure)
    }

    private fun finishHistoricalContent(openTurn: String?, active: String?, source: Source): List<VerifiedConversationEvent> {
        val keepAcp = active != null && acpMessageId?.startsWith("history-acp:") == true &&
            (matchesTurnIdentity(rows[acpMessageId]?.generationId, active) || matchesTurnIdentity(historicalTurnId, active))
        val flushed = if (keepAcp) emptyList() else flushTrailingHistoricalAcpTurn(source)
        val settled = if (openTurn != null && !matchesTurnIdentity(openTurn, active)) settleHistoricalRunningTools(openTurn, source, active) else emptyList()
        historicalTurnId = null
        lastHistoricalNumberedTurn = null
        lastAcpHistoricalUserId = null
        return flushed + settled
    }

    private fun rememberHistoricalTurnEnd(end: NumberedTurnEnd, explicitNumber: Long?) =
        historicalNumberedTurnEnds.record(end, historicalTurnAliases[explicitNumber?.toString()], generationId)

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

    fun markAcpQuestionRequested(): String {
        val previous = generationId
        val turn = ensureAcpLiveGeneration()
        if (turn != previous) {
            submittedGenerationId = null
            resetAcpTurnContent()
        }
        generationState = GenerationState.RUNNING
        return turn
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
            historySequence = source.archiveSequenceFor(previous),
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

    fun applyHistoryActivity(read: RemoteIdleHistory.Read, history: RemoteHistoryPage): Boolean =
        idleHistory.apply(read, history, generationId, generationState, lastSeq)

    fun reconcileHistoryActivity(history: RemoteHistoryPage, historyRead: Long?, codexActive: String?): RecoveredGeneration? =
        reconcileHistoryActivity(backend, history, historyRead, codexActive)

    fun retireHistoryTurn(id: String, historyRead: Long?): RecoveredGeneration {
        val events = finalizeStreaming("$backend-history-retired:$id", Source(true, lastHistoricalTimestamp, historyRead))
        generationId = null
        generationState = GenerationState.IDLE
        if (submittedGenerationId?.let(::resolveGeneration) == id) submittedGenerationId = null
        clientRequestId = null
        return RecoveredGeneration(id, ended = null, events = events)
    }

    fun recoverHarnessTurnEnd(id: String, end: JsonValue, historyRead: Long?): RecoveredGeneration {
        val ended = RemoteFollowTurnEnd(id, submittedGenerationId, newTerminal = true)
        val time = end.number("time")?.takeIf { it > 0 } ?: lastHistoricalTimestamp
        // 沿用实时终态处理，补发的正文仍标记为历史来源。
        val events = durable(end, Source(false, time, historyRead, catchUpReplay = true), acpArchive = false)
        clientRequestId = null
        return RecoveredGeneration(id, ended, events)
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
        val type = value.text("type")
        if (type == "snapshot") return acceptSnapshot(value, receivedAt, source)
        if (type == "assistant-stream") return acceptAssistantStream(value, source)
        val wrappedEvent = value.at("event")
        if (type == "event" || wrappedEvent != null) return acceptDurableEvent(value, wrappedEvent, source, historyOrigin)
        val method = value.text("method") ?: return emptyList()
        return acceptNativeFrame(value, method, source)
    }

    private fun acceptSnapshot(value: JsonValue, receivedAt: Long, source: Source): List<VerifiedConversationEvent> {
        projectHarnessSnapshotControls(value, source)
        val stream = RemoteTimelineStreamSnapshot(value)
        val fresh = harnessReplyAttempts.acceptsSnapshot(stream.cursor)
        val replay = value.array("records").orEmpty().flatMap { record ->
            accept(record, history = true, receivedAt, source.historyRead, projectQuickControl = source.projectQuickControl)
        }
        val activeTurn = stream.activeTurn(historicalTurnId).takeIf { fresh }
        val events = replay + finishHistoricalReplay(historyRead = source.historyRead, activeGenerationId = activeTurn).events
        stream.cursor?.let { lastSeq = maxOf(lastSeq ?: it, it) }
        harnessReplyAttempts.observeCursor(stream.cursor)
        return if (fresh) projectFreshStreamSnapshot(stream, activeTurn, source, events) else events
    }

    private fun projectFreshStreamSnapshot(stream: RemoteTimelineStreamSnapshot, activeTurn: String?, source: Source,
        history: List<VerifiedConversationEvent>): List<VerifiedConversationEvent> {
        val removed = harnessReplyAttempts.retireMissing(stream).map { retractAssistantAttempt(it, source) }
        val archives = harnessReplyAttempts.releaseWaitingArchives().currentHarnessArchives(rows)
        val settled = (history + archives).withHarnessBaselineRetractions(removed, harnessReplyAttempts::rememberReplacement)
        return settled + projectStreamSnapshot(stream, activeTurn, source)
    }

    private fun projectHarnessSnapshotControls(value: JsonValue, source: Source) {
        if (backend != "harness" || !source.projectQuickControl || RemoteBodyVisibility.isHidden(value)) return
        val projections = value.at("projections") ?: value.at("snapshot")?.at("projections")
        projections?.at("values")?.let { quickControl.harnessSnapshot(it, source.quickControlReplay) }
    }

    private fun projectStreamSnapshot(
        stream: RemoteTimelineStreamSnapshot,
        activeTurn: String?,
        source: Source,
    ): List<VerifiedConversationEvent> = buildList {
        val replay = Source(true, 0, source.historyRead, projectQuickControl = source.projectQuickControl)
        val allowed = stream.allowsEnvelope
        for (entry in stream.entries.filter { harnessReplyAttempts.acceptSnapshot(it, allowed) }) {
            addAll(inToolTurn(explicitTurn(entry) ?: activeTurn) { assistantSnapshot(entry, replay, allowed) })
        }
        stream.message?.let { addAll(projectSnapshotMessage(it, activeTurn, replay, allowed)) }
        stream.activeAttempt?.takeIf { harnessReplyAttempts.acceptSnapshot(it, allowed) }?.let { attempt ->
            addAll(inToolTurn(stream.activeAttemptTurn ?: activeTurn) {
                assistantActiveAttempt(attempt, source, fallbackTurn = activeTurn, allowsEnvelope = allowed)
            })
        }
    }

    private fun projectSnapshotMessage(
        message: JsonValue,
        activeTurn: String?,
        source: Source,
        allowed: Boolean,
    ): List<VerifiedConversationEvent> {
        if (!allowed) {
            val id = message.nonBlankText("id") ?: return emptyList()
            return hideTimelineRow(id, source)
        }
        if (backend == "harness" && rows[message.nonBlankText("id")]?.state == "CONFIRMED") return emptyList()
        return inToolTurn(explicitTurn(message) ?: activeTurn) {
            upsert(message, "assistant", true, null, source, toolTurn)
        }
    }

    private fun acceptAssistantStream(value: JsonValue, source: Source): List<VerifiedConversationEvent> {
        val frame = value.at("frame") ?: return emptyList()
        harnessReplyAttempts.end(frame, { listOf(retractAssistantAttempt(it, source)) }, { attempt, archive ->
            replaceHarnessAttempt(attempt, archive, source)
        })?.let { return it.currentHarnessArchives(rows) }
        val turn = explicitTurn(frame) ?: attemptTurns[frame.text("attemptId")] ?: generationId
        if (!source.historical && turn?.let(::terminal)?.state == GenerationState.FAILED) return emptyList()
        if (!harnessReplyAttempts.acceptLive(frame, value)) return emptyList()
        return inToolTurn(turn) { assistantStream(frame, source, value) }
    }

    private fun acceptDurableEvent(
        envelope: JsonValue,
        wrappedEvent: JsonValue?,
        source: Source,
        historyOrigin: RemoteHistoryOrigin,
    ): List<VerifiedConversationEvent> {
        val event = wrappedEvent ?: envelope
        val seq = event.number("seq")
        if (!acceptDurableSequence(seq, source.historical)) return emptyList()
        val durableSource = source.copy(
            time = durableEventTime(event, source), historySequence = archiveSequence(seq, source.historical, persistentMessageSequence),
        )
        val data = event.at("data")
        val turn = canonicalTimelineTurn(data?.let(::explicitTurn) ?: currentTurn(source))
        if (RemoteBodyVisibility.isHidden(envelope) || RemoteBodyVisibility.isHidden(event)) {
            val id = (data?.at("message") ?: data)?.nonBlankText("id") ?: return emptyList()
            return hideTimelineRow(id, durableSource, mayBeArchived = true)
        }
        val acpArchive = isAcpArchivedTimelineEvent(envelope, wrappedEvent, event, seq, source.historical, historyOrigin)
        val events = inToolTurn(turn) { durable(event, durableSource, acpArchive) }
            .map { recordHistoryToolOrder(event, it, durableSource) }
        if (!source.historical && event.text("type") == "turn/start") idleHistory.confirmQuestionTurn(generationId)
        return harnessReplyAttempts.reconcile(event, events) { attempt, archive ->
            replaceHarnessAttempt(attempt, archive, durableSource)
        }
    }

    private fun recordHistoryToolOrder(
        event: JsonValue, projected: VerifiedConversationEvent, source: Source,
    ): VerifiedConversationEvent {
        if (!source.historical || event.text("type") !in DURABLE_TOOL_CALL_TYPES) return projected
        val upsert = projected as? VerifiedConversationEvent.TimelineUpsert ?: return projected
        val row = upsert.message
        if (row.historySequence != null || !row.id.startsWith("history-tool:")) return projected
        val ordered = row.copy(historySequence = source.historySequence)
        rows[row.id] = ordered
        return upsert.copy(message = ordered)
    }

    private fun acceptDurableSequence(seq: Long?, historical: Boolean): Boolean {
        if (historical || seq == null) return true
        val previous = lastSeq
        if (previous != null) {
            if (seq <= previous) return false
            if (seq != previous + 1) throw RemoteSessionException("REMOTE_HISTORY_GAP")
        }
        lastSeq = seq
        return true
    }

    private fun durableEventTime(event: JsonValue, source: Source): Long {
        val time = event.number("time")?.takeIf { it > 0 }
        if (!source.historical) return time ?: source.time
        if (time != null) lastHistoricalTimestamp = time
        return lastHistoricalTimestamp
    }

    private fun currentTurn(source: Source): String? = if (source.historical) historicalTurnId else generationId
    private fun acceptNativeFrame(value: JsonValue, method: String, source: Source): List<VerifiedConversationEvent> {
        val params = value.at("params") ?: obj()
        if (RemoteBodyVisibility.isHidden(value) || !matchesTimelineNativeSession(params, nativeSessionId)) return emptyList()
        val update = params.at("update") ?: params
        val explicit = explicitNativeFrameTurn(params, update)
        val active = currentTurn(source)
        val kind = if (method == "session/update") acpTimelineUpdateKind(update) else null
        val turn = explicit ?: active
        if (dropsFailedNativeContent(method, kind, turn, source)) return emptyList()
        if (kind == "tool_call" || kind == "tool_call_update") {
            return acceptNativeAcpToolFrame(params, update, source, explicit, active, isUpdate = kind == "tool_call_update")
        }
        return inToolTurn(turn) { nativeFrame(method, params, source) }
    }

    private fun explicitNativeFrameTurn(params: JsonValue, update: JsonValue): String? =
        explicitTurn(params) ?: params.at("item")?.let(::explicitTurn) ?: explicitTurn(update)

    private fun dropsFailedNativeContent(method: String, acpKind: String?, turn: String?, source: Source): Boolean =
        !source.historical && turn?.let(::terminal)?.state == GenerationState.FAILED &&
            (method.endsWith("/delta") || acpKind in ACP_CONTENT_AFTER_FAILURE_KINDS)

    private fun acceptNativeAcpToolFrame(
        params: JsonValue,
        update: JsonValue,
        source: Source,
        explicit: String?,
        active: String?,
        isUpdate: Boolean,
    ): List<VerifiedConversationEvent> {
        if (isHiddenAcpTimelineUpdate(params, update)) return emptyList()
        val callId = extractToolCallId(update)
        val prior = if (isUpdate && explicit == null) priorAcpCallTurn(callId, active) else null
        if (!source.historical && explicit == null && callId != null) {
            return acceptLiveImplicitAcpToolFrame(params, update, source, callId, active, prior, isUpdate)
        }
        return inToolTurn(explicit ?: prior ?: active) { nativeFrame("session/update", params, source) }
    }

    private fun priorAcpCallTurn(callId: String?, active: String?): String? {
        // 旧 ACP 更新不带轮次，只有已知且仍唯一的调用才能回写旧轮次。
        if (callId == null || inToolTurn(active) { callId in knownTools }) return null
        return inToolTurn(null) { toolGenerationByCallId[callId] }
    }

    private fun acceptLiveImplicitAcpToolFrame(
        params: JsonValue,
        update: JsonValue,
        source: Source,
        callId: String,
        active: String?,
        prior: String?,
        isUpdate: Boolean,
    ): List<VerifiedConversationEvent> {
        if (isUpdate && prior == null && (active == null || terminal(active) != null) &&
            !inToolTurn(active) { callId in knownTools }) {
            // 没有活跃轮次时，等同 ID 的开始帧到达后再认领结果。
            bufferAcpToolUpdate(update, callId, source, unclaimed = true)
            return emptyList()
        }
        val turn = if (isUpdate) prior ?: active else ensureAcpLiveGeneration()
        return inToolTurn(turn) { nativeFrame("session/update", params, source) }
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
        val seq = event.number("seq")
        val id = "event:${seq ?: ++liveSequence}"
        val turn = explicitTurn(data)
        rememberNumberedTurn(data, source)
        return when (val type = event.text("type")) {
            "turn/start" -> startDurableTurn(turn ?: id, source)
            "turn/end" -> durableTurnEnd(data, turn, id, source)
            "user/message" -> durableUserMessage(data, seq, turn, source, acpArchive)
            "assistant/message" -> durableAssistantMessage(data, seq, turn, source, acpArchive)
            else -> durableNonMessage(type, data, id, seq, turn, source)
        }
    }

    private fun rememberNumberedTurn(data: JsonValue, source: Source) {
        if (source.historical) data.number("turn")?.let { lastHistoricalNumberedTurn = it }
    }

    private fun startDurableTurn(id: String, source: Source): List<VerifiedConversationEvent> {
        if (source.historical) {
            historicalTurnId = id
        } else {
            confirmGeneration(id)
            clientRequestId = null
        }
        return emptyList()
    }

    private fun durableAssistantMessage(
        data: JsonValue, seq: Long?, turn: String?, source: Source, acpArchive: Boolean,
    ): List<VerifiedConversationEvent> = upsert(data, "assistant", false, seq, source, turn ?: currentTurn(source),
        requireAssistantBlockSource = source.historical && backend != "harness",
        inheritsAcpArchiveText = acpArchive &&
            data.at("message")?.matchesAcpArchiveMessage(role = "assistant", sourceKind = "model") == true)

    private fun durableNonMessage(
        type: String?, data: JsonValue, id: String, seq: Long?, turn: String?, source: Source,
    ): List<VerifiedConversationEvent> = when (type) {
        in DURABLE_TOOL_CALL_TYPES -> durableToolCall(data, id, seq, turn, source)
        "tool/result", "tool_result" -> if (isHiddenProtocolToolPayload(data)) emptyList()
            else execution(data, id, source, completed = true, explicitSeq = seq, explicitTurn = turn, isBareResult = true)
        "session/title", "title/changed" -> durableTitle(data, id, source)
        else -> emptyList()
    }

    private fun durableToolCall(
        data: JsonValue, id: String, seq: Long?, turn: String?, source: Source,
    ): List<VerifiedConversationEvent> {
        if (isHiddenProtocolToolPayload(data)) {
            extractToolCallId(data, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
            return emptyList()
        }
        if (!source.historical) attempts.values.forEach { it.finishTrailingReasoning() }
        return execution(data, id, source, completed = false, explicitSeq = seq, explicitTurn = turn, isBareResult = false)
    }

    private fun durableTitle(data: JsonValue, id: String, source: Source): List<VerifiedConversationEvent> {
        val title = data.text("title")?.let(ContextInjectionFilter::sanitizeTitleText)?.takeIf(String::isNotEmpty)
            ?: return emptyList()
        return listOf(VerifiedConversationEvent.TitleUpdated(source.id(id), source.time, ConversationId(sessionId), title))
    }

    private fun durableTurnEnd(data: JsonValue, turn: String?, id: String, source: Source): List<VerifiedConversationEvent> {
        val reason = data.at("reason")
        val terminal = when (reason?.normalizedTurnEndKind()) {
            "error" -> GenerationState.FAILED
            "cancelled", "interrupted" -> GenerationState.CANCELLED
            else -> GenerationState.COMPLETED
        }
        val failure = if (terminal == GenerationState.FAILED) reason?.let(::remoteConversationFailure) else null
        if (source.historical) return endDurableHistoryTurn(data.number("turn"), turn, terminal, source, failure)
        val terminalId = canonicalTimelineTurn(turn) ?: generationId ?: return emptyList()
        val diagnostic = recordTerminal(terminalId, terminal, source, failure)
        return if (resolveGeneration(terminalId) != generationId) diagnostic else finalizeStreaming(id, source) + diagnostic
    }

    private fun endDurableHistoryTurn(
        number: Long?, turn: String?, terminal: GenerationState, source: Source, failure: ConversationFailure?,
    ): List<VerifiedConversationEvent> {
        (number ?: lastHistoricalNumberedTurn)?.let {
            rememberHistoricalTurnEnd(NumberedTurnEnd(it, terminal, source.time, failure), number)
        }
        val ended = turn ?: historicalTurnId
        val settled = ended?.let { settleHistoricalRunningTools(it, source) }.orEmpty()
        if (turn == null || turn == historicalTurnId) historicalTurnId = null
        return settled + canonicalTimelineTurn(ended)?.let { recordTerminal(it, terminal, source, failure) }.orEmpty()
    }

    private fun durableUserMessage(
        data: JsonValue, seq: Long?, turn: String?, source: Source, acpArchive: Boolean,
    ): List<VerifiedConversationEvent> {
        val message = data.at("message") ?: data
        val messageTurn = turn ?: currentTurn(source)
        if (message.isTimelineToolResult()) return upsert(data, "user", false, seq, source, messageTurn)
        val humanSource = data.hasDurableHumanSource(message)
        if (RemoteBodyVisibility.isHidden(data) || RemoteBodyVisibility.isHidden(message)) {
            return hideDurableUser(message, source, mayBeArchived = true)
        }
        if (backend == "harness" && !humanSource) return hideDurableUser(message, source, mayBeArchived = false)
        val request = durableUserRequest(data, message, humanSource, source)
        return upsert(data, "user", false, seq, source, messageTurn,
            inheritsHumanSource = backend == "harness" && humanSource,
            confirmedClientId = request,
            inheritsAcpArchiveText = acpArchive && isAcpArchiveUser(data, message))
    }

    private fun durableUserRequest(
        data: JsonValue, message: JsonValue, humanSource: Boolean, source: Source,
    ): ClientMessageId? {
        if (backend != "harness" || !humanSource) return null
        val request = (message.at("source") ?: data.at("source"))?.nonBlankText("rpcId") ?: return null
        if (!source.historical) clientRequestId = request
        return ClientMessageId(request)
    }

    private fun hideDurableUser(message: JsonValue, source: Source, mayBeArchived: Boolean): List<VerifiedConversationEvent> =
        message.nonBlankText("id")?.let { hideTimelineRow(it, source, mayBeArchived = mayBeArchived) }.orEmpty()

    private fun isAcpArchiveUser(data: JsonValue, message: JsonValue): Boolean =
        data.at("message") == null && message.matchesAcpArchiveMessage(role = "user", sourceKind = "user") &&
            RemoteBodyVisibility.allowsUserBlock(message, inheritsHumanSource = false)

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
            "end" -> return listOf(retractAssistantAttempt(attempt, source))
        }
        return emptyList()
    }

    private fun retractAssistantAttempt(attempt: String, source: Source): VerifiedConversationEvent.TimelineTombstoned {
        val rowId = "remote-stream:$attempt"
        attempts.remove(attempt)
        attemptTurns.remove(attempt)
        attemptNextIndices.remove(attempt)
        liveContent.remove(rowId)
        rowHistorical.remove(rowId)
        rows.remove(rowId)
        // 归档已接管的工具继续指向持久行，仅清理仍指向临时行的所有者记录。
        toolOwnerMessageId.removeValues(rowId)
        return VerifiedConversationEvent.TimelineTombstoned(source.id("stream-end:${nextRevision()}"), source.time,
            rowId, revision, ConversationId(sessionId), projectionOnly = true)
    }

    private fun replaceHarnessAttempt(attempt: String, archive: VerifiedConversationEvent.TimelineUpsert, source: Source): List<VerifiedConversationEvent> {
        val current = archive.currentHarnessArchive(rows) ?: return emptyList()
        val kept = rows["remote-stream:$attempt"]?.let { previous ->
            transferHarnessReplyTools(previous, current.message)
        } ?: current.message
        val retraction = retractAssistantAttempt(attempt, source)
        return listOf(harnessReplyAttempts.rememberReplacement(current.replacingHarnessAttempt(kept, retraction)
            .also { rows[it.message.id] = it.message }))
    }

    private fun transferHarnessReplyTools(previous: TimelineMessage, target: TimelineMessage): TimelineMessage =
        inToolTurn(previous.generationId ?: target.generationId) {
            val owned = previous.executionSteps.map { it.stepId }.filter { toolOwnerMessageId[it] == previous.id }.toSet()
            owned.forEach { id ->
                toolOwnerMessageId[id] = target.id
                knownTools[id]?.let { knownTools[id] = it.copy(sourceMessageId = target.id) }
            }
            target.mergeHarnessReplyTools(previous, owned)
        }

    private val nativeFrames = RemoteTimelineNativeFrameProjection(
        nativeSessionId = nativeSessionId,
        turns = NativeTurnFrames(
            diff = ::projectCodexTurnDiff,
            plan = ::projectCodexTurnPlan,
            settings = ::projectCodexThreadSettings,
            started = ::projectTurnStarted,
            completed = ::projectCodexTurnCompleted,
            threadStatus = ::projectCodexThreadStatus,
            error = ::projectCodexError,
        ),
        items = NativeItemFrames(
            agentDelta = ::projectCodexAgentDelta,
            reasoningDelta = ::projectCodexReasoningDelta,
            toolProgress = ::codexToolProgress,
            item = ::projectCodexItem,
        ),
        acp = NativeAcpFrames(
            tasks = ::projectAcpTasks,
            assistant = ::projectAcpAssistantDelta,
            user = ::projectAcpUserChunk,
            tool = ::projectAcpTool,
            title = ::projectAcpTitle,
            terminal = ::projectAcpTerminal,
        ),
    )

    private fun nativeFrame(method: String, params: JsonValue, source: Source): List<VerifiedConversationEvent> =
        nativeFrames.project(method, params, source)

    private fun projectCodexTurnDiff(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (backend != "codex" || RemoteBodyVisibility.isHidden(params)) return emptyList()
        val id = params.nonBlankText("turnId") ?: currentTurn(source) ?: return emptyList()
        val turnId = resolveGeneration(id)
        if (source.historical && turnId in liveTurnDiffs) return emptyList()
        val summary = readCodexTurnDiff(params) ?: return emptyList()
        turnFileChanges[turnId] = summary
        if (source.historical) return emptyList()
        liveTurnDiffs += turnId
        return listOf(VerifiedConversationEvent.TurnFileChangesUpdated(
            source.id("turn-diff:$turnId:${nextRevision()}"), source.time, ConversationId(sessionId), turnId, summary,
        ))
    }

    private fun allowsCodexQuickControl(params: JsonValue, source: Source): Boolean =
        backend == "codex" && source.projectQuickControl && !RemoteBodyVisibility.isHidden(params)

    private fun projectCodexTurnPlan(params: JsonValue, source: Source) {
        if (!allowsCodexQuickControl(params, source)) return
        params.array("plan")?.let { quickControl.codexTasks(it, source.quickControlReplay) }
    }

    private fun projectCodexThreadSettings(params: JsonValue, source: Source) {
        if (!allowsCodexQuickControl(params, source)) return
        codexPermissionPreset(params)?.let { quickControl.codexPermission(it, source.quickControlReplay) }
    }

    private fun projectTurnStarted(params: JsonValue, source: Source) {
        val id = params.at("turn")?.text("id") ?: params.text("turnId") ?: return
        userEchoes.openCodexTurn(id, source.historical)
        if (source.historical) historicalTurnId = id
        else if (terminal(id) == null) confirmGeneration(id)
    }

    private fun projectCodexThreadStatus(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (backend != "codex" || params.text("threadId") != nativeSessionId) return emptyList()
        val status = params.at("status") ?: return emptyList()
        if (status.text("type") !in setOf("systemError", "failed")) return emptyList()
        val id = params.nonBlankText("turnId") ?: return emptyList()
        val failure = remoteConversationFailure(if (params.at("error") != null) params else status)
        return projectCodexFailure(id, "turn-system-error:$id", failure, source)
    }

    private fun projectCodexError(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (backend != "codex" || params.flag("willRetry") != false || params.text("threadId") != nativeSessionId) return emptyList()
        val id = params.nonBlankText("turnId") ?: return emptyList()
        return projectCodexFailure(id, "turn-error:$id", remoteConversationFailure(params), source)
    }

    private fun projectCodexFailure(
        turnId: String,
        eventId: String,
        failure: ConversationFailure?,
        source: Source,
    ): List<VerifiedConversationEvent> {
        val diagnostic = recordTerminal(turnId, GenerationState.FAILED, source, failure)
        if (source.historical || generationId != turnId) return diagnostic
        return finalizeStreaming(eventId, source) + diagnostic
    }

    private fun projectCodexTurnCompleted(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        val turn = params.at("turn")
        val terminalId = turn?.text("id") ?: params.text("turnId") ?: currentTurn(source)
        val toolUpdates = projectCodexTurnToolSnapshot(params, turn, terminalId, source)
        val state = codexTimelineTerminalState(turn)
        val failure = if (state == GenerationState.FAILED) turn?.let(::remoteConversationFailure) else null
        val diagnostic = terminalId?.let { recordTerminal(it, state, source, failure) }.orEmpty()
        return toolUpdates + settleCodexCompletedTurn(terminalId, source) + diagnostic
    }

    private fun projectCodexTurnToolSnapshot(
        params: JsonValue,
        turn: JsonValue?,
        terminalId: String?,
        source: Source,
    ): List<VerifiedConversationEvent> {
        if (backend != "codex" || turn == null || RemoteBodyVisibility.isHidden(params)) return emptyList()
        if (RemoteBodyVisibility.isHidden(turn) || turn.text("threadId")?.let { it != nativeSessionId } == true) return emptyList()
        val id = turn.nonBlankText("id") ?: params.nonBlankText("turnId") ?: terminalId.takeIf { source.historical }
            ?: return emptyList()
        return inToolTurn(id) { codexTurnToolResults(turn, id, source) }
    }

    private fun settleCodexCompletedTurn(id: String?, source: Source): List<VerifiedConversationEvent> {
        if (source.historical) return settleHistoricalCodexTurn(id, source)
        if (id == null) return emptyList()
        // 冷打开可能错过 turn/started，已对齐的历史工具仍应随原生轮结束。
        val settled = if (id in historicalTurnAliases.values) settleHistoricalRunningTools(id, source) else emptyList()
        if (resolveGeneration(id) != generationId) return settled
        return settled + finalizeStreaming("turn-end:${++liveSequence}", source)
    }

    private fun settleHistoricalCodexTurn(id: String?, source: Source): List<VerifiedConversationEvent> {
        val settled = if (id != null) settleHistoricalRunningTools(id, source) else emptyList()
        if (id == null || id == historicalTurnId) historicalTurnId = null
        return settled
    }

    private fun projectCodexAgentDelta(params: JsonValue, source: Source): List<VerifiedConversationEvent> {
        if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
        val id = params.requiredText("itemId")
        if (id in hiddenCodexItems) return emptyList()
        val buffer = codexAgentMessages.getOrPut(id) { StringBuilder() }
        buffer.append(params.text("delta").orEmpty())
        val turn = params.text("turnId") ?: currentTurn(source)
        return upsertCodexAgentText(id, buffer.toString(), source, turn, streaming = true)
    }

    private fun projectCodexReasoningDelta(params: JsonValue, source: Source, summary: Boolean): List<VerifiedConversationEvent> {
        if (!RemoteBodyVisibility.allowsAssistantBody(params)) return emptyList()
        val id = params.requiredText("itemId")
        if (id in hiddenCodexItems) return emptyList()
        val content = codexContent.getOrPut(id) { AssistantContent() }
        val part = if (summary) "summary:${params.number("summaryIndex") ?: 0}" else "content:${params.number("contentIndex") ?: 0}"
        content.append(part, "reasoning", params.text("delta").orEmpty())
        return upsertContent(id, content, source, explicitGeneration = params.text("turnId") ?: currentTurn(source))
    }

    private fun projectCodexItem(params: JsonValue, source: Source, completed: Boolean): List<VerifiedConversationEvent> {
        val item = params.at("item") ?: return emptyList()
        if (RemoteBodyVisibility.isHidden(params) || RemoteBodyVisibility.isHidden(item)) {
            observeHiddenCodexUser(params, item, source)
            return hideCodexItem(item, source)
        }
        if (item.nonBlankText("id") in hiddenCodexItems) return emptyList()
        if (isHiddenProtocolToolPayload(item)) {
            extractToolCallId(item, allowRecordIdFallback = true)?.let { hiddenToolCallIds[it] = Unit }
            return emptyList()
        }
        val turn = params.nonBlankText("turnId") ?: item.nonBlankText("turnId") ?: currentTurn(source)
        return projectVisibleCodexItem(params, item, source, completed, turn)
    }

    private fun observeHiddenCodexUser(params: JsonValue, item: JsonValue, source: Source) {
        if (item.text("type") != "userMessage") return
        val id = item.nonBlankText("id") ?: return
        val turn = params.nonBlankText("turnId") ?: item.nonBlankText("turnId") ?: currentTurn(source)
        userEchoes.observeCodex(turn, id, null, source.historical)
    }

    private fun hideCodexItem(item: JsonValue, source: Source): List<VerifiedConversationEvent> {
        val id = item.nonBlankText("id") ?: return emptyList()
        codexAgentMessages.remove(id)
        codexContent.remove(id)
        val events = hideTimelineRow(id, source, mayBeArchived = true)
        return hiddenCodexItems.remember(id, live = backend == "codex" && !source.historical, events = events)
    }

    private fun projectVisibleCodexItem(
        params: JsonValue,
        item: JsonValue,
        source: Source,
        completed: Boolean,
        turn: String?,
    ): List<VerifiedConversationEvent> = when (item.text("type")) {
        "agentMessage" -> projectCodexAgentItem(params, item, source, completed, turn)
        "userMessage" -> projectCodexUserItem(item, turn, source, completed)
        "reasoning", "plan" -> projectCodexReasoningItem(params, item, source, completed, turn)
        in CODEX_TOOL_ITEM_TYPES -> codexToolItem(item, completed, source, explicitTurn(params) ?: turn, params)
        else -> emptyList()
    }

    private fun projectCodexUserItem(item: JsonValue, turn: String?, source: Source, completed: Boolean): List<VerifiedConversationEvent> {
        val trustedNativeContent = backend == "codex" && !source.historical && item.array("content") != null
        val events = upsert(item, "user", false, null, source, turn, inheritsHumanSource = trustedNativeContent)
        val id = item.nonBlankText("id") ?: return events
        val blocks = item.array("content") ?: item.array("input").orEmpty()
        userEchoes.observeCodex(turn, id, blocks, source.historical)
        return if (completed && !source.historical) events + matchCodexUserEcho() else events
    }

    private fun projectCodexAgentItem(
        params: JsonValue,
        item: JsonValue,
        source: Source,
        completed: Boolean,
        turn: String?,
    ): List<VerifiedConversationEvent> {
        val id = item.requiredText("id")
        if (!allowsCodexItemBody(params, item)) return hideCodexItem(item, source)
        if (completed) codexAgentMessages.remove(id)
        return upsertCodexAgentText(id, item.text("text").orEmpty(), source, turn, streaming = !completed,
            phase = item.timelineReplyPhase())
    }

    private fun upsertCodexAgentText(
        id: String,
        text: String,
        source: Source,
        turn: String?,
        streaming: Boolean,
        phase: ReplyPhase = ReplyPhase.UNKNOWN,
    ): List<VerifiedConversationEvent> =
        upsert(obj("id" to id, "phase" to phase.wirePhase(), "content" to listOf(obj("type" to "text", "text" to text))),
            "assistant", streaming, null, source, turn)

    private fun projectCodexReasoningItem(
        params: JsonValue,
        item: JsonValue,
        source: Source,
        completed: Boolean,
        turn: String?,
    ): List<VerifiedConversationEvent> {
        val id = item.requiredText("id")
        if (!allowsCodexItemBody(params, item)) return hideCodexItem(item, source)
        val completeText = codexItemText(item)
        val content = if (completeText != null) replaceCodexReasoning(id, completeText)
            else codexContent.getOrPut(id) { AssistantContent() }
        if (completed) content.finish()
        return upsertContent(id, content, source, streaming = !completed, explicitGeneration = turn)
    }

    private fun replaceCodexReasoning(id: String, text: String): AssistantContent {
        // 权威快照替换增量内容时继承首个思考块的 key，避免步骤身份改变。
        val key = codexContent[id]?.firstReasoningKey() ?: "content:0"
        val replacement = AssistantContent()
        replacement.append(key, "reasoning", text)
        codexContent[id] = replacement
        return replacement
    }

    private fun projectAcpTasks(update: JsonValue, source: Source) {
        if (source.projectQuickControl) quickControl.acpTasks(update, source.quickControlReplay)
    }

    private fun projectAcpAssistantDelta(kind: String, text: String, source: Source): List<VerifiedConversationEvent> {
        val id = ensureAcpAssistantMessage(source)
        acpContent.append(kind, text)
        return upsertAcpAssistantContent(id, source)
    }

    private fun upsertAcpAssistantContent(id: String, source: Source): List<VerifiedConversationEvent> {
        acpTurnHadContent = true
        if (!source.historical) generationState = GenerationState.RUNNING
        return upsertContent(
            id = id,
            content = acpContent,
            source = source,
            streaming = !source.historical,
            messageTimestamp = acpMessageTimestamp,
            explicitOrder = acpMessageOrder,
            explicitGeneration = toolTurn,
        )
    }

    private fun projectAcpUserChunk(params: JsonValue, update: JsonValue, source: Source): List<VerifiedConversationEvent> {
        val messageId = update.text("messageId")?.takeIf { it.isNotBlank() }
        val finalized = beforeAcpUserChunk(messageId, source)
        val chunk = visibleAcpUserBlock(params, update) ?: return finalized
        // 缺少明确的消息 ID 时不能猜测分片的消息边界。
        val id = messageId?.let { "remote-acp-user:message:$it" } ?: nextAcpId("remote-acp-user")
        // 迟到的同 ID 用户分片不能重开上一轮。
        if (!source.historical && generationState == GenerationState.FAILED && id !in rows) {
            ensureAcpLiveGeneration()
            generationState = GenerationState.RUNNING
        }
        val content = if (messageId != null) acpUserContent.getOrPut(id) { mutableListOf() }.apply { add(chunk) }
            else listOf(chunk)
        if (!source.historical) userEchoes.observeAcp(toolTurn, id, content)
        return finalized + upsertAcpUserContent(id, content, source)
    }

    private fun beforeAcpUserChunk(messageId: String?, source: Source): List<VerifiedConversationEvent> {
        if (!source.historical) return emptyList()
        val previousId = acpMessageId
        val finalized = if (acpTurnHadContent && previousId != null && (messageId == null || messageId != lastAcpHistoricalUserId)) {
            finishAcpContent(previousId, source)
        } else emptyList()
        lastAcpHistoricalUserId = messageId
        return finalized
    }

    private fun upsertAcpUserContent(id: String, content: List<JsonValue>, source: Source): List<VerifiedConversationEvent> =
        upsert(obj("id" to id, "content" to content), "user", false, null, source,
            messageGeneration = toolTurn ?: currentTurn(source),
            messageTimestamp = rows[id]?.timestamp?.takeIf { it > 0L } ?: source.time)

    private fun projectAcpTool(update: JsonValue, source: Source, isUpdate: Boolean): List<VerifiedConversationEvent> {
        val id = extractToolCallId(update, allowRecordIdFallback = true) ?: return emptyList()
        val completed = isToolBlockCompleted(update)
        if (isUpdate) {
            val existing = knownTools[id]
            if (existing != null) return projectKnownAcpToolUpdate(id, update, existing, completed, source)
            if (ToolCallPairing.isPlaceholderToolName(extractToolName(update, allowGenericFallback = false))) {
                // 缺少对应开始帧和真实工具定义的更新先按 ID 缓冲。
                bufferAcpToolUpdate(update, id, source)
                return emptyList()
            }
        } else if (!source.historical) {
            claimUnassignedAcpToolResult(id)
        }
        return projectAcpToolCall(id, update, completed, source)
    }

    private fun claimUnassignedAcpToolResult(id: String) {
        val pending = unclaimedAcpResults.remove(id) ?: return
        bufferPendingToolResult(id, pending.output, pending.failed, pending.status, pending.occurredAt, fileChanges = pending.fileChanges)
    }

    private fun projectKnownAcpToolUpdate(
        id: String,
        update: JsonValue,
        existing: NativeExecutionStep,
        completed: Boolean,
        source: Source,
    ): List<VerifiedConversationEvent> {
        val step = parseToolBlockStep(
            block = update,
            fallbackId = id,
            completed = completed,
            source = source,
            sourceMessageId = existing.sourceMessageId,
            orderSeq = existing.orderSequence ?: allocateOrder(null, historical = source.historical),
        )
        knownTools[id] = step
        val ownerId = toolOwnerMessageId[id]
        if (ownerId != null && ownerId != acpMessageId) return listOfNotNull(applyToolUpdateToOwnerRow(step, source))
        return upsertAcpTool(step, ownerId ?: ensureAcpAssistantMessage(source), source)
    }

    private fun projectAcpToolCall(id: String, update: JsonValue, completed: Boolean, source: Source): List<VerifiedConversationEvent> {
        val messageId = ensureAcpAssistantMessage(source)
        val step = parseToolBlockStep(
            block = update,
            fallbackId = id,
            completed = completed,
            source = source,
            sourceMessageId = messageId,
            orderSeq = knownTools[id]?.orderSequence ?: allocateOrder(null, historical = source.historical),
        )
        return upsertAcpTool(applyBufferedResultToCall(step), messageId, source)
    }

    private fun upsertAcpTool(step: NativeExecutionStep, messageId: String, source: Source): List<VerifiedConversationEvent> {
        val merged = acpContent.upsertTool(step)
        knownTools[merged.stepId] = merged
        toolOwnerMessageId[merged.stepId] = messageId
        toolTurn?.let { toolGenerationByCallId.putIfAbsent(merged.stepId, it) }
        return upsertAcpAssistantContent(messageId, source)
    }

    private fun projectAcpTitle(title: String, source: Source): List<VerifiedConversationEvent> =
        listOf(VerifiedConversationEvent.TitleUpdated(source.id("title:${nextRevision()}"), source.time, ConversationId(sessionId), title))

    private fun projectAcpTerminal(params: JsonValue, update: JsonValue, source: Source): List<VerifiedConversationEvent> {
        val explicitId = update.nonBlankText("turnId") ?: params.nonBlankText("turnId")
        // 已结算的 Cursor 终态重放时，补帧仍属于旧轮正文，不能交给当前投影。
        if (backend == "cursor" && !source.historical && explicitId?.let(::terminal) != null) return emptyList()
        val recovered = recoverAcpCatchUp(update.array("catchUp").orEmpty(), source)
        val state = acpTimelineTerminalState(update)
        val failure = if (state == GenerationState.FAILED) remoteConversationFailure(update) else null
        if (source.historical) {
            val ended = explicitId ?: acpMessageId ?: historicalTurnId
            val finalized = finalizeStreaming("turn-end:${++liveSequence}", source)
            return recovered + finalized + ended?.let { recordTerminal(it, state, source, failure) }.orEmpty()
        }
        return recovered + finishLiveAcpTurn(explicitId, update, state, failure, source)
    }

    private fun finishLiveAcpTurn(
        explicitId: String?,
        update: JsonValue,
        state: GenerationState,
        failure: ConversationFailure?,
        source: Source,
    ): List<VerifiedConversationEvent> {
        val previousGeneration = generationId
        bindLiveAcpTurnRequest(explicitId, update, previousGeneration)
        val id = explicitId ?: generationId ?: acpMessageId ?: nextAcpId("acp-turn")
        if (generationId == null) generationId = id
        val diagnostic = recordTerminal(id, state, source, failure)
        if (resolveGeneration(id) != generationId) return diagnostic
        unclaimedAcpResults.clear()
        return finalizeStreaming("turn-end:${++liveSequence}", source, previousGeneration) + diagnostic
    }

    private fun bindLiveAcpTurnRequest(explicitId: String?, update: JsonValue, previousGeneration: String?) {
        if (explicitId == null || previousGeneration == null) return
        val request = update.nonBlankText("clientRequestId")?.let { "request:$it" }
        val matchesRequest = request == previousGeneration && request == submittedGenerationId
        // 接管后的正文没有轮次 ID，首个对应终态才携带 Host 的轮次 ID。
        if (matchesRequest || canAdoptCursorTurn(previousGeneration, explicitId)) {
            bindSubmittedGeneration(previousGeneration, explicitId)
        }
    }

    private fun canAdoptCursorTurn(previous: String, explicit: String): Boolean =
        backend == "cursor" && previous.startsWith("acp-turn:$acpProjectionId:") &&
            terminal(previous) == null && terminal(explicit) == null

    private fun identifiedAcpUserChunk(frame: JsonValue): Pair<String, JsonValue>? {
        if (frame.text("method") != "session/update") return null
        val params = frame.at("params") ?: return null
        if (!matchesTimelineNativeSession(params, nativeSessionId)) return null
        val update = params.at("update") ?: params
        if (acpTimelineUpdateKind(update) != "user_message_chunk") return null
        val messageId = update.text("messageId")?.takeIf { it.isNotBlank() } ?: return null
        val content = visibleAcpUserBlock(params, update) ?: return null
        return "remote-acp-user:message:$messageId" to content
    }

    private fun visibleAcpUserBlock(params: JsonValue, update: JsonValue): JsonValue? {
        if (isHiddenAcpTimelineUpdate(params, update)) return null
        return update.at("content")?.takeIf { RemoteBodyVisibility.allowsUserBlock(it, inheritsHumanSource = false) }
    }

    private fun hideTimelineRow(
        id: String,
        source: Source,
        mayBeArchived: Boolean = false,
        retractLiveBody: Boolean = false,
    ): List<VerifiedConversationEvent> {
        if (source.historical && hasLiveTimelineRow(id) && !retractLiveBody) return emptyList()
        liveContent.remove(id)
        // 历史分页和带原生消息身份的明确隐藏帧都可能指向当前投影尚未加载的存档。
        if (rows.remove(id) == null && !source.historical && !mayBeArchived) return emptyList()
        rowHistorical.remove(id)
        return listOf(VerifiedConversationEvent.TimelineTombstoned(
            source.id("hide-message:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
            projectionOnly = true,
        ))
    }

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
            acceptsCodexTurnToolItem(item, source.historical) && !isHiddenCodexToolItem(item) &&
                explicitTurn(item)?.let { matchesTurnIdentity(it, turnId) } != false
        }
        val resultIds = codexSnapshotResultIds(items)
        return items.flatMap { item -> projectCodexTurnToolItem(item, resultIds, turnId, source) }
    }

    private fun codexSnapshotResultIds(items: List<JsonValue>): Set<String> = items.asSequence()
        .filter { it.text("type") in CODEX_FUNCTION_RESULT_TYPES }
        .flatMap(::codexSnapshotResultCallIds)
        .map(::canonicalToolId)
        .filterNot { it in hiddenToolCallIds }
        .toSet()

    private fun projectCodexTurnToolItem(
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

    private fun hasSettledCodexFunctionResult(ids: List<String>, resultIds: Set<String>): Boolean = ids.any { id ->
        id in resultIds || pendingResults[id]?.status?.let(ToolCallPairing::isTerminalStatus) == true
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
        if (!matchesTimelineNativeSession(params, nativeSessionId)) return false
        val update = params.at("update") ?: params
        val kind = acpTimelineUpdateKind(update)
        if (kind == "tool_call_update") return true
        if (kind != "tool_call") return false
        val callId = extractToolCallId(update, allowRecordIdFallback = true)
        return callId == null || callId !in knownTools || isToolBlockCompleted(update)
    }

    private fun recoverAcpCatchUp(frames: List<JsonValue>, source: Source): List<VerifiedConversationEvent> {
        val flushedHistory = if (!source.historical && acpMessageId?.startsWith("history-acp:") == true) {
            flushTrailingHistoricalAcpTurn(Source(historical = true, time = acpMessageTimestamp))
        } else emptyList()
        val users = collectAcpUserChunks(frames)
        val recoverOtherContent = !acpTurnHadContent
        if (recoverOtherContent && frames.isNotEmpty()) resetAcpTurnContent()
        // 补帧沿用原事件投影，只把展示来源标为快照。
        val catchUpSource = source.copy(catchUpReplay = true)
        return flushedHistory + frames.flatMap { replayAcpCatchUpFrame(it, users, recoverOtherContent, catchUpSource) }
    }

    private fun collectAcpUserChunks(frames: List<JsonValue>): MutableMap<String, MutableList<JsonValue>> {
        val users = linkedMapOf<String, MutableList<JsonValue>>()
        for (frame in frames) {
            val (id, chunk) = identifiedAcpUserChunk(frame) ?: continue
            users.getOrPut(id) { mutableListOf() }.add(chunk)
        }
        return users
    }

    private fun replayAcpCatchUpFrame(
        frame: JsonValue,
        users: MutableMap<String, MutableList<JsonValue>>,
        recoverOtherContent: Boolean,
        source: Source,
    ): List<VerifiedConversationEvent> {
        val id = identifiedAcpUserChunk(frame)?.first
        if (id != null) {
            val snapshot = users.remove(id) ?: return emptyList()
            if (!includesKnownAcpUserChunks(snapshot, acpUserContent[id].orEmpty())) return emptyList()
            acpUserContent[id] = snapshot
            return upsertAcpUserContent(id, snapshot, source)
        }
        // 即使实时正文已到达，仍需补收终态工具结果与任务更新。
        if (!(recoverOtherContent || isAcpToolCatchUpFrame(frame) || frame.isAcpTaskUpdate())) return emptyList()
        return accept(frame, source.historical, source.time, catchUpReplay = true, projectQuickControl = source.projectQuickControl)
    }

    private fun finalizeStreaming(
        eventId: String,
        source: Source,
        previousGeneration: String? = generationId,
    ): List<VerifiedConversationEvent> {
        resetAcpTurnContent()
        return rows.values.filter {
            it.state == "STREAMING" &&
                (it.generationId?.let(::resolveGeneration) == generationId || it.generationId == previousGeneration)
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
            ).withCodexHistoricalPrefix(message, backend, source.historical, completed)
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
        if (assistantContentIsEmpty(parts, timelineSteps, executionSteps, reasoningList)) {
            return retractEmptyContent(id, source)
        }
        val nativeGeneration = rowGeneration(id, explicitGeneration ?: currentTurn(source), previous)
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
            localPlaceholder = id.isTimelinePlaceholder(),
            reasoning = reasoningList,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            timelineSteps = timelineSteps,
            orderSequence = rowOrder,
            historySequence = source.archiveSequenceFor(previous),
            replyPhase = previous?.replyPhase ?: ReplyPhase.UNKNOWN,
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

    private fun retractEmptyContent(id: String, source: Source): List<VerifiedConversationEvent> {
        val hadRow = rows.remove(id) != null
        rowHistorical.remove(id)
        rowSequences.remove(id)
        if (!hadRow) return emptyList()
        return listOf(VerifiedConversationEvent.TimelineTombstoned(
            source.id("empty-tombstone:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
            projectionOnly = true,
        ))
    }

    internal fun projectArchiveAttachments(blocks: List<JsonValue>, row: TimelineMessage, revision: RemoteMediaRevision) =
        extractMessageBlocks(
            blocks, emptyList(), false, revision, row.id, row.orderSequence ?: 0L, row.generationId,
            Source(historical = true, time = row.timestamp, historyRead = revision.historyRead),
        ).parts.filterIsInstance<MessagePart.Attachment>()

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

    private fun rowGeneration(id: String, turn: String?, previous: TimelineMessage?): String {
        val existing = canonicalTimelineTurn(previous?.generationId)
        val observed = canonicalTimelineTurn(turn)
        return when {
            observed == null -> existing ?: "remote-turn:$id"
            isNumericTurnId(observed) && existing != null && !isNumericTurnId(existing) &&
                !existing.startsWith("remote-turn:") -> existing
            else -> observed
        }
    }

    private data class MessagePlacement(
        val id: String,
        val generation: String?,
        val timestamp: Long,
        val order: Long,
        val streaming: Boolean,
        val source: Source,
    )

    private fun upsert(value: JsonValue, fallbackRole: String, streaming: Boolean, seq: Long?, source: Source,
        messageGeneration: String? = generationId, messageTimestamp: Long = source.time,
        inheritsHumanSource: Boolean = false, confirmedClientId: ClientMessageId? = null,
        requireAssistantBlockSource: Boolean = false, inheritsAcpArchiveText: Boolean = false): List<VerifiedConversationEvent> {
        val frame = RemoteMessageFrame(value, fallbackRole, inheritsHumanSource, requireAssistantBlockSource, inheritsAcpArchiveText)
        val id = frame.id(seq)
        if (!recordMessageSequence(id, seq, source)) return emptyList()
        val order = rowOrderSequences.getOrPut(id) { allocateOrder(seq, historical = source.historical) }
        if (frame.rejectsEnvelope()) return hideTimelineRow(id, source, mayBeArchived = frame.nativeId != null)
        if (frame.rejectsAssistantBody()) return hideTimelineRow(id, source)
        val placement = MessagePlacement(id, messageGeneration, messageTimestamp, order, streaming, source)
        return projectVisibleMessage(frame, placement, seq, confirmedClientId)
    }

    private fun recordMessageSequence(id: String, seq: Long?, source: Source): Boolean {
        if (persistentMessageSequence && seq != null && rowSequences[id]?.let { it > seq } == true) return false
        if (source.historical && source.historyRead == null && hasLiveTimelineRow(id)) return false
        if (seq != null) rowSequences[id] = seq
        return true
    }

    private fun projectVisibleMessage(
        frame: RemoteMessageFrame, placement: MessagePlacement, sequence: Long?, confirmedClientId: ClientMessageId?,
    ): List<VerifiedConversationEvent> {
        val source = placement.source
        val extracted = extractMessageBlocks(
            frame.visibleBlocks(), frame.extraToolCalls(), placement.streaming,
            RemoteMediaRevision(placement.id, sequence, source.historical, source.historyRead),
            placement.id, placement.order, placement.generation, source,
        )
        if (frame.isToolResult) {
            return extracted.updatedOwnerEvents + projectTopLevelToolResult(frame.body, frame.envelope, extracted.parts, source)
        }
        val previous = rows[placement.id]
        val clientId = confirmedClientId ?: userRequestsByItem[placement.id] ?: previous?.clientMessageId
        val candidate = buildTimelineMessage(frame, placement, extracted, previous, clientId)
        if (candidate.shouldDropProjectedBody()) {
            return suppressProjectedMessage(frame, candidate, source, confirmedClientId, extracted.updatedOwnerEvents)
        }
        return publishProjectedMessage(candidate, placement, extracted.updatedOwnerEvents)
    }

    private fun buildTimelineMessage(
        frame: RemoteMessageFrame, placement: MessagePlacement, extracted: ExtractedMessageContent,
        previous: TimelineMessage?, clientId: ClientMessageId?,
    ): TimelineMessage {
        val rawParts = frame.rawParts(extracted.parts)
        val steps = extracted.timelineSteps
        val sanitized = ContextInjectionFilter.sanitizeParts(
            parts = rawParts,
            role = ContextInjectionFilter.contentSanitizationRole(frame.role),
            streaming = placement.streaming,
            reasoning = steps.toMessageReasonings(),
            timelineSteps = steps,
        )
        return TimelineMessage(
            placement.id, frame.role, sanitized.parts, previous?.timestamp?.takeIf { it > 0L } ?: placement.timestamp,
            if (placement.streaming) "STREAMING" else "CONFIRMED", ConversationId(sessionId),
            clientMessageId = clientId,
            generationId = rowGeneration(placement.id, placement.generation, previous),
            executionSteps = mergeDerivedExecutionSteps(sanitized.timelineSteps, previous?.executionSteps.orEmpty()),
            localPlaceholder = placement.id.isTimelinePlaceholder(),
            reasoning = sanitized.reasoning,
            visibility = frame.visibility,
            messageType = frame.messageType,
            timelineSteps = sanitized.timelineSteps,
            orderSequence = placement.order,
            bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
            hasUnverifiedBody = frame.hasUnverifiedBody(rawParts),
            historySequence = placement.source.archiveSequenceFor(previous),
            replyPhase = previous.mergedReplyPhase(frame.body, frame.envelope),
        ).retainingVerifiedBody(previous)
    }

    private fun suppressProjectedMessage(
        frame: RemoteMessageFrame, row: TimelineMessage, source: Source, client: ClientMessageId?,
        ownerEvents: List<VerifiedConversationEvent>,
    ): List<VerifiedConversationEvent> {
        if (frame.hasExplicitlyHiddenBody()) {
            // 带读取代次的快照可明确撤下实时投影中同一原生消息的正文。
            return ownerEvents + hideTimelineRow(row.id, source, mayBeArchived = frame.nativeId != null,
                retractLiveBody = source.historyRead != null)
        }
        if (row.sender == "user" || row.hasUnverifiedBody) {
            return listOfNotNull(client?.takeUnless { source.historical }?.let { userEchoAccepted(row.id, it, source.time) })
        }
        return ownerEvents + retractEmptyContent(row.id, source)
    }

    private fun publishProjectedMessage(
        candidate: TimelineMessage, placement: MessagePlacement, ownerEvents: List<VerifiedConversationEvent>,
    ): List<VerifiedConversationEvent> {
        val row = candidate.copy(contentRevision = nextRevision())
        val source = placement.source
        rows[row.id] = row
        rowHistorical[row.id] = source.historical
        val origin = if (placement.streaming || row.hasExecutionSteps) source.presentationOrigin else StreamPresentationOrigin.SNAPSHOT
        // 先呈现持久行再撤下已被接管的临时工具行，同轮工具调用键负责去重。
        val (replacedRows, updates) = ownerEvents.partition { it is VerifiedConversationEvent.TimelineTombstoned }
        return updates + VerifiedConversationEvent.TimelineUpsert(
            source.id("message:${row.id}:$revision"), source.time, revision, row, presentationOrigin = origin,
        ) + replacedRows
    }

    private fun projectTopLevelToolResult(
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

    private fun contentText(value: JsonValue): String = value.array("content").orEmpty().mapNotNull {
        if (it.text("type") == "text" && RemoteBodyVisibility.allowsAssistantBody(it)) it.text("text") else null
    }.joinToString("")

    private fun parseToolBlockStep(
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

    private fun projectToolQuickControl(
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
}

private val ACP_CONTENT_AFTER_FAILURE_KINDS = setOf(
    "agent_message_chunk", "agent_message", "agent_thought_chunk", "agent_thought", "tool_call",
)
private val DURABLE_TOOL_CALL_TYPES = setOf("tool/call", "tool_start", "tool_call")

private val ASSISTANT_BODY_DELTA_TYPES = setOf("text-delta", "reasoning-delta", "thinking-delta", "thought-delta")

internal val TOOL_USE_BLOCK_TYPES = setOf(
    "tool_use",
    "tool_call",
    "toolCall",
    "tool-call",
    "function_call",
    "functionCall",
)

private val HARNESS_TODO_TOOLS = setOf("todo_write", "todowrite")

internal val TOOL_RESULT_BLOCK_TYPES = setOf(
    "tool_result",
    "toolResult",
    "tool-result",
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
