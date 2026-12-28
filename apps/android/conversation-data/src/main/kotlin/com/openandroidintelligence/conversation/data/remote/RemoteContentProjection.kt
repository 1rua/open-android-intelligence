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
    attemptPosition: StreamAttemptPosition? = null,
): List<VerifiedConversationEvent> {
    if (streaming) liveContent[id] = content else liveContent.remove(id)
    val previous = rows[id]
    val segment = attemptPosition?.attemptId?.let { harnessAttemptSegments.restoredRow(it, id) }
    val rowOrder = assistantContentOrder(id, explicitOrder, segment, source)
    val effectiveTimestamp = contentTimestamp(previous, segment, messageTimestamp)
    val sanitizedResult = sanitizeAssistantContent(content, streaming)
    val parts = sanitizedResult.parts
    val timelineSteps = sanitizedResult.timelineSteps
    val reasoningList = sanitizedResult.reasoning
    val executionSteps = mergeDerivedExecutionSteps(timelineSteps, previous?.standaloneExecutionSteps().orEmpty())
    if (assistantContentIsEmpty(parts, timelineSteps, executionSteps, reasoningList)) {
        return retractEmptyContent(id, source, hadSavedRow = segment != null)
    }
    val nativeGeneration = rowGeneration(id, explicitGeneration ?: currentTurn(source), previous)
    val row = TimelineMessage(
        id = id,
        sender = "assistant",
        parts = parts,
        timestamp = effectiveTimestamp,
        state = if (streaming) "STREAMING" else "CONFIRMED",
        conversationId = ConversationId(sessionId),
        // 每个实时回复段使用独立身份，绝不复用提问的受理号或从正文生成。
        clientMessageId = acpReplyIdentity(id, previous),
        sentAfterSequence = acpReplyBoundary(id, previous),
        localOrderSource = orderSource(source, previous),
        contentRevision = nextRevision(),
        generationId = nativeGeneration,
        executionSteps = executionSteps,
        localPlaceholder = id.isTimelinePlaceholder(),
        streamAttemptPosition = attemptPosition ?: previous?.streamAttemptPosition,
        reasoning = reasoningList,
        bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        timelineSteps = timelineSteps,
        orderSequence = rowOrder,
        historySequence = source.archiveSequenceFor(previous),
        replyPhase = phase ?: ReplyPhase.UNKNOWN,
    ).retainingExecutionBoundary(previous ?: segment).retainingReplyEvidence(previous)
    return publishAssistantContent(row, source, presentationOrigin)
}

private fun RemoteTimelineProjection.acpReplyIdentity(id: String, previous: TimelineMessage?): ClientMessageId? =
    previous?.clientMessageId ?: if (id == liveAcpMessage?.id) ClientMessageId(id.replace(':', '_')) else null

private fun RemoteTimelineProjection.acpReplyBoundary(id: String, previous: TimelineMessage?) =
    previous?.sentAfterSequence ?: acpSentAfter.takeIf { id == liveAcpMessage?.id }

private fun RemoteTimelineProjection.assistantContentOrder(
    id: String, explicitOrder: Long?, segment: TimelineMessage?, source: Source,
): Long = explicitOrder ?: rowOrderSequences.getOrPut(id) {
    segment?.orderSequence?.let { allocateOrder(it, historical = true) } ?: allocateOrder(null, historical = source.historical)
}

private fun contentTimestamp(previous: TimelineMessage?, segment: TimelineMessage?, fallback: Long): Long =
    (previous ?: segment)?.timestamp?.takeIf { it > 0L } ?: fallback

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

internal fun RemoteTimelineProjection.retractEmptyContent(id: String, source: Source, hadSavedRow: Boolean = false): List<VerifiedConversationEvent> {
    val hadRow = rows.remove(id) != null
    rowHistorical.remove(id)
    rowSequences.remove(id)
    if (!hadRow && !hadSavedRow) return emptyList()
    return listOf(VerifiedConversationEvent.TimelineTombstoned(
        source.id("empty-tombstone:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
        projectionOnly = true,
    ))
}
