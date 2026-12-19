package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.upsertContent(
    id: String,
    content: AssistantContent,
    source: Source,
    streaming: Boolean = true,
    messageTimestamp: Long = source.time,
    explicitOrder: Long? = null,
    explicitGeneration: String? = null,
    presentationOrigin: StreamPresentationOrigin =
        if (streaming) source.presentationOrigin else StreamPresentationOrigin.SNAPSHOT,
    phase: ReplyPhase? = null,
): List<VerifiedConversationEvent> {
    if (streaming) liveContent[id] = content else liveContent.remove(id)
    val previous = rows[id]
    val rowOrder = explicitOrder ?: rowOrderSequences.getOrPut(id) { allocateOrder(null, historical = source.historical) }
    val effectiveTimestamp = previous?.timestamp?.takeIf { it > 0L } ?: messageTimestamp
    val sanitizedResult = sanitizeAssistantContent(content, streaming)
    val parts = sanitizedResult.parts
    val timelineSteps = sanitizedResult.timelineSteps
    val reasoningList = sanitizedResult.reasoning
    val executionSteps = mergeDerivedExecutionSteps(timelineSteps, previous?.standaloneExecutionSteps().orEmpty())
    if (assistantContentIsEmpty(parts, timelineSteps, executionSteps, reasoningList)) {
        return retractEmptyContent(id, source)
    }
    val nativeGeneration = rowGeneration(id, explicitGeneration ?: currentTurn(source), previous)
    val row = TimelineMessage(
        id = id,
        sender = "assistant",
        parts = parts,
        timestamp = effectiveTimestamp,
        state = if (streaming) "STREAMING" else "CONFIRMED",
        conversationId = ConversationId(sessionId),
        clientMessageId = previous?.clientMessageId,
        contentRevision = nextRevision(),
        generationId = nativeGeneration,
        executionSteps = executionSteps,
        localPlaceholder = id.isTimelinePlaceholder(),
        reasoning = reasoningList,
        bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        timelineSteps = timelineSteps,
        orderSequence = rowOrder,
        historySequence = source.archiveSequenceFor(previous),
        replyPhase = phase ?: ReplyPhase.UNKNOWN,
    ).retainingExecutionBoundary(previous).retainingReplyEvidence(previous)
    return publishAssistantContent(row, source, presentationOrigin)
}

private fun RemoteTimelineProjection.sanitizeAssistantContent(content: AssistantContent, streaming: Boolean): ContextInjectionFilter.SanitizedPartsResult {
    val rawCandidateParts = content.toRawParts()
    val rawTimelineSteps = content.toTimelineSteps(streaming = streaming)
    val rawReasoning = rawTimelineSteps.toMessageReasonings()
    return ContextInjectionFilter.sanitizeParts(
        parts = rawCandidateParts,
        role = ContextInjectionFilter.SenderRole.ASSISTANT,
        streaming = streaming,
        reasoning = rawReasoning,
        timelineSteps = rawTimelineSteps,
    )
}

private fun RemoteTimelineProjection.publishAssistantContent(
    row: TimelineMessage, source: Source, presentationOrigin: StreamPresentationOrigin,
): List<VerifiedConversationEvent> {
    val id = row.id
    rows[id] = row
    rowHistorical[id] = source.historical
    return listOf(VerifiedConversationEvent.TimelineUpsert(
        source.id("message:$id:$revision"),
        source.time,
        revision,
        row,
        presentationOrigin,
    ))
}

internal fun RemoteTimelineProjection.retractEmptyContent(id: String, source: Source): List<VerifiedConversationEvent> {
    val hadRow = rows.remove(id) != null
    rowHistorical.remove(id)
    rowSequences.remove(id)
    if (!hadRow) return emptyList()
    return listOf(VerifiedConversationEvent.TimelineTombstoned(
        source.id("empty-tombstone:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
        projectionOnly = true,
    ))
}
