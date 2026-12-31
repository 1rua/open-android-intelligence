package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.ports.AgentCommandCatalog
import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.workbench.CommandTriggerKind
import com.openandroidintelligence.conversation.workbench.activeCommandToken
import kotlinx.coroutines.launch

internal data class CatalogTarget(val scope: ConversationScope, val conversationId: String?, val navigationEpoch: Long)

internal fun WorkbenchSession.onCommandCatalogConnectivityChanged(online: Boolean): Unit = synchronized(catalogLock) {
    catalogTarget = null
    ++catalogRequestEpoch
    catalogLoadJob?.cancel()
    catalogEventJob?.cancel()
    if (online) loadCatalog() else update { it.copy(catalog = Loadable.Idle) }
}

internal fun WorkbenchSession.loadCatalog(forInput: Boolean = false): Unit = synchronized(catalogLock) {
    if (closed || retiring || !remoteConversationOnline || !canReadConversations()) return
    val current = mutableState.value
    val requested = CatalogTarget(scopeFactory(), current.activeThreadId, current.timelineRequestEpoch)
    val target = catalogTarget?.takeIf { it == requested } ?: requested
    val changedTarget = target !== catalogTarget
    if (changedTarget) {
        catalogTarget = target
        catalogEventJob?.cancel()
    }
    val epoch = ++catalogRequestEpoch
    val eventRevision = catalogEventRevision
    catalogLoadJob?.cancel()
    if (changedTarget || mutableState.value.catalog !is Loadable.Ready) {
        publishCommandCatalog(target, Loadable.Loading)
    }
    if (changedTarget) observeCatalogTarget(target)
    val loadCommands = current.shouldLoadCommandSession(forInput)
    catalogLoadJob = workScope.launch { loadCatalogTarget(target, epoch, eventRevision, loadCommands) }
}

// 技能只刷新已有目录，不触发斜杠命令专用的会话加载。
private fun WorkbenchUiState.shouldLoadCommandSession(forInput: Boolean) =
    forInput && activeCommandToken(draft)?.kind != CommandTriggerKind.SKILL

private fun WorkbenchSession.observeCatalogTarget(target: CatalogTarget) {
    catalogEventJob = workScope.launch {
        catalogRepository.observe(target.scope.gatewayId, target.conversationId).collect { catalog ->
            synchronized(catalogLock) {
                if (isCurrentCatalogTarget(target)) {
                    catalogEventRevision++
                    publishCommandCatalog(target, catalog.toCatalogState())
                }
            }
        }
    }
}

private suspend fun WorkbenchSession.loadCatalogTarget(
    target: CatalogTarget, epoch: Long, eventRevision: Long, forInput: Boolean,
) {
    if (!synchronized(catalogLock) { isCurrentCatalogTarget(target) }) return
    val result = timelineLoadResult {
        if (forInput) catalogRepository.forInput(target.scope.gatewayId, languageCode, target.conversationId)
        else catalogRepository.get(target.scope.gatewayId, languageCode, target.conversationId)
    }
    synchronized(catalogLock) {
        if (epoch == catalogRequestEpoch && eventRevision == catalogEventRevision) {
            publishCommandCatalog(target, result.toLoadable { it.commands.isEmpty() })
        }
    }
}

private fun WorkbenchSession.isCurrentCatalogTarget(target: CatalogTarget, state: WorkbenchUiState = mutableState.value): Boolean =
    !closed && !retiring && remoteConversationOnline && canReadConversations() && catalogTarget === target &&
        scopeFactory() == target.scope && activeThreadId == target.conversationId &&
        state.activeThreadId == target.conversationId && state.timelineRequestEpoch == target.navigationEpoch

private fun WorkbenchSession.publishCommandCatalog(target: CatalogTarget, catalog: Loadable<AgentCommandCatalog>) {
    // 切换会话与发布目录竞争时，按同一帧状态重新校验归属。
    update { state -> if (isCurrentCatalogTarget(target, state)) state.copy(catalog = catalog) else state }
}

private fun AgentCommandCatalog.toCatalogState(): Loadable<AgentCommandCatalog> =
    if (commands.isEmpty()) Loadable.Empty else Loadable.Ready(this)
