package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.assistant.AssistantHandoffRejectKind
import com.openandroidintelligence.mobile.diagnostics.recordHandoffPreparation
import android.os.SystemClock
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.AssistantDraftSnapshot
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.sync.withLock
import com.openandroidintelligence.mobile.RemoteRuntime.HandoffReceiver
import com.openandroidintelligence.mobile.RemoteRuntime.PreparedAssistantHandoff
import com.openandroidintelligence.mobile.RemoteRuntime.AssistantAccess

internal suspend fun RemoteRuntime.runtimePrepareAssistantHandoff(
    key: AssistantHandoffKey,
    deadlineElapsedRealtimeMs: Long,
    isRequestCurrent: () -> Boolean,
): AssistantHandoffResult = diagnostics.recordHandoffPreparation(isRequestCurrent) preparation@{
    if (!key.isValid() || !isRequestCurrent()) return@preparation handoffNotReady()
    val previous = synchronized(assistantHandoffLock) { preparedHandoffs[key.sessionToken] }
    if (previous?.key == key) {
        return@preparation if (SystemClock.elapsedRealtime() < previous.deadline) AssistantHandoffResult.Prepared(previous.target)
        else handoffTimedOut()
    }
    previous?.let { cancelAssistantHandoff(it.key) }
    startHandoff(key, deadlineElapsedRealtimeMs, isRequestCurrent)
}

private class HandoffAttempt(
    val key: AssistantHandoffKey,
    val deadline: Long,
    val sender: WorkbenchController,
    val receiver: WorkbenchController,
    val workspace: AssistantConversationWorkspace,
    val identity: RemoteRuntime.AssistantWorkspaceIdentity,
    val profile: String,
    val stillCurrent: () -> Boolean,
) {
    fun remaining() = deadline - SystemClock.elapsedRealtime()
}

private suspend fun RemoteRuntime.startHandoff(
    key: AssistantHandoffKey,
    deadline: Long,
    isRequestCurrent: () -> Boolean,
): AssistantHandoffResult {
    val token = key.sessionToken
    val sender = assistantControllers[token] ?: return handoffNotReady()
    val receiver = controller.value ?: return handoffNotReady()
    val workspace = assistantWorkspace ?: return handoffNotReady()
    val access = assistantAccess()
    if (!access.connected) return AssistantHandoffResult.Rejected(AssistantHandoffReasons.notConnected(context))
    val identity = access.identity ?: return handoffNotReady()
    val profile = connectedProfileId ?: return handoffNotReady()
    val attempt = HandoffAttempt(key, deadline, sender, receiver, workspace, identity, profile) {
        isRequestCurrent() && ownsHandoff(token, sender, receiver, workspace, access)
    }
    return prepareHandoffDraft(attempt)
}

private fun RemoteRuntime.ownsHandoff(
    token: String,
    sender: WorkbenchController,
    receiver: WorkbenchController,
    workspace: AssistantConversationWorkspace,
    access: AssistantAccess,
) = assistantControllers[token] === sender && controller.value === receiver &&
    assistantWorkspace === workspace && assistantAccess() == access

private suspend fun RemoteRuntime.prepareHandoffDraft(request: HandoffAttempt): AssistantHandoffResult {
    if (!request.stillCurrent()) return handoffNotReady()
    if (request.remaining() <= 0L) return handoffTimedOut()
    val initial = request.sender.state.value
    val receiver = request.receiver
    val initialReceiverThread = initial.activeThreadId ?: receiver.state.value.activeThreadId
    // 保留首次编辑快照，防止超时重试覆盖主工作台期间输入的内容。
    val editor = receiver.assistantHandoffEditorSnapshot(initialReceiverThread) ?: return handoffNotReady()
    synchronized(assistantHandoffLock) {
        if (!request.stillCurrent()) return handoffNotReady()
        pinHandoffReceiver(request.key.sessionToken, receiver, initialReceiverThread, editor)
    }
    val conversation = if (initial.awaitingFirstSend()) {
        request.awaitConversation() ?: return if (request.remaining() <= 0L) handoffTimedOut() else handoffNotReady()
    } else initial.activeThreadId
    return waitForHandoffAttachments(request, conversation)
}

private fun com.openandroidintelligence.conversation.state.WorkbenchUiState.awaitingFirstSend() =
    activeThreadId == null && (pendingBatch.isNotEmpty() || creatingThread)

private suspend fun HandoffAttempt.awaitConversation(): String? = withTimeoutOrNull(remaining()) {
    sender.state.first { state ->
        state.activeThreadId != null || !stillCurrent() || (state.pendingBatch.isEmpty() && !state.creatingThread)
    }.activeThreadId
}

private suspend fun RemoteRuntime.waitForHandoffAttachments(
    request: HandoffAttempt,
    conversation: String?,
): AssistantHandoffResult {
    val wait = minOf(request.remaining(), ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS)
    if (wait <= 0L) return handoffTimedOut()
    if (!request.sender.awaitHandoffAttachments(wait)) return handoffAttachmentsNotReady()
    return selection.withLock {
        if (request.remaining() <= 0L) return@withLock handoffTimedOut()
        val current = request.sender.state.value
        if (!request.stillCurrent() || current.activeThreadId != conversation || current.awaitingFirstSend()) {
            return@withLock handoffNotReady()
        }
        val draft = request.sender.assistantDraftForHandoff()
        if (!request.sender.isAssistantHandoffReady() || draft.attachments.size > MAX_COMPOSER_ATTACHMENTS ||
            draft.attachments.any { it.state != AttachmentState.VERIFIED }
        ) return@withLock handoffAttachmentsNotReady()
        recordHandoff(request, conversation, draft)
    }
}

private fun RemoteRuntime.recordHandoff(
    request: HandoffAttempt,
    conversation: String?,
    draft: AssistantDraftSnapshot,
): AssistantHandoffResult = with(request) {
    val senderEditor = sender.assistantHandoffEditorSnapshot(conversation) ?: return handoffNotReady()
    val receiverThread = conversation ?: receiver.state.value.activeThreadId
    val receiverEditor = receiver.assistantHandoffEditorSnapshot(receiverThread) ?: return handoffNotReady()
    val target = AssistantHandoffTarget(profile, identity.account.accountId, endpointId(identity.endpoint), conversation)
    synchronized(assistantHandoffLock) {
        if (!stillCurrent()) return handoffNotReady()
        if (remaining() <= 0L) return handoffTimedOut()
        val pin = pinHandoffReceiver(key.sessionToken, receiver, receiverThread, receiverEditor)
        if (handoffConflicts(pin.editor, receiverEditor, draft)) return handoffConflict()
        val prepared = PreparedAssistantHandoff(key, target, identity, workspace, sender, senderEditor, pin, draft, deadline)
        preparedHandoffs[key.sessionToken] = prepared
        prepared.expiryJob = scope.launch {
            delay(remaining().coerceAtLeast(1L))
            finishPreparedHandoff(key, handoffTimedOut())
        }
        AssistantHandoffResult.Prepared(target)
    }
}

private fun RemoteRuntime.pinHandoffReceiver(
    token: String,
    controller: WorkbenchController,
    threadId: String?,
    editor: WorkbenchController.AssistantHandoffEditorSnapshot,
): HandoffReceiver = handoffReceivers[token]?.takeIf { it.controller === controller && it.threadId == threadId }
    ?: HandoffReceiver(controller, threadId, editor).also { handoffReceivers[token] = it }

internal fun RemoteRuntime.runtimeCancelAssistantHandoff(key: AssistantHandoffKey) {
    finishPreparedHandoff(key, handoffConflict())
}

private fun RemoteRuntime.finishPreparedHandoff(key: AssistantHandoffKey, result: AssistantHandoffResult) {
    val prepared = synchronized(assistantHandoffLock) {
        preparedHandoffs[key.sessionToken]?.takeIf { it.key == key }
            ?.also { preparedHandoffs.remove(key.sessionToken) }
    } ?: return
    publishHandoffCompletion(prepared, result)
}

private fun RemoteRuntime.publishHandoffCompletion(prepared: PreparedAssistantHandoff, result: AssistantHandoffResult) {
    prepared.expiryJob?.cancel()
    diagnostics?.handoff(result)
    mutableAssistantHandoffCompletions.tryEmit(prepared.key to result)
    if (prepared.detached) prepared.workspace.release(prepared.key.sessionToken)
}

internal suspend fun RemoteRuntime.runtimeConsumeAssistantHandoff(key: AssistantHandoffKey): AssistantHandoffResult = selection.withLock {
    val (prepared, result) = synchronized(assistantHandoffLock) {
        val stage = preparedHandoffs[key.sessionToken]?.takeIf { it.key == key }
            ?: return@withLock handoffNotReady()
        preparedHandoffs.remove(key.sessionToken)
        stage to commitAssistantHandoff(stage)
    }
    publishHandoffCompletion(prepared, result)
    result
}

private fun RemoteRuntime.stillOwnsHandoff(prepared: PreparedAssistantHandoff): Boolean {
    val (receiver, receiverThread) = prepared.receiver
    val conversation = prepared.target.conversationId
    return assistantAccess() == AssistantAccess(prepared.identity, true) && controller.value === receiver &&
        assistantWorkspace === prepared.workspace && assistantControllers[prepared.key.sessionToken] === prepared.sender &&
        prepared.sender.state.value.activeThreadId == conversation &&
        (conversation != null || receiver.state.value.activeThreadId == receiverThread)
}

private fun RemoteRuntime.commitAssistantHandoff(prepared: PreparedAssistantHandoff): AssistantHandoffResult {
    val (receiver, receiverThread, receiverEditor) = prepared.receiver
    val token = prepared.key.sessionToken
    val conversation = prepared.target.conversationId
    if (SystemClock.elapsedRealtime() >= prepared.deadline) return handoffTimedOut()
    if (!stillOwnsHandoff(prepared)) return handoffNotReady()
    if (!prepared.matchesSenderDraft()) return handoffConflict()
    val current = receiver.assistantHandoffEditorSnapshot(receiverThread) ?: return handoffNotReady()
    if (!receiver.isAssistantHandoffReady() || handoffConflicts(receiverEditor, current, prepared.draft)) return handoffConflict()
    if (conversation != null && !receiver.openThreadFromAssistant(prepared.sender, conversation)) return handoffNotReady()
    receiver.adoptAssistantDraft(prepared.draft.text, prepared.draft.attachments)
    transferAssistantAttachments(token, prepared.draft)
    handoffReceivers.remove(token)
    return AssistantHandoffResult.Accepted(prepared.target)
}

private fun RemoteRuntime.transferAssistantAttachments(token: String, draft: AssistantDraftSnapshot) {
    val wrapper = assistantWrappers[token] ?: return
    draft.attachments.forEach { wrapper.disown(it.id.value) }
}

private fun PreparedAssistantHandoff.matchesSenderDraft() = sender.isAssistantHandoffReady() &&
    sender.assistantHandoffEditorSnapshot(target.conversationId) == senderEditor && sender.assistantDraftForHandoff() == draft

private fun RemoteRuntime.handoffConflicts(
    previous: WorkbenchController.AssistantHandoffEditorSnapshot,
    current: WorkbenchController.AssistantHandoffEditorSnapshot,
    draft: AssistantDraftSnapshot,
): Boolean {
    val hasTextConflict = draft.text.isNotBlank() && current.text.isNotBlank() &&
        (previous.revision != current.revision || previous.text != current.text)
    val hasAttachmentConflict = draft.attachments.isNotEmpty() && current.attachmentIds.isNotEmpty() &&
        previous.attachmentIds != current.attachmentIds
    return hasTextConflict || hasAttachmentConflict
}

private fun RemoteRuntime.handoffNotReady() = AssistantHandoffResult.Rejected(AssistantHandoffReasons.workbenchNotReady(context))

private fun RemoteRuntime.handoffTimedOut() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_timeout), AssistantHandoffRejectKind.TIMEOUT)

private fun RemoteRuntime.handoffAttachmentsNotReady() = AssistantHandoffResult.Rejected(AssistantHandoffReasons.attachmentsNotReady(context))

private fun RemoteRuntime.handoffConflict() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_rejected), AssistantHandoffRejectKind.CONFLICT)
