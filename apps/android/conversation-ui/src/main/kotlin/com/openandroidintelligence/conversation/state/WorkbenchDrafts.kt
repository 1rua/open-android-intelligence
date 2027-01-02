package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.workbench.activeCommandToken
import com.openandroidintelligence.conversation.workbench.normalizeCommandPrefix
import com.openandroidintelligence.gateway.diagnostics.GatewayLog

internal fun WorkbenchSession.submittedAttachmentIds(): Set<String> = submissionAttachmentIds(
    waitingAttachmentSubmissions.values.map { it.submission.attachmentIds }, nativePendingSubmissions.values.map { it.attachmentIds },
)

internal fun WorkbenchSession.rememberComposerDraft() {
    val state = mutableState.value
    val saved = SavedComposerDraft(activeThreadId, state.draft, draftRevision,
        state.attachments.withoutAttachmentIds(state.inFlightAttachmentIds + submittedAttachmentIds()))
    composerDrafts[activeThreadId] = saved.withFailedText(failedSubmission, threadEpoch)
}

internal fun WorkbenchSession.editDraft(text: String) {
    if (closed) { retiredDraftEditing?.invoke(text); return }
    val previous = mutableState.value
    val opensCommands = shouldRefreshCatalogForDraft(previous.draft, text, previous.catalog)
    cancelUnfrozenSubmission()
    updateSelectedCommandAfterEdit(previous.draft, text)
    draftRevision++
    userDraftUpdate = true
    try { update { it.copy(draft = text) } } finally { userDraftUpdate = false }
    if (opensCommands) loadCatalog(forInput = true)
}

private fun shouldRefreshCatalogForDraft(
    previousDraft: String,
    nextDraft: String,
    catalog: Loadable<*>,
): Boolean {
    val current = activeCommandToken(nextDraft) ?: return false
    val previous = activeCommandToken(previousDraft)
    val enteredCommand = previous == null ||
        previous.kind != current.kind ||
        previous.startIndex != current.startIndex
    val retryableFailure = nextDraft != previousDraft && (catalog as? Loadable.Failed)?.retryable == true
    return enteredCommand || catalog is Loadable.Idle || retryableFailure
}

internal fun WorkbenchSession.editDraft(text: String, expectedEpoch: Long) {
    if (expectedEpoch != mutableState.value.draftEpoch) return
    if (closed) {
        val version = retiredDraftVersion ?: mutableState.value.draftVersion
        retiredDraftVersion = version + 1
        retiredVersionedDraftEditing?.invoke(text, version) ?: retiredDraftEditing?.invoke(text)
        return
    }
    editDraft(text)
}

internal fun WorkbenchSession.editDraftAtVersion(text: String, expectedVersion: Long) {
    if (!closed && mutableState.value.draftVersion == expectedVersion) editDraft(text)
}

internal fun WorkbenchSession.redirectRetiredDraftEditing(editDraft: (String,Long) -> Unit) {
    retiredVersionedDraftEditing = editDraft
}

internal fun WorkbenchSession.submitComposerDraft(text: String, expectedEpoch: Long,
    delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode): Long? {
    if (closed || expectedEpoch != mutableState.value.draftEpoch) return null
    if (mutableState.value.draft != text) editDraft(text, expectedEpoch)
    sendDraft(delivery)
    return mutableState.value.draftEpoch.takeIf { it != expectedEpoch }
}

/** 修改下一条草稿时，保留已进入时间线的上一条提交。 */
internal fun WorkbenchSession.cancelUnfrozenSubmission() {
    if (pendingSubmission?.optimisticEntry == null && mutableState.value.composer != ComposerState.WAITING_ATTACHMENTS)
        cancelPendingSubmission()
}

internal fun WorkbenchSession.cancelPendingSubmission() = cancelPendingSubmission(pendingSubmission)

internal fun WorkbenchSession.cancelPendingSubmission(cancelled: DraftSubmission?) {
    if (cancelled?.recoveryTarget != null) { cancelLocalRecoveryDraft(); return }
    cancelled?.let { removePendingSubmission(it.clientMessageId) }
    if (pendingSubmission?.clientMessageId == cancelled?.clientMessageId) pendingSubmission = null
    if (mutableState.value.composer == ComposerState.WAITING_ATTACHMENTS) {
        if (cancelled != null && returnsToOriginalDraft(cancelled)) restoreWithdrawnDraft(cancelled)
        update { it.cancelWaitingDraft(cancelled, pendingSubmission != null, draftRevision, ::renderPendingTimeline) }
    }
}

// 同页撤回尚未校验的首发时，随正文保留原创建号。切页或已编辑的新消息不承接。
private fun WorkbenchSession.returnsToOriginalDraft(cancelled: DraftSubmission) =
    cancelled.creationClientId != null && activeThreadId == null && cancelled.draftSourceEpoch == threadEpoch &&
        pendingSubmission == null && mutableState.value.draft.isEmpty() && draftRevision == cancelled.revision

private fun WorkbenchSession.restoreWithdrawnDraft(cancelled: DraftSubmission) {
    failedSubmission = cancelled
    cancelled.selectedCommand?.let { selectedDraftCommands[null] = it }
}

private fun WorkbenchSession.renderPendingTimeline(pending: List<TimelineEntry>) = renderTimeline(pending)

private fun WorkbenchSession.removePendingSubmission(clientId: String) {
    activeWork.cancelPending(clientId)
    waitingAttachmentSubmissions.remove(clientId)
    recoveredAttachmentSubmissions.remove(clientId)
}

internal fun WorkbenchSession.sendDraft() = sendDraft(MessageDeliveryMode.NORMAL)

internal fun WorkbenchSession.sendDraft(delivery: MessageDeliveryMode) { enqueueDraft(delivery) }

internal fun WorkbenchSession.enqueueDraft(delivery: com.openandroidintelligence.conversation.ports.MessageDeliveryMode =
    com.openandroidintelligence.conversation.ports.MessageDeliveryMode.NORMAL): String? {
    val clickedAt = System.nanoTime()
    if (!allowSending) { update { it.copy(notice=WorkbenchNotices.Offline) }; return null }
    val recoveryTarget = localRecoveryTargetForClick(delivery)
    if (!remoteSendSupported || (!remoteConversationOnline && recoveryTarget == null)) {
        update { it.copy(notice="AGENT_OFFLINE") }
        return null
    }
    val current = mutableState.value
    if (!canSubmitComposer(current)) return null
    // 已由远端认领的命令走专用通路，不产生模型消息、标题或重发记录。
    if (catalogRepository.handlesCommand(current.draft)) {
        executeRemoteCommand(current)
        return null
    }
    val draftAttachments = current.editableAttachments
    val effectiveDelivery = delivery.forGeneration(current.generation)
    val selection = selectDraftSubmission(current.draft, draftAttachments, effectiveDelivery) ?: return null
    if (!canScheduleDraft(selection, recoveryTarget)) return null
    val frozen = selection.copy(recoveryTarget = recoveryTarget)
    acceptDraft(frozen, current.generation, draftAttachments, clickedAt)
    return frozen.clientMessageId
}

private fun WorkbenchSession.canSubmitComposer(current: WorkbenchUiState): Boolean {
    if (!current.historyHydrated) {
        update { it.copy(notice = WorkbenchNotices.Loading) }
        return false
    }
    if (!current.canSend) return false
    // 等待创建时禁止将消息或命令发回原会话。
    if (creationBlocksActiveThread()) {
        update { it.copy(notice = "CONVERSATION_CREATING:SEND_BLOCKED") }
        return false
    }
    return true
}

private fun WorkbenchSession.localRecoveryTargetForClick(delivery: MessageDeliveryMode): RecoverySendTarget? {
    if (remoteConversationOnline || activeThreadId == null || delivery != MessageDeliveryMode.NORMAL) return null
    if (!localSendRecovery.isActive) endLocalSendRecovery()
    if (!isAssistantHandoffReady()) return null
    return localSendRecovery.capture(scopeFactory(), threadEpoch)
}

private fun WorkbenchSession.acceptDraft(submission: DraftSubmission, generation: GenerationState, drafts: List<AttachmentDraft>, clickedAt: Long) {
    attachmentTargetRevision++
    val recoveryTarget = submission.recoveryTarget
    if (recoveryTarget != null) localSendRecovery.keep(recoveryTarget.scope, submission, drafts)
    else if (submission.delivery == MessageDeliveryMode.NORMAL) {
        activeThreadId?.let { localTurnClientsByThread[it] = setOf(submission.clientMessageId) }
    }
    GatewayLog.protocolEvidence("send.clicked", mapOf("clientMessageId" to submission.clientMessageId,
        "conversationId" to submission.conversationId, "clickedAtNs" to clickedAt))
    publishFrozenDraft(submission, generation, drafts)
    if (recoveryTarget == null) submitWhenAttachmentsVerified()
}

private fun WorkbenchSession.selectDraftSubmission(
    text: String, attachments: List<AttachmentDraft>, delivery: MessageDeliveryMode,
): DraftSubmission? {
    val ids = attachments.map { it.id.value }
    val failed = failedSubmission?.takeIf { it.ownsActiveContext(activeThreadId, threadEpoch) }
    val recoverable = activeThreadId?.let(::recoverableOrdinaryAtoms).orEmpty()
    val owners = unknownAttachmentOwners(recoverable, failed, ids)
    if (owners.isNotEmpty()) return selectAttachmentRetry(owners, failed, text, ids)
    val previous = failed?.takeIf { it.attachmentIds == ids && it.text == text }
    val selected = selectedDraftCommands[activeThreadId]
    if (previous != null && canReuseFailedDraft(previous, delivery)) {
        return previous.copy(revision = draftRevision, delivery = delivery, selectedCommand = previous.selectedCommand ?: selected)
    }
    val recovered = recoverable.matchFailedAttachmentDraft(delivery, text, ids, attachmentCoordinator)
    return if (recovered != null) {
        DraftSubmission(text, ids, draftRevision, activeThreadId, recovered.clientMessageId.value,
            delivery = delivery, selectedCommand = selected)
    } else {
        // 正文或附件变更需要新消息号。同页尚未绑定的草稿仍凭原创建号找回回执和预选。
        val creationId = failed?.creationClientId.takeIf { activeThreadId == null }
        DraftSubmission(text, ids, draftRevision, activeThreadId, delivery = delivery,
            selectedCommand = selected, creationClientId = creationId)
    }
}

// 切走再回来时，输入栏只留下附件。用原会话保存的上传引用认领，不能只依赖最后一份失败草稿。
private fun WorkbenchSession.unknownAttachmentOwners(
    atoms: List<LocalSendAtom>, failed: DraftSubmission?, ids: List<String>,
): List<LocalSendAtom> {
    if (ids.isEmpty()) return emptyList()
    val references = ids.map { attachmentCoordinator?.remoteAttachmentId(it) ?: it }.toSet()
    val failedOwner = failed?.takeIf { draft -> draft.attachmentIds.any { it in ids } }?.clientMessageId
    return atoms.filter { atom ->
        atom.hasUnconfirmedOutcome() && (atom.clientMessageId.value == failedOwner ||
            atom.parts.any { it is MessagePart.Attachment && it.draftId.value in references })
    }
}

// 只允许用整组原附件核对原消息。输入过又清空不改变原请求，新内容和部分附件都留给用户编辑。
private fun WorkbenchSession.selectAttachmentRetry(
    owners: List<LocalSendAtom>, failed: DraftSubmission?, text: String, ids: List<String>,
): DraftSubmission? {
    val original = owners.singleOrNull()?.takeIf { text.isEmpty() }
    if (original != null) {
        val draft = failed?.takeIf { it.clientMessageId == original.clientMessageId.value }
        if (draft?.attachmentIds == ids) return draft.copy(revision = draftRevision)
        val references = original.parts.filterIsInstance<MessagePart.Attachment>().map { it.draftId.value }
        if (references == ids.map { attachmentCoordinator?.remoteAttachmentId(it) ?: it }) {
            return DraftSubmission(original.originalSubmissionText(), ids, draftRevision, activeThreadId,
                original.clientMessageId.value, delivery = original.delivery, expectedGenerationId = original.generationId)
        }
    }
    update { it.copy(notice = "ATTACHMENT_DELIVERY_UNCONFIRMED") }
    return null
}

// 短时离线恢复只接收新草稿，不能让待核对的消息随重连自动发送。
private fun WorkbenchSession.canScheduleDraft(submission: DraftSubmission, recovery: RecoverySendTarget?): Boolean =
    recovery == null || (failedSubmission?.clientMessageId != submission.clientMessageId &&
        submission.conversationId?.let { atomsFor(it)[submission.clientMessageId] } == null)

private fun WorkbenchSession.canReuseFailedDraft(submission: DraftSubmission, mode: MessageDeliveryMode): Boolean =
    submission.canRetryWith(mode, draftRevision, submission.conversationId?.let { atomsFor(it)[submission.clientMessageId] })

internal fun WorkbenchSession.selectCommand(command: String) {
    val normalized = normalizeCommandPrefix(command)
    update { state ->
        val token = activeCommandToken(state.draft)
        val startIndex: Int
        val newDraft = if (token != null) {
            // 斜杠命令与技能触发词均按原区间替换，保留已有空白分隔符（换行/制表符/空格）及全部后文。
            val before = state.draft.substring(0, token.startIndex)
            val after = state.draft.substring(token.endIndex)
            startIndex = token.startIndex
            if (after.isEmpty()) "$before$normalized " else "$before$normalized$after"
        } else {
            val rest = if (state.draft.contains(' ')) state.draft.substringAfter(' ') else ""
            startIndex = 0
            if (rest.isEmpty()) "$normalized " else "$normalized $rest"
        }
        val version = (state.catalog as? Loadable.Ready)?.value?.version
        selectedDraftCommands[activeThreadId] = SelectedDraftCommand(normalized, startIndex, version)
        state.copy(draft = newDraft)
    }
}

internal fun WorkbenchSession.isNewConversationCommand(command: String): Boolean =
    command.trim().trimStart('/').equals(NEW_CONVERSATION_COMMAND.trimStart('/'), ignoreCase = true)
