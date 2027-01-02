package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun WorkbenchSession.beginHistoryOpening(hasRecentHistory: Boolean): Long {
    historyWindow.reset()
    val epoch = ++threadEpoch
    openingHistoryEpoch = epoch.takeUnless { hasRecentHistory }
    unverifiedRecentHistoryEpoch = openingHistoryEpoch
    openingPresentationIdentities.clear()
    openingSubmissionClients.clear()
    openingLiveFailureMessageIds.clear()
    openingLiveFailureReceiptIds.clear()
    return epoch
}

internal fun WorkbenchSession.rememberOpeningSubmission(threadId: String?, clientId: String) {
    if (threadId != null && threadId == activeThreadId && openingHistoryEpoch == threadEpoch) {
        openingSubmissionClients += clientId
    }
}

internal fun WorkbenchSession.rememberOpeningPresentationRows(entries: List<TimelineEntry>) {
    // 首屏已有的回复和轮次直接呈现，后续补帧沿用这一展示边界。
    entries.forEach { entry ->
        openingPresentationIdentities += "message:${entry.key}"
        entry.generationId?.let { openingPresentationIdentities += "generation:$it" }
        entry.clientMessageId?.value?.let { openingPresentationIdentities += "client:$it" }
    }
}

internal fun WorkbenchSession.beginLocalSubmission(clientId: String, threadId: String?) {
    rememberOpeningSubmission(threadId, clientId)
    activeWork.begin(clientId, threadId)
}

internal fun WorkbenchSession.presentationOf(message: TimelineMessage): StreamPresentationMetadata =
    streamPresentations[message.id]?.metadata ?: StreamPresentationMetadata(
        StreamPresentationOrigin.SNAPSHOT, message.contentRevision ?: mirroredRevisions[message.id] ?: 0L,
    )

internal fun WorkbenchSession.rememberActiveTimeline() {
    val id = activeThreadId ?: return
    if (unverifiedRecentHistoryEpoch == threadEpoch || historyWindow.isWindowed || !mutableState.value.timeline.isTimelinePublished()) return
    val threadArrivals = mirroredArrivalOrder.entries
        .mapNotNull { (k, v) -> if (k.first == id) k.second to v else null }
        .toMap()
    timelineSnapshots[scopeFactory() to id] = CachedTimeline(mirrored.values.toList(), mirroredRevisions.toMap(),
        messageStatusRevisions.toMap(), messageStatusesById.toMap(), messageStatusesByClientId.toMap(),
        mutableState.value.historyHydrated, threadArrivals)
    var weight = timelineSnapshots.values.sumOf { it.weight }
    val iterator = timelineSnapshots.entries.iterator()
    while (weight > timelineSnapshotBudget && iterator.hasNext()) {
        weight -= iterator.next().value.weight
        iterator.remove()
    }
}

internal fun WorkbenchSession.retryTimeline() {
    activeThreadId?.let(::reloadTimeline) ?: refreshThreads()
}

internal fun WorkbenchSession.loadOlderHistory() {
    if (closed || retiring || !mutableState.value.historyWindow.canLoadOlder) return
    val thread = activeThreadId ?: return
    val target = OlderHistoryTarget(thread, threadEpoch, scopeFactory())
    val read = historyWindow.beginOlder(canReadRemoteHistory()) ?: return
    update { it }
    historyWindow.track(read, workScope.launch { readOlderHistory(this, target, read) })
}

internal fun WorkbenchSession.expandSamePageHistory(threadId: String?, epoch: Long, startId: String) {
    val thread = activeThreadId ?: return
    if (closed || retiring || threadId != thread || epoch != threadEpoch) return
    val batch = historyWindow.takeSamePageTurn(startId) ?: return
    applyOlderHistory(thread, batch, emptySet())
    update { it.copy(timeline = historyTimelineLoadable(thread, renderTimeline())) }
}

internal fun WorkbenchSession.dismissOlderHistoryFailure(id: Long) {
    if (historyWindow.dismissFailure(id)) update { it }
}

internal fun WorkbenchSession.redirectRetiredNavigation(openThread: (String) -> Unit, editDraft: (String) -> Unit) {
    retiredThreadSelection = openThread
    retiredDraftEditing = editDraft
}

internal fun WorkbenchSession.openThreadFromAssistant(sender: WorkbenchSession, threadId: String): Boolean {
    val scope = scopeFactory()
    if (closed || sender.localConversationScope != scope || sender.state.value.activeThreadId != threadId ||
        threadId in deletedThreads
    ) return false
    val target = scope to threadId
    sender.creationsAwaitingCatalog[target]?.let { creationsAwaitingCatalog.putIfAbsent(target, it) }
    if (activeThreadId == threadId) retryTimeline() else openThread(threadId)
    return activeThreadId == threadId
}

internal fun WorkbenchSession.openThread(threadId: String) {
    val clickedAt = System.nanoTime()
    if (!canOpenThread(threadId)) return
    val openEpoch = prepareThreadOpening(threadId, clickedAt)
    timelineJob = workScope.launch {
        if (!restoreLocalTimeline(threadId) || !canContinueRemoteHistory(openEpoch)) return@launch
        if (isObservedHistory(threadId)) return@launch
        loadPendingDeliveries(threadId)
        restoreOpeningApprovalFallbacks(this, threadId, openEpoch)
        if (!canContinueRemoteHistory(openEpoch)) return@launch
        syncRecentHistory(this, threadId, openEpoch, firstOpen = true)
    }
    observeThreadEvents()
}

private suspend fun WorkbenchSession.restoreOpeningApprovalFallbacks(request: CoroutineScope, threadId: String, epoch: Long) {
    timelineLoadResult {
        repository.pendingApprovalFallbacks(threadId).forEach { fallback ->
            if (isCurrentTimelineRequest(request, threadId, epoch)) rememberApprovalFallback(fallback)
        }
    }.onFailure { failure ->
        // 审批仍可由实时事件送达，读取失败只记录诊断。
        GatewayLog.w("OaiWorkbench", "pending approval fallback read failed: ${failure.javaClass.simpleName}")
    }
}

private fun WorkbenchSession.canOpenThread(threadId: String): Boolean {
    if (closed) { retiredThreadSelection?.invoke(threadId); return false }
    if (threadId in deletedThreads) return false
    return activeThreadId != threadId
}

private fun WorkbenchSession.prepareThreadOpening(threadId: String, clickedAt: Long): Long {
    cancelLocalRecoveryDraft(restoreComposer = false)
    rememberActiveTimeline()
    rememberComposerDraft()
    preserveInFlightDraftCreation(bootstrapJob?.takeIf { it.isActive && bootstrapJobEpoch == threadEpoch })
    val memory = timelineSnapshots[scopeFactory() to threadId]?.takeIf { it.hydrated }
    val restored = deferredThreadCheckpoint?.takeIf { it.threadId == threadId }
    deferredThreadCheckpoint = null
    prepareOpeningSubmission()
    val hasLegacyCache = persistence !is AwaitableWorkbenchPersistence && !restored?.messages.isNullOrEmpty()
    val openEpoch = beginHistoryOpening(memory != null || hasLegacyCache)
    activeThreadId = threadId
    val savedComposer = composerDrafts[threadId]
    restoreOpeningDraftState(threadId, savedComposer, restored)
    if (sendAtomPersistence==null) sendAtomsByThread.putIfAbsent(threadId,linkedMapOf())
    clearOpeningMirror()
    memory?.let { restoreOpeningCache(threadId, it) }
    restored?.let { saved ->
        draftRevision = saved.draftRevision
        restoreOpeningMessages(threadId, saved.messages, saved.revisions)
    }
    timelineJob?.cancel()
    disarmReplyWatchdog()
    val waiting = waitingAttachmentSubmissions.values.filter { it.submission.conversationId == threadId }
    pendingSubmission = waiting.lastOrNull()?.submission
    publishThreadOpening(threadId, clickedAt, memory, restored, savedComposer, waiting)
    // 首次目录请求要绑定刚刚发布的会话与页面代次，快速失败也能在当前页提示。
    onActiveThreadChanged(threadId)
    loadCatalog()
    GatewayLog.protocolEvidence("timeline.opened", mapOf("conversationId" to threadId, "epoch" to threadEpoch,
        "source" to if (memory != null) "memory" else "pending", "clickedAtNs" to clickedAt))
    attachmentCoordinator?.let { coordinator ->
        mutableState.value.attachments.forEach { observeAttachment(coordinator, it.id.value) }
    }
    return openEpoch
}

private fun WorkbenchSession.prepareOpeningSubmission() {
    attachmentTargetRevision++
    if (pendingSubmission?.clientMessageId in waitingAttachmentSubmissions) pendingSubmission = null
    else cancelPendingSubmission()
}

private fun WorkbenchSession.restoreOpeningDraftState(threadId: String, savedComposer: SavedComposerDraft?, restored: WorkbenchCheckpoint?) {
    failedSubmission = recoveredSubmissionFor(threadId) ?: failedSubmission?.takeIf { it.conversationId == threadId }
    draftRevision = savedComposer?.revision ?: restored?.draftRevision ?: 0L
}

internal fun WorkbenchSession.clearOpeningMirror() {
    mirrored.clear(); streamPresentations.clear()
    renderedEntryCache.clear()
    mirroredRevisions.clear()
    messageStatusRevisions.clear()
    messageStatusesById.clear()
    messageStatusesByClientId.clear()
    // 切换会话只清活动消息；账号级审批卡片和其他会话的缩略图需要保留。
}

private fun WorkbenchSession.restoreOpeningCache(threadId: String, saved: CachedTimeline) {
    saved.arrivalOrders.forEach { (msgId, order) ->
        mirroredArrivalOrder.putIfAbsent(threadId to msgId, order)
    }
    messageStatusRevisions.putAll(saved.statusRevisions)
    messageStatusesById.putAll(saved.statusesById)
    messageStatusesByClientId.putAll(saved.statusesByClient)
    restoreOpeningMessages(threadId, saved.messages, saved.revisions)
}

private fun WorkbenchSession.restoreOpeningMessages(threadId: String, messages: List<TimelineMessage>, revisions: Map<String, Long>) {
    messages.filter { it.isFailureDiagnostic() }.forEach { row ->
        row.generationId?.let { rememberExecutionTerminal(threadId, it, GenerationState.FAILED) }
    }
    mirrored.putAll(
        messages
            .mapNotNull(::projectForMirror)
            .onEach { recordMessageArrival(threadId, it.id) }
            .associateBy { it.id }
    )
    restoreMirroredRevisions(messages,revisions)
}

private fun WorkbenchSession.publishThreadOpening(
    threadId: String, clickedAt: Long, memory: CachedTimeline?, restored: WorkbenchCheckpoint?,
    savedComposer: SavedComposerDraft?, waiting: List<FrozenAttachmentSubmission>,
) {
    val waitingRows = waiting.mapNotNull { it.visibleEntry }
    val attachments = restored?.attachments ?: savedComposer?.attachments.orEmpty()
    update {
        it.copy(
            activeThreadId = threadId,
            isDraftSession = false,
            draftTargetFolderId = null,
            draftEpoch = it.draftEpoch + 1,
            timelineOpenedAtNs = clickedAt,
            timelineRequestEpoch = threadEpoch,
            timelineDataSource = if (memory != null) "memory" else null,
            activeThreadTitle = threadTitleOf(threadId),
            draft = openingDraftText(threadId, restored, savedComposer),
            attachments = attachments.withRestoredAttachments(waiting.flatMap { it.attachments.values }),
            historyHydrated = memory != null || sendAtomPersistence==null,
            timeline = if (memory != null) renderTimeline(waitingRows).let { rows ->
                if (rows.isEmpty()) Loadable.Empty else Loadable.Ready(rows)
            } else Loadable.Loading,
            pendingBatch = waitingRows,
            pendingDeliveries = emptyList(),
            // 生成状态、输入状态和通知属于原会话，切换时不得带入新会话。
            generation = GenerationState.IDLE,
            composer = if (waiting.isNotEmpty()) ComposerState.WAITING_ATTACHMENTS else ComposerState.EDITING,
            notice = null,
        )
    }
}

private fun WorkbenchSession.openingDraftText(threadId: String, restored: WorkbenchCheckpoint?, savedComposer: SavedComposerDraft?): String =
    restored?.let { saved ->
        if (saved.draftExplicit) saved.draft else saved.draft.ifBlank {
            failedSubmission?.takeIf { it.conversationId == threadId }?.text.orEmpty()
        }
    } ?: savedComposer?.text.orEmpty()

internal fun WorkbenchSession.canContinueRemoteHistory(epoch: Long): Boolean = canReadRemoteHistory() && threadEpoch == epoch

private fun WorkbenchSession.isObservedHistory(threadId: String): Boolean =
    (mutableState.value.timeline is Loadable.Ready || mutableState.value.timeline is Loadable.Empty) &&
        (repository as? com.openandroidintelligence.conversation.ports.EventSynchronizedHistory)?.observesHistory(threadId) == true

internal fun WorkbenchSession.isCurrentTimelineRequest(request: CoroutineScope, threadId: String, epoch: Long): Boolean =
    request.isActive && activeThreadId == threadId && threadEpoch == epoch

internal fun WorkbenchSession.projectRemoteHistoryMessage(threadId: String, rawMessage: TimelineMessage): TimelineMessage? {
    if (rawMessage.isDeleted || snapshotDeletedIdsByThread[threadId]?.contains(rawMessage.id) == true) return null
    return projectForMirror(rawMessage) ?: run {
        mirrored.remove(rawMessage.id)
        mirroredRevisions.remove(rawMessage.id)
        null
    }
}

internal fun WorkbenchSession.shouldIngestHistoryMessage(message: TimelineMessage): Boolean {
    val currentRevision = mirroredRevisions[message.id] ?: 0L
    return !mirrored.containsKey(message.id) || replacesUnverifiedProjection(message) ||
        (message.contentRevision?.let { it > currentRevision } == true) || (message.state == "CONFIRMED" && currentRevision == 0L)
}

internal fun WorkbenchSession.historyTimelineLoadable(threadId: String, rendered: List<TimelineEntry>): Loadable<List<TimelineEntry>> =
    if (rendered.isEmpty() && creationReceiptRow(threadId) == null && approvalRowsForActiveThread().isEmpty()) {
        Loadable.Empty
    } else {
        Loadable.Ready(rendered)
    }
