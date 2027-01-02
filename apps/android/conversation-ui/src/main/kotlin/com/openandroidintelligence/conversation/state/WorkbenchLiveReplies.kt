package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.isActive

internal fun WorkbenchSession.applyMessageAcceptedEvent(event: VerifiedConversationEvent.MessageAccepted, threadId: String) {
    update { state ->
        state.withAcceptedMessage(event, threadId, { pending, correlation ->
            settledPendingBatch(threadId, pending, correlation)
        }) { pending, deliveries -> renderTimeline(pending, deliveries) }
    }
}

internal fun WorkbenchSession.applyMessageStatusEvent(event: VerifiedConversationEvent.MessageStatus, route: ActiveConversationEvent): Boolean {
    val threadId = route.threadId
    val steering = atomsFor(event.conversationId.value)[event.clientMessageId.value]?.delivery == MessageDeliveryMode.STEER
    if (event.conversationId.value != threadId) {
        if (!steering && event.status.isTerminalReceipt()) schedulePendingDeliveryDrain(event.conversationId.value)
        refreshThreads()
        return false
    }
    if (event.revision <= latestStatusRevision(event)) return false
    val receipt = rememberMessageStatusReceipt(event)
    val generationId = statusGeneration(event, threadId)
    val terminal = resolveMessageStatusTerminal(event, threadId, generationId, steering)
    val settlesCurrent = route.settlesCurrentTurn && generationFactRevision == route.turnRevision
    if (settlesCurrent) observeGenerationIdentity(generationId)
    val clients = if (terminal == null) emptySet() else {
        settleTerminalReceipt(event, threadId, generationId, receipt, terminal, settlesCurrent)
    }
    update { state ->
        state.withMessageStatus(event, receipt, terminal, settlesCurrent, { pending ->
            settledPendingBatch(threadId, pending, terminalClients = clients)
        }) { pending, deliveries -> renderTimeline(pending, deliveries) }
    }
    return true
}

private fun WorkbenchSession.rememberMessageStatusReceipt(event: VerifiedConversationEvent.MessageStatus): MessageStatusReceipt {
    val receipt = event.toReceipt(messageStatusesByClientId[event.clientMessageId.value])
    messageStatusRevisions[event.messageId] = event.revision
    messageStatusesById[event.messageId] = receipt
    messageStatusesByClientId[event.clientMessageId.value] = receipt
    mirrored[event.messageId]?.let { mirrored[event.messageId] = receipt.projectOnto(it, event.generationId) }
    return receipt
}

private fun WorkbenchSession.resolveMessageStatusTerminal(
    event: VerifiedConversationEvent.MessageStatus,
    threadId: String,
    generationId: String?,
    steering: Boolean,
): GenerationState? {
    val pendingCancel = requestedCancellations[threadId to generationId]
    if (!steering && event.status.isTerminalReceipt()) pendingCancel?.terminalReceipt = event
    val clientId = event.clientMessageId.value
    val cancelling = isCancelledMessage(threadId, event.generationId, event.messageId, clientId)
    val cancelled = isCancelledMessage(threadId, event.generationId, event.messageId, clientId, confirmedOnly = true)
    return event.status.receiptTerminalState(steering, cancelling, cancelled)
}

private fun WorkbenchSession.settleTerminalReceipt(
    event: VerifiedConversationEvent.MessageStatus,
    threadId: String,
    generationId: String?,
    receipt: MessageStatusReceipt,
    terminal: GenerationState,
    settlesCurrent: Boolean,
): Set<String> {
    val clientId = event.clientMessageId.value
    val clients = terminalClientIds(threadId, generationId, clientId, settlesCurrent)
    if (terminal == GenerationState.FAILED) recordTurnFailure(
        threadId, generationId, clientId, receipt.failure, event.errorCode, event.occurredAt, fromLiveEvent = true,
    )
    finishStreaming(threadId, generationId, terminal, event.occurredAt, clientId, belongsToCurrentTurn = settlesCurrent)
    return clients
}

internal suspend fun WorkbenchSession.applyTimelineUpsert(event: VerifiedConversationEvent.TimelineUpsert, route: ActiveConversationEvent): Boolean {
    val threadId = route.threadId
    if (event.message.conversationId?.value?.let { it != threadId } == true) {
        refreshThreads()
        return false
    }
    // 快照可能先显示修订后的正文，仍须按各自修订号撤下被替换的临时气泡。
    var retracted = false
    event.projectionRetractions.forEach { (id, revision) ->
        if (retractMirroredProjection(id, revision)) retracted = true
    }
    if (applyCurrentUpsert(event, route)) return true
    if (retracted) republishFilteredTimeline(route)
    return retracted
}

private suspend fun WorkbenchSession.applyCurrentUpsert(event: VerifiedConversationEvent.TimelineUpsert, route: ActiveConversationEvent): Boolean {
    val threadId = route.threadId
    if (ignoreRetiredStream(threadId, event.message)) return false
    val message = projectLiveUpsert(event, route, withLatestMessageStatus(event.message)) ?: return false
    val reply = LiveTimelineMessage(message, message.isFailureDiagnostic())
    if (!reply.failureDiagnostic) maybeArmCreationGrace(message.conversationId?.value, message)
    if (reply.isUser && startsLegacyTurn(threadId, message)) beginLegacyTurn(threadId)
    val canAdvance = canAdvanceLiveTurn(route, message)
    val match = prepareLiveReply(reply, threadId, canAdvance)
    if (match == LiveReplyMatch.ALREADY_CONFIRMED) return false
    ingestLiveUpsert(event, route, reply)
    val settlement = settleLiveUpsert(event, threadId, reply, canAdvance)
    publishLiveUpsert(route, reply, match, settlement)
    return true
}

private fun WorkbenchSession.ignoreRetiredStream(threadId: String, message: TimelineMessage): Boolean {
    if (!message.isAssistantStream()) return false
    val generationId = message.generationId
    val retired = isRetiredProgress(threadId, generationId) ||
        (generationId == null && threadId to message.id in retiredLegacyMessageIds)
    if (retired && generationId == null) retireLegacyMessage(threadId, message.id)
    return retired
}

private suspend fun WorkbenchSession.projectLiveUpsert(
    event: VerifiedConversationEvent.TimelineUpsert,
    route: ActiveConversationEvent,
    rawMessage: TimelineMessage,
): TimelineMessage? {
    if (rawMessage.isDeleted || snapshotDeletedIdsByThread[route.threadId]?.contains(rawMessage.id) == true) {
        timelineEvents.removeMessage(rawMessage.id)
        update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
        commitHandledEvent(event.eventId)
        return null
    }
    if (timelineEvents.ignoresUpsert(rawMessage, event.revision)) return null
    val message = projectForMirror(rawMessage)
    if (message != null) return message
    if (timelineEvents.removeFilteredMessage(rawMessage.id, event.revision)) republishFilteredTimeline(route)
    commitHandledEvent(event.eventId)
    return null
}

private fun WorkbenchSession.republishFilteredTimeline(route: ActiveConversationEvent) {
    update { state ->
        if (!route.context.isActive || !state.timeline.isTimelinePublished()) return@update state
        val rendered = renderTimeline(state.pendingBatch)
        state.copy(timeline = if (rendered.isEmpty()) Loadable.Empty else Loadable.Ready(rendered))
    }
}

private fun WorkbenchSession.startsLegacyTurn(threadId: String, message: TimelineMessage): Boolean {
    val terminalAt = legacyTerminalBarriers[threadId] ?: return false
    return message.timestamp > terminalAt && message.id !in mirrored &&
        message.clientMessageId?.value?.let { it in atomsFor(threadId) } != true
}

private fun WorkbenchSession.canAdvanceLiveTurn(route: ActiveConversationEvent, message: TimelineMessage): Boolean =
    generationFactRevision == route.turnRevision && message.canAdvanceGeneration(
        (repository as? GenerationTracker)?.generationSnapshot?.value, route.threadId,
    )

private fun WorkbenchSession.prepareLiveReply(reply: LiveTimelineMessage, threadId: String, canAdvance: Boolean): LiveReplyMatch {
    if (!reply.isAssistant || reply.failureDiagnostic) return LiveReplyMatch.NONE
    val message = reply.message
    return when (message.state) {
        "CONFIRMED" -> {
            val matched = pruneConfirmedAssistantDuplicates(message)
            disarmReplyWatchdogFor(threadId, message.generationId, message.clientMessageId?.value, belongsToCurrentTurn = matched)
            if (matched) LiveReplyMatch.CURRENT_TURN else LiveReplyMatch.NONE
        }
        "STREAMING" -> prepareStreamingReply(message, threadId, canAdvance)
        else -> LiveReplyMatch.NONE
    }
}

private fun WorkbenchSession.prepareStreamingReply(message: TimelineMessage, threadId: String, canAdvance: Boolean): LiveReplyMatch {
    disarmReplyWatchdogFor(
        threadId, message.generationId, message.clientMessageId?.value, belongsToCurrentTurn = timelineReplies.isInCurrentTurn(message.timestamp),
    )
    // 已有覆盖这段内容的确认回复时，丢弃迟到的流式分片。
    if (timelineReplies.isCoveredByConfirmedReply(message, messageTextOf(message))) return LiveReplyMatch.ALREADY_CONFIRMED
    if (canAdvance) observeGenerationIdentity(message.generationId)
    timelineEvents.removeSupersededStreams(message, timelineReplies::haveDistinctNativeAssistantIds)
    return LiveReplyMatch.NONE
}

private fun WorkbenchSession.ingestLiveUpsert(event: VerifiedConversationEvent.TimelineUpsert, route: ActiveConversationEvent, reply: LiveTimelineMessage) {
    if (!reply.isUser && !reply.isAssistant) return
    val message = reply.message
    if (reply.isUser) timelineEvents.removeLocalEchoes(message, authoritativeMessageIds)
    val ingested = ingestMirroredMessage(route.threadId, message, event.revision, event.presentationOrigin) ?: return
    // 首屏动画会按快照处理，失败来源仍以原事件为准。
    val openingLive = openingHistoryEpoch == route.epoch && event.presentationOrigin == StreamPresentationOrigin.LIVE
    if (openingLive && ingested.isFailureDiagnostic()) openingLiveFailureMessageIds += ingested.id
}

private suspend fun WorkbenchSession.settleLiveUpsert(
    event: VerifiedConversationEvent.TimelineUpsert,
    threadId: String,
    reply: LiveTimelineMessage,
    canAdvance: Boolean,
): LiveTimelineSettlement {
    val message = reply.message
    val publicationRevision = generationFactRevision
    if (reply.advancesDelivery()) promotePromptsDelivered(threadId, message)
    val stillCurrent = canAdvance && generationFactRevision == publicationRevision
    val generationId = message.generationId
    if (!reply.failureDiagnostic || generationId == null) return LiveTimelineSettlement(emptySet(), stillCurrent, false)
    val clientId = message.clientMessageId?.value
    val closesCurrent = stillCurrent && terminalBelongsToCurrentTurn(threadId, generationId, clientId, message.id)
    val clients = terminalClientIds(threadId, generationId, clientId, closesCurrent)
    finishStreaming(threadId, generationId, failedOrCancelled(threadId, generationId), event.occurredAt, belongsToCurrentTurn = closesCurrent)
    return LiveTimelineSettlement(clients, stillCurrent, closesCurrent)
}

private fun WorkbenchSession.failedOrCancelled(threadId: String, generationId: String?): GenerationState =
    if (threadId to generationId in cancelledGenerations) GenerationState.CANCELLED else GenerationState.FAILED

private fun WorkbenchSession.publishLiveUpsert(
    route: ActiveConversationEvent,
    reply: LiveTimelineMessage,
    match: LiveReplyMatch,
    settlement: LiveTimelineSettlement,
) {
    val threadId = route.threadId
    val generationId = reply.message.generationId
    update { state ->
        if (!route.context.isActive || threadEpoch != route.epoch || state.activeThreadId != threadId) return@update state
        val pending = settledPendingBatch(threadId, state.pendingBatch, terminalClients = settlement.clients)
        state.copy(
            pendingBatch = pending,
            timeline = if (reply.failureDiagnostic || state.timeline.isTimelinePublished()) {
                Loadable.Ready(renderTimeline(pending))
            } else state.timeline,
            generation = settlement.publishedGeneration(reply, match, state.generation, hasUnconfirmedCancellation(threadId),
                { failedOrCancelled(threadId, generationId) }, { isRetiredProgress(threadId, generationId) }),
        )
    }
}

internal fun WorkbenchSession.applyTimelineTombstone(event: VerifiedConversationEvent.TimelineTombstoned, threadId: String) {
    if (event.conversationId?.value != threadId) return
    val changed = timelineEvents.applyTombstone(event, ::retractMirroredProjection) { messageId ->
        messageStatusRevisions.remove(messageId)
        messageStatusesById.remove(messageId)
    }
    if (changed) update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
}

internal fun WorkbenchSession.applyGenerationCancelledEvent(event: VerifiedConversationEvent.GenerationCancelled, route: ActiveConversationEvent) {
    val eventThreadId = event.conversationId?.value ?: return
    if (eventThreadId != route.threadId) {
        schedulePendingDeliveryDrain(eventThreadId)
        return
    }
    val settlesCurrent = route.settlesCurrentTurn && generationFactRevision == route.turnRevision
    val clients = terminalClientIds(route.threadId, event.generationId, belongsToCurrentTurn = settlesCurrent)
    finishStreaming(route.threadId, event.generationId, GenerationState.CANCELLED, event.occurredAt, belongsToCurrentTurn = settlesCurrent)
    if (settlesCurrent) observeGenerationIdentity(event.generationId)
    update { state ->
        val pending = settledPendingBatch(route.threadId, state.pendingBatch, terminalClients = clients)
        val deliveries = state.pendingDeliveries.withoutClient(event.undispatchedAttachmentClientId)
        state.copy(
            generation = if (settlesCurrent) GenerationState.CANCELLED else state.generation,
            pendingBatch = pending,
            pendingDeliveries = deliveries,
            timeline = Loadable.Ready(renderTimeline(pending, deliveries)),
        )
    }
}

internal fun WorkbenchSession.applyPendingDeliveryEvent(event: VerifiedConversationEvent.PendingDeliveryUpdated, threadId: String) {
    val delivery = event.delivery
    if (delivery.conversationId.value != threadId) return
    val generationId = delivery.generationId
    val clientId = delivery.clientMessageId.value
    val atom = atomsFor(threadId)[clientId]
    // 迟到的排队失败不能覆盖已由 Agent 受理的原请求。
    if (atom?.submissionState == com.openandroidintelligence.conversation.model.LocalSubmissionState.ACCEPTED) return
    if (delivery.state == PendingDeliveryState.QUEUED && atom != null && !atom.canApplyQueueAdmission()) return
    val terminalFailure = delivery.isTerminalAttachmentDelivery()
    if (terminalFailure && generationId != null) {
        rememberMessageGeneration(threadId, clientId, clientId, generationId)
        recordTurnFailure(threadId, generationId, clientId, delivery.failure, occurredAt = event.occurredAt, fromLiveEvent = true)
    }
    update { state ->
        state.withPendingDelivery(delivery, terminalFailure, { pending ->
            settledPendingBatch(threadId, pending, terminalClients = setOf(clientId))
        }) { pending, deliveries -> renderTimeline(pending, deliveries) }
    }
}
