package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 取同帧事实与发布必须串行，旧读不能越过较新的发布；锁序为发布器到投影。 */
internal class RemoteGenerationState {
    private val lock = Any()
    private var closed = false
    private val current = MutableStateFlow(GenerationSnapshot(null, GenerationState.IDLE))
    val snapshot = current.asStateFlow()
    private val currentId = MutableStateFlow<String?>(null)
    val generationId = currentId.asStateFlow()
    private val currentState = MutableStateFlow(GenerationState.IDLE)
    val generationState = currentState.asStateFlow()

    fun publish(read: () -> GenerationSnapshot) = synchronized(lock) {
        if (!closed) update(read())
    }
    fun close() = synchronized(lock) {
        closed = true
        update(GenerationSnapshot(null, GenerationState.IDLE))
    }
    private fun update(value: GenerationSnapshot) {
        currentId.value = value.generationId
        currentState.value = value.state
        current.value = value
    }
}

/** 首屏活动信息只随当前读取更新，后续分页和迟到的并发读取不参与判断。 */
internal class RemoteIdleHistory {
    data class Read(val order: Long, val generationId: String?, val state: GenerationState) {
        fun matches(activeId: String?, activeState: GenerationState): Boolean =
            generationId == activeId && state == activeState
    }

    private var latestRead = 0L
    private var disconnectedQuestionTurn: String? = null
    var confirmed = false
        private set

    /** 连接断开后，保留的旧运行态无法证明新订阅上收到的问卷属于该轮。 */
    fun disconnectQuestionTurn(id: String?) { disconnectedQuestionTurn = id }
    fun confirmQuestionTurn(id: String?) {
        if (id == disconnectedQuestionTurn) disconnectedQuestionTurn = null
    }
    fun mayBindQuestionTurn(id: String): Boolean = id != disconnectedQuestionTurn

    fun begin(cursor: String?, generationId: String?, state: GenerationState): Read? =
        if (cursor == null) Read(++latestRead, generationId, state) else null

    fun apply(read: Read, history: RemoteHistoryPage, activeId: String?, state: GenerationState, lastSeq: Long?): Boolean {
        if (read.order != latestRead || !read.matches(activeId, state)) return false
        val revision = history.revision
        if (revision != null && lastSeq != null && revision < lastSeq) return false
        val authoritative = history.activityKnown && revision != null
        confirmed = authoritative && history.activeGenerationId == null
        return authoritative
    }
}

internal fun RemoteTimelineProjection.questionTurn(): String? = generationId
    ?.takeIf(idleHistory::mayBindQuestionTurn)
    ?.takeIf { generationState == GenerationState.RUNNING || generationState == GenerationState.QUEUED }

internal fun RemoteTimelineProjection.disconnectQuestionTurn() = synchronized(this) {
    idleHistory.disconnectQuestionTurn(generationId)
}

internal fun ReplayedRemoteTimeline.bindHarnessQuestions(id: String, target: RemoteTimelineProjection, questions: RemoteQuestionInbox) {
    val turn = harnessQuestionTurn ?: return
    target.idleHistory.confirmQuestionTurn(turn)
    questions.bindTurn(id, turn)
}

internal fun Map<String, PendingTurn>.awaitHistoryTerminal(target: RemoteTimelineProjection, generationId: String) = synchronized(this) {
    val retired = synchronized(target) { values.filter { target.resolveGeneration(it.generation) == generationId } }
    retired.forEach { it.awaitingTerminalEvidence = true }
}

internal fun RemoteTimelineProjection.generationSnapshot(conversationId: String): GenerationSnapshot {
    val turnId = generationId
    return GenerationSnapshot(turnId, generationState, conversationId, turnId?.let(::terminal)?.failure,
        idleConfirmed = turnId == null && generationState == GenerationState.IDLE && idleHistory.confirmed)
}

/** 推断出的活动身份不能替换中断目标，但明确的旧轮结束记录仍可结算。 */
internal fun RemoteHistoryPage.canReconcileHarnessTurn(end: JsonValue?): Boolean =
    end != null || activeGenerationId == null || explicitActiveGenerationId != null

/** 历史结束记录须和实时投影使用同一轮次身份及可见性规则。 */
internal fun List<JsonValue>.harnessTurnEnd(matches: (String) -> Boolean): JsonValue? =
    asReversed().firstNotNullOfOrNull { record ->
        val event = record.visibleHarnessTurnEnd() ?: return@firstNotNullOfOrNull null
        val data = event.at("data") ?: return@firstNotNullOfOrNull null
        val id = data.text("turnId") ?: data.number("turn")?.toString() ?: return@firstNotNullOfOrNull null
        event.takeIf { matches(id) }
    }

internal fun JsonValue.visibleHarnessTurnEnd(): JsonValue? {
    val event = at("event") ?: this
    if (event.text("type") != "turn/end" || RemoteBodyVisibility.isHidden(this) || RemoteBodyVisibility.isHidden(event)) return null
    return event
}

/** 宿主的 aborted 与 cancelled 使用同一个取消回执。 */
internal fun JsonValue.normalizedTurnEndKind(): String? =
    text("kind").let { kind -> if (kind == "aborted") "cancelled" else kind }

/** 未绑定原生身份的本机提交仍可能对应刚结束的轮次。 */
internal fun RemoteTimelineProjection.mayOwnTerminal(generation: String, requestGeneration: String, ended: String): Boolean =
    synchronized(this) {
        val resolved = resolveGeneration(generation)
        resolved == ended || resolved == requestGeneration
    }

internal fun RemoteTimelineProjection.TerminalReceipt.toRemoteTurnEvent(conversationId: String): VerifiedConversationEvent? =
    when (state) {
        GenerationState.CANCELLED -> VerifiedConversationEvent.GenerationCancelled(
            "remote-cancelled:$generationId", occurredAt, generationId, ConversationId(conversationId),
        )
        GenerationState.COMPLETED, GenerationState.FAILED -> {
            val status = if (state == GenerationState.FAILED) AgentMessageStatus.FAILED else AgentMessageStatus.COMPLETED
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(generationId.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
            val syntheticUser = "remote-turn-$digest"
            VerifiedConversationEvent.MessageStatus(
                "remote-terminal:$generationId", occurredAt, ConversationId(conversationId),
                syntheticUser, ClientMessageId(syntheticUser), status, 2,
                if (status == AgentMessageStatus.FAILED) AgentMessageErrorCode.AGENT_REQUEST_FAILED else null,
                generationId, failure,
            )
        }
        else -> null
    }
