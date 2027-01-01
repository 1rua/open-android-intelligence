package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog

internal data class MessageStatusReceipt(
    val status: AgentMessageStatus,
    val revision: Long,
    val errorCode: AgentMessageErrorCode?,
    val failure: ConversationFailure?,
) {
    fun projectOnto(message: TimelineMessage, generationId: String?): TimelineMessage = message.copy(
        state = status.wireValue,
        errorCode = errorCode?.wireValue,
        generationId = generationId ?: message.generationId,
        failure = failure,
    )
}

internal fun VerifiedConversationEvent.MessageStatus.toReceipt(previous: MessageStatusReceipt?): MessageStatusReceipt =
    MessageStatusReceipt(status, revision, errorCode, failure ?: previous?.failure?.takeIf { status == AgentMessageStatus.FAILED })

internal fun AgentMessageStatus.isTerminalReceipt(): Boolean =
    this == AgentMessageStatus.COMPLETED || this == AgentMessageStatus.FAILED

internal fun AgentMessageStatus.receiptTerminalState(
    steering: Boolean,
    cancelling: Boolean,
    cancelled: Boolean,
): GenerationState? {
    if (steering) return null
    return when (this) {
        AgentMessageStatus.COMPLETED -> GenerationState.COMPLETED
        AgentMessageStatus.FAILED -> when {
            cancelled -> GenerationState.CANCELLED
            cancelling -> null
            else -> GenerationState.FAILED
        }
        else -> null
    }
}

internal fun LocalSendAtom.applyMessageStatus(event: VerifiedConversationEvent.MessageStatus): LocalSendAtom {
    if (event.revision <= statusRevision) return this
    // 投递状态可以来自另一个宿主 ID，已确定的本地消息身份仍保持原样。
    val provisional = messageId == null || messageId == clientMessageId.value
    if (!provisional && messageId != event.messageId) {
        GatewayLog.w(
            "OaiWorkbench",
            "status identity diverged atom=$messageId event=${event.messageId} client=${clientMessageId.value}",
        )
    }
    return identified(event.messageId).copy(
        status = event.status,
        statusRevision = event.revision,
        errorCode = event.errorCode,
        failure = if (event.status == AgentMessageStatus.FAILED) event.failure ?: failure else null,
    )
}

internal fun LocalSendAtom.applyTimelineTombstone(revision: Long): LocalSendAtom =
    if (revision < contentRevision || revision <= (tombstoneRevision ?: -1L)) this
    else copy(parts = emptyList(), tombstoneRevision = revision)

internal fun LocalSendAtom.applyPendingDelivery(delivery: PendingDelivery): LocalSendAtom = copy(
    submissionState = when (delivery.state) {
        PendingDeliveryState.QUEUED, PendingDeliveryState.SENDING -> LocalSubmissionState.QUEUED
        PendingDeliveryState.FAILED -> LocalSubmissionState.FAILED
        PendingDeliveryState.OUTCOME_UNKNOWN -> LocalSubmissionState.OUTCOME_UNKNOWN
    },
    // 无错误码的派发标记仍待回执，宿主已明确结果未知时也要归还附件。
    submissionErrorCode = delivery.errorCode ?: "REMOTE_SUBMISSION_OUTCOME_UNKNOWN".takeIf {
        delivery.state == PendingDeliveryState.OUTCOME_UNKNOWN
    },
    failure = delivery.failure.takeIf { delivery.finishedAttempt },
)

internal val PendingDelivery.finishedAttempt: Boolean
    get() = state == PendingDeliveryState.FAILED || state == PendingDeliveryState.OUTCOME_UNKNOWN

internal fun deliveryEvidenceTargets(
    atoms: Collection<LocalSendAtom>,
    generationId: String?,
    generationFor: (String) -> String?,
): List<LocalSendAtom> {
    val queued = atoms.filter {
        it.submissionState == LocalSubmissionState.ACCEPTED && it.status == AgentMessageStatus.QUEUED && it.messageId != null
    }
    if (generationId == null || queued.isEmpty()) return queued
    val linked = queued.filter { atom ->
        val messageId = atom.messageId ?: return@filter false
        generationFor(messageId) == generationId || generationFor(atom.clientMessageId.value) == generationId
    }
    // 未建立轮次关联时，只推进最近的一条，保留其余消息的排队状态。
    return linked.ifEmpty { listOfNotNull(queued.maxByOrNull { it.timestamp }) }
}

internal fun LocalSendAtom.markDeliveredIfQueued(): LocalSendAtom =
    if (status == AgentMessageStatus.QUEUED) copy(status = AgentMessageStatus.DELIVERED) else this

internal inline fun WorkbenchUiState.withAcceptedMessage(
    event: VerifiedConversationEvent.MessageAccepted,
    threadId: String,
    settlePending: (List<TimelineEntry>, String?) -> List<TimelineEntry>,
    render: (List<TimelineEntry>, List<PendingDelivery>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val correlation = event.correlationId.takeIf { event.conversationId?.value == threadId && it.isNotBlank() }
    val deliveries = pendingDeliveries.filterNot { it.clientMessageId.value == event.correlationId }
    val pending = settlePending(pendingBatch, correlation)
    return copy(
        pendingDeliveries = deliveries,
        pendingBatch = pending,
        timeline = if (timeline.isTimelinePublished()) Loadable.Ready(render(pending, deliveries)) else timeline,
    )
}

internal inline fun WorkbenchUiState.withMessageStatus(
    event: VerifiedConversationEvent.MessageStatus,
    receipt: MessageStatusReceipt,
    terminal: GenerationState?,
    settlesCurrent: Boolean,
    settlePending: (List<TimelineEntry>) -> List<TimelineEntry>,
    render: (List<TimelineEntry>, List<PendingDelivery>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val localKey = "local_${event.clientMessageId.value}"
    val updatedPending = pendingBatch.map { row ->
        if (row.key == localKey) {
            row.copy(messageStatus = event.status, messageStatusErrorCode = event.errorCode, failure = receipt.failure)
        } else row
    }
    val pending = settlePending(updatedPending)
    val deliveries = if (terminal != null || event.status == AgentMessageStatus.DELIVERED) pendingDeliveries.filterNot {
        it.clientMessageId == event.clientMessageId && it.state == PendingDeliveryState.OUTCOME_UNKNOWN
    } else pendingDeliveries
    return copy(
        timeline = if (terminal == GenerationState.FAILED || timeline.isTimelinePublished()) {
            Loadable.Ready(render(pending, deliveries))
        } else timeline,
        pendingBatch = pending,
        pendingDeliveries = deliveries,
        generation = if (terminal != null && settlesCurrent) terminal else generation,
    )
}

internal inline fun WorkbenchUiState.withPendingDelivery(
    delivery: PendingDelivery,
    terminalFailure: Boolean,
    settlePending: (List<TimelineEntry>) -> List<TimelineEntry>,
    render: (List<TimelineEntry>, List<PendingDelivery>) -> List<TimelineEntry>,
): WorkbenchUiState {
    val deliveries = pendingDeliveries.filterNot { it.clientMessageId == delivery.clientMessageId } +
        listOfNotNull(delivery.takeUnless { terminalFailure })
    // 没有轮次号的失败也要撤下临时行，原请求仍可从发送日志恢复。
    val finished = delivery.finishedAttempt
    val pending = if (finished) settlePending(pendingBatch) else pendingBatch
    return copy(
        pendingDeliveries = deliveries,
        pendingBatch = pending,
        timeline = if (finished) Loadable.Ready(render(pending, deliveries)) else timeline,
    )
}
