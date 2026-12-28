package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.ports.ConversationFolder
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.sort
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal fun WorkbenchSession.isThreadUserRenamed(threadId: String): Boolean = userRenamedThreads.contains(threadId)

internal fun WorkbenchSession.renameThread(threadId: String, newTitle: String) {
    if (closed || newTitle.isBlank() || !canRenameThread()) return
    val previousTitle = if (activeThreadId == threadId) {
        mutableState.value.activeThreadTitle
    } else {
        threadTitleOf(threadId)
    }
    val alreadyUserRenamed = userRenamedThreads.contains(threadId)
    userRenamedThreads.add(threadId)
    if (activeThreadId == threadId) {
        update { it.copy(activeThreadTitle = newTitle) }
    }
    workScope.launch {
        val saved = saveTitle(threadId, newTitle)
        if (saved) {
            refreshThreads()
            return@launch
        }
        if (!alreadyUserRenamed) {
            userRenamedThreads.remove(threadId)
        }
        // 列表可改名非活动会话，宿主拒绝时也要把结果告诉用户。
        update { state ->
            val title = if (activeThreadId == threadId && state.activeThreadTitle == newTitle) {
                previousTitle
            } else state.activeThreadTitle
            state.copy(activeThreadTitle = title, notice = "CONVERSATION_RENAME_FAILED:CONVERSATION_RENAME_REJECTED")
        }
    }
}

internal suspend fun WorkbenchSession.saveTitle(threadId: String, title: String): Boolean =
    timelineLoadResult { repository.updateTitle(threadId, title) }.getOrElse { cause ->
        GatewayLog.w("OaiWorkbench", "stage=thread.title code=${errorCodeOf(cause)}")
        false
    }

private fun WorkbenchSession.canRenameThread(): Boolean {
    val reason = when {
        !remoteConversationOnline -> "AGENT_OFFLINE"
        !supportsConversationRename || !allowSending -> "CONVERSATION_RENAME_UNSUPPORTED"
        else -> return true
    }
    update { it.copy(notice = reason) }
    return false
}

internal fun WorkbenchSession.renameActiveThread(newTitle: String) {
    val id = activeThreadId ?: return
    renameThread(id, newTitle)
}

private fun WorkbenchSession.beginManagement(threadId: String? = null, operation: suspend () -> Unit) {
    if (closed) return
    if (!supportsConversationManagement || !allowSending) {
        update { it.copy(notice="CONVERSATION_MANAGEMENT_UNSUPPORTED") }
        return
    }
    if (mutableState.value.managingThreads) return
    if (threadId != null && threadId in (ownedBusyThreadIds + externalBusyThreadIds())) {
        update { it.copy(notice=WorkbenchNotices.Busy) }
        return
    }
    organizationMutationEpoch++
    threadRequestEpoch++ // 旧目录读取不得覆盖本次提交。
    update { it.copy(managingThreads=true, notice=null) }
    managementJob=workScope.launch {
        try {
            timelineLoadResult { operation() }.onFailure { failure ->
                update { it.copy(notice = "CONVERSATION_MANAGEMENT_FAILED:${errorCodeOf(failure)}") }
            }
        } finally {
            update { it.copy(managingThreads=false) }
            refreshThreads()
        }
    }
}

internal fun WorkbenchSession.archiveThread(threadId: String, archived: Boolean = true) = beginManagement(threadId) {
    check(remoteConversationOnline) { "AGENT_OFFLINE" }
    check(if (archived) supportsConversationArchive else supportsConversationUnarchive) { "CONVERSATION_ARCHIVE_UNSUPPORTED" }
    repository.setArchived(threadId, archived)
    update { state -> state.copy(threads=(state.threads as? Loadable.Ready)?.let { list ->
        Loadable.Ready(list.value.map { if (it.id.value == threadId) it.copy(archived=archived) else it })
    } ?: state.threads) }
}

internal fun WorkbenchSession.deleteThread(threadId: String) = beginManagement(threadId) {
    check(remoteConversationOnline) { "AGENT_OFFLINE" }
    check(supportsConversationDelete) { "CONVERSATION_DELETE_UNSUPPORTED" }
    repository.deleteConversation(threadId)
    creationsAwaitingCatalog.remove(scopeFactory() to threadId)
    deletedThreads.add(threadId)
    timelineSnapshots.remove(scopeFactory() to threadId)
    composerDrafts.remove(threadId)
    localSendRecovery.forgetThread(scopeFactory(), threadId)
    removeRecoveredSubmissionsFor(threadId)
    waitingAttachmentSubmissions.entries.removeAll { it.value.submission.conversationId == threadId }
    sendAtomsEpoch++
    sendAtomsByThread.remove(threadId)
    snapshotDeletedIdsByThread.remove(threadId)
    userRenamedThreads.remove(threadId)
    creationReceipts.remove(threadId)
    executionFacts.keys.removeAll { it.first == threadId }
    turnFileChanges.removeThread(threadId)
    provisionalGenerationAliases.keys.removeAll { it.first == threadId }
    executionStepArrivalOrder.keys.removeAll { it.first == threadId }
    mirroredArrivalOrder.keys.removeAll { it.first == threadId }
    synchronized(approvalLock) {
        approvalCards.entries.removeAll { it.value.request.conversationId?.value == threadId }
    }
    historicalAttachments.snapshot().keys.filter { it.threadId == threadId }.forEach { historicalAttachments.remove(it) }
    val organization = mutableState.value.organization
    update { state ->
        val remaining=(state.threads as? Loadable.Ready)?.value.orEmpty().filterNot { it.id.value == threadId }
        state.copy(threads=if (remaining.isEmpty()) Loadable.Empty else Loadable.Ready(remaining),
            organization=organization.copy(customOrder=organization.customOrder.filterNot { it == threadId }, assignments=organization.assignments-threadId))
    }
    if (activeThreadId == threadId) leaveManagedThread(threadId)
}

/** 操作成功后停止当前会话的时间线读取和事件路由。 */
internal fun WorkbenchSession.leaveManagedThread(threadId: String) {
    if (activeThreadId != threadId) return
    attachmentTargetRevision++
    cancelPendingSubmission()
    threadEpoch++
    historyWindow.reset()
    timelineJob?.cancel()
    disarmReplyWatchdog()
    activeThreadId=null
    onActiveThreadChanged(null)
    mirrored.clear(); streamPresentations.clear(); mirroredRevisions.clear(); messageStatusRevisions.clear()
    renderedEntryCache.clear()
    messageStatusesById.clear(); messageStatusesByClientId.clear()
    failedSubmission=failedSubmission?.takeUnless { it.conversationId == threadId }
    update { it.copy(activeThreadId=null, activeThreadTitle="", timeline=Loadable.Empty, pendingBatch=emptyList(),
        generation=GenerationState.IDLE, composer=ComposerState.EDITING, historyHydrated=true) }
    loadCatalog()
    if (mutableState.value.draft.isBlank() && mutableState.value.attachments.isEmpty()) {
        (mutableState.value.threads as? Loadable.Ready)?.value?.firstOrNull { !it.archived && it.id.value !in deletedThreads }?.let { openThread(it.id.value) }
    }
}

private fun WorkbenchSession.changeOrganization(change: (ConversationOrganization) -> ConversationOrganization) {
    if (closed) return
    val requestedScope=scopeFactory()
    beginManagement {
        commitOrganizationChange(requestedScope, change)
    }
}

internal suspend fun WorkbenchSession.commitOrganizationChange(
    requestedScope: ConversationScope,
    change: (ConversationOrganization) -> ConversationOrganization,
): Boolean {
    repeat(MAX_ORGANIZATION_UPDATE_ATTEMPTS) { attempt ->
        if (!canCommitOrganization(requestedScope)) return false
        // 发生版本冲突时，基于最新目录重新应用同一操作。
        val current = repository.readOrganization()
        if (!canCommitOrganization(requestedScope)) return false
        val next = change(current)
        if (next == current) {
            installOrganization(current)
            return true
        }
        timelineLoadResult {
            val committed = repository.updateOrganization(current.revision, next)
            if (!canCommitOrganization(requestedScope)) return false
            installOrganization(committed)
            return true
        }.onFailure { failure ->
            if (!canCommitOrganization(requestedScope)) return false
            if (attempt == MAX_ORGANIZATION_UPDATE_ATTEMPTS - 1 ||
                errorCodeOf(failure).substringAfterLast(':') != "ORGANIZATION_CONFLICT") throw failure
        }
    }
    return false
}

private suspend fun WorkbenchSession.canCommitOrganization(requestedScope: ConversationScope): Boolean {
    currentCoroutineContext().ensureActive()
    return !closed && requestedScope == scopeFactory()
}

private fun WorkbenchSession.installOrganization(organization: ConversationOrganization) {
    if (organization.revision < mutableState.value.organization.revision) return
    update { state -> state.copy(organization=organization,
        selectedFolderId=state.selectedFolderId?.takeIf { id -> organization.folders.any { it.folderId == id } },
        threads=(state.threads as? Loadable.Ready)?.let {
        Loadable.Ready(organization.sort(it.value))
    } ?: state.threads) }
}

internal fun WorkbenchSession.selectFolder(folderId: String?) {
    update { state -> state.copy(selectedFolderId = folderId?.takeIf { id ->
        state.organization.folders.any { it.folderId == id }
    }) }
}

internal fun WorkbenchSession.createFolder(name: String) {
    val clean=name.trim()
    if (clean.isBlank()) return
    val id="folder_"+UUID.randomUUID().toString()
    changeOrganization { it.copy(folders=it.folders+ConversationFolder(id,clean)) }
}

internal fun WorkbenchSession.renameFolder(folderId: String, name: String) {
    val clean=name.trim()
    if (clean.isBlank()) return
    changeOrganization { state ->
        check(state.folders.any { it.folderId == folderId }) { "FOLDER_NOT_FOUND" }
        state.copy(folders=state.folders.map { if (it.folderId == folderId) it.copy(name=clean) else it })
    }
}

internal fun WorkbenchSession.deleteFolder(folderId: String) = changeOrganization { state ->
    state.copy(folders=state.folders.filterNot { it.folderId == folderId }, assignments=state.assignments.filterValues { it != folderId })
}

internal fun WorkbenchSession.assignThreadToFolder(threadId: String, folderId: String?) {
    pendingFolderAssignments.remove(threadId)
    changeOrganization { state ->
        check(folderId == null || state.folders.any { it.folderId == folderId }) { "FOLDER_NOT_FOUND" }
        state.copy(assignments=if (folderId == null) state.assignments-threadId else state.assignments+(threadId to folderId))
    }
}

internal fun WorkbenchSession.setThreadSortMode(mode: ConversationSortMode) = changeOrganization { it.copy(sortMode=mode) }

internal fun WorkbenchSession.reorderThreads(orderedIds: List<String>) = changeOrganization { state ->
    check(orderedIds.size == orderedIds.toSet().size) { "CONVERSATION_ORDER_INVALID" }
    // 文件夹内排序保留其他会话的相对顺序。
    val supplied=orderedIds.toSet()
    val visible=state.sort((mutableState.value.threads as? Loadable.Ready)?.value.orEmpty()).map { it.id.value }
    val current=(if (state.sortMode == ConversationSortMode.CUSTOM) state.customOrder+visible else visible+state.customOrder).distinct()
    val iterator=orderedIds.iterator()
    val merged=current.map { id -> if (id in supplied && iterator.hasNext()) iterator.next() else id }.toMutableList()
    while (iterator.hasNext()) merged.add(iterator.next())
    state.copy(sortMode=ConversationSortMode.CUSTOM, customOrder=merged.distinct())
}

internal fun WorkbenchSession.managementBusyThreadIds(state: WorkbenchUiState): Set<String> = buildSet {
    addAll(activeWork.conversationIds())
    pendingSubmission?.conversationId?.let(::add)
    frozenBatches.values.forEach { add(it.conversationId) }
    collectingUnits.values.forEach { add(it.first) }
    pendingCreation?.sourceThreadId?.let(::add)
    if (state.generation in setOf(GenerationState.QUEUED,GenerationState.RUNNING,GenerationState.CANCEL_REQUESTED,GenerationState.OUTCOME_UNKNOWN)) {
        state.activeThreadId?.let(::add)
    }
}
