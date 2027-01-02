package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationPage
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.completeConversations
import com.openandroidintelligence.conversation.ports.sort
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun WorkbenchSession.refreshThreads() {
    startThreadRefresh()
}

internal fun WorkbenchSession.startThreadRefresh(): Job? {
    if (closed || mutableState.value.managingThreads) return null
    retryFolderAssignments()
    val request = CatalogRead(++threadRequestEpoch, organizationMutationEpoch, scopeFactory(), threadEpoch, activeThreadId)
    update { if (it.threads.isTimelinePublished()) it else it.copy(threads = Loadable.Loading) }
    return workScope.launch {
        timelineLoadResult { loadThreads(request) }.onFailure { failure ->
            if (request.epoch != threadRequestEpoch || request.scope != scopeFactory()) return@launch
            // 只记录读取阶段和异常类型，不将会话名称、令牌或远端错误正文写入日志。
            GatewayLog.w("OaiWorkbench", "stage=${request.stage} kind=${failure.javaClass.simpleName}")
            update { state ->
                if (state.threads is Loadable.Ready || state.threads is Loadable.Empty) state.copy(notice="THREAD_SYNC_FAILED:${errorCodeOf(failure)}")
                else state.copy(threads=Loadable.Failed(errorCodeOf(failure)))
            }
        }
    }
}

private class CatalogRead(
    val epoch: Long, val mutation: Long, val scope: ConversationScope, val threadEpoch: Long, val activeId: String?,
) {
    var stage = "local.list_read"
}

private suspend fun WorkbenchSession.loadThreads(request: CatalogRead) {
    val local = (persistence as? AwaitableWorkbenchPersistence)?.let { store ->
        val started = System.nanoTime()
        withContext(persistenceDispatcher) { store.loadConversations() }.also {
            GatewayLog.protocolEvidence("local.list_read", mapOf("elapsedNs" to System.nanoTime() - started,
                "source" to "local", "found" to (it != null)))
        }
    }
    if (closed || request.epoch != threadRequestEpoch || request.scope != scopeFactory()) return
    if (local != null && mutableState.value.threads !is Loadable.Ready) {
        val cached = catalogRows(local.conversations, mutableState.value.organization)
        update { it.copy(threads = if (cached.isEmpty()) Loadable.Empty else Loadable.Ready(cached)) }
    }
    if (!canReadConversations()) return publishDisconnectedCatalog(local)
    loadRemoteCatalog(request)
}

private suspend fun WorkbenchSession.loadRemoteCatalog(request: CatalogRead) {
    val remoteStarted = System.nanoTime()
    request.stage = "remote.list_read"
    val page = repository.completeConversations(request.scope)
    GatewayLog.protocolEvidence("remote.list_synced", mapOf("elapsedNs" to System.nanoTime() - remoteStarted,
        "source" to "remote", "authoritative" to page.authoritative))
    request.stage = "organization.read"
    val organization = if (supportsConversationManagement) repository.readOrganization() else mutableState.value.organization
    if (closed || request.epoch != threadRequestEpoch || request.mutation != organizationMutationEpoch ||
        request.scope != scopeFactory()) return
    request.stage = "catalog.publish"
    installThreadCatalog(request, page, organization)
}

private fun WorkbenchSession.publishDisconnectedCatalog(local: ConversationPage?) {
    if (local != null || mutableState.value.threads.isTimelinePublished()) return
    val connecting = mutableState.value.streamHealth in setOf(
        com.openandroidintelligence.conversation.model.StreamHealth.CONNECTING,
        com.openandroidintelligence.conversation.model.StreamHealth.RECONNECTING,
    )
    if (!connecting) update { it.copy(threads=Loadable.Failed("AGENT_OFFLINE")) }
}

private fun WorkbenchSession.catalogRows(rows: List<ConversationSummary>, organization: ConversationOrganization) =
    organization.sort(rows.filterNot { it.id.value in deletedThreads }
        .map { it.copy(title = ContextInjectionFilter.sanitizeTitleText(it.title)) })

private fun WorkbenchSession.installThreadCatalog(request: CatalogRead, page: ConversationPage, organization: ConversationOrganization) {
    threadsSnapshotRevision=page.snapshotRevision
    val installedOrganization=organization.takeUnless { it.revision < mutableState.value.organization.revision } ?: mutableState.value.organization
    // 缓存页只能补齐已知会话，缺席不能作为删除证据。
    if (page.authoritative) page.conversations.forEach { summary ->
        creationsAwaitingCatalog.remove(request.scope to summary.id.value)
    }
    val catalogSummaries = if (page.authoritative) page.conversations else
        (( mutableState.value.threads as? Loadable.Ready)?.value.orEmpty() + page.conversations).distinctBy { it.id }
    // 原生会话已创建且可打开时，尚未进入持久化目录不等同于被删除。
    val summaries = (catalogSummaries + creationsAwaitingCatalog.filterKeys { it.first == request.scope }.values)
        .distinctBy { it.id }
    val threads = catalogRows(summaries, installedOrganization)
    publishThreadCatalog(threads, installedOrganization, page.authoritative)
    reconcileThreadSelection(request, page.authoritative, threads)
    if (canRestoreSelection()) {
        val first = threads.firstOrNull { !it.archived }
        if (first != null) openThread(first.id.value)
        // 自动恢复空目录只开本地欢迎页，不能替用户在电脑上留下新会话。
        else if (lazyDraftCreation && remoteConversationOnline && page.authoritative) startDraftThread(prepareRemote = false)
    }
}

private fun WorkbenchSession.publishThreadCatalog(
    threads: List<ConversationSummary>, installedOrganization: ConversationOrganization, authoritative: Boolean,
) {
    update { state -> state.copy(organization=installedOrganization,
        // 只有远端正式目录才能消除本次同步提示，本地缓存和其他错误不受影响。
        notice = state.notice?.takeUnless { authoritative && it.startsWith("THREAD_SYNC_FAILED:") },
        selectedFolderId=state.selectedFolderId?.takeIf { id -> installedOrganization.folders.any { it.folderId == id } },
        threads=if (threads.isEmpty()) Loadable.Empty else Loadable.Ready(threads),
        activeThreadTitle=if (activeThreadId in userRenamedThreads) state.activeThreadTitle
            else threads.firstOrNull { it.id.value == activeThreadId }?.title ?: state.activeThreadTitle) }
}

private fun WorkbenchSession.reconcileThreadSelection(request: CatalogRead, authoritative: Boolean, threads: List<ConversationSummary>) {
    if (!supportsConversationManagement || !authoritative) return
    val active = activeThreadId ?: return
    if (request.activeId != active || request.threadEpoch != threadEpoch) return
    if (bootstrapJob?.isActive == true || mutableState.value.creatingThread) return
    if (threads.none { it.id.value == active }) leaveManagedThread(active)
}

private fun WorkbenchSession.canRestoreSelection(): Boolean =
    restoreLastThread && !mutableState.value.isDraftSession && activeThreadId == null &&
        bootstrapJob?.isActive != true && !mutableState.value.creatingThread &&
        mutableState.value.draft.isBlank() && mutableState.value.attachments.isEmpty() &&
        pendingSubmission == null && failedSubmission == null
