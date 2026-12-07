package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessagePart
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

    /** 同一正文修订的归档只补齐新附件，保留现有正文、可见性版本与实时展示状态。 */
    fun mergeSnapshotAttachments(message: TimelineMessage) {
        val current = messages[message.id] ?: return
        if (message.bodyOrigin != MessageBodyOrigin.REMOTE_VISIBLE || message.bodyOrigin != current.bodyOrigin) return
        if (message.contentRevision == null || message.contentRevision != revisions[message.id] ||
            message.bodyVisibilityRevision != current.bodyVisibilityRevision) return
        val known = current.parts.filterIsInstance<MessagePart.Attachment>().mapTo(hashSetOf()) { it.draftId }
        val added = message.parts.filterIsInstance<MessagePart.Attachment>().filter { known.add(it.draftId) }
        if (added.isEmpty()) return
        messages[message.id] = current.copy(parts = current.parts + added, rawParts = current.rawParts?.plus(added))
    }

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

/**
 * 同一回合（相同 generationId）内相邻的非用户条目若全部携带协议/投影单调顺序号 [TimelineEntry.orderSequence]，
 * 严格按顺序号重排，防止服务端秒级时间戳或时钟抖动打乱思考与工具的真实先后顺序。
 */
internal fun stabilizeTurnOrder(entries: List<TimelineEntry>): List<TimelineEntry> {
    if (entries.size <= 1) return entries
    val out = entries.toMutableList()
    var i = 0
    while (i < out.size) {
        val first = out[i]
        val gen = first.generationId?.takeIf { it.isNotBlank() }
        if (first.isUser || gen == null || first.orderSequence == null) {
            i++
            continue
        }
        val j = endOfSequencedTurn(out, i + 1, gen)
        if (j - i > 1) {
            val sortedSlice = out.subList(i, j).sortedBy { requireNotNull(it.orderSequence) }
            for (k in sortedSlice.indices) {
                out[i + k] = sortedSlice[k]
            }
        }
        i = j
    }
    return out
}

private fun endOfSequencedTurn(rows: List<TimelineEntry>, first: Int, generationId: String): Int {
    var end = first
    while (end < rows.size) {
        val next = rows[end]
        if (next.isUser || next.generationId != generationId || next.orderSequence == null) break
        end++
    }
    return end
}
