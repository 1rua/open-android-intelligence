package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.flow.first

internal suspend fun WorkbenchSession.applyGenerationSnapshot(tracker: GenerationTracker, snapshot: GenerationSnapshot) {
    val threadId = activeThreadId ?: return
    val authoritative = tracker.generationSnapshot != null
    if (authoritative && snapshot.conversationId != threadId) return
    val id = snapshot.generationId ?: observedTurn(threadId).takeIf { snapshot.state.isTurnTerminal() }
    if (!canPublishGeneration(threadId, id, snapshot, authoritative)) return
    if (snapshot.state.isTurnTerminal() && !awaitCurrentTerminal(tracker, snapshot, threadId, id)) return
    publishGenerationObservation(threadId, snapshot.copy(generationId = id), authoritative)
}

private fun WorkbenchSession.canPublishGeneration(threadId: String, id: String?, snapshot: GenerationSnapshot, authoritative: Boolean): Boolean = when {
    isPreviousTurn(threadId, id) -> false
    snapshot.state.isActiveTrackedTurn() -> !isRetiredProgress(threadId, id) &&
        snapshot.state.withStopConnection(remoteConversationOnline) == snapshot.state
    snapshot.state == GenerationState.IDLE && authoritative ->
        snapshot.isIdleFor(threadId) && snapshot != mutableState.value.generationSnapshot && !keepStateOnIdleSnapshot(threadId)
    else -> true
}

private suspend fun WorkbenchSession.awaitCurrentTerminal(
    tracker: GenerationTracker, snapshot: GenerationSnapshot, threadId: String, generationId: String?,
): Boolean {
    if (generationId == null && !localTurnClientsByThread[threadId].isNullOrEmpty()) return false
    val epoch = threadEpoch
    val requestRevision = generationFactRevision
    // 等待终态之前已到达的事件落盘，避免输入恢复早于时间线结算。
    (repository as? com.openandroidintelligence.conversation.ports.EventCommitBarrier)?.awaitPendingEventCommits()
    activeEventApplyCount.first { it == 0 }
    if (threadEpoch != epoch || activeThreadId != threadId || generationFactRevision != requestRevision) return false
    val latest = tracker.generationSnapshot?.value
    return if (latest != null) snapshot.terminalStillApplies(latest, generationId)
    else tracker.generationState?.value == snapshot.state
}

internal fun WorkbenchSession.keepStateOnIdleSnapshot(threadId: String): Boolean {
    val id = observedTurn(threadId)
    val awaitingCancel = requestedCancellations[threadId to id]?.factRevision == generationFactRevision
    return !remoteConversationOnline || (id == null && !localTurnClientsByThread[threadId].isNullOrEmpty()) ||
        mutableState.value.generation.preservesOutcomeWhenTrackerIsIdle(awaitingCancel, hasUnconfirmedCancellation(threadId))
}

internal fun WorkbenchSession.hasUnconfirmedCancellation(threadId: String): Boolean =
    unconfirmedCancellationRevision == generationFactRevision && observedTurn(threadId) != null

internal fun WorkbenchSession.publishGenerationObservation(threadId: String, snapshot: GenerationSnapshot, authoritative: Boolean) {
    val id = snapshot.generationId
    val pending = requestedCancellations[threadId to (id ?: observedTurn(threadId))]
        ?.takeIf { it.factRevision == generationFactRevision }
    pending?.observe(snapshot)
    val generation = snapshot.observedState(pending, threadId to id in cancelledGenerations, authoritative).withStopConnection(remoteConversationOnline)
    if (mutableState.value.generation == GenerationState.CANCEL_REQUESTED && generation == GenerationState.OUTCOME_UNKNOWN)
        unconfirmedCancellationRevision = generationFactRevision
    val clients = if (generation.isTurnTerminal()) {
        settleObservedGeneration(threadId, id, generation, snapshot.failure)
    } else emptySet()
    if (authoritative && openingHistoryEpoch == threadEpoch && id != null) openingPresentationIdentities += "generation:$id"
    if (snapshot.state != GenerationState.IDLE) observeGenerationIdentity(id)
    publishGenerationSettlement(threadId, generation, clients, snapshot.takeIf { authoritative })
}

internal fun WorkbenchSession.publishGenerationSettlement(
    threadId: String, generation: GenerationState, clients: Set<String>, snapshot: GenerationSnapshot? = null,
    refreshTimeline: Boolean = generation.isTurnTerminal(), notice: (String?) -> String? = { it },
) = update { state ->
    if (snapshot?.confirmsGenerationChange(threadId) == true) {
        val latest = (repository as? GenerationTracker)?.generationSnapshot?.value
        if (state.activeThreadId != threadId || !snapshot.isStillPublishable(latest)) return@update state
        inactiveGenerations.record(threadId, state.generationSnapshot?.generationId, snapshot.generationId)
    }
    val pending = settledPendingBatch(threadId, state.pendingBatch, terminalClients = clients)
    state.copy(generation = generation, pendingBatch = pending, notice = notice(state.notice),
        generationSnapshot = snapshot ?: state.generationSnapshot,
        timeline = if (refreshTimeline || pending.size != state.pendingBatch.size) Loadable.Ready(renderTimeline(pending))
        else state.timeline)
}

internal fun WorkbenchSession.settleObservedGeneration(
    threadId: String, generationId: String?, generation: GenerationState, failure: ConversationFailure?,
    receipt: VerifiedConversationEvent.MessageStatus? = null,
): Set<String> {
    val clientId = receipt?.clientMessageId?.value
    val clients = terminalClientIds(threadId, generationId, clientId, belongsToCurrentTurn = true)
    val occurredAt = receipt?.occurredAt ?: 0L
    if (generation == GenerationState.FAILED) recordTurnFailure(threadId, generationId, clients.firstOrNull(), failure,
        receipt?.errorCode, occurredAt, fromLiveEvent = receipt != null)
    if (generation == GenerationState.CANCELLED && generationId != null) rememberCancelledGeneration(threadId, generationId)
    finishStreaming(threadId, generationId, generation, occurredAt, clientId, belongsToCurrentTurn = true)
    return clients
}
