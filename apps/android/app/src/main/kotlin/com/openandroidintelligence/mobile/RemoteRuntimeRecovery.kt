package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 先登记惰性任务再启动，确保前台恢复和冷启动宽限期复用同一任务。 */
internal fun RemoteRuntime.runtimeRestoreSessionIfAvailable(): Job {
    val job = synchronized(stateLock) {
        val active = startupRecoveryJob?.takeIf { it.isActive }
        if (coldStartBootstrapped && active != null) return active
        if (coldStartBootstrapped && agentConnection.value.phase != AgentConnectionPhase.DISCONNECTED) {
            return CompletableDeferred(Unit)
        }
        if (accountRuntime.account.value != null && agentConnection.value.hosts.isNotEmpty()) {
            return CompletableDeferred(Unit)
        }
        if (active != null) return active
        scope.launch(start = CoroutineStart.LAZY) { restoreForegroundSession() }.also { startupRecoveryJob = it }
    }
    job.start()
    return job
}

private suspend fun RemoteRuntime.restoreForegroundSession() {
    if (agentConnection.value.busy) return
    // 后台待命可能只启动了 Host。已有本地选择时，账号恢复也要纳入宽限重试。
    val peeked = accountRuntime.peekRestorableAccount()
    if (peeked != null && recoverSavedSelection(peeked, publishAccount = true)) return
    updateLayerStates(agentTransform = { it.copy(busy = true) })
    try {
        runWorkspaceOperation(onFailure = ::fail) {
            val account = accountRuntime.restore()
            if (account == null) {
                updateLayerStates(agentTransform = { it.copy(account = null) })
                return
            }
            val agents = workspaceCatalogCache.loadDiscoveredAgents(account)
            updateLayerStates(agentTransform = { it.restoreAccount(account, agents, avatar(account)) })
            if (!recoverSavedSelection(account, publishAccount = false) &&
                agentConnection.value.phase != AgentConnectionPhase.CONNECTED
            ) refreshHostsInternal()
        }
    } finally {
        updateLayerStates(agentTransform = { it.copy(busy = false) })
    }
}

private fun AgentConnectionState.restoreAccount(
    account: RemoteActiveAccount,
    cached: List<DiscoveredAgent>,
    avatar: String?,
) = copy(account = account, agents = agents.ifEmpty { cached }, accountAvatarBase64 = avatar)

private suspend fun RemoteRuntime.recoverSavedSelection(account: RemoteActiveAccount, publishAccount: Boolean): Boolean {
    val saved = workspaceCatalogCache.loadSavedSelection(account) ?: return false
    if (mutableController.value != null) return false
    val agentKey = AgentKey.fromEndpointKey(saved.endpoint.key)
    val cachedAgents = if (publishAccount) workspaceCatalogCache.loadDiscoveredAgents(account) else null
    val workspaces = cacheSelectedWorkspace(saved, agentKey)
    val sessions = withContext(Dispatchers.IO) { loadCachedWorkspaceSessionsSnapshot(workspaces) }
    val mounted = selection.withLock {
        if (mutableController.value != null) return@withLock false
        val agent = (cachedAgents ?: agentConnection.value.agents).firstOrNull { it.key == agentKey }
        mountOfflineWorkspaceSynchronously(
            workspace = saved,
            cachedAgentWorkspaces = workspaces,
            cachedSessions = sessions,
            activeHostName = agent?.hostName,
            activeAgentName = agent?.displayName ?: saved.endpoint.key.backendId.value,
            extraAgentTransform = { current ->
                if (cachedAgents == null) current else current.restoreAccount(account, cachedAgents, avatar(account))
            },
        )
    }
    if (mounted) runColdStartGracefulRecovery(account, saved)
    return mounted
}

internal fun RemoteRuntime.cacheSelectedWorkspace(saved: RemoteWorkspace, agent: AgentKey): List<RemoteWorkspace> {
    val cached = workspaceCatalogCache.loadCachedAgentWorkspaces(agent)
    val workspaces = if (cached.any { it.endpoint.key == saved.endpoint.key }) cached else cached + saved
    putCachedWorkspaces(agent, workspaces)
    return workspaces
}
