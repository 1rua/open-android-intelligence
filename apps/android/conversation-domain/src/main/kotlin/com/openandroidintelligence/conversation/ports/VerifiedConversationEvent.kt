package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.*

sealed interface VerifiedConversationEvent {
    val eventId: String
    val occurredAt: Long

    data class MessageAccepted(
        override val eventId: String,
        override val occurredAt: Long,
        val messageId: String,
        val correlationId: String,
        val conversationId: ConversationId? = null,
        /** Legacy Gateway acceptance also means delivered; native Core can acknowledge admission only. */
        val agentReceived: Boolean = true,
    ) : VerifiedConversationEvent

    data class MessageStatus(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId,
        val messageId: String,
        val clientMessageId: ClientMessageId,
        val status: AgentMessageStatus,
        val revision: Long,
        val errorCode: AgentMessageErrorCode?,
        val generationId: String? = null,
        val failure: ConversationFailure? = null,
    ) : VerifiedConversationEvent
    data class GenerationCancelled(
        override val eventId: String,
        override val occurredAt: Long,
        val generationId: String,
        val conversationId: ConversationId? = null,
        /** 本机确认附件消息尚未派发时，按该消息身份恢复草稿。 */
        val undispatchedAttachmentClientId: ClientMessageId? = null,
    ) : VerifiedConversationEvent
    data class CommandResult(
        override val eventId: String,
        override val occurredAt: Long,
        val command: String,
        /** 只有 [CommandOutcome.CREATED_CONVERSATION] 与有效 [conversationId] 同时出现才可切换会话。 */
        val outcome: CommandOutcome = CommandOutcome.OUTCOME_UNKNOWN,
        val sourceConversationId: ConversationId? = null,
        val sourceMessageId: String? = null,
        val conversationId: ConversationId? = null,
    ) : VerifiedConversationEvent

    data class TitleUpdated(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId,
        val newTitle: String,
    ) : VerifiedConversationEvent

    /** Account-wide metadata changed; fetch committed organization and history again. */
    data class ConversationsChanged(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId? = null,
        val deleted: Boolean = false,
    ) : VerifiedConversationEvent

    data class TimelineUpsert(
        override val eventId: String,
        override val occurredAt: Long,
        val revision: Long,
        val message: TimelineMessage,
        /** 仅供临时呈现区分实时正文与历史同步，不进入消息持久化。 */
        val presentationOrigin: StreamPresentationOrigin = StreamPresentationOrigin.SNAPSHOT,
        /** 与持久回复一同生效的临时投影撤回。 */
        val projectionRetractions: Map<String, Long> = emptyMap(),
    ) : VerifiedConversationEvent

    /** Native execution facts have their own revision domain, separate from message content. */
    data class ExecutionStepsUpdated(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId,
        val generationId: String,
        val executionRevision: Long,
        val steps: List<NativeExecutionStep>,
        val clientMessageId: String? = null,
        val userMessageId: String? = null,
        /** 仅供临时呈现区分实时执行与快照同步，不影响执行步骤事实。 */
        val presentationOrigin: StreamPresentationOrigin = StreamPresentationOrigin.SNAPSHOT,
    ) : VerifiedConversationEvent

    /** 单轮次文件变动汇总更新（支持协议原生权威 Diff 或聚合结果）。 */
    data class TurnFileChangesUpdated(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId,
        val generationId: String,
        val summary: TurnFileChangeSummary,
    ) : VerifiedConversationEvent

    data class TimelineTombstoned(
        override val eventId: String,
        override val occurredAt: Long,
        val messageId: String,
        val revision: Long,
        val conversationId: ConversationId? = null,
        /** 仅撤下临时展示，不产生正文或附件删除事实。 */
        val projectionOnly: Boolean = false,
    ) : VerifiedConversationEvent

    data class SnapshotInvalidated(
        override val eventId: String,
        override val occurredAt: Long,
        val snapshotRevision: Long,
        val conversationId: ConversationId? = null,
    ) : VerifiedConversationEvent

    /**
     * The Gateway asked the phone to decide one command execution (§7.2).
     *
     * This is a request, not a message: it never becomes a chat bubble and no
     * user turn is spent on it. [request] carries the tiers the Gateway offers,
     * which is the only set the UI may draw.
     */
    data class ApprovalRequested(
        override val eventId: String,
        override val occurredAt: Long,
        val request: ApprovalRequest,
        val conversationId: ConversationId? = null,
    ) : VerifiedConversationEvent

    /**
     * How one approval ended (§7.2).
     *
     * The Gateway owns every terminal outcome, including `timeout` and
     * `withdrawn`: a card may grey itself out on its own countdown, but only
     * this event is allowed to say what actually happened.
     */
    data class ApprovalResolved(
        override val eventId: String,
        override val occurredAt: Long,
        val approvalId: ApprovalId,
        val outcome: ApprovalOutcome,
        val decidedAt: Long? = null,
        val conversationId: ConversationId? = null,
    ) : VerifiedConversationEvent

    /** 保留无法显示为审批卡的操作，供用户通过宿主入口处理。 */
    data class ApprovalTextFallback(
        override val eventId: String,
        override val occurredAt: Long,
        val conversationId: ConversationId,
        val approvalId: ApprovalId? = null,
        val command: String,
        val reason: String = "",
        val commands: List<String> = emptyList(),
        val diagnosticCode: String? = null,
        val anchorMessageId: String? = null,
    ) : VerifiedConversationEvent

    /** A phone-held queue item changed state without becoming a new Agent turn yet. */
    data class PendingDeliveryUpdated(
        override val eventId: String,
        override val occurredAt: Long,
        val delivery: PendingDelivery,
    ) : VerifiedConversationEvent
}
