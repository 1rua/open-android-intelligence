package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.hideTimelineRow(
    id: String,
    source: Source,
    mayBeArchived: Boolean = false,
    retractLiveBody: Boolean = false,
): List<VerifiedConversationEvent> {
    if (source.historical && hasLiveTimelineRow(id) && !retractLiveBody) return emptyList()
    liveContent.remove(id)
    // 历史分页和带原生消息身份的明确隐藏帧都可能指向当前投影尚未加载的存档。
    if (rows.remove(id) == null && !source.historical && !mayBeArchived) return emptyList()
    rowHistorical.remove(id)
    return listOf(VerifiedConversationEvent.TimelineTombstoned(
        source.id("hide-message:$id:${nextRevision()}"), source.time, id, revision, ConversationId(sessionId),
        projectionOnly = true,
    ))
}

internal fun RemoteTimelineProjection.rowGeneration(id: String, turn: String?, previous: TimelineMessage?): String {
    val existing = canonicalTimelineTurn(previous?.generationId)
    val observed = canonicalTimelineTurn(turn)
    return when {
        observed == null -> existing ?: "remote-turn:$id"
        isNumericTurnId(observed) && existing != null && !isNumericTurnId(existing) &&
            !existing.startsWith("remote-turn:") -> existing
        else -> observed
    }
}

private data class MessagePlacement(
    val id: String,
    val generation: String?,
    val timestamp: Long,
    val order: Long,
    val streaming: Boolean,
    val source: Source,
)

internal fun RemoteTimelineProjection.upsert(value: JsonValue, fallbackRole: String, streaming: Boolean, seq: Long?, source: Source,
    messageGeneration: String? = generationId, messageTimestamp: Long = source.time,
    inheritsHumanSource: Boolean = false, confirmedClientId: ClientMessageId? = null,
    requireAssistantBlockSource: Boolean = false, inheritsAcpArchiveText: Boolean = false): List<VerifiedConversationEvent> {
    val frame = RemoteMessageFrame(value, fallbackRole, inheritsHumanSource, requireAssistantBlockSource, inheritsAcpArchiveText)
    val id = frame.id(seq)
    if (!recordMessageSequence(id, seq, source)) return emptyList()
    val order = rowOrderSequences.getOrPut(id) { allocateOrder(seq, historical = source.historical) }
    if (frame.rejectsEnvelope()) return hideTimelineRow(id, source, mayBeArchived = frame.nativeId != null)
    if (frame.rejectsAssistantBody()) return hideTimelineRow(id, source)
    val placement = MessagePlacement(id, messageGeneration, messageTimestamp, order, streaming, source)
    return projectVisibleMessage(frame, placement, seq, confirmedClientId)
}

private fun RemoteTimelineProjection.recordMessageSequence(id: String, seq: Long?, source: Source): Boolean {
    if (persistentMessageSequence && seq != null && rowSequences[id]?.let { it > seq } == true) return false
    if (source.historical && source.historyRead == null && hasLiveTimelineRow(id)) return false
    if (seq != null) rowSequences[id] = seq
    return true
}

private fun RemoteTimelineProjection.projectVisibleMessage(
    frame: RemoteMessageFrame, placement: MessagePlacement, sequence: Long?, confirmedClientId: ClientMessageId?,
): List<VerifiedConversationEvent> {
    val source = placement.source
    val extracted = extractMessageBlocks(
        frame.visibleBlocks(), frame.extraToolCalls(), placement.streaming,
        RemoteMediaRevision(placement.id, sequence, source.historical, source.historyRead),
        placement.id, placement.order, placement.generation, source,
    )
    if (frame.isToolResult) {
        return extracted.updatedOwnerEvents + projectTopLevelToolResult(frame.body, frame.envelope, extracted.parts, source)
    }
    val previous = rows[placement.id]
    val clientId = confirmedClientId ?: userRequestsByItem[placement.id] ?: previous?.clientMessageId
    val candidate = harnessAttemptSegments.omitArchivedPrefix(buildTimelineMessage(frame, placement, extracted, previous, clientId))
    if (candidate.shouldDropProjectedBody()) {
        return suppressProjectedMessage(frame, candidate, source, confirmedClientId, extracted.updatedOwnerEvents)
    }
    return publishProjectedMessage(candidate, placement, extracted.updatedOwnerEvents)
}

/** 原生实时帧无宿主序号，归档补正文时沿用首次分配序号的来源。 */
internal fun RemoteTimelineProjection.orderSource(source: Source, previous: TimelineMessage?): String? {
    if (previous?.orderSequence != null) return previous.localOrderSource
    return source.localOrderSource
}

private fun RemoteTimelineProjection.buildTimelineMessage(
    frame: RemoteMessageFrame, placement: MessagePlacement, extracted: ExtractedMessageContent,
    previous: TimelineMessage?, clientId: ClientMessageId?,
): TimelineMessage {
    val generation = rowGeneration(placement.id, placement.generation, previous)
    val rawParts = frame.rawParts(extracted.parts)
    val steps = extracted.timelineSteps
    val sanitized = ContextInjectionFilter.sanitizeParts(
        parts = rawParts,
        role = ContextInjectionFilter.contentSanitizationRole(frame.role),
        streaming = placement.streaming,
        reasoning = steps.toMessageReasonings(),
        timelineSteps = steps,
    )
    val visible = if (placement.source.literalDevicePrefix && frame.role == "user" && sanitized.parts.isEmpty()) {
        // 仅恢复本机已用后续分片排除的来源前缀。正文块仍经过用户来源和可见性检查。
        rawParts
    } else sanitized.parts
    return TimelineMessage(
        placement.id, frame.role, visible, previous?.timestamp?.takeIf { it > 0L } ?: placement.timestamp,
        if (placement.streaming) "STREAMING" else "CONFIRMED", ConversationId(sessionId),
        clientMessageId = clientId,
        generationId = generation,
        executionSteps = mergeDerivedExecutionSteps(sanitized.timelineSteps, previous?.executionSteps.orEmpty()),
        localPlaceholder = placement.id.isTimelinePlaceholder(),
        reasoning = sanitized.reasoning,
        visibility = frame.visibility,
        messageType = frame.messageType,
        timelineSteps = sanitized.timelineSteps,
        localOrderSource = orderSource(placement.source, previous),
        archiveRequestIds = userEchoes.archiveRequests(placement.id),
        olderHistoryOnly = userEchoes.olderOnly(placement.id),
        sentAfterSequence = previous?.sentAfterSequence ?: acpSentAfter.takeIf { placement.id.startsWith("remote-acp-user:") },
        orderSequence = placement.order,
        bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        hasUnverifiedBody = frame.hasUnverifiedBody(rawParts),
        historySequence = placement.source.archiveSequenceFor(previous),
        replyPhase = frame.replyPhase(),
        hasHiddenBodyBlocks = frame.hasExplicitlyHiddenBody(),
    ).retainingVerifiedBody(previous).retainingReplyEvidence(previous)
}

private fun RemoteTimelineProjection.suppressProjectedMessage(
    frame: RemoteMessageFrame, row: TimelineMessage, source: Source, client: ClientMessageId?,
    ownerEvents: List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    if (frame.hasExplicitlyHiddenBody()) {
        // 带读取代次的快照可明确撤下实时投影中同一原生消息的正文。
        return ownerEvents + hideTimelineRow(row.id, source, mayBeArchived = frame.nativeId != null,
            retractLiveBody = source.historyRead != null)
    }
    if (row.sender == "user" || row.hasUnverifiedBody) {
        return listOfNotNull(client?.takeUnless { source.historical }?.let { userEchoAccepted(row.id, it, source.time) })
    }
    return ownerEvents + retractEmptyContent(row.id, source)
}

private fun RemoteTimelineProjection.publishProjectedMessage(
    candidate: TimelineMessage, placement: MessagePlacement, ownerEvents: List<VerifiedConversationEvent>,
): List<VerifiedConversationEvent> {
    val row = candidate.copy(contentRevision = nextRevision())
    val source = placement.source
    rows[row.id] = row
    rowHistorical[row.id] = source.historical
    val origin = if (placement.streaming || row.hasExecutionSteps) source.presentationOrigin else StreamPresentationOrigin.SNAPSHOT
    // 先呈现持久行再撤下已被接管的临时工具行，同轮工具调用键负责去重。
    val (replacedRows, updates) = ownerEvents.partition { it is VerifiedConversationEvent.TimelineTombstoned }
    return updates + VerifiedConversationEvent.TimelineUpsert(
        source.id("message:${row.id}:$revision"), source.time, revision, row, presentationOrigin = origin,
    ) + replacedRows
}
