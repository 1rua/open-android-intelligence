package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

/** 每个仓储实例只持有一个 Endpoint，原生消息 ID 无需通过字符串猜测后端。 */
internal class RemoteTimelineProjection(internal val sessionId: String, internal val nativeSessionId: String = RemoteLocalIds.decode(sessionId),
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val mediaReference: ((String, JsonValue, RemoteMediaRevision) -> MessagePart.Attachment?)? = null,
    internal val persistentMessageSequence: Boolean = true,
    private val matchStartedGenerationToSubmission: Boolean = true,
    internal val backend: String = "harness",
    private val allocateRevision: (() -> Long)? = null,
) {
    val rows = linkedMapOf<String, TimelineMessage>()
    var generationId: String? = null
        internal set

    var generationState = GenerationState.IDLE
        internal set

    val idleHistory = RemoteIdleHistory()
    val acpHistoryReads = AcpHistoryReads()
    var clientRequestId: String? = null
        internal set

    var terminalGeneration: Pair<String, GenerationState>? = null
        internal set

    internal var revision = 0L

    internal fun nextRevision(): Long = (allocateRevision?.invoke() ?: (revision + 1L)).also { revision = it }

    internal var lastSeq: Long? = null
    internal val quickControl = RemoteQuickControlProjection(nativeSessionId)
    val projectedQuickControl = quickControl.snapshot
    internal val turnFileChanges = mutableMapOf<String, TurnFileChangeSummary>()
    internal val liveTurnDiffs = mutableSetOf<String>()

    fun authoritativeTurnFileChanges(): Map<String, TurnFileChangeSummary> = turnFileChanges.toMap()

    data class TerminalReceipt(
        val generationId: String,
        val state: GenerationState,
        val occurredAt: Long,
        val failure: ConversationFailure? = null,
    )

    internal val terminals = mutableMapOf<String, TerminalReceipt>()
    internal val failureRowIds = mutableMapOf<String, String>()
    internal val generationAliases = mutableMapOf<String, String>()

    // 仅标识 beginTurn 建立的本地等待窗口，不授权使用通知中的原生身份。
    var submittedGenerationId: String? = null
        internal set

    fun resolveGeneration(id: String): String = generationAliases[id] ?: id

    fun isUnconfirmedGeneration(id: String): Boolean = generationAliases[id] == id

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

    internal val attempts = mutableMapOf<String, AssistantContent>()
    internal val harnessAttemptSegments = HarnessAttemptSegments()
    internal val attemptNextIndices = mutableMapOf<String, Long>()
    internal val attemptTurns = mutableMapOf<String, String>()
    internal val hiddenAttempts = mutableSetOf<String>()
    internal val harnessReplyAttempts = HarnessReplyAttempts(enabled = backend == "harness")
    internal val priorStreams = PriorStreamEvidence()
    internal val liveContent = mutableMapOf<String, AssistantContent>()
    internal val codexContent = mutableMapOf<String, AssistantContent>()
    internal val codexAgentMessages = mutableMapOf<String, StringBuilder>()
    internal val codexArchivePagination = CodexArchivePagination()
    internal val hiddenCodexItems = CodexHiddenItems()
    internal val rowHistorical = mutableMapOf<String, Boolean>()

    internal fun hasLiveTimelineRow(id: String): Boolean = rowHistorical[id] == false

    internal val rowSequences = mutableMapOf<String, Long>()
    internal val rowOrderSequences = mutableMapOf<String, Long>()

    internal data class PendingToolResult(
        val output: String?,
        val failed: Boolean,
        val status: NativeExecutionStatus,
        val occurredAt: Long,
        val fileChanges: List<FileChangeEntry>,
    )

    internal var toolTurn: String? = null
    internal val knownTools = TurnToolRecords<NativeExecutionStep>()
    internal val lateQuestions = HarnessLateQuestions()
    internal val toolOwnerMessageId = TurnToolRecords<String>()

    // 决策前已显示的独立工具保留原归属，迟到的归档只更新原行。
    internal val decisionToolRows = mutableSetOf<String>()
    internal val toolGenerationByCallId = TurnToolRecords<String>()

    /** 记录 Codex 等后端历史数字 turn 序号与原生 turnId 的等价关系，避免活跃回合收尾失配。 */
    internal val historicalTurnAliases = mutableMapOf<String, String>()

    /** 记录已过滤的内部协议工具调用 ID，防止其后续结果或增量残留在缓冲或时间线中。 */
    internal val hiddenToolCallIds = TurnToolRecords<Unit>()
    internal val toolCallAliases = TurnToolRecords<String>()
    internal val codexFileChanges = TurnToolRecords<JsonValue.JArray>()

    /** 乱序结果等到同轮同调用的开始事件后才进入时间线。 */
    internal val pendingResults = TurnToolRecords<PendingToolResult>()
    internal val unclaimedAcpResults = mutableMapOf<String, PendingToolResult>()
    internal var nextOrderSequence = 0L

    internal inline fun <T> inToolTurn(turn: String?, action: () -> T): T {
        val previous = toolTurn
        toolTurn = turn
        return try { action() } finally { toolTurn = previous }
    }

    /** 保留原生 callId，并在存取时核对轮次。历史别名确立后，访问同轮的唯一记录。 */
    internal inner class TurnToolRecords<T> {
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
        fun uniqueOwner(id: String): T? = byCall[id]?.values?.singleOrNull()
        fun currentValues(): List<T> = byCall.values.mapNotNull { it[if (toolTurn == null) null else key(it)] }
        fun removeValues(value: T) { byCall.values.forEach { it.values.removeAll { stored -> stored == value } } }
        fun replaceValues(transform: (T) -> T) { byCall.values.forEach { it.replaceAll { _, value -> transform(value) } } }
    }

    /** 查询工具调用当前绑定的宿主消息行 ID，供历史分页收集归属行。 */
    fun ownerMessageIdForTool(callId: String, turn: String? = null): String? = inToolTurn(turn) {
        ToolCallPairing.normalizeCallId(callId)?.let { toolOwnerMessageId[canonicalToolId(it)] }
    }

    internal fun matchesTurnIdentity(candidate: String?, target: String?): Boolean {
        val c = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val t = target?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (c == t) return true
        val rc = resolveGeneration(canonicalHistoricalTurnId(c) ?: c)
        val rt = resolveGeneration(canonicalHistoricalTurnId(t) ?: t)
        return rc == rt
    }

    internal fun canonicalTimelineTurn(turn: String?): String? = canonicalHistoricalTurnId(turn)?.let(::resolveGeneration)

    internal fun verifyArchiveTurns(history: RemoteHistoryPage, recent: Boolean) {
        if (recent && history.origin == RemoteHistoryOrigin.ACP_SESSION_HISTORY) return bindAcpToolTurns(history.records)
        if (history.origin != RemoteHistoryOrigin.CODEX_SESSION_HISTORY) return
        for ((number, native) in history.records.codexHistoryTurnAliases()) {
            if (historicalTurnAliases.entries.any { (other, id) -> other != number && id == native }) continue
            historicalTurnAliases.putIfAbsent(number, native)
        }
    }

    internal fun observeArchivedUserEcho(record: JsonValue, recent: Boolean) {
        val event = record.historyEvent()
        val data = event.at("data") ?: return
        val turn = canonicalTimelineTurn(data.let(::explicitTurn) ?: historicalTurnId) ?: return
        when (event.text("type")) {
            "turn/start" -> userEchoes.openCodexTurn(turn, historical = true)
            "user/message" -> observeArchiveInput(record, event, data, turn, recent)
        }
    }

    private fun observeArchiveInput(record: JsonValue, event: JsonValue, data: JsonValue, turn: String, recent: Boolean) {
        val message = data.at("message") ?: data
        val item = message.nonBlankText("id") ?: return
        val blocks = record.visibleArchiveUserBlocks(event, data, message)
        if (backend == "codex") userEchoes.observeCodex(turn, item, blocks, historical = true)
        else if (backend != "harness") {
            userEchoes.observeAcpArchive(item, record, blocks, recent, item in rows)
            if (blocks != null) observeAcpUser(record, turn, item, blocks)
        }
    }

    private fun observeAcpUser(record: JsonValue, turn: String, item: String, blocks: List<JsonValue>) {
        // 无媒体读取代次时同 ID 实时行会阻止历史正文重写，单独补齐已核验的归档位置。
        val live = rows[item] ?: return
        if (userEchoes.matchesExistingAcp(live, blocks) && matchesTurnIdentity(live.generationId, turn)) {
            rows[item] = archiveTimelineFacts(live, record).copy(localPlaceholder = false)
        }
    }

    internal fun archiveTimelineFacts(row: TimelineMessage, record: JsonValue): TimelineMessage {
        val data = record.historyEvent().at("data")
        val turn = canonicalTimelineTurn(data?.let(::explicitTurn) ?: historicalTurnId)
        if (row.state == "STREAMING" && isNumericTurnId(turn) && row.generationId != turn) return row
        val generation = rowGeneration(row.id, turn, row)
        return row.withArchiveTimelineFacts(record, generation)
    }

    /** 仅随历史页交付撤回，镜像在同一事务内替换。只读状态核对不改变本机可见消息。 */
    internal fun acpHistoryRetractions(pageIds: Set<String>, idle: Boolean, recent: Boolean, complete: Boolean): Map<String, Long> =
        priorStreams.coveredBy(this, pageIds, idle, recent, complete).associate { it.id to nextRevision() }

    internal var acpSentAfter: Long? = null
    internal fun recordAcpBoundary() {
        if (backend != "harness" && backend != "codex") acpSentAfter = priorStreams.archiveTail
    }

    internal var historicalTurnId: String? = null
    internal var lastHistoricalNumberedTurn: Long? = null
    internal val historicalNumberedTurnEnds = HistoricalNumberedTurnEnds()
    internal var lastHistoricalTimestamp = 0L
    internal val userEchoes = RemoteUserEchoes(backend)
    internal val userRequestsByItem = mutableMapOf<String, ClientMessageId>()

    internal fun acceptUserEcho(turn: PendingTurn, item: String?): List<VerifiedConversationEvent> {
        val explicit = userEchoes.accept(turn.requestGeneration, turn.generation, item, terminal(turn.generation) != null)
        return explicit?.let { bindUserRequest(it.first, it.second) } ?: matchCodexUserEcho()
    }

    internal fun matchCodexUserEcho(): List<VerifiedConversationEvent> =
        userEchoes.matchCodex(rows).flatMap { (item, client) -> bindUserRequest(item, client) }

    // 历史回放与当前回复可能交错，两者只结算各自正在拼接的消息。
    internal var liveAcpMessage: AcpAssistantMessage? = null
    internal var historicalAcpMessage: AcpAssistantMessage? = null
    internal val acpHistoricalUserIds = mutableSetOf<String>()
    internal val acpUserContent = mutableMapOf<String, MutableList<JsonValue>>()
    internal val acpDeviceFragments = AcpDeviceFragments(::canonicalTimelineTurn)
    internal var liveSequence = 0L
    internal val projectionId by lazy { UUID.randomUUID().toString() }

    fun freezeDecisionBoundary(occurredAt: Long, observedTurn: String? = generationId): RemoteDecisionBoundary {
        if (backend == "harness" || backend == "codex") return freezeNativeDecisionBoundary(occurredAt, observedTurn)
        val anchor = rows.values.latestVisibleDecisionRow { hasLiveTimelineRow(it.id) }?.id
        return RemoteDecisionBoundary(anchor, freezeAcpExecutionSegment(occurredAt))
    }

    /** 收尾历史执行段，仍在运行的工具保留原状态。 */
    fun finishHistoricalReplay(
        historyRead: Long? = null,
        activeGenerationId: String? = null,
        inferTrailingActiveTurnAlias: Boolean = true,
        latestTurnNumber: Long? = null,
    ): FinishedHistoricalReplay {
        val source = Source(historical = true, time = lastHistoricalTimestamp, historyRead = historyRead)
        val pendingUsers = projectBufferedUsers(acpDeviceFragments.finish(source))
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
        return FinishedHistoricalReplay(pendingUsers + aligned + trailing + finalized, ended, codexActive)
    }

    fun markAcpQuestionRequested(): String {
        val previous = generationId
        val turn = ensureAcpLiveGeneration()
        if (turn != previous) {
            submittedGenerationId = null
            liveAcpMessage = null
        }
        generationState = GenerationState.RUNNING
        return turn
    }

    fun beginTurn(localRequestId: String) {
        recordAcpBoundary()
        generationAliases.putIfAbsent(localRequestId, localRequestId)
        submittedGenerationId = localRequestId
        generationId = localRequestId
        generationState = GenerationState.QUEUED
        liveAcpMessage = null
    }

    fun confirmGeneration(id: String) {
        val previous = generationId
        if (previous != id && previous != submittedGenerationId) submittedGenerationId = null
        // 只有本地 request 身份等待远端回执时才做身份迁移；新一轮真实 turn
        // 不能继承上一轮已经记录的终态。
        if (previous != null && previous != id) bindStartedTurn(previous, id)
        generationId = id
        terminals[id]?.let { receipt ->
            terminalGeneration = id to receipt.state
            generationState = receipt.state
        } ?: run { generationState = GenerationState.RUNNING }
    }

    private fun bindStartedTurn(previous: String, id: String) {
        if (!matchStartedGenerationToSubmission || !isUnconfirmedGeneration(previous)) return
        generationAliases[previous] = id
        terminals[previous]?.let { receipt -> terminals.putIfAbsent(id, receipt.copy(generationId = id)) }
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

    internal val nativeFrames = RemoteTimelineNativeFrameProjection(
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

    internal fun projectArchiveAttachments(blocks: List<JsonValue>, row: TimelineMessage, revision: RemoteMediaRevision) =
        extractMessageBlocks(
            blocks, emptyList(), false, revision, row.id, row.orderSequence ?: 0L, row.generationId,
            Source(historical = true, time = row.timestamp, historyRead = revision.historyRead),
        ).parts.filterIsInstance<MessagePart.Attachment>()
}
