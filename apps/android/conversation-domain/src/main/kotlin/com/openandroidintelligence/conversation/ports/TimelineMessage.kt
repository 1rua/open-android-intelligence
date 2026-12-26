package com.openandroidintelligence.conversation.ports

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 正文来源由 Android 的构造入口或加密镜像确定，与消息身份和修订号独立。 */
enum class MessageBodyOrigin {
    LOCAL_SUBMISSION,
    REMOTE_VISIBLE,
    UNVERIFIED,
    /** 仅供仍使用旧过滤规则的非 Remote 构造入口。旧缓存缺字段时读取为 UNVERIFIED。 */
    LEGACY_COMPAT,
}

/** 临时回复在宿主上的开始位置和本行所属内容块，跨连接只用于核对尝试与分段。 */
data class StreamAttemptPosition(
    val turn: Long,
    val step: Long,
    val startedAfterSequence: Long,
    val attemptId: String? = null,
    val blockKeys: Set<String> = emptySet(),
)

data class TimelineMessage(
    val id: String,
    val sender: String,
    val parts: List<MessagePart>,
    val timestamp: Long,
    val state: String = "CONFIRMED",
    /** 事件声明的原始会话。 */
    val conversationId: ConversationId? = null,
    val errorCode: String? = null,
    val batchId:String?=null,
    val clientMessageId: ClientMessageId? = null,
    val localSubmissionFailure: String? = null,
    /** 宿主明确发布的单条正文版本；缺少时沿用既有兼容路径。 */
    val contentRevision: Long? = null,
    /** 实时或历史事件确认的轮次。 */
    val generationId: String? = null,
    val executionSteps: List<NativeExecutionStep> = emptyList(),
    /** 仅端侧临时流式行设为 true；不能从真实 ID 的字符串形式猜测。 */
    val localPlaceholder: Boolean = false,
    val reasoning: List<MessageReasoning> = emptyList(),
    val isMeta: Boolean = false,
    /** 协议层声明的消息可见性标识（如 hidden/internal/visible）。 */
    val visibility: String? = null,
    /** 协议层声明的消息类型标识（如 system/context/control/chat）。 */
    val messageType: String? = null,
    /** 保留未经上下文净化前的原始分段，供持久化只读镜像在投影层按最新规则重新计算。 */
    val rawParts: List<MessagePart>? = null,
    /** 统一有序异构执行步骤（思考与工具调用严格按到达顺序/内容块原始索引排列）。 */
    val timelineSteps: List<ExecutionTimelineStep> = emptyList(),
    /** 该消息首次出现在会话时间线中的单调顺序号（协议 seq 或实时到达序），结果更新不改写。 */
    val orderSequence: Long? = null,
    val bodyOrigin: MessageBodyOrigin = MessageBodyOrigin.LEGACY_COMPAT,
    /** 当前帧缺少可信正文，附件、思考或工具可独立更新。 */
    val hasUnverifiedBody: Boolean = false,
    /** 继承正文时记录它实际通过校验的修订。 */
    val verifiedBodyRevision: Long? = null,
    val failure: ConversationFailure? = null,
    /** 未标阶段的正文保留实时阅读，显式阶段随消息保存。 */
    val replyPhase: ReplyPhase = ReplyPhase.UNKNOWN,
    /** 同一会话的归档位置，独立于本机接收序与内容修订。 */
    val historySequence: Long? = null,
    /** 此消息之后有独立决策点。即使决策卡不可恢复，执行过程也从此分段。 */
    val endsExecutionSegment: Boolean = false,
    /** 当前快照明确隐藏了部分正文。后续合并只能展示该快照仍允许显示的块。 */
    val hasHiddenBodyBlocks: Boolean = false,
    val streamAttemptPosition: StreamAttemptPosition? = null,
    /** 正式归档已扣除的决策前分段，仅记录同一会话内已核验的行身份。 */
    val executionPrefixIds: List<String> = emptyList(),
    /** 归档自报的请求号只用于排除身份冲突，不能充当本机受理回执。 */
    val archiveRequestIds: Set<String> = emptySet(),
    /** 仅在向前分页时见过的记录不得按内容认领实时提交。 */
    val olderHistoryOnly: Boolean = false,
    /** 实时行对应轮次开始时已知的归档尾序。 */
    val sentAfterSequence: Long? = null,
    /** 端侧生成的序号只在同一份投影内可比，空值沿用宿主序号规则。 */
    val localOrderSource: String? = null,
) {
    fun conflictsWithRequest(client: ClientMessageId?): Boolean =
        archiveRequestIds.isNotEmpty() && (client == null || archiveRequestIds.singleOrNull() != client.value)

    val bodyVisibilityRevision: Long get() = when {
        bodyOrigin == MessageBodyOrigin.UNVERIFIED -> 0L
        hasUnverifiedBody -> verifiedBodyRevision ?: 0L
        else -> contentRevision ?: 0L
    }

    /** 明确删除的消息身份不能因缺少正文而被本地发送副本补回。 */
    val isDeleted: Boolean get() = state.equals("DELETED", ignoreCase = true) || state.equals("TOMBSTONED", ignoreCase = true)

    /** 是否包含原生或统一时间线中的工具调用步骤。 */
    val hasExecutionSteps: Boolean
        get() = executionSteps.isNotEmpty() || timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep }

    /** 是否包含思考块或统一时间线中的思考步骤。 */
    val hasReasoningSteps: Boolean
        get() = reasoning.isNotEmpty() || timelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }

    /** 同一消息后续快照继承已知边界，再独立核对正文、附件和工具。 */
    fun retainingVerifiedBody(previous: TimelineMessage?): TimelineMessage =
        retainingExecutionBoundary(previous).retainingAssistantBody(previous)

    /** 流式终答仍可追加分片，确认后的正文只接受同阶段更新或显式撤回。 */
    val hasConfirmedFinalBody: Boolean
        get() = replyPhase == ReplyPhase.FINAL && state == "CONFIRMED" &&
            parts.any { it is MessagePart.Attachment || it is MessagePart.Text && it.value.isNotBlank() }

    /** 迟到播报和无阶段快照仍能补齐附件、工具和位置，不能用旧文字替换终答。 */
    fun retainingReplyEvidence(previous: TimelineMessage?): TimelineMessage {
        if (previous == null || previous.id != id || hasConflictingConversation(previous)) return this
        val phase = replyPhase.mergeEvidence(previous.replyPhase)
        if (phase == replyPhase) return this
        if (!previous.hasConfirmedFinalBody || !canShareAssistantBody(previous)) {
            return copy(replyPhase = phase)
        }
        return withAssistantBodyFrom(previous).copy(
            replyPhase = phase, state = previous.state, generationId = generationId ?: previous.generationId,
            hasUnverifiedBody = true, hasHiddenBodyBlocks = previous.hasHiddenBodyBlocks,
        )
    }

    /** 只在同一会话的同一条消息补证，避免把决策边界赋给别的轮次。 */
    fun retainingExecutionBoundary(previous: TimelineMessage?): TimelineMessage {
        if (endsExecutionSegment || previous?.endsExecutionSegment != true) return this
        if (id != previous.id || hasConflictingConversation(previous)) return this
        return copy(endsExecutionSegment = true)
    }

    private fun hasConflictingConversation(previous: TimelineMessage): Boolean =
        conversationId != null && previous.conversationId != null && conversationId != previous.conversationId

    /** 工具块更新重建内嵌步骤，独立工具沿用已有事实。 */
    fun standaloneExecutionSteps(): List<NativeExecutionStep> {
        val derivedIds = timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().mapTo(hashSetOf()) { it.stepId }
        return executionSteps.filterNot { it.stepId in derivedIds }
    }

    private fun retainingAssistantBody(previous: TimelineMessage?): TimelineMessage {
        if (previous == null || !hasUnverifiedBody || !canShareAssistantBody(previous)) return this
        return withAssistantBodyFrom(previous)
    }

    private fun withAssistantBodyFrom(previous: TimelineMessage): TimelineMessage {
        val previousBodyLength = previous.parts.filterIsInstance<MessagePart.Text>().sumOf { it.value.length }
        if (previousBodyLength == 0 && !previous.hasReasoningSteps && !previous.hasConfirmedFinalBody) return this

        val previousTools = previous.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>()
        val incomingTools = timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>()
        val tools = mergeExecutionSteps(previous.executionSteps + previousTools.map { it.step } +
            executionSteps + incomingTools.map { it.step })
        return copy(
            parts = retainBodyAttachments(previous.parts),
            rawParts = null,
            reasoning = if (previous.hasReasoningSteps) previous.reasoning else reasoning,
            executionSteps = tools.values.toList(),
            timelineSteps = mergeTimelineSteps(previous, previousBodyLength, tools, previousTools, incomingTools),
            verifiedBodyRevision = previous.bodyVisibilityRevision,
        )
    }

    private fun canShareAssistantBody(previous: TimelineMessage): Boolean =
        !hasHiddenBodyBlocks && id == previous.id && conversationId != null && conversationId == previous.conversationId &&
            hasVerifiedAssistantProjection() && previous.hasVerifiedAssistantProjection()

    private fun retainBodyAttachments(previousParts: List<MessagePart>): List<MessagePart> {
        val updatedAttachments = parts.filterIsInstance<MessagePart.Attachment>().associateBy { it.draftId }
        val existingAttachmentIds = previousParts.filterIsInstance<MessagePart.Attachment>().mapTo(hashSetOf()) { it.draftId }
        return previousParts.map { part ->
            if (part is MessagePart.Attachment) updatedAttachments[part.draftId] ?: part else part
        } + updatedAttachments.values.filterNot { it.draftId in existingAttachmentIds }
    }

    private fun mergeTimelineSteps(
        previous: TimelineMessage,
        previousBodyLength: Int,
        tools: Map<String, NativeExecutionStep>,
        previousTools: List<ExecutionTimelineStep.ToolCallStep>,
        incomingTools: List<ExecutionTimelineStep.ToolCallStep>,
    ): List<ExecutionTimelineStep> {
        val anchoredTools = previousTools.mapTo(hashSetOf()) { it.step.canonicalToolId() }
        val previousOrder = previous.timelineSteps.maxOfOrNull { it.orderIndex } ?: -1
        val addedThoughts = timelineSteps.filterIsInstance<ExecutionTimelineStep.ThinkingStep>()
            .takeUnless { previous.hasReasoningSteps }.orEmpty()
            .mapIndexed { index, thought ->
                thought.copy(bodyOffset = thought.bodyOffset.coerceIn(0, previousBodyLength), orderIndex = previousOrder + index + 1)
            }
        return previous.timelineSteps.map { step ->
            if (step is ExecutionTimelineStep.ToolCallStep) step.copy(step = tools.getValue(step.step.canonicalToolId())) else step
        } + addedThoughts + incomingTools.filterNot { it.step.canonicalToolId() in anchoredTools }.distinctBy { it.step.canonicalToolId() }
            .mapIndexed { index, tool -> tool.copy(step = tools.getValue(tool.step.canonicalToolId()),
                bodyOffset = previousBodyLength, orderIndex = previousOrder + addedThoughts.size + index + 1) }
    }

    private fun hasVerifiedAssistantProjection(): Boolean = bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && !isDeleted &&
        ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
        !ContextInjectionFilter.isNonConversationalMessage(sender, isMeta, visibility, messageType)
}

private fun NativeExecutionStep.canonicalToolId(): String = ToolCallPairing.normalizeCallId(stepId) ?: stepId

private fun mergeExecutionSteps(steps: List<NativeExecutionStep>): Map<String, NativeExecutionStep> {
    val tools = linkedMapOf<String, NativeExecutionStep>()
    steps.forEach { step ->
        val id = step.canonicalToolId()
        tools[id] = tools[id]?.applyNewerSnapshot(step) ?: step
    }
    return tools
}
