package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalId
import com.openandroidintelligence.conversation.model.ApprovalOption
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.ApprovalOutcome
import com.openandroidintelligence.conversation.model.ApprovalRequest
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 把一条界面条目投影为线上 DTO；正文截断标记决定 `textTruncated`。 */
fun TimelineEntry.toDto(): AssistantTimelineEntryDto = AssistantTimelineEntryDto(
    id = key,
    sender = sender,
    text = text,
    streaming = isStreaming,
    textTruncated = text.contains(TEXT_TRUNCATION_MARKER),
    attachments = attachments.map { it.toAssistantAttachmentDto() },
    executionSteps = executionSteps.map { it.toAssistantExecutionStepDto() },
    approval = approval?.toAssistantApprovalDto(),
    messageStatus = messageStatus?.wireValue,
    submissionFailureCode = submissionFailureCode,
    clientMessageId = clientMessageId?.value,
    localPlaceholder = localPlaceholder,
    generationId = generationId,
    executionFact = executionFact,
    executionGenerationState = executionGenerationState?.name,
    presentationOrigin = presentation?.origin?.name,
    presentationRevision = presentation?.revision ?: 0L,
    toolPresentationOrigins = presentation?.toolOrigins.orEmpty().mapValues { it.value.name },
    snapshotTextLength = presentation?.snapshotTextLength ?: 0,
    reasoning = reasoning.map { AssistantReasoningDto(it.id, it.text, it.bodyOffset, it.complete) },
    timelineSteps = timelineSteps.map { step ->
        when (step) {
            is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep ->
                AssistantTimelineStepDto(
                    kind = "thinking",
                    stepId = step.stepId,
                    bodyOffset = step.bodyOffset,
                    orderIndex = step.orderIndex,
                    text = step.text,
                    complete = step.complete,
                )
            is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep ->
                AssistantTimelineStepDto(
                    kind = "tool_call",
                    stepId = step.stepId,
                    bodyOffset = step.bodyOffset,
                    orderIndex = step.orderIndex,
                    tool = step.step.toAssistantExecutionStepDto(),
                )
        }
    },
    orderSequence = orderSequence,
    historySequence = historySequence,
    replyPhase = replyPhase.takeUnless { it == ReplyPhase.UNKNOWN }?.name,
    failureDiagnostic = failureDiagnostic,
)

/** 把一条线上投影还原为界面条目。 */
fun AssistantTimelineEntryDto.toTimelineEntry(): TimelineEntry {
    val role = ContextInjectionFilter.classifySender(sender)
    val (sanitizedText, rebasedReasoning, rebasedTimelineSteps) = sanitizedBody()
    return TimelineEntry(
        key = id,
        sender = ContextInjectionFilter.canonicalSender(sender),
        text = sanitizedText,
        isUser = role == ContextInjectionFilter.SenderRole.USER,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        attachments = attachments.map { it.toTimelineAttachment() },
        isStreaming = streaming,
        messageStatus = AgentMessageStatus.entries.firstOrNull { it.wireValue == messageStatus },
        submissionFailureCode = submissionFailureCode,
        approval = approval?.toApprovalCardState(),
        clientMessageId = clientMessageId?.takeIf { it.isNotBlank() }?.let { runCatching { ClientMessageId(it) }.getOrNull() },
        executionSteps = executionSteps.map { it.toNativeExecutionStep() },
        localPlaceholder = localPlaceholder,
        generationId = generationId,
        executionFact = executionFact,
        // 未知状态名折成 null：宁可「不知道任务结论」，也不能猜成已完成或失败。
        executionGenerationState = GenerationState.entries.firstOrNull { it.name == executionGenerationState },
        presentation = presentationFor(sanitizedText),
        reasoning = rebasedReasoning,
        timelineSteps = rebasedTimelineSteps,
        orderSequence = orderSequence,
        historySequence = historySequence,
        replyPhase = ReplyPhase.entries.firstOrNull { it.name == replyPhase } ?: ReplyPhase.UNKNOWN,
        failureDiagnostic = failureDiagnostic,
    )
}

internal fun AssistantTimelineEntryDto.presentationFor(sanitizedText: String) =
    StreamPresentationOrigin.entries.firstOrNull { it.name == presentationOrigin }
        ?.let { rowOrigin ->
            val toolOrigins = toolPresentationOrigins.mapNotNull { (stepId, name) ->
                StreamPresentationOrigin.entries.firstOrNull { it.name == name }?.let { stepId to it }
            }.toMap()
            val snapshotLength = snapshotTextLength.takeIf { sanitizedText == text && it in 0..text.length } ?: 0
            StreamPresentationMetadata(rowOrigin, presentationRevision, toolOrigins, snapshotLength)
        }

internal fun AssistantTimelineEntryDto.sanitizedBody(): Triple<
    String, List<com.openandroidintelligence.conversation.model.MessageReasoning>,
    List<com.openandroidintelligence.conversation.model.ExecutionTimelineStep>,
> {
    val mappedReasoning = reasoning.map {
        com.openandroidintelligence.conversation.model.MessageReasoning(it.id, it.text, it.bodyOffset, it.complete)
    }
    val mappedTimelineSteps = timelineSteps.mapNotNull { item ->
        when (item.kind) {
            "thinking" -> if (item.stepId.isNotEmpty() && item.bodyOffset >= 0) {
                com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep(
                    stepId = item.stepId,
                    text = item.text,
                    bodyOffset = item.bodyOffset,
                    complete = item.complete,
                    orderIndex = item.orderIndex,
                )
            } else null
            "tool_call" -> item.tool?.takeIf { it.stepId.isNotEmpty() && item.bodyOffset >= 0 }?.let { toolDto ->
                com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep(
                    step = toolDto.toNativeExecutionStep(),
                    bodyOffset = item.bodyOffset,
                    orderIndex = item.orderIndex,
                )
            }
            else -> null
        }
    }
    return if (approval != null || executionFact) {
        Triple(text, mappedReasoning, mappedTimelineSteps)
    } else {
        val result = ContextInjectionFilter.sanitizeParts(
            parts = listOf(com.openandroidintelligence.conversation.model.MessagePart.Text(text)),
            role = ContextInjectionFilter.contentSanitizationRole(sender),
            streaming = streaming,
            reasoning = mappedReasoning,
            timelineSteps = mappedTimelineSteps,
        )
        val cleaned = result.parts.filterIsInstance<com.openandroidintelligence.conversation.model.MessagePart.Text>()
            .joinToString("") { it.value }
        Triple(cleaned, result.reasoning, result.timelineSteps)
    }
}

private fun TimelineAttachment.toAssistantAttachmentDto(): AssistantAttachmentDto = AssistantAttachmentDto(
    draftId = draftId,
    filename = filename,
    mediaType = mediaType,
    isImage = isImage,
    localKey = draftId,
    localState = localState.name,
)

private fun AssistantAttachmentDto.toTimelineAttachment(): TimelineAttachment {
    val parsedState = AttachmentLocalState.entries.firstOrNull { it.name == localState }
        ?: AttachmentLocalState.PENDING
    return TimelineAttachment(
        draftId = draftId,
        filename = filename,
        mediaType = mediaType,
        savedOffline = parsedState == AttachmentLocalState.SAVED,
        localState = parsedState,
    )
}

fun TurnFileChangeSummary.toAssistantDto(): AssistantTurnFileChangeSummaryDto = toFileChangeSummaryDto()

fun AssistantTurnFileChangeSummaryDto.toTurnFileChangeSummary(): TurnFileChangeSummary = toDomainSummary()

private fun ApprovalCardState.toAssistantApprovalDto(): AssistantApprovalDto = AssistantApprovalDto(
    approvalId = request.approvalId.value,
    state = when (this) {
        is ApprovalCardState.Waiting -> APPROVAL_WAITING
        is ApprovalCardState.Submitting -> APPROVAL_SUBMITTING_PREFIX + choice.wireValue
        is ApprovalCardState.Resolved -> APPROVAL_RESOLVED_PREFIX + outcome.wireValue
        is ApprovalCardState.TextOnly -> APPROVAL_TEXT_ONLY
    },
    command = request.command,
    reason = request.reason,
    expiresAt = request.expiresAt,
    options = request.options.map { it.toAssistantApprovalOptionDto() },
)

private fun ApprovalOption.toAssistantApprovalOptionDto(): AssistantApprovalOptionDto =
    AssistantApprovalOptionDto(choice = choice.wireValue, label = label, style = style.wireValue)

private fun AssistantApprovalOptionDto.toApprovalOption(): ApprovalOption = ApprovalOption(
    choice = ApprovalChoice.of(choice),
    label = label,
    style = ApprovalOptionStyle.of(style),
)

private fun AssistantApprovalDto.toApprovalCardState(): ApprovalCardState? {
    // 无法构成合法身份时只能丢弃这张卡：伪造一个 approvalId 会让按键指向不存在的审批。
    val id = runCatching { ApprovalId(approvalId) }.getOrNull() ?: return null
    val request = ApprovalRequest(
        approvalId = id,
        conversationId = null,
        command = command,
        reason = reason,
        severity = null,
        options = options.map { it.toApprovalOption() },
        timeoutSeconds = 0L,
        // 线上只承诺 expiresAt；requestedAt 取同一个截止时刻，避免本地倒计时重算。
        requestedAt = expiresAt,
        expiresAt = expiresAt,
    )
    return when {
        state == APPROVAL_TEXT_ONLY -> ApprovalCardState.TextOnly(request, commands = listOf(command))
        state.startsWith(APPROVAL_SUBMITTING_PREFIX) ->
            ApprovalCardState.Submitting(request, ApprovalChoice.of(state.removePrefix(APPROVAL_SUBMITTING_PREFIX)))
        state.startsWith(APPROVAL_RESOLVED_PREFIX) ->
            ApprovalCardState.Resolved(request, ApprovalOutcome.of(state.removePrefix(APPROVAL_RESOLVED_PREFIX)))
        else -> ApprovalCardState.Waiting(request)
    }
}
