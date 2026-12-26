package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.sort
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.launch

internal fun WorkbenchSession.startWorkbench() {
    persistence?.load()?.let(::restoreCheckpoint)
    refreshThreads()
    if (supportsConversationManagement) observeThreadEvents()
    workScope.launch { activeWork.ids.collect { update { it } } }
    observeAgentQuestions()
    loadCatalog()
    observeStreamHealth()
    recoverKnownMedia()
    (repository as? GenerationTracker)?.let { tracker ->
        generationJob = tracker.observations()?.let { snapshots ->
            workScope.launch { snapshots.collect { applyGenerationSnapshot(tracker, it) } }
        }
    }
}

private fun WorkbenchSession.restoreCheckpoint(saved: WorkbenchCheckpoint) {
    saved.composerDrafts.forEach { composerDrafts[it.threadId] = it }
    saved.pendingSubmissions.forEach { recoveredAttachmentSubmissions[it.conversationId] = it.toDraftSubmission() }
    val restoredDrafts = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id }
    saved.failedDraftCreations.forEach { savedFailed ->
        val restored = savedFailed.toFailedDraftCreation(restoredDrafts)
        failedDraftCreations[restored.submission.clientMessageId] = restored
    }
    val restoreComposer = restoreLastThread || saved.threadId == null
    if (!restoreLastThread && saved.threadId != null) deferredThreadCheckpoint = saved
    restoreConversationFacts(saved)
    restoreSubmissions(saved)
    val openedSavedThread = restoreSelectedThread(saved, restoreComposer)
    val displayedSubmission = failedSubmission?.takeIf { it.conversationId == activeThreadId }
    displayRestoredHistory(saved, restoreComposer, openedSavedThread, displayedSubmission)
    resumeRestoredThread()
}

private fun WorkbenchSession.displayRestoredHistory(
    saved: WorkbenchCheckpoint, restoreComposer: Boolean, openedSavedThread: Boolean, displayedSubmission: DraftSubmission?,
) {
    val displayedOutcomeUnknown = displayedSubmission?.let { submission ->
        activeThreadId?.let { atomsFor(it)[submission.clientMessageId]?.submissionState } == LocalSubmissionState.OUTCOME_UNKNOWN
    } == true
    val restoredRows = renderTimeline()
    val showRestoredHistory = openingHistoryEpoch != threadEpoch ||
        (!canReadRemoteHistory() && restoredRows.isNotEmpty())
    if (openedSavedThread && showRestoredHistory) {
        openingHistoryEpoch = null
        rememberOpeningPresentationRows(restoredRows)
    }
    publishRestoredState(saved, restoreComposer, openedSavedThread, displayedSubmission,
        displayedOutcomeUnknown, restoredRows, showRestoredHistory)
}

private fun WorkbenchSession.resumeRestoredThread() {
    attachmentCoordinator?.let { coordinator ->
        mutableState.value.attachments.forEach { observeAttachment(coordinator,it.id.value) }
    }
    onActiveThreadChanged(activeThreadId)
    if (activeThreadId != null) { observeThreadEvents(); activeThreadId?.let(::reloadTimeline) }
}

private fun WorkbenchSession.restoreConversationFacts(saved: WorkbenchCheckpoint) {
    saved.cancellations.forEach { rememberCancelledGeneration(it.conversationId, it.generationId) }
    saved.messageGenerations.forEach { messageGenerations[it.conversationId to it.messageId] = MessageGeneration(it.generationId, it.revision) }
    saved.pendingFolderAssignments.forEach { pendingFolderAssignments[it.conversationId] = it.folderId }
    folderAssignmentScope = scopeFactory()
    unconfirmedConversationCreation = saved.pendingConversationCreation?.let {
        ConversationCreationAttempt(scopeFactory(), it.clientId, it.folderId, it.mayHaveBeenSent)
    }
    deletedThreads.addAll(saved.deletedThreadIds)
    threadsSnapshotRevision=saved.threadsSnapshotRevision
}

private fun WorkbenchSession.restoreSubmissions(saved: WorkbenchCheckpoint) {
    hydrateInitialSendAtoms(buildSet {
        saved.threadId?.let(::add)
        saved.submission?.conversationId?.let(::add)
        saved.localRecoveryDrafts.forEach { add(it.conversationId) }
        saved.batches.forEach { add(it.conversationId) }
    }, saved.localRecoveryDrafts.map { it.clientMessageId }.toSet())
    restoreLocalRecoveryDrafts(saved.localRecoveryDrafts)
    saved.batches.forEach { batch ->
        if (batch.sealed) frozenBatches[batch.batchId] = batch
        else batch.messages.forEach { collectingUnits[it.clientMessageId.value] = batch.conversationId to it }
    }
}

private fun WorkbenchSession.restoreSelectedThread(saved: WorkbenchCheckpoint, restoreComposer: Boolean): Boolean {
    activeThreadId = saved.threadId.takeIf { restoreLastThread }
    val openedSavedThread = activeThreadId != null
    if (openedSavedThread) {
        // 可读镜像负责证明完整性，检查点只先恢复已见记录和编辑状态。
        beginHistoryOpening(saved.hasCompleteHistory || persistence !is AwaitableWorkbenchPersistence)
    }
    if (restoreLastThread) {
        mirrored.putAll(
            saved.messages
                .mapNotNull(::projectForMirror)
                .associateBy { it.id }
        )
        restoreMirroredRevisions(saved.messages,saved.revisions)
    }
    handledEventIds.addAll(saved.eventIds)
    userRenamedThreads.addAll(saved.renamedThreads)
    draftRevision = if (restoreComposer) saved.draftRevision else 0
    failedSubmission = saved.submission?.toDraftSubmission() ?: recoveredAttachmentSubmissions[activeThreadId]
    saved.threadId?.let(::reconcileDeletedRecoveryUnits)
    return openedSavedThread
}

private fun WorkbenchSession.publishRestoredState(
    saved: WorkbenchCheckpoint, restoreComposer: Boolean, openedSavedThread: Boolean, displayedSubmission: DraftSubmission?,
    displayedOutcomeUnknown: Boolean, restoredRows: List<TimelineEntry>, showRestoredHistory: Boolean,
) {
    val cleanSavedThreads = saved.threads.map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) }
    val threads = if (cleanSavedThreads.isEmpty()) Loadable.Empty else Loadable.Ready(saved.organization.sort(cleanSavedThreads))
    mutableState.value = mutableState.value.copy(
        threads = threads,
        organization = saved.organization,
        pendingFolderAssignments = pendingFolderAssignments.toMap(),
        activeThreadId = activeThreadId,
        activeThreadTitle = if (restoreLastThread) ContextInjectionFilter.sanitizeTitleText(saved.title) else "",
        timelineRequestEpoch = threadEpoch,
        timelineOpenedAtNs = if (openedSavedThread) System.nanoTime() else 0,
        timelineDataSource = "local".takeIf { openedSavedThread && showRestoredHistory },
        draftVersion=saved.draftVersion,
        draft = restoredText(saved, restoreComposer, displayedSubmission),
        attachments = if (restoreComposer) restoredAttachments(saved) else emptyList(),
        pendingBatch = restoredBatch(saved),
        historyHydrated = !openedSavedThread || sendAtomPersistence == null || openingHistoryEpoch != threadEpoch,
        timeline = restoredTimeline(showRestoredHistory, restoredRows),
        composer = if (restoreComposer && displayedSubmission != null) ComposerState.FAILED else ComposerState.EDITING,
        failedDraftCreations = failedDraftCreationSummaries(activeThreadId),
        hasRecoverableSubmissions = hasSavedSubmissions(),
        notice = recoveryNotice(restoreComposer, displayedSubmission, displayedOutcomeUnknown),
    )
}

private fun WorkbenchSession.restoredTimeline(show: Boolean, rows: List<TimelineEntry>): Loadable<List<TimelineEntry>> = when {
    !show -> Loadable.Loading
    rows.isEmpty() -> Loadable.Empty
    else -> Loadable.Ready(rows)
}

private fun WorkbenchSession.restoredText(saved: WorkbenchCheckpoint, restore: Boolean, displayed: DraftSubmission?): String = when {
    !restore -> ""
    saved.draftExplicit -> saved.draft
    else -> saved.draft.ifBlank { displayed?.text.orEmpty() }
}

private fun WorkbenchSession.restoredAttachments(saved: WorkbenchCheckpoint): List<AttachmentDraft> {
    val owned = saved.composerDrafts.firstOrNull { it.threadId == activeThreadId }?.attachments ?: saved.attachments
    val restored = attachmentCoordinator?.restoredDrafts().orEmpty().associateBy { it.id }
    return owned.map { restored[it.id] ?: it }
}

private fun WorkbenchSession.restoredBatch(saved: WorkbenchCheckpoint) =
    saved.batches.filter { it.conversationId == activeThreadId }.flatMap { b ->
        b.messages.filterNot { atomsFor(b.conversationId)[it.clientMessageId.value]?.isDeleted == true }.map { m ->
            TimelineEntry(
                "local_"+m.clientMessageId.value,
                "user",
                m.command?.rawText ?: m.text,
                true,
                atomsFor(b.conversationId)[m.clientMessageId.value]?.timestamp ?: 0L,
                true,
                b.batchId,
            )
        }
    }

private fun WorkbenchSession.hasSavedBatch(): Boolean = frozenBatches.values.any { it.conversationId == activeThreadId } ||
    collectingUnits.values.any { it.first == activeThreadId }

private fun WorkbenchSession.hasSavedSubmissions(): Boolean = recoveredAttachmentSubmissions.containsKey(activeThreadId) ||
    (activeThreadId == null && failedDraftCreations.isNotEmpty()) ||
    hasSavedBatch() || activeThreadId?.let { recoverableOrdinaryAtoms(it).isNotEmpty() } == true

internal fun WorkbenchSession.recoveryNotice(restore: Boolean, displayed: DraftSubmission?, unknown: Boolean): String? = when {
    !restore || unknown -> null
    displayed != null -> WorkbenchNotices.RetryMessage
    hasSavedBatch() -> WorkbenchNotices.RetryBatch
    else -> null
}
