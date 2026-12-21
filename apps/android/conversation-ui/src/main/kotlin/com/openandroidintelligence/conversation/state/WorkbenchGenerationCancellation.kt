package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.CancelGenerationOutcome
import com.openandroidintelligence.conversation.ports.CancelGenerationResult
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.GenerationTracker
import kotlinx.coroutines.launch

internal fun WorkbenchSession.retryPendingDeliveries() {
    activeThreadId?.let(::schedulePendingDeliveryDrain)
}

internal suspend fun WorkbenchSession.loadPendingDeliveries(threadId: String) {
    if (!canReadConversations()) return
    val deliveries = repository.readPendingDeliveries(threadId) ?: return
    if (activeThreadId == threadId) update { it.copy(pendingDeliveries = deliveries) }
}

internal fun WorkbenchSession.schedulePendingDeliveryDrain(threadId: String) {
    if (closed || retiring || pendingDeliveryDrainJobs[threadId]?.isActive == true) return
    pendingDeliveryDrainJobs[threadId] = workScope.launch {
        try {
            timelineLoadResult {
                repository.retryPendingDeliveries(threadId)
                loadPendingDeliveries(threadId)
            }.onFailure { failure ->
                if (failure !is Exception) throw failure
                val text = failure.queueDrainNotice(conversationNoticeText)
                if (text != null) update { state -> if (state.activeThreadId == threadId) state.copy(notice = text) else state }
            }
        } finally {
            pendingDeliveryDrainJobs.remove(threadId)
        }
    }
}

internal fun WorkbenchSession.stopGeneration() {
    if (closed) return
    val threadId = activeThreadId ?: return
    val tracker = repository as? GenerationTracker
    val captured = tracker?.generationSnapshot?.value
    if (captured != null && captured.conversationId != threadId) return
    val id = tracker.capturedStopId(captured)
    if (id == null || captured?.isIdleOrTerminal() == true) {
        reconcileStopWithoutActiveIdentity(tracker, captured, threadId)
    } else if (canCancelGeneration(threadId, id)) {
        requestGenerationCancellation(CancellationTarget(threadId, id, threadEpoch), tracker)
    }
}

private fun WorkbenchSession.canCancelGeneration(threadId: String, id: String): Boolean =
    mutableState.value.generation != GenerationState.CANCEL_REQUESTED && !isPreviousTurn(threadId, id) &&
        !isRetiredProgress(threadId, id) && threadId to id !in requestedCancellations

private fun WorkbenchSession.reconcileStopWithoutActiveIdentity(tracker: GenerationTracker?, snapshot: GenerationSnapshot?, threadId: String) {
    if (tracker != null && snapshot != null && (snapshot.state.isTurnTerminal() || snapshot.isIdleFor(threadId))) {
        workScope.launch {
            if (tracker.generationSnapshot?.value == snapshot) applyGenerationSnapshot(tracker, snapshot)
        }
    } else if (remoteConversationOnline && mutableState.value.generation.isTurnProgress()) {
        reloadTimeline(threadId)
    }
}

private fun WorkbenchSession.requestGenerationCancellation(target: CancellationTarget, tracker: GenerationTracker?) {
    val key = target.threadId to target.generationId
    observeGenerationIdentity(target.generationId)
    val pending = PendingCancellation(generationFactRevision)
    requestedCancellations[key] = pending
    update { it.copy(generation = GenerationState.CANCEL_REQUESTED) }
    workScope.launch {
        var result: CancelGenerationResult? = null
        try {
            result = target.request(repository)
            if (result.outcome == CancelGenerationOutcome.CANCELLED) {
                rememberCancelledGeneration(target.threadId, target.generationId)
                flushPendingPersistence()
            }
        } finally {
            requestedCancellations.remove(key)
            if (target.ownsResult(closed, activeThreadId, threadEpoch, generationFactRevision, tracker, pending)) {
                applyCancelResult(target, pending, result ?: CancelGenerationResult(CancelGenerationOutcome.OUTCOME_UNKNOWN),
                    tracker?.generationSnapshot?.value)
            } else if (activeThreadId == target.threadId) update { it.copy(timeline = Loadable.Ready(renderTimeline(it.pendingBatch))) }
        }
    }
}

private fun WorkbenchSession.applyCancelResult(
    target: CancellationTarget, pending: PendingCancellation, result: CancelGenerationResult, snapshot: GenerationSnapshot?,
) {
    val threadId = target.threadId
    val id = target.generationId
    val confirmed = threadId to id in cancelledGenerations
    val outcome = pending.resolve(result.outcome, confirmed).withStopConnection(remoteConversationOnline)
    val idle = snapshot.takeIf { remoteConversationOnline && it?.isIdleFor(threadId) == true }
        .takeIf { outcome == GenerationState.OUTCOME_UNKNOWN || outcome == GenerationState.CANCEL_REQUESTED }
    val generation = if (idle != null) GenerationState.IDLE else outcome
    unconfirmedCancellationRevision = generationFactRevision.takeIf { outcome == GenerationState.OUTCOME_UNKNOWN }
    val receipt = pending.terminalReceipt
    val clients = if (generation.isTurnTerminal()) {
        settleObservedGeneration(threadId, id, generation, receipt?.failure ?: pending.trackerFailure, receipt)
    } else emptySet()
    publishGenerationSettlement(threadId, generation, clients, idle, true) {
        result.noticeAfter(if (result.lostTargetIdentity) generation else outcome, it, conversationNoticeText)
    }
    if (generation == GenerationState.OUTCOME_UNKNOWN && remoteConversationOnline) reloadTimeline(threadId)
}
