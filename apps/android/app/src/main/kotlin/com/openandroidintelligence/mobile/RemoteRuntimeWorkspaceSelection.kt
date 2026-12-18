package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal suspend fun RemoteRuntime.selectWorkspaceLocked(
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
) {
    val targetAgent = AgentKey.fromEndpointKey(workspace.endpoint.key)
    if (agentConnection.value.activeAgent != targetAgent) {
        selectAgentLocked(targetAgent, preferredWorkspace = workspace, initialThreadId = initialThreadId, ticket = ticket)
        return
    }
    val account = agentConnection.value.account ?: accountRuntime.account.value
    if (account == null) {
        fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
        return
    }
    if (resumeCurrentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)) return
    switchSameAgentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)
}

private suspend fun RemoteRuntime.resumeCurrentWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
): Boolean {
    if (workspaceContext.value.activeWorkspace != workspace.endpoint.key) return false
    val activeController = controller.value ?: return false
    if (hotRepository?.isOnline == true) {
        updateLayerStates(agentTransform = { it.withConnectedWorkspace() })
        initialThreadId?.let(activeController::openThread)
    } else {
        launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
    }
    return true
}

private suspend fun RemoteRuntime.switchSameAgentWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
    ticket: Long,
    lossEpochAtStart: Long,
) {
    updateLayerStates(
        agentTransform = { it.copy(busy = true, reconnectingInPlace = false, errorCode = null) },
        workspaceTransform = { it.copy(models = null, modelBusy = false) },
    )
    try {
        runWorkspaceOperation(onFailure = { failure ->
            if (switchGeneration.get() != ticket) return
            val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
            if (terminal != null) handleAuthRevoked(terminal) else fail(failure)
        }) {
            if (reuseOnlineWorkspaceLocked(account, workspace, initialThreadId)) return
            switchOfflineWorkspaceOnlyLocked(workspace, initialThreadId)
            launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
        }
    } finally {
        withContext(NonCancellable) {
            if (switchGeneration.get() == ticket) updateLayerStates(agentTransform = { it.copy(busy = false) })
        }
    }
}

private suspend fun RemoteRuntime.reuseOnlineWorkspaceLocked(
    account: RemoteActiveAccount,
    workspace: RemoteWorkspace,
    initialThreadId: String?,
): Boolean {
    val key = workspace.endpoint.key
    val reusableChannel = channel?.takeIf {
        it.scope.hostDeviceId == key.hostId && it.scope.accountId == account.accountId &&
            (hotRepository?.isOnline == true || agentConnection.value.phase == AgentConnectionPhase.CONNECTED)
    } ?: return false
    val reusableCarrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
        ?: carriers(reusableChannel).firstOrNull { it.backend == key.backendId.value } ?: return false
    val resolved = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key } ?: workspace
    switchWorkspaceControllerLocked(account, reusableChannel, reusableCarrier, resolved, initialThreadId)
    updateLayerStates(
        agentTransform = { it.withConnectedWorkspace(busy = false) },
        workspaceTransform = { current ->
            val workspaces = if (current.containsWorkspace(key)) current.workspaces else current.workspaces + resolved
            current.copy(agentKey = AgentKey.fromEndpointKey(key), workspaces = workspaces, activeWorkspace = key)
        },
    )
    controller.value?.let { refreshModels(it.state.value.activeThreadId) }
    hydrateWorkspaces(force = false)
    return true
}

internal fun RemoteRuntime.runtimeCreateSessionInWorkspace(workspace: RemoteWorkspace): Job {
    val activeKey = workspaceContext.value.activeWorkspace
    if (activeKey == workspace.endpoint.key) {
        controller.value?.createThread()
        return CompletableDeferred(Unit)
    }
    return scope.launch {
        selectWorkspace(workspace).join()
        if (workspaceContext.value.activeWorkspace == workspace.endpoint.key) {
            controller.value?.createThread()
        }
    }
}
