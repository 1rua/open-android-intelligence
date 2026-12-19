package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteRuntime.observeRuntimeState() {
    scope.launch {
        accountRuntime.standbyActive.collect { running ->
            if (running && historyPrefetchLease) historyPrefetch?.yieldToForeground()
            clientActivity.refresh()
        }
    }
    scope.launch {
        accountRuntime.hosts.collect { devices ->
            if (agentConnection.value.account == accountRuntime.account.value) {
                val previousHosts = agentConnection.value.hosts.associateBy { it.deviceId }
                updateLayerStates(agentTransform = { it.withHostDirectory(devices) })
                val activeHostId = agentConnection.value.activeAgent?.hostId
                if (activeHostId != null && devices.firstOrNull { it.deviceId == activeHostId }?.online == true &&
                    previousHosts[activeHostId]?.online != true
                ) {
                    requestImmediateDataReconnect(ReconnectReason.HOST_ONLINE)
                }
            }
        }
    }
    scope.launch {
        accountRuntime.clientControlGeneration.collect { requestImmediateDataReconnect(ReconnectReason.CLIENT_CONTROL_READY) }
    }
    scope.launch {
        accountRuntime.clientFailureSnapshot.collect { failure ->
            if (failure == null) return@collect
            selection.withLock {
                if (currentWorkspaceClientFailure() == failure && workspaceContext.value.activeWorkspace != null) {
                    handleAuthRevoked(failure.code)
                }
            }
        }
    }
    scope.launch {
        accountRuntime.dataConnectionClosures.collect(::handleDataConnectionClosure)
    }
    scope.launch {
        combine(
            nativeConversationNotifications.sessions,
            replyNotifications.enabled,
            replyNotifications.allowed,
        ) { _, _, _ -> Unit }.collect { onConversationWorkChanged() }
    }
}
