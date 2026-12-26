package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.GenerationTracker
import kotlinx.coroutines.flow.update

internal fun WorkbenchSession.update(transform: (WorkbenchUiState) -> WorkbenchUiState) {
    if (closed) return
    mutableState.update { current -> stateForPublication(current, transform(current)) }
    persistCheckpoint()
}

private fun WorkbenchSession.stateForPublication(current: WorkbenchUiState, candidate: WorkbenchUiState): WorkbenchUiState {
    val opening = openingHistoryEpoch == threadEpoch && candidate.activeThreadId == activeThreadId
    val openingRows = openingRowsFor(candidate, opening)
    val transformed = candidate.retainingOpeningTimeline(current, opening)
        .withStaticIncompleteHistory(showingIncompleteHistoryFallback) { messageId ->
            streamPresentations[messageId]?.receivedLiveUpdate == true
        }.let(::withHistoryWindowPublication)
    if (transformed.startsPublishingTimeline(current)) rememberOpeningPresentation(transformed)
    val nextDraftEpoch = transformed.nextDraftEpoch(current, userDraftUpdate)
    val recoverable = hasRecoverableSubmissions(transformed.activeThreadId)
    val unknownOutcome = hasUnknownSubmissionOutcome(transformed.activeThreadId)
    val nextDraftVersion = transformed.nextDraftVersion(current, nextDraftEpoch, draftRevision)
    val catalog = if (transformed.activeThreadId != current.activeThreadId) Loadable.Idle else transformed.catalog
    val nextPendingFolders = reuseIfEqual(current.pendingFolderAssignments, pendingFolderAssignments) { it.toMap() }
    val stableBusyThreadIds = reuseIfEqual(
        current.busyThreadIds,
        managementBusyThreadIds(transformed) + externalBusyThreadIds(),
    )
    val recentLiveDiffs = turnFileChanges.recentLiveGenerationIds(transformed.activeThreadId)
    val next = transformed.copy(
        agentQuestions = questionCardsForPublication(current, transformed),
        draftEpoch = nextDraftEpoch,
        draftVersion = nextDraftVersion,
        submittedAttachmentIds = reuseIfEqual(current.submittedAttachmentIds, submittedAttachmentIds()),
        waitingAttachmentErrorIds = waitingAttachmentErrorIds(transformed.activeThreadId),
        catalog = catalog,
        openingSubmissionRows = reuseIfEqual(current.openingSubmissionRows, openingRows),
        turnFileChangesByGeneration = reuseIfEqual(
            current.turnFileChangesByGeneration,
            turnFileChanges.project(transformed.activeThreadId, recentLiveDiffs),
        ),
        recentLiveTurnFileChangeGenerationIds = recentLiveDiffs,
        pendingFolderAssignments = nextPendingFolders,
        hasRecoverableSubmissions = recoverable,
        hasUnknownSubmissionOutcome = unknownOutcome,
        recoveryFailures = localSendRecovery.failures(scopeFactory(), transformed.activeThreadId),
        failedDraftCreations = failedDraftCreationSummaries(transformed.activeThreadId),
        activeDraftBusy = isActiveDraftCreationBusy(transformed.activeThreadId),
        generationSnapshot = transformed.generationSnapshot?.takeIf { it.conversationId == transformed.activeThreadId },
        busyThreadIds = stableBusyThreadIds,
    )
    return withPublishedCapabilities(next)
}

private fun WorkbenchSession.withPublishedCapabilities(state: WorkbenchUiState): WorkbenchUiState = state.copy(
    isOnline = allowSending && remoteConversationOnline,
    sendSupported = remoteSendSupported,
    steeringSupported = supportsSteering,
    localSendRecoveryActive = !remoteConversationOnline && localSendRecovery.isActive,
    conversationManagementSupported = supportsConversationManagement,
    conversationDeleteSupported = supportsConversationDelete && remoteConversationOnline,
    conversationArchiveSupported = supportsConversationArchive && remoteConversationOnline,
    conversationUnarchiveSupported = supportsConversationUnarchive && remoteConversationOnline,
    conversationRenameSupported = supportsConversationRename && remoteConversationOnline,
    organizationStoredLocally = organizationStoredLocally,
).withApprovalSupport(supportsApprovalCards)

private fun WorkbenchSession.withHistoryWindowPublication(ui: WorkbenchUiState): WorkbenchUiState = ui.copy(
    timelineDataSource = ui.publishedTimelineSource(),
    historyWindow = historyWindow.uiState(!retiring && ui.activeThreadId != null && ui.timeline.isTimelinePublished()),
)

private fun WorkbenchSession.waitingAttachmentErrorIds(threadId: String?): Set<String> = waitingUploadErrors(
    threadId, waitingAttachmentSubmissions.values.map { it.submission.conversationId to it.attachments.values },
)

private fun WorkbenchSession.questionCardsForPublication(current: WorkbenchUiState, next: WorkbenchUiState): List<AgentQuestionCard> {
    val sameTarget = next.activeThreadId == current.activeThreadId && next.timelineRequestEpoch == current.timelineRequestEpoch
    return if (sameTarget && !retiring) next.agentQuestions else emptyList()
}

private fun WorkbenchSession.openingRowsFor(candidate: WorkbenchUiState, opening: Boolean): List<TimelineEntry> {
    // 首屏只提前发布本次发送和已校验的实时诊断，完整历史继续等待补齐。
    val hasOpeningRows = openingSubmissionClients.isNotEmpty() ||
        openingLiveFailureMessageIds.isNotEmpty() || openingLiveFailureReceiptIds.isNotEmpty()
    if (!opening || !hasOpeningRows) return emptyList()
    return renderTimeline(candidate.pendingBatch, candidate.pendingDeliveries, openingSubmissionClients)
        .filter { it.isUser || it.failureDiagnostic }
}

private fun WorkbenchSession.rememberOpeningPresentation(state: WorkbenchUiState) {
    val tracked = (repository as? GenerationTracker)?.generationSnapshot?.value
    tracked?.takeIf { it.conversationId != null && it.conversationId == state.activeThreadId }
        ?.generationId?.let { openingPresentationIdentities += "generation:$it" }
    rememberOpeningPresentationRows((state.timeline as? Loadable.Ready)?.value.orEmpty())
}

internal fun WorkbenchSession.hasRecoverableSubmissions(threadId: String?): Boolean =
    recoveredAttachmentSubmissions.containsKey(threadId) ||
        (threadId == null && failedDraftCreations.isNotEmpty()) ||
        waitingAttachmentSubmissions.values.any { it.submission.conversationId == threadId } ||
        frozenBatches.values.any { it.conversationId == threadId } ||
        collectingUnits.values.any { it.first == threadId } ||
        threadId?.let { recoverableOrdinaryAtoms(it).isNotEmpty() } == true

private fun WorkbenchSession.hasUnknownSubmissionOutcome(threadId: String?): Boolean {
    if (threadId == null) return false
    return hasUnknownFrozenSubmission(threadId) || hasUnknownCollectingSubmission(threadId) ||
        recoverableOrdinaryAtoms(threadId).any { it.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN }
}

private fun WorkbenchSession.hasUnknownFrozenSubmission(threadId: String): Boolean = frozenBatches.values.any { batch ->
    batch.conversationId == threadId && batch.messages.any { hasUnknownSendAtom(threadId, it.clientMessageId.value) }
}

private fun WorkbenchSession.hasUnknownCollectingSubmission(threadId: String): Boolean =
    collectingUnits.filterValues { it.first == threadId }.keys.any { hasUnknownSendAtom(threadId, it) }

private fun WorkbenchSession.hasUnknownSendAtom(threadId: String, clientId: String): Boolean =
    atomsFor(threadId)[clientId]?.submissionState == LocalSubmissionState.OUTCOME_UNKNOWN

private inline fun <T> reuseIfEqual(current: T, candidate: T, copy: (T) -> T = { it }): T =
    if (candidate == current) current else copy(candidate)
