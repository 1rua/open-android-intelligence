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

        /** 仅对账读取前后未变化的旧轮次，较早的宿主修订不能替换实时投影。 */
        fun replacedBy(history: RemoteHistoryPage, activeId: String?, activeState: GenerationState, lastSeq: Long?): String? {
            if (!matches(activeId, activeState) || (history.revision ?: return null) < (lastSeq ?: -1)) return null
            return generationId?.takeUnless { it == history.activeGenerationId }
        }
    }

    private var latestRead = 0L
    var confirmed = false
        private set

    fun begin(cursor: String?, generationId: String?, state: GenerationState): Read? =
        if (cursor == null) Read(++latestRead, generationId, state) else null

    fun apply(read: Read, history: RemoteHistoryPage): Boolean {
        if (read.order != latestRead) return false
        val authoritative = history.activityKnown && history.revision != null
        confirmed = authoritative && history.activeGenerationId == null
        return authoritative
    }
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
internal fun RemoteHistoryPage.harnessTurnEnd(matches: (String) -> Boolean): JsonValue? =
    records.asReversed().firstNotNullOfOrNull { record ->
        val event = record.at("event") ?: record
        if (event.text("type") != "turn/end") return@firstNotNullOfOrNull null
        val data = event.at("data") ?: return@firstNotNullOfOrNull null
        val id = data.text("turnId") ?: data.number("turn")?.toString() ?: return@firstNotNullOfOrNull null
        event.takeIf { matches(id) && !RemoteBodyVisibility.isHidden(record) && !RemoteBodyVisibility.isHidden(event) }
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
