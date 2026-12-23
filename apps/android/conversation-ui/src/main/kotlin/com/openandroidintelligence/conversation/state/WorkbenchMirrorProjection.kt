package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter

internal fun WorkbenchSession.recordMessageArrival(threadId: String, messageId: String) {
    val key = threadId to messageId
    if (key !in mirroredArrivalOrder) {
        mirroredArrivalOrder[key] = ++nextArrivalOrder
    }
}

private fun WorkbenchSession.preserveOrderSequence(incoming: TimelineMessage): TimelineMessage =
    incoming.withExistingTimelinePosition(mirrored[incoming.id])

/**
 * 控制器镜像写入的单一权威投影闸门：
 * 所有远端快照、本地缓存恢复、实时事件和本地发送受理写入 `mirrored` 前均统一经由此处
 * 叠加最新状态并通过 [ContextInjectionFilter.projectMessage] 过滤与剥离，杜绝单点漏过滤。
 */
internal fun WorkbenchSession.projectForMirror(rawMessage: TimelineMessage): TimelineMessage? {
    val withStatus = withLatestMessageStatus(rawMessage)
    if (withStatus.isDeleted) return null
    return ContextInjectionFilter.projectMessage(withStatus)
}

internal fun WorkbenchSession.retractMirroredProjection(messageId: String, revision: Long): Boolean =
    timelineEvents.retractProjection(messageId, revision) { streamPresentations.remove(it) }

internal fun WorkbenchSession.snapshotProjectionRows(threadId: String, page: TimelinePage, older: Boolean = false): List<TimelineMessage> {
    page.executionEvents.filter { it.conversationId.value == threadId }.forEach { recordExecutionFacts(it, fromHistory = true) }
    page.projectionRetractions.forEach { (id, revision) ->
        if (id !in page.deletedMessageIds && snapshotDeletedIdsByThread[threadId]?.contains(id) != true) {
            retractMirroredProjection(id, revision)
        }
    }
    val rows = timelineEvents.visibleSnapshotRows(page) { isRemoteBodyDeleted(threadId, it) }
    if (older) return rows
    rows.forEach { row ->
        if (!row.isDeleted && row.isFailureDiagnostic()) row.generationId?.let { generationId ->
            rememberExecutionTerminal(threadId, generationId, GenerationState.FAILED)
        }
    }
    return rows
}

internal fun WorkbenchSession.isRemoteBodyDeleted(threadId: String, row: TimelineMessage): Boolean =
    !row.isDeleted && row.bodyOrigin == MessageBodyOrigin.REMOTE_VISIBLE &&
        MediaMessageKey(scopeFactory(),threadId,row.id) in mediaDeletions

internal fun WorkbenchSession.replacesUnverifiedProjection(message: TimelineMessage): Boolean = timelineEvents.replacesUnverifiedProjection(message)

internal fun WorkbenchSession.restoreMirroredRevisions(messages: List<TimelineMessage>, revisions: Map<String, Long>) =
    timelineEvents.restoreRevisions(messages, revisions)

internal fun WorkbenchSession.ingestMirroredMessage(
    threadId: String,
    rawMessage: TimelineMessage,
    revisionOverride: Long? = null,
    presentationOrigin: StreamPresentationOrigin = StreamPresentationOrigin.SNAPSHOT,
    removeIfFiltered: Boolean = true,
): TimelineMessage? {
    val projected = projectForMirror(rawMessage)
    if (projected == null) {
        if (removeIfFiltered) {
            mirrored.remove(rawMessage.id)
            mirroredRevisions.remove(rawMessage.id)
        }
        return null
    }
    val targetRevision = if (projected.bodyOrigin == MessageBodyOrigin.UNVERIFIED) 0L
        else revisionOverride ?: projected.contentRevision ?: 0L
    val previousRevision = if (replacesUnverifiedProjection(projected)) 0L else mirroredRevisions[projected.id] ?: 0L
    val origin = displayOrigin(threadId, presentationOrigin, projected.id,
        projected.generationId, projected.clientMessageId?.value)
    streamPresentations[projected.id] = updatedMessageStreamPresentation(
        projected, targetRevision, origin, presentationOrigin,
        mirrored[projected.id], streamPresentations[projected.id],
        canContinueOpeningStream = canPresentLiveUpdate(threadId),
    )
    recordMessageArrival(threadId, projected.id)
    mirrored[projected.id] = preserveOrderSequence(projected)
    mirroredRevisions[projected.id] = maxOf(previousRevision, targetRevision)
    return projected
}
