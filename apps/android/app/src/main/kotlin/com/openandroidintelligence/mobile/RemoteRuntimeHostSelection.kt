package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal suspend fun RemoteRuntime.switchHostLocked(host: RemoteHostDevice, ticket: Long) {
    updateLayerStates(agentTransform = { it.copy(switchingHostId = host.deviceId, busy = true, errorCode = null) })
    val previousChannel = channel
    var candidate: RemoteRpcChannel? = null
    try {
        runWorkspaceOperation(onFailure = { failure ->
            currentCoroutineContext().ensureActive()
            if (switchGeneration.get() == ticket) fail(failure)
        }) {
            val account = agentConnection.value.account ?: accountRuntime.account.value
                ?: throw RemoteSessionException("ACCOUNT_AUTH_REQUIRED")
            if (!host.online) throw RemoteSessionException("HOST_OFFLINE")
            if (accountRuntime.account.value == null) accountRuntime.restore()
            val opened = obtainOrConnectChannelLocked(host.deviceId, publish = false).also { candidate = it }
            currentCoroutineContext().ensureActive()
            if (switchGeneration.get() != ticket) return
            val (prepared, target) = prepareHostSelection(host, account, opened, ticket)
            selectAgentLocked(target.key, preferredWorkspace = null, initialThreadId = null, ticket = ticket, preparedHost = prepared)
        }
    } finally {
        closeHostSwitchChannel(candidate, previousChannel)
    }
}

private fun RemoteRuntime.prepareHostSelection(
    host: RemoteHostDevice,
    account: RemoteActiveAccount,
    opened: RemoteRpcChannel,
    ticket: Long,
): Pair<PreparedHostSelection, DiscoveredAgent> {
    check(accountRuntime.account.value == account && opened.scope.origin == account.origin &&
        opened.scope.accountId == account.accountId && opened.scope.hostDeviceId == host.deviceId) {
        "REMOTE_CONNECTION_REPLACED"
    }
    val available = if (channel === opened) activeCarriers else carriers(opened)
    val discovered = buildHostDiscoveredAgents(account, host.deviceId, host.name, available)
    updateLayerStates(agentTransform = {
        if (switchGeneration.get() == ticket && accountRuntime.account.value == account) {
            mergeHostAgents(it, account, host.deviceId, discovered)
        } else it
    })
    return PreparedHostSelection(opened, available) to preferredHostAgent(account, host.deviceId, discovered)
}

private fun RemoteRuntime.preferredHostAgent(account: RemoteActiveAccount, hostId: String, discovered: List<DiscoveredAgent>): DiscoveredAgent {
    val currentBackend = agentConnection.value.activeAgent?.backendId
    val rememberedBackend = preferences.getString(lastHostBackendKey(account, hostId), null)
    return discovered.firstOrNull { it.key.backendId == currentBackend }
        ?: discovered.firstOrNull { it.key.backendId.value == rememberedBackend }
        ?: discovered.firstOrNull()
        ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
}

private suspend fun RemoteRuntime.closeHostSwitchChannel(candidate: RemoteRpcChannel?, previous: RemoteRpcChannel?) {
    val abandoned = candidate?.takeUnless { it === channel || it === previous }
    val replaced = previous?.takeIf { candidate === channel && it !== channel }
    withContext(NonCancellable) {
        val closing = abandoned ?: replaced
        connectionTrace.closeRequested(closing, CloseReason.HOST_SWITCH)
        logWorkspaceCleanupFailure("HOST_SWITCH_CHANNEL_CLEANUP_FAILED") { closing?.close() }
    }
}

internal data class PreparedHostSelection(val channel: RemoteRpcChannel, val carriers: List<RemoteSessionCarrier>)

/** 先登记用户选择，再启动协程，避免控制面恢复抢占刚发起的切换。 */
internal fun RemoteRuntime.launchWorkspaceSelection(operation: suspend (Long, Long) -> Unit): Job = synchronized(selectionRequestLock) {
    if (historyPrefetchLease) historyPrefetch?.yieldToForeground()
    val ticket = switchGeneration.incrementAndGet()
    val lossEpochAtStart = networkLossEpoch.get()
    val previousLoop = reconnectWorker.loop
    val previousOp = activeOperationJob
    scope.launch(start = CoroutineStart.LAZY) {
        try {
            previousLoop?.cancel()
            previousOp?.cancel()
            selection.withLock {
                if (switchGeneration.get() != ticket) return@withLock
                consumePendingNetworkLossLocked(lossEpochAtStart)
                operation(ticket, lossEpochAtStart)
            }
        } finally {
            withContext(NonCancellable) {
                if (switchGeneration.get() == ticket) {
                    updateLayerStates(
                        agentTransform = {
                            it.copy(busy = false, switchingAgent = null, switchingHostId = null, reconnectingInPlace = false)
                        },
                    )
                }
            }
        }
    }.also {
        activeOperationJob = it
        userSelectionJob = it
    }
}.also { it.start() }
