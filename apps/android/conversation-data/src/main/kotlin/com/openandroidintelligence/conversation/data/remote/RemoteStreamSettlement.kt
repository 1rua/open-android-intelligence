package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.finalizeStreaming(
    eventId: String,
    source: Source,
    previousGeneration: String? = generationId,
): List<VerifiedConversationEvent> {
    liveAcpMessage = null
    return rows.values.filter {
        it.state == "STREAMING" &&
            (it.generationId?.let(::resolveGeneration) == generationId || it.generationId == previousGeneration)
    }.mapNotNull { message ->
        settleStreamRow(message, source, eventId)
    }
}

private fun RemoteTimelineProjection.settleStreamRow(
    message: TimelineMessage, source: Source, eventId: String,
): VerifiedConversationEvent.TimelineUpsert? {
    val content = liveContent.remove(message.id)
    val completed = generationState == GenerationState.COMPLETED
    content?.finish(completeReasoningAndText = completed, terminalToolsAsUnknown = true)
    val rawCandidateParts = content?.toRawParts() ?: (message.rawParts ?: message.parts)
    val role = ContextInjectionFilter.contentSanitizationRole(message.sender)
    val rawTimelineSteps = content?.toTimelineSteps(streaming = !completed)
    val rawReasoning = rawTimelineSteps?.toMessageReasonings()
    val sanitized = ContextInjectionFilter.sanitizeParts(
        parts = rawCandidateParts,
        role = role,
        streaming = !completed,
        reasoning = rawReasoning.orEmpty(),
        timelineSteps = rawTimelineSteps.orEmpty(),
    )
    val newParts = sanitized.parts
    val newTimelineSteps = if (rawTimelineSteps == null) settleSteps(message, newParts, role, completed) else sanitized.timelineSteps
    val newReasoning = if (rawReasoning == null) {
        settleReasoning(message, newParts, role, completed, newTimelineSteps)
    } else sanitized.reasoning
    val newExecutionSteps = mergeDerivedExecutionSteps(
        timelineSteps = newTimelineSteps,
        existingSteps = message.executionSteps.map { step ->
            if (step.status == NativeExecutionStatus.RUNNING) step.copy(status = NativeExecutionStatus.UNKNOWN) else step
        },
    )
    if (dropSettledRow(message, newParts, newTimelineSteps, newExecutionSteps, newReasoning)) {
        rows.remove(message.id)
        return null
    }
    val confirmed = message.copy(
        state = "CONFIRMED",
        contentRevision = nextRevision(),
        parts = newParts,
        reasoning = newReasoning,
        executionSteps = newExecutionSteps,
        timelineSteps = newTimelineSteps,
        generationId = message.generationId ?: generationId,
        rawParts = null,
    ).withCodexHistoricalPrefix(message, backend, source.historical, completed)
    rows[message.id] = confirmed
    return VerifiedConversationEvent.TimelineUpsert(source.id("$eventId:${message.id}"), source.time, revision, confirmed)
}

private fun RemoteTimelineProjection.settleSteps(
    message: TimelineMessage, newParts: List<MessagePart>, role: ContextInjectionFilter.SenderRole, completed: Boolean,
): List<ExecutionTimelineStep> {
    val settledSteps = message.timelineSteps.map { step ->
        when (step) {
            is ExecutionTimelineStep.ThinkingStep ->
                if (completed) step.copy(complete = true) else step
            is ExecutionTimelineStep.ToolCallStep ->
                if (step.step.status == NativeExecutionStatus.RUNNING) {
                    step.copy(step = step.step.copy(status = NativeExecutionStatus.UNKNOWN))
                } else step
        }
    }
    return ContextInjectionFilter.rebaseTimelineStepsOnProjection(
        message = message.copy(timelineSteps = settledSteps),
        targetParts = newParts,
        role = role,
        streaming = !completed,
    )
}

private fun RemoteTimelineProjection.settleReasoning(
    message: TimelineMessage, newParts: List<MessagePart>, role: ContextInjectionFilter.SenderRole, completed: Boolean,
    newTimelineSteps: List<ExecutionTimelineStep>,
): List<MessageReasoning> {
    return if (newTimelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }) {
        newTimelineSteps.toMessageReasonings()
    } else {
        val completedReasoning = message.reasoning.map { if (completed) it.copy(complete = true) else it }
        ContextInjectionFilter.rebaseReasoningOnProjection(
            message = message.copy(reasoning = completedReasoning),
            targetParts = newParts,
            role = role,
            streaming = !completed,
        )
    }
}

private fun RemoteTimelineProjection.dropSettledRow(
    message: TimelineMessage, newParts: List<MessagePart>, newTimelineSteps: List<ExecutionTimelineStep>,
    newExecutionSteps: List<NativeExecutionStep>, newReasoning: List<MessageReasoning>,
): Boolean {
    val sanitizedText = newParts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }
    val hasAttachments = newParts.any { it is MessagePart.Attachment }
    val hasSteps = newExecutionSteps.isNotEmpty() || newTimelineSteps.any { it is ExecutionTimelineStep.ToolCallStep }
    val hasReasoning = newReasoning.isNotEmpty() || newTimelineSteps.any { it is ExecutionTimelineStep.ThinkingStep }
    return ContextInjectionFilter.shouldDropMessage(
        text = sanitizedText, hasAttachments = hasAttachments, hasSteps = hasSteps, hasReasoning = hasReasoning,
        isMeta = message.isMeta, sender = message.sender, visibility = message.visibility, messageType = message.messageType,
    )
}
