package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

internal class WorkbenchTimelineEvents(
    private val messages: MutableMap<String, TimelineMessage>,
    private val revisions: MutableMap<String, Long>,
) {
    fun retractProjection(messageId: String, revision: Long, forgetPresentation: (String) -> Unit): Boolean {
        val current = messages[messageId]
        if (current?.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION) return false
        val visibleRevision = if (current?.hasUnverifiedBody == true || current?.bodyOrigin == MessageBodyOrigin.UNVERIFIED) {
            current.bodyVisibilityRevision
        } else revisions[messageId] ?: -1L
        if (revision < visibleRevision) return false
        messages.remove(messageId)
        revisions[messageId] = revision
        forgetPresentation(messageId)
        return true
    }

    fun visibleSnapshotRows(page: TimelinePage, isRemoteBodyDeleted: (TimelineMessage) -> Boolean): List<TimelineMessage> =
        page.messages.filter { row -> !isRemoteBodyDeleted(row) && isVisibleSnapshotRow(row, page) }

    private fun isVisibleSnapshotRow(row: TimelineMessage, page: TimelinePage): Boolean {
        if (wouldReplaceVerifiedBody(row)) return false
        val hiddenRevision = maxOf(
            page.projectionRetractions[row.id] ?: -1L,
            revisions[row.id]?.takeUnless { row.id in messages } ?: -1L,
        )
        return row.isDeleted || row.bodyOrigin == MessageBodyOrigin.LOCAL_SUBMISSION || row.bodyVisibilityRevision > hiddenRevision
    }

    private fun wouldReplaceVerifiedBody(row: TimelineMessage): Boolean =
        row.bodyOrigin == MessageBodyOrigin.UNVERIFIED &&
            messages[row.id]?.let { it.bodyOrigin != MessageBodyOrigin.UNVERIFIED } == true

    fun replacesUnverifiedProjection(message: TimelineMessage): Boolean =
        messages[message.id]?.bodyOrigin == MessageBodyOrigin.UNVERIFIED && message.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE

    /** 同一正文修订可以补齐已核对的归档位置和新附件，保留原文与实时展示状态。 */
    fun mergeSnapshotEvidence(message: TimelineMessage) {
        val current = messages[message.id] ?: return
        if (!message.sharesVisibleRevision(current)) return
        val known = current.parts.filterIsInstance<MessagePart.Attachment>().mapTo(hashSetOf()) { it.draftId }
        val added = message.parts.filterIsInstance<MessagePart.Attachment>().filter { known.add(it.draftId) }
        val positioned = current.withArchivePosition(message)
        if (added.isEmpty() && positioned === current) return
        messages[message.id] = if (added.isEmpty()) positioned
            else positioned.copy(parts = current.parts + added, rawParts = current.rawParts?.plus(added))
    }

    private fun TimelineMessage.sharesVisibleRevision(current: TimelineMessage) =
        bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE && bodyOrigin == current.bodyOrigin &&
            conversationId == current.conversationId && sender == current.sender &&
            contentRevision != null && contentRevision == revisions[id] && bodyVisibilityRevision == current.bodyVisibilityRevision

    // 归档与实时回复可能具有相同修订。仅给已验证的同一行补序号，避免窗口滑动后旧回复被排到新轮之后。
    private fun TimelineMessage.withArchivePosition(saved: TimelineMessage): TimelineMessage {
        if (saved.historySequence == null) return this
        if (historySequence != null && historySequence != saved.historySequence) return this
        if (!sameConfirmedReply(saved)) return this
        // 仅归档能将临时请求号补为真实轮次，不能重写宿主已经确认的轮次。
        val turn = confirmedTurn() ?: saved.confirmedTurn() ?: generationId
        if (turn == generationId && historySequence == saved.historySequence) return this
        return copy(historySequence = saved.historySequence, generationId = turn)
    }

    private fun TimelineMessage.confirmedTurn() =
        generationId?.takeUnless { it.isBlank() || ToolCallPairing.isProvisionalGenerationId(it) }

    private fun TimelineMessage.isVerifiedReply() =
        localPlaceholder && sender == "assistant" && conversationId != null && state == "CONFIRMED" &&
            !hasUnverifiedBody && !hasHiddenBodyBlocks

    private fun TimelineMessage.sameConfirmedReply(saved: TimelineMessage) =
        isVerifiedReply() && saved.isVerifiedReply() && clientMessageId == saved.clientMessageId &&
            parts.filterNot { it is MessagePart.Attachment } == saved.parts.filterNot { it is MessagePart.Attachment } &&
            saved.parts.containsAll(parts.filterIsInstance<MessagePart.Attachment>())

    fun restoreRevisions(rows: List<TimelineMessage>, restored: Map<String, Long>) {
        val unverifiedIds = rows.filter { it.bodyOrigin == MessageBodyOrigin.UNVERIFIED }.mapTo(hashSetOf()) { it.id }
        revisions.putAll(restored.filterKeys { it !in unverifiedIds })
    }

    fun ignoresUpsert(message: TimelineMessage, revision: Long): Boolean {
        val previous = revisions[message.id] ?: return false
        if (replacesUnverifiedProjection(message)) return false
        if (revision < previous) return true
        return message.id !in messages && (revision == previous ||
            (message.hasUnverifiedBody && message.bodyVisibilityRevision <= previous))
    }

    fun removeMessage(messageId: String) {
        messages.remove(messageId)
        revisions.remove(messageId)
    }

    fun removeFilteredMessage(messageId: String, revision: Long): Boolean {
        val removed = messages.remove(messageId) != null
        revisions[messageId] = revision
        return removed
    }

    fun removeSupersededStreams(incoming: TimelineMessage, distinctIds: (TimelineMessage, TimelineMessage) -> Boolean) {
        val keys = messages.filterValues { previous ->
            previous.isAssistantStream() && previous.id != incoming.id &&
                !distinctIds(previous, incoming) && sharesStreamGeneration(previous, incoming)
        }.keys
        keys.forEach(::removeMessage)
    }

    fun removeLocalEchoes(incoming: TimelineMessage, authoritativeIds: Boolean) {
        val clientId = incoming.clientMessageId?.value ?: return
        // 只替换同一 client 的本地占位，保留两个不同的宿主消息 ID。
        val keys = messages.entries.filter { (key, row) ->
            key != incoming.id && senderRoleOf(row) == ContextInjectionFilter.SenderRole.USER &&
                (!authoritativeIds || row.localPlaceholder) && row.clientMessageId?.value == clientId
        }.map { it.key }
        keys.forEach(::removeMessage)
    }

    fun applyTombstone(
        event: VerifiedConversationEvent.TimelineTombstoned,
        retractProjection: (String, Long) -> Boolean,
        clearStatus: (String) -> Unit,
    ): Boolean {
        if (event.projectionOnly) return retractProjection(event.messageId, event.revision)
        val previous = revisions[event.messageId] ?: 0L
        if (event.revision < previous && event.messageId in messages) return false
        messages.remove(event.messageId)
        revisions[event.messageId] = maxOf(previous, event.revision)
        clearStatus(event.messageId)
        return true
    }
}

internal fun sharesStreamGeneration(previous: TimelineMessage, incoming: TimelineMessage): Boolean =
    previous.generationId == null || incoming.generationId == null || previous.generationId == incoming.generationId

private fun senderRoleOf(message: TimelineMessage): ContextInjectionFilter.SenderRole =
    ContextInjectionFilter.classifySender(message.sender)

internal fun TimelineMessage.isAssistantStream(): Boolean =
    state == "STREAMING" && senderRoleOf(this) == ContextInjectionFilter.SenderRole.ASSISTANT

internal class LiveTimelineMessage(val message: TimelineMessage, val failureDiagnostic: Boolean) {
    private val senderRole = senderRoleOf(message)
    val isUser: Boolean get() = senderRole == ContextInjectionFilter.SenderRole.USER
    val isAssistant: Boolean get() = senderRole == ContextInjectionFilter.SenderRole.ASSISTANT

    fun advancesDelivery(): Boolean =
        isAssistant && !failureDiagnostic && (message.state == "STREAMING" || message.state == "CONFIRMED")
}

internal enum class LiveReplyMatch { NONE, CURRENT_TURN, ALREADY_CONFIRMED }

internal class LiveTimelineSettlement(
    val clients: Set<String>,
    val stillCurrentTurn: Boolean,
    val closesCurrentTurn: Boolean,
)

internal inline fun LiveTimelineSettlement.publishedGeneration(
    reply: LiveTimelineMessage,
    match: LiveReplyMatch,
    current: GenerationState,
    awaitingStopResult: Boolean,
    failureState: () -> GenerationState,
    isRetired: () -> Boolean,
): GenerationState {
    if (closesCurrentTurn) return failureState()
    if (!stillCurrentTurn || !reply.isAssistant) return current
    if (reply.message.state == "STREAMING" && current.canResumeFromReply(awaitingStopResult) && !isRetired()) {
        return GenerationState.RUNNING
    }
    return if (completesLegacyReply(reply, match, current)) GenerationState.COMPLETED else current
}

/** 同轮的迟到正文可以更新消息，停止结果仍由宿主回执确认。 */
private fun GenerationState.canResumeFromReply(awaitingStopResult: Boolean): Boolean =
    this != GenerationState.CANCEL_REQUESTED && (this != GenerationState.OUTCOME_UNKNOWN || !awaitingStopResult)

private fun completesLegacyReply(reply: LiveTimelineMessage, match: LiveReplyMatch, current: GenerationState): Boolean =
    !reply.failureDiagnostic && reply.message.state == "CONFIRMED" && reply.message.generationId == null &&
        match == LiveReplyMatch.CURRENT_TURN && current.isTurnProgress()

internal fun GenerationState.isTurnProgress(): Boolean =
    this == GenerationState.QUEUED || this == GenerationState.RUNNING

/** 归档缺少阶段标记时保留已经证实的实时阶段。 */
internal fun TimelineMessage.withExistingTimelinePosition(previous: TimelineMessage?): TimelineMessage {
    if (previous == null) return this
    val reply = retainingReplyEvidence(previous)
    val order = orderSequence ?: previous.orderSequence
    val sequence = historySequence ?: previous.historySequence
    if (order == orderSequence && sequence == historySequence) return reply
    return reply.copy(orderSequence = order, historySequence = sequence)
}

/** 按首次到达的位置插入决策卡，状态更新不会让提问越过后续步骤。 */
internal fun WorkbenchUiState.withQuestionAnchors(cards: List<AgentQuestionCard>): WorkbenchUiState {
    val rows = (displayedTimeline as? Loadable.Ready)?.value.orEmpty()
    val previous = agentQuestions.associateBy { it.id }
    return copy(agentQuestions = cards.map { card ->
        val known = previous[card.id]
        val anchor = if (known != null) known.anchorMessageId else rows.lastOrNull {
            it.timestamp <= card.requestedAt
        }?.key
        if (anchor == null || card.anchorMessageId != null) card else card.copy(anchorMessageId = anchor)
    })
}

internal fun List<TimelineEntry>.approvalPosition(card: TimelineEntry): Int {
    val anchor = card.approval?.request?.anchorMessageId
    if (anchor != null) {
        val index = indexOfLast { it.key == anchor || it.approval?.request?.anchorMessageId == anchor }
        if (index >= 0) return index + 1
    }
    return indexOfFirst { it.timestamp > 0L && it.timestamp > card.timestamp }.takeIf { it >= 0 } ?: size
}
