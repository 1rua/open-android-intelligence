package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ConversationStreamFailure
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.inTimelineOrder
import com.openandroidintelligence.conversation.model.reconcileSnapshotDeletions
import com.openandroidintelligence.conversation.ports.GenerationSnapshot
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

internal fun WorkbenchSession.canReadRemoteHistory(): Boolean = remoteConversationOnline && canReadConversations()

internal fun WorkbenchSession.hasOpenHistoryWindow(): Boolean = openingHistoryEpoch == threadEpoch || historyWindow.initialized

private suspend fun WorkbenchSession.readLoggedRemoteHistory(threadId: String, epoch: Long): Result<TimelinePage> {
    val remoteStarted = System.nanoTime()
    val result = timelineLoadResult {
        repository.readRecentHistory(threadId).also { page ->
            check(page.hasRecentHistory || !canReadRemoteHistory()) { "HISTORY_INCOMPLETE" }
        }
    }
    GatewayLog.protocolEvidence("timeline.remote_synced", mapOf("conversationId" to threadId,
        "epoch" to epoch,"messageCount" to result.getOrNull()?.messages?.size,
        "source" to "remote", "elapsedNs" to System.nanoTime()-remoteStarted, "success" to result.isSuccess))
    return result
}

private fun WorkbenchSession.publishHistoryFailure(threadId: String, epoch: Long, cause: Throwable) = update { state ->
    if (state.activeThreadId != threadId || threadEpoch != epoch) return@update state
    state.withHistoryReadFailure(cause) {
        if (openingHistoryEpoch != epoch && !showingIncompleteHistoryFallback) return@withHistoryReadFailure emptyList()
        renderTimeline(state.pendingBatch, state.pendingDeliveries).also { rows ->
            if (rows.isNotEmpty()) {
                // 结束首屏等待，历史仍不完整，后续切换不能复用为完整内存快照。
                openingHistoryEpoch = null
                historyFailureFallbackEpoch = epoch
            }
        }
    }
}

internal fun WorkbenchSession.reloadTimeline(threadId: String) {
    if (closed || retiring) return
    if (mutableState.value.historyWindow.loadingOlder) {
        historyWindow.cancelOlder()
        update { it }
    }
    val remoteEpoch = threadEpoch
    timelineJob?.cancel()
    timelineJob = workScope.launch {
        if (!restoreLocalTimeline(threadId) || !canContinueRemoteHistory(remoteEpoch)) return@launch
        syncRecentHistory(this, threadId, remoteEpoch)
    }
}

private val gapRetryDelays = listOf(0L, 250L, 500L)

private suspend fun WorkbenchSession.readAfterGap(
    threadId: String, epoch: Long, gap: ConversationStreamFailure?,
): Result<TimelinePage>? {
    if (gap == null) return readLoggedRemoteHistory(threadId, epoch)
    val scope = scopeFactory()
    var result: Result<TimelinePage>? = null
    // 新缺口接替旧缺口时沿用剩余次数，已耗尽则只保留手动重试。
    while (deliveryGapAttempts < gapRetryDelays.size && ownsLocalGap(gap, scope, epoch)) {
        delay(gapRetryDelays[deliveryGapAttempts])
        if (!ownsLocalGap(gap, scope, epoch)) return null
        deliveryGapAttempts++
        result = readLoggedRemoteHistory(threadId, epoch)
        if (result.exceptionOrNull()?.isTemporaryGapReadFailure() != true) break
    }
    return result
}

private fun Throwable.isTemporaryGapReadFailure() = when (this) {
    is RemoteRpcException -> origin == RemoteRpcFailureOrigin.LOCAL_TRANSPORT && code == "RPC_TIMEOUT"
    is java.io.IOException -> true
    is IllegalStateException -> message == "HISTORY_INCOMPLETE"
    else -> false
}

internal suspend fun WorkbenchSession.syncRecentHistory(
    request: CoroutineScope, threadId: String, remoteEpoch: Long, firstOpen: Boolean = false,
    gap: ConversationStreamFailure? = null,
) {
    turnFileChanges.withHistoryRead(threadId) { snapshotBaseVersion ->
        val turnRevision = generationFactRevision
        val result = readAfterGap(threadId, remoteEpoch, gap) ?: return@withHistoryRead
        if (!isCurrentTimelineRequest(request, threadId, remoteEpoch)) return@withHistoryRead
        result.fold(
            onSuccess = { page ->
                val progress = recentReadingProgress(threadId, page)
                if (!isCurrentTimelineRequest(request, threadId, remoteEpoch)) return@fold
                val deletedIds = prepareReloadDeletions(threadId, page)
                if (!isCurrentTimelineRequest(request, threadId, remoteEpoch)) return@fold
                historyWindow.cancelOlder()
                val visible = page.retainVisibleTurnIds(mirrored)
                val window = historyWindow.selectRecent(page, visible, snapshotBaseVersion, online = true, progress)
                val before = RecentHistoryRead(remoteEpoch, snapshotBaseVersion, turnRevision, firstOpen)
                applyReloadedHistory(request, threadId, window, deletedIds, before)
            },
            onFailure = { cause -> publishHistoryFailure(threadId, remoteEpoch, cause) },
        )
    }
}

internal suspend fun WorkbenchSession.readOlderHistory(request: CoroutineScope, target: OlderHistoryTarget, read: OlderHistoryRead) {
    val thread = target.threadId
    try {
        turnFileChanges.withHistoryRead(thread) { diffVersion ->
            val result = timelineLoadResult {
                read.slice?.visible ?: HistoryBatch(repository.readOlderHistory(thread, requireNotNull(read.cursor)), diffVersion)
            }
            if (!ownsOlderHistory(request, target, read)) return@withHistoryRead
            result.fold(
                onSuccess = { applyOlderHistoryRead(request, target, read, it) },
                onFailure = { publishOlderHistoryFailure(read, it) },
            )
        }
    } finally {
        if (historyWindow.abandonOlder(read)) update { it }
    }
}

private suspend fun WorkbenchSession.applyOlderHistoryRead(request: CoroutineScope, target: OlderHistoryTarget, read: OlderHistoryRead, batch: HistoryBatch) {
    val result = timelineLoadResult {
        historyWindow.verifyNext(read, batch.page)
        prepareReloadDeletions(target.threadId, batch.page)
    }
    if (!ownsOlderHistory(request, target, read)) return
    val deleted = result.getOrElse { return publishOlderHistoryFailure(read, it) }
    applyOlderHistory(target.threadId, batch, deleted)
    historyWindow.finishOlder(read, batch.page)
    update { it.copy(timeline = historyTimelineLoadable(target.threadId, renderTimeline())) }
}

private fun WorkbenchSession.ownsOlderHistory(request: CoroutineScope, target: OlderHistoryTarget, read: OlderHistoryRead): Boolean =
    !closed && !retiring && isCurrentTimelineRequest(request, target.threadId, target.epoch) &&
        scopeFactory() == target.scope && historyWindow.owns(read)

private fun WorkbenchSession.publishOlderHistoryFailure(read: OlderHistoryRead, failure: Throwable) {
    GatewayLog.w("OaiWorkbench", "stage=timeline.older_read code=${errorCodeOf(failure)}")
    historyWindow.failOlder(read)
    update { it }
}

internal fun WorkbenchSession.applyOlderHistory(threadId: String, batch: HistoryBatch, deleted: Set<String>) {
    val knownDiffs = turnFileChanges.project(threadId, emptyList())
    applyLocalHistory(threadId, batch.page.copy(turnFileChanges = batch.page.turnFileChanges - knownDiffs.keys),
        batch.diffVersion, older = true)
    if (deleted.isEmpty()) return
    deleted.forEach(messageStatusesById::remove)
    reconcileDeletedRecoveryUnits(threadId)
    removeDeletedHistoricalAttachments(threadId, deleted)
}

private suspend fun WorkbenchSession.prepareReloadDeletions(threadId: String, page: TimelinePage): Set<String> {
    val deletedIds = page.deletedTimelineIds()
    if (deletedIds.isEmpty()) return deletedIds
    deletedIds.forEach { cancelMessageMedia(threadId,it) }
    snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.addAll(deletedIds)
    sendAtomsMutex.withLock {
        val latestAtoms=loadSendAtomsOnIo(threadId)
        val reconciled=reconcileSnapshotDeletions(page.messages,latestAtoms).map { atom ->
            if (atom.messageId in deletedIds) atom.copy(parts=emptyList(),snapshotDeleted=true) else atom
        }
        if (reconciled!=latestAtoms) saveAtoms(threadId,reconciled)
        var epoch=sendAtomsEpoch
        var latest=if (sendAtomPersistence!=null) loadSendAtomsOnIo(threadId) else reconciled
        while (epoch!=sendAtomsEpoch) { epoch=sendAtomsEpoch; latest=loadSendAtomsOnIo(threadId) }
        currentCoroutineContext().ensureActive()
        if (!closed) sendAtomsByThread[threadId]=latest.associateByTo(linkedMapOf()) { it.clientMessageId.value }
        latest.forEach(activeWork::atomChanged)
    }
    return deletedIds
}

private fun WorkbenchSession.applyReloadedHistory(
        request: CoroutineScope,
    threadId: String, page: TimelinePage, deletedIds: Set<String>, read: RecentHistoryRead,
) {
    reconcileDeletedRecoveryUnits(threadId)
    deletedIds.forEach { id -> mirrored.remove(id); mirroredRevisions.remove(id); messageStatusesById.remove(id) }
    val rows = snapshotProjectionRows(threadId,page)
    scheduleHistoricalMedia(threadId,rows)
    removeDeletedHistoricalAttachments(threadId, deletedIds)
    var receivedConfirmedAssistantForCurrentTurn = false
    rows.inTimelineOrder().forEach { rawMessage ->
        if (applyReloadedHistoryMessage(threadId, rawMessage)) receivedConfirmedAssistantForCurrentTurn = true
    }
    recordTurnFileChangesSnapshot(threadId, page.turnFileChanges, read.diffVersion)
    maybeArmCreationGraceFromTimeline(threadId)
    if (openingHistoryEpoch == read.epoch) openingHistoryEpoch = null
    unverifiedRecentHistoryEpoch = read.epoch.takeUnless { page.hasRecentHistory }
    if (page.hasRecentHistory && generationFactRevision == read.generationRevision) reconcileHistoryTerminal(threadId, rows)
    publishReloadedHistory(request, threadId, page, read, receivedConfirmedAssistantForCurrentTurn)
}

private fun WorkbenchSession.reconcileHistoryTerminal(threadId: String, rows: List<TimelineMessage>) {
    val id = terminalTurnIdentity(threadId) ?: return
    if (isPreviousTurn(threadId, id)) return
    val row = rows.terminalRowFor(threadId, id) ?: return recoverIdleCancellation(threadId)
    val clientId = row.clientMessageId?.value
    if (clientId != null && atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER) return
    if (!terminalBelongsToCurrentTurn(threadId, id, clientId, row.id)) return
    val terminal = requireNotNull(row.recoveredGenerationTerminal())
    publishGenerationObservation(threadId, GenerationSnapshot(id, terminal, threadId, row.failure), authoritative = true)
}

private fun WorkbenchSession.recoverIdleCancellation(threadId: String) {
    if (!hasUnconfirmedCancellation(threadId) || keepStateOnIdleSnapshot(threadId)) return
    val snapshot = (repository as? GenerationTracker)?.generationSnapshot?.value ?: return
    if (snapshot.isIdleFor(threadId)) publishGenerationObservation(threadId, snapshot, authoritative = true)
}

private fun WorkbenchSession.removeDeletedHistoricalAttachments(threadId: String, deletedIds: Set<String>) {
    historicalAttachments.snapshot().forEach { (key,value) ->
        if (key.scope == scopeFactory() && key.threadId == threadId && (value.messageId in deletedIds ||
            value.clientMessageId?.value?.let { atomsFor(threadId)[it]?.isDeleted } == true)) historicalAttachments.remove(key)
    }
}

private fun WorkbenchSession.applyReloadedHistoryMessage(threadId: String, rawMessage: TimelineMessage): Boolean {
    val message = projectRemoteHistoryMessage(threadId, rawMessage) ?: return false
    val senderRole = ContextInjectionFilter.classifySender(message.sender)
    val isUserRole = senderRole == ContextInjectionFilter.SenderRole.USER
    val isAssistantRole = senderRole == ContextInjectionFilter.SenderRole.ASSISTANT
    if (isUserRole && message.state.lowercase() in setOf("completed", "failed", "cancelled")) {
        message.clientMessageId?.value?.let { activeWork.settledClient(threadId, it) }
    }
    val shouldIngest = shouldIngestHistoryMessage(message)
    val matched = if (isAssistantRole && message.state == "CONFIRMED") {
        val matchedCurrentTurn = pruneConfirmedAssistantDuplicates(message)
        disarmReplyWatchdogFor(
            threadId, message.generationId,
            clientMessageId = message.clientMessageId?.value,
            belongsToCurrentTurn = matchedCurrentTurn,
        )
        matchedCurrentTurn
    } else false
    if (shouldIngest) {
        ingestMirroredMessage(threadId, message, presentationOrigin = StreamPresentationOrigin.SNAPSHOT)
    } else timelineEvents.mergeSnapshotEvidence(message)
    return matched
}

private fun WorkbenchSession.publishReloadedHistory(
        request: CoroutineScope,
    threadId: String, page: TimelinePage, read: RecentHistoryRead, receivedConfirmedAssistantForCurrentTurn: Boolean,
) {
    update { state ->
        if (!request.isActive || state.activeThreadId != threadId || threadEpoch != read.epoch) state
        else {
            val hasStreaming = mirrored.values.any {
                ContextInjectionFilter.classifySender(it.sender) == ContextInjectionFilter.SenderRole.ASSISTANT &&
                    it.state == "STREAMING"
            }
            val reconciledPending = settledPendingBatch(threadId, state.pendingBatch)
            val rendered = renderTimeline(reconciledPending)
            state.copy(
                pendingBatch = reconciledPending,
                timelineDataSource = state.timelineDataSource ?: if (page.hasRecentHistory) "remote" else "local",
                timeline = historyTimelineLoadable(threadId, rendered),
                generation = if (read.firstOpen && generationFactRevision == read.generationRevision) {
                    generationAfterHistory(threadId, state.generation, hasStreaming)
                } else reloadHistoryGeneration(threadId, state.generation, hasStreaming,
                    receivedConfirmedAssistantForCurrentTurn && generationFactRevision == read.generationRevision),
                notice = state.notice.withoutHistoryReadNotice(),
            )
        }
    }
}

private fun WorkbenchSession.reloadHistoryGeneration(
    threadId: String, current: GenerationState, hasStreaming: Boolean, receivedConfirmed: Boolean,
): GenerationState = if (hasStreaming) {
    generationAfterHistory(threadId, current, hasStreaming = true)
} else if (trackedGenerationId(threadId) == null && observedTurn(threadId) == null &&
    receivedConfirmed && current.isTurnProgress()) {
    GenerationState.COMPLETED
} else {
    current
}

internal fun WorkbenchSession.generationAfterHistory(threadId: String, current: GenerationState, hasStreaming: Boolean): GenerationState {
    val observation = (repository as? GenerationTracker)?.historyObservation(threadId)
    val id = observation?.generationId
    return selectHistoryGeneration(current, observation?.state.takeUnless { isRetiredProgress(threadId, id) },
        id?.let { finishedGenerations[threadId to it] }, hasStreaming && canResumeFromHistory(threadId, observation),
        awaitingSameCancellation = hasUnconfirmedCancellation(threadId) && id == observedTurn(threadId))
}

private fun WorkbenchSession.canResumeFromHistory(threadId: String, snapshot: GenerationSnapshot?): Boolean =
    snapshot?.isIdleFor(threadId) != true && !hasUnconfirmedCancellation(threadId) &&
        mirrored.values.any { it.isAssistantStream() && !inactiveGenerations.contains(threadId, it.generationId) }
