package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private data class AgentSelection(
    val account: RemoteActiveAccount,
    val agent: AgentKey,
    val ticket: Long,
    val preparedHost: PreparedHostSelection?,
    val previousAgent: AgentKey?,
    val previousWorkspace: RemoteWorkspace?,
    val hostName: String?,
    val displayName: String,
)

private data class AgentWorkspaceCatalog(
    val carrier: RemoteSessionCarrier,
    val workspaces: List<RemoteWorkspace>,
    val target: RemoteWorkspace,
    val agents: List<DiscoveredAgent>,
    val sessions: Map<EndpointKey, Loadable<List<ConversationSummary>>>,
    val organizations: Map<EndpointKey, ConversationOrganization>,
)

internal suspend fun RemoteRuntime.selectAgentLocked(
    agent: AgentKey,
    preferredWorkspace: RemoteWorkspace?,
    initialThreadId: String?,
    ticket: Long,
    preparedHost: PreparedHostSelection? = null,
) {
    val account = agentConnection.value.account ?: accountRuntime.account.value
    if (account == null) {
        fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
        return
    }
    val request = beginAgentSelection(account, agent, ticket, preparedHost)
    try {
        runWorkspaceOperation(onFailure = { failure -> handleAgentSelectionFailure(request, failure) }) {
            val targetChannel = prepareAgentChannel(request)
            currentCoroutineContext().ensureActive()
            if (switchGeneration.get() != ticket) return
            val catalog = loadAgentWorkspaceCatalog(request, preferredWorkspace)
            if (switchGeneration.get() != ticket) return
            activateSelectedAgent(request, targetChannel, catalog, initialThreadId)
            publishAgentSelection(request, catalog)
        }
    } finally {
        withContext(NonCancellable) {
            if (switchGeneration.get() == ticket) clearAgentSelectionProgress()
        }
    }
}

private fun RemoteRuntime.beginAgentSelection(account: RemoteActiveAccount, agent: AgentKey, ticket: Long, prepared: PreparedHostSelection?): AgentSelection {
    val current = agentConnection.value
    val discovered = current.agents.firstOrNull { it.key == agent }
    val hostName = current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name ?: discovered?.hostName
    val backendName = backendDisplayName(agent.backendId.value)
    val request = AgentSelection(account, agent, ticket, prepared, current.activeAgent, currentWorkspace(account),
        hostName, discovered?.displayName ?: hostName?.let { "$it · $backendName" } ?: backendName)
    updateLayerStates(
        agentTransform = { it.copy(busy = true, switchingAgent = agent, reconnectingInPlace = false, errorCode = null) },
        workspaceTransform = { if (prepared == null) it.copy(models = null, modelBusy = false) else it },
    )
    return request
}

private suspend fun RemoteRuntime.prepareAgentChannel(request: AgentSelection): RemoteRpcChannel {
    if (accountRuntime.account.value == null) accountRuntime.restore()
    request.preparedHost?.let { return it.channel }
    val previousHost = channel?.scope?.hostDeviceId
    if (previousHost != null && previousHost != request.agent.hostId && hotRepository?.isOnline == true) {
        detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
    }
    return obtainOrConnectChannelLocked(request.agent.hostId)
}

private suspend fun RemoteRuntime.loadAgentWorkspaceCatalog(request: AgentSelection, preferred: RemoteWorkspace?): AgentWorkspaceCatalog {
    val agent = request.agent
    val available = request.preparedHost?.carriers ?: activeCarriers
    val carrier = available.firstOrNull { it.backend == agent.backendId.value }
        ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
    val workspaces = carrier.workspaces().withHostNames(request.hostName, carrier.backend)
    workspaceHydration.invalidate()?.cancel()
    persistAgentWorkspacesIfCurrent(agent, workspaces)
    val target = workspaceCatalogCache.chooseTargetWorkspace(agent, workspaces, preferred)
        ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
    val agents = buildHostDiscoveredAgents(request.account, agent.hostId, request.hostName ?: agent.hostId, available)
    val sessions = withContext(Dispatchers.IO) { loadCachedWorkspaceSessionsSnapshot(workspaces) }
    val organizations = loadWorkspaceOrganizationsSnapshot(workspaces)
    return AgentWorkspaceCatalog(carrier, workspaces, target, agents, sessions, organizations)
}

private suspend fun RemoteRuntime.activateSelectedAgent(
    request: AgentSelection,
    targetChannel: RemoteRpcChannel,
    catalog: AgentWorkspaceCatalog,
    initialThreadId: String?,
) {
    val current = mutableController.value
    val reuse = current != null && hotRepository?.isOnline == true && channel === targetChannel &&
        request.agent == request.previousAgent && workspaceContext.value.activeWorkspace == catalog.target.endpoint.key
    if (reuse) {
        initialThreadId?.let { current?.openThread(it) }
    } else {
        switchWorkspaceControllerLocked(request.account, targetChannel, catalog.carrier, catalog.target, initialThreadId,
            preparedHost = request.preparedHost, selectionTicket = request.ticket)
    }
}

private fun RemoteRuntime.publishAgentSelection(request: AgentSelection, catalog: AgentWorkspaceCatalog) {
    val agent = request.agent
    val account = request.account
    updateLayerStates(
        agentTransform = { current ->
            mergeHostAgents(current, account, agent.hostId, catalog.agents).copy(
                account = account,
                activeAgent = agent,
                activeHostName = request.hostName ?: current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name,
                activeAgentName = request.displayName,
                phase = AgentConnectionPhase.CONNECTED,
                busy = request.preparedHost != null,
                switchingAgent = null,
                reconnectingInPlace = false,
                offlineConfirmed = false,
                errorCode = null,
            )
        },
        workspaceTransform = { current ->
            WorkspaceContextState(
                agentKey = agent,
                workspaces = catalog.workspaces,
                catalogPhase = WorkspaceCatalogPhase.READY,
                activeWorkspace = catalog.target.endpoint.key,
                sessionsByWorkspace = catalog.sessions,
                organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, catalog.organizations),
            )
        },
    )
    channel?.let { remotePhone?.adoptedByChat(it) }
    remotePhone?.select(account, agent.hostId)
    historyPrefetch?.confirm(account, agent)
    preferences.edit().putString(lastHostBackendKey(account, agent.hostId), agent.backendId.value).apply()
    quickControl.refreshQuickControlBinding(activeThreadRef?.get())
    mutableController.value?.state?.value?.activeThreadId?.let { refreshModels(it) }
    hydrateWorkspaces(force = true)
}

private suspend fun RemoteRuntime.handleAgentSelectionFailure(request: AgentSelection, failure: Throwable) {
    currentCoroutineContext().ensureActive()
    if (request.preparedHost != null) throw failure
    if (switchGeneration.get() != request.ticket) return
    val code = errorCodeOf(failure)
    val terminal = workspaceAuthorizationFailure(code)
    if (terminal != null) {
        handleAuthRevoked(terminal)
        return
    }
    val sameHostOnline = hasOnlineWorkspaceOn(request.previousAgent)
    if (!sameHostOnline && mutableController.value != null) detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
    publishFailedAgentSelection(code, sameHostOnline)
    val previous = request.previousWorkspace
    if (!sameHostOnline && mutableController.value != null && previous != null && switchGeneration.get() == request.ticket) {
        startBackgroundReconnectLoop(previous, request.ticket)
    }
}

private fun RemoteRuntime.hasOnlineWorkspaceOn(agent: AgentKey?): Boolean {
    val connected = channel ?: return false
    return connected.scope.hostDeviceId == agent?.hostId && hotRepository?.isOnline == true
}

private fun RemoteRuntime.publishFailedAgentSelection(code: String, sameHostOnline: Boolean) = updateLayerStates(agentTransform = {
    val offline = !sameHostOnline && mutableController.value != null && it.activeAgent != null
    it.copy(
        busy = false,
        switchingAgent = null,
        reconnectingInPlace = false,
        errorCode = code,
        phase = if (offline) AgentConnectionPhase.OFFLINE else it.phase,
        offlineConfirmed = offline,
    )
})
