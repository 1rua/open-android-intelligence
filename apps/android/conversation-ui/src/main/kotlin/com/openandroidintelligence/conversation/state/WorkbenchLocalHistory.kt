package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.LocalTimelineFailure
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 已核验的最近窗口可先显示。旧版未核验缓存仍沿用原有回退规则。 */
internal suspend fun WorkbenchSession.restoreLocalTimeline(threadId: String): Boolean =
    turnFileChanges.withHistoryRead(threadId) { snapshotBaseVersion ->
        val expectedEpoch = threadEpoch
        timelineLoadResult {
            val cached = readLocalTimeline(threadId, expectedEpoch)
            currentCoroutineContext().ensureActive()
            if (closed || activeThreadId != threadId || threadEpoch != expectedEpoch) return@withHistoryRead false
            cached?.let { page ->
                val progress = recentReadingProgress(threadId, page)
                if (closed || activeThreadId != threadId || threadEpoch != expectedEpoch) return@withHistoryRead false
                val visible = page.retainVisibleTurnIds(mirrored)
                val recent = historyWindow.selectRecent(page, visible, snapshotBaseVersion, online = false, progress)
                applyLocalHistory(threadId, recent, snapshotBaseVersion)
            }
            publishLocalHistory(threadId, expectedEpoch, cached)
            true
        }.getOrElse { failure ->
            reportLocalHistoryFailure(threadId, expectedEpoch, failure)
            false
        }
    }

internal suspend fun WorkbenchSession.recentReadingProgress(thread: String, page: TimelinePage): ConversationReadingProgress? {
    if (page.earlierTurnStartIds.isEmpty()) return null
    return readingProgress.cached(thread) ?: timelineLoadResult { loadReadingProgress(thread) }.getOrNull()
}

private fun WorkbenchSession.reportLocalHistoryFailure(threadId: String, epoch: Long, failure: Throwable) {
    if (closed || activeThreadId != threadId || threadEpoch != epoch) return
    if (failure is LocalTimelineFailure) {
        GatewayLog.w("OaiWorkbench", "stage=timeline.local_read code=${failure.code}")
    }
    update { it.withLocalHistoryRestoreFailure(failure) }
}

private suspend fun WorkbenchSession.readLocalTimeline(threadId: String, expectedEpoch: Long): TimelinePage? {
    val localStarted = System.nanoTime()
    hydrateSendAtoms(threadId,refresh=true)
    val cached = (persistence as? AwaitableWorkbenchPersistence)?.let { store ->
        store.loadHistoryTimeline(threadId, persistenceDispatcher) { canContinueRemoteHistory(expectedEpoch) }
    }
    GatewayLog.protocolEvidence("timeline.local_read", mapOf("conversationId" to threadId, "epoch" to expectedEpoch,
        "source" to "local", "elapsedNs" to System.nanoTime() - localStarted, "found" to (cached != null)))
    return cached
}

internal fun WorkbenchSession.applyLocalHistory(threadId: String, page: TimelinePage, snapshotBaseVersion: Long, older: Boolean = false) {
    val deleted = page.deletedTimelineIds()
    snapshotDeletedIdsByThread.getOrPut(threadId) { linkedSetOf() }.addAll(deleted)
    deleted.forEach { mirrored.remove(it); mirroredRevisions.remove(it) }
    val rows = snapshotProjectionRows(threadId, page, older)
    rows.filterNot { it.isDeleted || snapshotDeletedIdsByThread[threadId]?.contains(it.id) == true }.forEach { rawMessage ->
        val message = projectForMirror(rawMessage) ?: return@forEach
        val revision = message.contentRevision ?: 0L
        val existingLive = older && streamPresentations[message.id]?.receivedLiveUpdate == true
        if (!existingLive && canIngestLocalHistory(message, revision)) {
            ingestMirroredMessage(threadId, message, revisionOverride = revision, presentationOrigin = StreamPresentationOrigin.SNAPSHOT)
        } else if (older) timelineEvents.mergeSnapshotAttachments(message)
    }
    recordTurnFileChangesSnapshot(threadId, page.turnFileChanges, snapshotBaseVersion)
    scheduleHistoricalMedia(threadId,rows)
}

private fun WorkbenchSession.canIngestLocalHistory(message: TimelineMessage, revision: Long): Boolean =
    message.id !in mirrored || replacesUnverifiedProjection(message) || revision > (mirroredRevisions[message.id] ?: 0L)

private fun WorkbenchSession.publishLocalHistory(threadId: String, expectedEpoch: Long, cached: TimelinePage?) {
    val rows = renderTimeline()
    val cacheIsReady = cached?.hasRecentHistory == true
    val offline = !canReadRemoteHistory()
    val canShowCache = canShowLocalHistory(cacheIsReady, offline, rows)
    if (canShowCache && openingHistoryEpoch == expectedEpoch) openingHistoryEpoch = null
    if (cacheIsReady && unverifiedRecentHistoryEpoch == expectedEpoch) unverifiedRecentHistoryEpoch = null
    val publishHistory = canShowCache || (rows.isNotEmpty() && openingHistoryEpoch != expectedEpoch)
    val offlineWithoutHistory = offline && openingHistoryEpoch == expectedEpoch
    update { state ->
        if (state.activeThreadId != threadId || threadEpoch != expectedEpoch) return@update state
        state.withRestoredLocalHistory(rows, publishHistory, offlineWithoutHistory, showingIncompleteHistoryFallback) { hasStreaming ->
            generationAfterHistory(threadId, state.generation, hasStreaming)
        }
    }
}

internal fun WorkbenchSession.pruneConfirmedAssistantDuplicates(message: TimelineMessage): Boolean =
    timelineReplies.pruneConfirmedDuplicates(message)
