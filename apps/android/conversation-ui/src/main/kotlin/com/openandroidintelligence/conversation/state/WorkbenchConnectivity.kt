package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSubmissionState
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.launch

internal fun WorkbenchSession.setRemoteConversationOnline(online: Boolean, localSendRecoveryMillis: Long? = null) {
    if (closed || retiring) return
    onRemoteConnectivityChanged(online, localSendRecoveryMillis)
}

private fun WorkbenchSession.onRemoteConnectivityChanged(online: Boolean, recoveryMillis: Long?, recoverOnConnect: Boolean = false) {
    val wasOnline = remoteConversationOnline
    remoteConversationOnline = online
    if (!online && wasOnline) cancelLocalRecoveryDraft(restoreComposer = false)
    if (!online) localSendRecovery.onDisconnect(wasOnline, recoveryMillis.takeIf { remoteSendSupported })
    refreshAfterConnectivityChange(online, wasOnline, recoverOnConnect)
}

internal fun WorkbenchSession.updateRemoteCapabilities(online: Boolean, send: Boolean, delete: Boolean, archive: Boolean,
    rename: Boolean, approvals: Boolean, unarchive: Boolean = false, steer: Boolean = supportsSteering) {
    if (closed || retiring || capabilitiesUnchanged(online, send, delete, archive, rename, approvals, unarchive, steer)) return
    GatewayLog.protocolEvidence("conversation.connection",mapOf("wasOnline" to remoteConversationOnline,"online" to online,"canSend" to send,"canSteer" to steer))
    remoteSendSupported = send
    supportsConversationDelete = delete
    supportsConversationArchive = archive
    supportsConversationRename = rename
    supportsConversationUnarchive = unarchive
    supportsApprovalCards = approvals
    supportsSteering = steer
    onRemoteConnectivityChanged(online, null, recoverOnConnect = true)
}

private fun WorkbenchSession.capabilitiesUnchanged(online: Boolean, send: Boolean, delete: Boolean, archive: Boolean,
    rename: Boolean, approvals: Boolean, unarchive: Boolean, steer: Boolean): Boolean =
    remoteConversationOnline == online && remoteSendSupported == send &&
        supportsConversationDelete == delete && supportsConversationArchive == archive &&
        supportsConversationRename == rename && supportsApprovalCards == approvals &&
        supportsConversationUnarchive == unarchive && supportsSteering == steer

internal fun WorkbenchSession.dismissNotice() {
    update { it.copy(notice = null) }
}

internal fun WorkbenchSession.onForegrounded() {
    if (closed) return
    if (!localSendRecovery.isActive) endLocalSendRecovery()
    restartEventStream()
    refreshThreads()
    activeThreadId?.let(::reloadTimeline)
}

internal fun WorkbenchSession.onGatewayDeliveryStatus(status: VerifiedConversationEvent.MessageStatus) {
    if (closed || status.status != com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED) return
    workScope.launch {
        val threadId = status.conversationId.value
        if (threadId != activeThreadId) return@launch
        if (atomsFor(threadId).isEmpty()) return@launch
        var promoted = false
        changeSendAtom(threadId, status.clientMessageId.value) { old ->
            if (old != null &&
                old.submissionState == LocalSubmissionState.ACCEPTED &&
                old.status == com.openandroidintelligence.conversation.ports.AgentMessageStatus.QUEUED
            ) {
                promoted = true
                old.identified(status.messageId).copy(
                    status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED,
                )
            } else old
        }
        if (!promoted) return@launch
        update { state ->
            if (state.timeline.isTimelinePublished()) {
                state.copy(timeline = Loadable.Ready(renderTimeline(state.pendingBatch)))
            } else {
                state
            }
        }
    }
}

/** 从已有游标恢复账号订阅，先交接旧订阅，避免多次收到同一事件。 */
private fun WorkbenchSession.restartEventStream() {
    if (closed) return
    val running = eventJob
    if (running == null || !running.isActive) {
        observeThreadEvents()
        return
    }
    observeThreadEvents(windingDown = running)
}

private fun WorkbenchSession.refreshAfterConnectivityChange(online: Boolean, wasOnline: Boolean = !online, recoverOnConnect: Boolean = false) {
    val disconnected = wasOnline && !online
    if (disconnected && mutableState.value.generation == GenerationState.CANCEL_REQUESTED)
        unconfirmedCancellationRevision = generationFactRevision
    // 切换到离线历史时重读镜像边界，保留已展示的正文。
    val localThread = activeThreadId?.takeIf { disconnected && hasOpenHistoryWindow() }
    if (localThread != null) historyWindow.invalidateBoundary()
    refreshLocalSendRecovery(online)
    update { it.withStopConnection(online) }
    if (wasOnline == online) return
    onCommandCatalogConnectivityChanged(online)
    localThread?.let(::reloadTimeline)
    if (online && recoverOnConnect) {
        onForegrounded()
        recoverKnownMedia()
    }
}
