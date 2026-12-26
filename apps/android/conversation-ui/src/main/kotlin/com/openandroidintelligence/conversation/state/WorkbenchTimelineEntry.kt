package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

/** 保留消息事实与当前会话为此条目解析的展示状态。 */
internal fun TimelineMessage.toWorkbenchEntry(
    cancelled: Boolean,
    generation: String?,
    presentation: StreamPresentationMetadata?,
    attachments: List<TimelineAttachment>,
): TimelineEntry = TimelineEntry(
    key = id,
    sender = ContextInjectionFilter.canonicalSender(sender),
    text = timelineDisplayText(),
    isUser = ContextInjectionFilter.classifySender(sender) == ContextInjectionFilter.SenderRole.USER,
    timestamp = timestamp,
    pendingAcceptance = state == "PENDING",
    batchGroupId = batchId,
    attachments = attachments,
    isStreaming = state == "STREAMING",
    messageStatus = timelineMessageStatus(cancelled),
    messageStatusErrorCode = timelineErrorCode(cancelled),
    submissionFailureCode = localSubmissionFailure,
    clientMessageId = clientMessageId,
    generationId = generation,
    executionSteps = executionSteps,
    localPlaceholder = localPlaceholder,
    presentation = presentation,
    reasoning = reasoning,
    timelineSteps = timelineSteps,
    orderSequence = orderSequence,
    historySequence = historySequence,
    endsExecutionSegment = endsExecutionSegment,
    sentAfterSequence = sentAfterSequence,
    replyPhase = replyPhase,
    isMeta = ContextInjectionFilter.isNonConversationalMessage(sender, isMeta, visibility, messageType),
    failure = failure.takeUnless { cancelled },
    failureDiagnostic = isFailureDiagnostic(),
)

private fun TimelineMessage.timelineDisplayText(): String = parts.joinToString("") { part ->
    when (part) {
        is MessagePart.Text -> part.value
        is MessagePart.Command -> part.rawText
        is MessagePart.Attachment -> ""
    }
}

private fun TimelineMessage.timelineMessageStatus(cancelled: Boolean): AgentMessageStatus? =
    AgentMessageStatus.entries.firstOrNull { it.wireValue == state }
        ?.takeUnless { cancelled && it == AgentMessageStatus.FAILED }

private fun TimelineMessage.timelineErrorCode(cancelled: Boolean): AgentMessageErrorCode? {
    if (cancelled) return null
    return errorCode?.let { code -> AgentMessageErrorCode.entries.firstOrNull { it.wireValue == code } }
}
