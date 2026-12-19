package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import android.util.Log
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteRuntime.runtimeDiscover(host: RemoteHostDevice, selectForPhone: Boolean): Job = synchronized(selectionRequestLock) {
    val request = HostDiscoveryRequest(host, switchGeneration.incrementAndGet(), agentConnection.value.account, networkLossEpoch.get(), selectForPhone)
    remotePhone?.interruptOpening()
    val previousLoop = reconnectWorker.loop
    val previousJob = activeOperationJob
    scope.launch(start = CoroutineStart.LAZY) {
        runHostDiscovery(request, previousLoop, previousJob)
    }.also {
        activeOperationJob = it
        userSelectionJob = it
        // 同步发布浏览目标，页面无需等待发现结果或原会话恢复。
        updateLayerStates(agentTransform = { current ->
            if (current.account != request.account || current.browsedHostId == host.deviceId) current
            else current.copy(browsedHostId = host.deviceId, backendFailures = emptyMap())
        })
    }
}.also { it.start() }

private data class HostDiscoveryRequest(
    val host: RemoteHostDevice,
    val ticket: Long,
    val account: RemoteActiveAccount?,
    val lossEpoch: Long,
    val selectForPhone: Boolean,
)

private fun RemoteRuntime.ownsDiscovery(request: HostDiscoveryRequest): Boolean =
    switchGeneration.get() == request.ticket && agentConnection.value.account == request.account

private fun RemoteRuntime.canPublishDiscovery(request: HostDiscoveryRequest): Boolean =
    ownsDiscovery(request) && accountRuntime.account.value == request.account

private suspend fun RemoteRuntime.runHostDiscovery(request: HostDiscoveryRequest, previousLoop: Job?, previousJob: Job?) {
    try {
        previousLoop?.cancel()
        previousJob?.cancel()
        selection.withLock {
            if (!ownsDiscovery(request)) return@withLock
            updateLayerStates(agentTransform = {
                it.copy(busy = true, switchingAgent = null, switchingHostId = null, reconnectingInPlace = false, errorCode = null)
            })
            val previousWorkspace = currentWorkspace(request.account)
            consumePendingNetworkLossLocked(request.lossEpoch)
            discoverHostLocked(request, previousWorkspace)
        }
    } finally {
        withContext(NonCancellable) {
            if (ownsDiscovery(request)) clearAgentSelectionProgress()
        }
    }
}

private suspend fun RemoteRuntime.discoverHostLocked(request: HostDiscoveryRequest, previousWorkspace: RemoteWorkspace?) {
    var borrowed = channel?.takeIf { it.scope.hostDeviceId == request.host.deviceId }
    var discovery: RemoteRpcChannel? = null
    var ownError: String? = null
    try {
        runWorkspaceOperation(onFailure = { failure ->
            currentCoroutineContext().ensureActive()
            if (ownsDiscovery(request)) {
                ownError = errorCodeOf(failure)
                fail(failure)
            }
        }) {
            borrowed = probeDiscoveryChannel(borrowed)
            if (borrowed == null) prepareTemporaryDiscoveryChannel(previousWorkspace)
            val opened = borrowed?.also { diagnostics?.tunnel(RuntimeLogEvent.CONNECTION_REUSED, it) }
                ?: openDiagnosticChannel(request.host.deviceId)
            discovery = opened
            if (!canPublishDiscovery(request)) return
            val catalog = loadHostDiscoveryCatalog(request, opened) ?: return
            publishDiscoveredHost(request, catalog)
            if (previousWorkspace == null) borrowed = retainSelectedChannel(request, opened, borrowed)
        }
    } finally {
        try {
            withContext(NonCancellable) { if (discovery !== borrowed) discovery?.close() }
        } finally {
            // 关闭完成后恢复原会话。新选择或换账号可以取消恢复。
            if (borrowed == null) restoreAfterDiscovery(request, previousWorkspace, ownError)
        }
    }
}

/** 用户只选中了电脑时也可接收任务。跨电脑浏览期间仍待原工作台恢复。 */
private fun RemoteRuntime.retainSelectedChannel(
    request: HostDiscoveryRequest, opened: RemoteRpcChannel, borrowed: RemoteRpcChannel?,
): RemoteRpcChannel? {
    val phone = remotePhone ?: return borrowed
    val active = request.account ?: return borrowed
    if (!request.selectForPhone || !canPublishDiscovery(request)) return borrowed
    phone.select(active, request.host.deviceId)
    if (borrowed == null) publishMainChannel(opened, carriers(opened))
    return opened
}

private suspend fun RemoteRuntime.probeDiscoveryChannel(borrowed: RemoteRpcChannel?): RemoteRpcChannel? {
    if (borrowed == null) return null
    return try {
        borrowed.invoke("harness.transport.describe", JsonValue.JObject(emptyList()))
        borrowed
    } catch (failure: RemoteRpcException) {
        if (!failure.canReplaceProbedChannel()) throw failure
        android.util.Log.w("RemoteRuntime", "DISCOVERY_CHANNEL_NOT_SENT", failure)
        null
    } catch (failure: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        android.util.Log.w("RemoteRuntime", "DISCOVERY_CHANNEL_PROBE_TIMEOUT", failure)
        null
    }
}

private suspend fun RemoteRuntime.prepareTemporaryDiscoveryChannel(previousWorkspace: RemoteWorkspace?) {
    connectionTrace.closeRequested(channel, CloseReason.HOST_DISCOVERY)
    modelSequence.incrementAndGet()
    if (previousWorkspace != null && mutableController.value != null) {
        // 跨宿主发现期间保留原工作台，由本地镜像接管。
        detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
    }
    closeChannelOnly()
}

private class HostDiscoveryCatalog {
    val failures = linkedMapOf<String, String>()
    val agents = mutableListOf<DiscoveredAgent>()
    val workspacesByAgent = linkedMapOf<AgentKey, List<RemoteWorkspace>>()
}

private suspend fun RemoteRuntime.loadHostDiscoveryCatalog(request: HostDiscoveryRequest, channel: RemoteRpcChannel): HostDiscoveryCatalog? {
    val result = HostDiscoveryCatalog()
    val origin = RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin)
    val host = request.host
    for (carrier in carriers(channel)) {
        val agent = AgentKey(origin, channel.scope.accountId, host.deviceId, BackendId(carrier.backend))
        val workspaces = runWorkspaceOperation(onFailure = { failure ->
            currentCoroutineContext().ensureActive()
            result.failures[carrier.backend] = errorCodeOf(failure)
            null
        }) { carrier.workspaces().withHostNames(host.name, carrier.backend) }
        if (!canPublishDiscovery(request)) return null
        if (workspaces == null) continue
        val backendLabel = backendDisplayName(carrier.backend)
        result.agents += DiscoveredAgent(agent, host.name, backendLabel, "${host.name} · $backendLabel", host.online,
            availability = EndpointAvailability.AVAILABLE)
        result.workspacesByAgent[agent] = workspaces
        workspaceHydration.invalidate()?.cancel()
        persistAgentWorkspacesIfCurrent(agent, workspaces)
    }
    return result
}

private fun RemoteRuntime.publishDiscoveredHost(request: HostDiscoveryRequest, catalog: HostDiscoveryCatalog) = synchronized(stateLock) {
    if (!canPublishDiscovery(request)) return@synchronized
    updateLayerStates(
        agentTransform = { current ->
            val merged = (current.agents.filterNot { it.key.hostId == request.host.deviceId } + catalog.agents).distinctBy { it.key }
            request.account?.let { workspaceCatalogCache.saveDiscoveredAgents(it, merged) }
            current.copy(agents = merged, backendFailures = catalog.failures)
        },
        workspaceTransform = { current ->
            cachedWorkspacesByAgent.putAll(catalog.workspacesByAgent)
            val active = current.agentKey
            if (active == null || active.hostId != request.host.deviceId || active.backendId.value in catalog.failures) current
            else current.copy(workspaces = cachedWorkspacesByAgent[active].orEmpty(), catalogPhase = WorkspaceCatalogPhase.READY)
        },
    )
}

private suspend fun RemoteRuntime.restoreAfterDiscovery(request: HostDiscoveryRequest, previousWorkspace: RemoteWorkspace?, ownError: String?) {
    val account = request.account ?: return
    val workspace = previousWorkspace ?: return
    if (workspaceContext.value.activeWorkspace != workspace.endpoint.key || !currentCoroutineContext().isActive ||
        !canPublishDiscovery(request)
    ) return
    val restored = runWorkspaceOperation(onFailure = { failure ->
        currentCoroutineContext().ensureActive()
        android.util.Log.w("RemoteRuntime", "DISCOVERY_WORKSPACE_RESTORE_FAILED", failure)
        false
    }) {
        connectAndUpgradeCurrentWorkspaceLocked(account, workspace, forceFreshChannel = true)
        true
    }
    if (!canPublishDiscovery(request)) return
    if (restored) refreshModels() else {
        updateLayerStates(agentTransform = {
            it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true, reconnectingInPlace = false)
        })
        startBackgroundReconnectLoop(workspace, request.ticket)
    }
    if (ownError != null && agentConnection.value.errorCode == null) {
        updateLayerStates(agentTransform = { it.copy(errorCode = ownError) })
    }
}

internal fun RemoteRuntime.currentWorkspace(account: RemoteActiveAccount?): RemoteWorkspace? {
    val current = workspaceContext.value
    val key = current.activeWorkspace ?: return null
    return current.workspaces.firstOrNull { it.endpoint.key == key }
        ?: account?.let { workspaceCatalogCache.loadSavedSelectionIfMatches(it, key) }
}

internal fun RemoteRuntime.clearAgentSelectionProgress() = updateLayerStates(agentTransform = {
    it.copy(busy = false, switchingAgent = null, reconnectingInPlace = false)
})
