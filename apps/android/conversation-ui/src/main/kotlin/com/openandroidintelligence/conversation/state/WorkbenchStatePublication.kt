package com.openandroidintelligence.conversation.state

/** 审批能力取自网关，发布时值变化才复制状态。 */
internal fun WorkbenchUiState.withApprovalSupport(supported: Boolean): WorkbenchUiState =
    if (approvalCardsSupported == supported) this else copy(approvalCardsSupported = supported)

internal fun Loadable<*>.isTimelinePublished(): Boolean = this is Loadable.Ready || this is Loadable.Empty

internal fun WorkbenchUiState.retainingOpeningTimeline(current: WorkbenchUiState, opening: Boolean): WorkbenchUiState =
    if (opening && timeline.isTimelinePublished()) {
        copy(timeline = current.timeline, timelineDataSource = current.timelineDataSource)
    } else this

internal fun WorkbenchUiState.startsPublishingTimeline(current: WorkbenchUiState): Boolean =
    timeline.isTimelinePublished() && (current.activeThreadId != activeThreadId || !current.timeline.isTimelinePublished())

internal fun WorkbenchUiState.nextDraftEpoch(current: WorkbenchUiState, userDraftUpdate: Boolean): Long =
    if (!userDraftUpdate && draft != current.draft && draftEpoch == current.draftEpoch) current.draftEpoch + 1 else draftEpoch

internal fun WorkbenchUiState.nextDraftVersion(current: WorkbenchUiState, nextEpoch: Long, draftRevision: Long): Long {
    val versionChanged = nextEpoch != current.draftEpoch || draft != current.draft
    return maxOf(if (versionChanged) current.draftVersion + 1 else current.draftVersion, draftRevision)
}

internal fun WorkbenchUiState.publishedTimelineSource(): String? = timelineDataSource ?:
    "remote".takeIf { timelineOpenedAtNs > 0 && timeline.isTimelinePublished() }
