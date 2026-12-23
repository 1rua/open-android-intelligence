package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.GenerationTracker
import kotlinx.coroutines.flow.first

internal data class MessageGeneration(val id: String, val revision: Long)

internal fun WorkbenchSession.rememberMessageGeneration(threadId: String, messageId: String, clientId: String, generationId: String, revision: Long = -1L) {
    listOf(messageId, clientId).forEach { id ->
        val key = threadId to id
        if (revision > (messageGenerations[key]?.revision ?: Long.MIN_VALUE)) {
            messageGenerations[key] = MessageGeneration(generationId, revision)
        }
    }
    while (messageGenerations.size > 8192) messageGenerations.remove(messageGenerations.keys.first())
}

internal fun WorkbenchSession.rememberCancelledGeneration(threadId: String, generationId: String) {
    cancelledGenerations.add(threadId to generationId)
    rememberExecutionTerminal(threadId, generationId, GenerationState.CANCELLED)
    while (cancelledGenerations.size > 4096) cancelledGenerations.remove(cancelledGenerations.first())
}

internal fun WorkbenchSession.isCancelledMessage(threadId: String?, generationId: String?, messageId: String, clientId: String? = null,
    confirmedOnly: Boolean = false): Boolean {
    if (threadId == null) return false
    val knownGeneration = generationId ?: messageGenerations[threadId to messageId]?.id
        ?: clientId?.let { messageGenerations[threadId to it]?.id }
    return knownGeneration != null && (threadId to knownGeneration in cancelledGenerations ||
        (!confirmedOnly && threadId to knownGeneration in requestedCancellations))
}

internal fun WorkbenchSession.observeGenerationIdentity(generationId: String?) {
    val threadId = activeThreadId ?: return
    if (generationId == null) return
    val previous = observedGeneration
    if (previous == null || previous.id != generationId || previous.epoch != threadEpoch) generationFactRevision++
    observedGeneration = ObservedGeneration(generationId, threadEpoch, localTurnClientsByThread[threadId].orEmpty())
}

internal fun WorkbenchSession.observedTurn(threadId: String): String? = observedGeneration?.takeIf {
    it.epoch == threadEpoch && (localTurnClientsByThread[threadId].isNullOrEmpty() || it.clients == localTurnClientsByThread[threadId])
}?.id

internal fun WorkbenchSession.isPreviousTurn(threadId: String, generationId: String?): Boolean =
    observedGeneration?.takeIf { it.epoch == threadEpoch && it.id == generationId } != null && observedTurn(threadId) == null

internal fun WorkbenchSession.displayOrigin(
    threadId: String,
    origin: StreamPresentationOrigin,
    messageId: String? = null,
    generationId: String? = null,
    clientId: String? = null,
): StreamPresentationOrigin {
    if (origin == StreamPresentationOrigin.SNAPSHOT || !canPresentLiveUpdate(threadId) ||
        wasVisibleOnOpening(messageId, generationId, clientId)
    ) return StreamPresentationOrigin.SNAPSHOT
    return origin
}

internal fun WorkbenchSession.canPresentLiveUpdate(threadId: String): Boolean =
    threadId == activeThreadId && unverifiedRecentHistoryEpoch != threadEpoch && mutableState.value.timeline.isTimelinePublished()

private fun WorkbenchSession.wasVisibleOnOpening(messageId: String?, generationId: String?, clientId: String?): Boolean =
    messageId?.let { "message:$it" in openingPresentationIdentities } == true ||
    generationId?.let { "generation:$it" in openingPresentationIdentities } == true ||
    clientId?.let { "client:$it" in openingPresentationIdentities } == true

internal fun WorkbenchSession.beginLegacyTurn(threadId: String?) { threadId?.let(legacyTerminalBarriers::remove) }

internal fun WorkbenchSession.retireLegacyMessage(threadId: String, messageId: String) {
    retiredLegacyMessageIds.add(threadId to messageId)
    while (retiredLegacyMessageIds.size > 4096) retiredLegacyMessageIds.remove(retiredLegacyMessageIds.first())
}

internal fun WorkbenchSession.terminalBelongsToCurrentTurn(
    threadId: String,
    generationId: String?,
    clientMessageId: String? = null,
    sourceMessageId: String? = null,
): Boolean {
    if (activeThreadId != threadId) return false
    val currentGeneration = terminalTurnIdentity(threadId)
    if (currentGeneration != null && generationId != null && currentGeneration != generationId) return false
    val clients = localTurnClientsByThread[threadId]
    if (clients == null) return matchesObservedTurn(threadId, currentGeneration, generationId, clientMessageId, sourceMessageId)
    if (clientMessageId != null) return clientMessageId in clients &&
        matchesClientSource(threadId, clientMessageId, sourceMessageId, generationId)
    return generationId != null && (currentGeneration == generationId || matchesTurnClient(threadId, clients, generationId))
}

private fun WorkbenchSession.matchesObservedTurn(
    threadId: String, currentGeneration: String?, generationId: String?, clientMessageId: String?, sourceMessageId: String?,
): Boolean {
    if (currentGeneration == null || generationId != null) return true
    return clientMessageId != null && (messageGenerations[threadId to clientMessageId]?.id == currentGeneration ||
        sourceMessageId?.let { id -> mirrored[id]?.generationId == currentGeneration } == true)
}

private fun WorkbenchSession.matchesClientSource(threadId: String, clientMessageId: String, sourceMessageId: String?, generationId: String?): Boolean {
    val sourceClient = sourceMessageId?.let { mirrored[it]?.clientMessageId?.value }
    if (sourceClient != null && sourceClient != clientMessageId) return false
    val source = atomsFor(threadId)[clientMessageId]?.messageId?.takeUnless { it == clientMessageId }
    if (source != null && sourceMessageId != null && source != sourceMessageId) return false
    val known = messageGenerations[threadId to clientMessageId]?.id
    return generationId == null || known == null || known == generationId
}

private fun WorkbenchSession.matchesTurnClient(threadId: String, clients: Set<String>, generationId: String) =
    clients.any { clientId ->
        messageGenerations[threadId to clientId]?.id == generationId ||
            atomsFor(threadId)[clientId]?.messageId?.let { messageGenerations[threadId to it]?.id } == generationId
    }

internal fun WorkbenchSession.terminalTurnIdentity(threadId: String): String? = trackedGenerationId(threadId) ?: observedTurn(threadId)

internal fun WorkbenchSession.trackedGenerationId(threadId: String): String? {
    val tracker = repository as? GenerationTracker ?: return null
    val source = tracker.generationSnapshot ?: return tracker.generationId.value
    return source.value.generationId.takeIf { source.value.conversationId == threadId }
}

internal fun WorkbenchSession.isRetiredProgress(threadId: String, generationId: String?): Boolean =
    if (generationId == null) threadId in legacyTerminalBarriers
    else threadId to generationId in finishedGenerations || inactiveGenerations.contains(threadId, generationId)

internal fun WorkbenchSession.terminalClientIds(
    threadId: String,
    generationId: String?,
    clientMessageId: String? = null,
    belongsToCurrentTurn: Boolean,
): Set<String> = buildSet {
    clientMessageId?.let(::add)
    if (belongsToCurrentTurn) addAll(localTurnClientsByThread[threadId].orEmpty())
    if (generationId != null) {
        atomsFor(threadId).values.filter { atom ->
            messageGenerations[threadId to atom.clientMessageId.value]?.id == generationId
        }.forEach { add(it.clientMessageId.value) }
    }
}

/** 收尾同一轮流式内容，保留已经收到的正文。 */
internal fun WorkbenchSession.finishStreaming(
    threadId: String,
    generationId: String?,
    terminal: GenerationState,
    occurredAt: Long = 0L,
    clientMessageId: String? = null,
    belongsToCurrentTurn: Boolean = terminalBelongsToCurrentTurn(threadId, generationId, clientMessageId),
) {
    if (generationId != null) {
        activeWork.terminal(threadId, generationId)
        rememberExecutionTerminal(threadId, generationId, terminal)
    }
    if (belongsToCurrentTurn) retireLegacyTurn(threadId, occurredAt)
    if (activeThreadId != threadId) return
    timelineEvents.finishStreamingMessages(mirrored, generationId, terminal, includesLegacyStream = belongsToCurrentTurn)
    disarmReplyWatchdogFor(threadId, generationId, clientMessageId,
        belongsToCurrentTurn && timelineReplies.isInCurrentTurn(occurredAt))
    if (terminal.isTurnTerminal()) schedulePendingDeliveryDrain(threadId)
}

private fun WorkbenchSession.retireLegacyTurn(threadId: String, occurredAt: Long) {
    localTurnClientsByThread.remove(threadId)
    val terminalTime = occurredAt.takeIf { it > 0L }
        ?: mirrored.values.filter { it.sender == "assistant" }.maxOfOrNull { it.timestamp } ?: 0L
    legacyTerminalBarriers.remove(threadId)
    legacyTerminalBarriers[threadId] = terminalTime
    while (legacyTerminalBarriers.size > 4096) legacyTerminalBarriers.remove(legacyTerminalBarriers.keys.first())
    mirrored.values.filter { it.sender == "assistant" && it.generationId == null }.forEach { retireLegacyMessage(threadId, it.id) }
}
