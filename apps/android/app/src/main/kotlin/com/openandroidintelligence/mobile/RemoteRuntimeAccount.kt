package com.openandroidintelligence.mobile

import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.CloseReason
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import com.openandroidintelligence.mobile.RemoteRuntime.Registered

internal fun RemoteRuntime.access(connection: RemoteRpcConnectionScope): ControlAccessBinding {
    var discarded: AutoCloseable? = null
    try {
        return synchronized(registrationLock) {
            val peer = accountRuntime.authenticatedPeer(connection.connectionId)
            check(peer.scope == connection && peer.role == RemoteRole.HOST) { "REMOTE_HOST_BINDING_MISMATCH" }
            val active = accountRuntime.account.value ?: error("ACCOUNT_AUTH_REQUIRED")
            check(active.origin == connection.origin && active.accountId == connection.accountId) { "REMOTE_ACCOUNT_BINDING_MISMATCH" }
            fun current() = accountRuntime.account.value == active &&
                runWorkspaceOperation(onFailure = { failure ->
                    android.util.Log.w("RemoteRuntime", "REMOTE_PEER_RECHECK_FAILED:" + failure.javaClass.simpleName)
                    false
                }) { accountRuntime.authenticatedPeer(connection.connectionId) == peer }
            registered[connection]?.let {
                check(it.access.authorizationEpoch == active.epoch) { "REMOTE_AUTHORIZATION_CHANGED" }
                return@synchronized it.access
            }
            val access = ControlAccessBinding(
                RemoteControlPrincipal(
                    ControlOrigin.fromCanonical(connection.origin),
                    connection.accountId,
                    connection.clientDeviceId,
                    connection.hostDeviceId,
                    peer.peerFingerprint,
                    peer.localFingerprint,
                ),
                active.epoch,
                connection.connectionId,
                connection.generation,
            )
            val registration = phone.register(access, ::current)
            if (!current()) {
                discarded = registration
                error("REMOTE_AUTHORIZATION_CHANGED")
            }
            registered[connection] = Registered(access, registration)
            access
        }
    } finally {
        discarded?.close()
    }
}

private suspend fun RemoteRuntime.beginAccountReset(
    authenticate: suspend () -> Boolean,
) = coroutineScope {
    // 账号重置与 Host 发现、会话恢复使用同一把锁，先取消旧请求再交接控制器。
    val accountResetJob = coroutineContext.job
    synchronized(selectionRequestLock) {
        switchGeneration.incrementAndGet()
        activeOperationJob?.cancel()
        reconnectWorker.loop?.cancel()
        activeOperationJob = accountResetJob
        userSelectionJob = accountResetJob
    }
    selection.withLock {
        updateLayerStates(agentTransform = { it.copy(busy = true, errorCode = null) })
        try {
            connectionTrace.closeRequested(channel, CloseReason.ACCOUNT_REPLACED)
            retireAllAndClearController()
            val canRefreshHosts = runWorkspaceOperation(onFailure = { failure ->
                // 登录失败且原授权已撤销时，登录页不能继续展示先前缓存的账号。
                if (!failure.isTrueCancellation() && accountRuntime.account.value == null) {
                    updateLayerStates(agentTransform = { AgentConnectionState(busy = true) },
                        workspaceTransform = { WorkspaceContextState() })
                }
                throw failure
            }) { authenticate() }
            val acc = accountRuntime.account.value
            updateLayerStates(
                agentTransform = {
                    AgentConnectionState(
                        account = acc,
                        busy = true,
                        accountAvatarBase64 = acc?.let(::avatar),
                    )
                },
                workspaceTransform = { WorkspaceContextState() },
            )
            if (canRefreshHosts) {
                refreshHostsInternal()
            }
        } finally {
            updateLayerStates(agentTransform = { it.copy(busy = false) })
        }
    }
}

internal fun RemoteRuntime.runtimeLogin(origin: String, email: String, password: String) = scope.launch {
    loginEntryBridge.cancelLocal()
    runWorkspaceOperation(onFailure = ::fail) {
        beginAccountReset {
            canBrowseRegisteredHosts(accountRuntime.login(origin, email, password))
        }
    }
}

internal suspend fun RemoteRuntime.runtimeCompleteExternalLogin(token: String, loginAttemptId: String) {
    beginAccountReset {
        canBrowseRegisteredHosts(accountRuntime.loginAccountToken("https://dsh.r2049.cn", token, loginAttemptId))
    }
}

/** Client 与 Host 均未取得凭据时账号不会激活，必须把固定登录错误返回给登录页。 */
private fun RemoteRuntime.canBrowseRegisteredHosts(result: RemoteLoginResult): Boolean {
    if (result.client.state == RemoteRoleRegistrationState.FAILED &&
        result.host.state == RemoteRoleRegistrationState.FAILED
    ) {
        val reason = listOfNotNull(result.client.errorCode, result.host.errorCode)
            .firstOrNull { it != "REMOTE_ROLE_REGISTRATION_FAILED" }
        throw RemoteRpcException(reason ?: "REMOTE_ROLE_REGISTRATION_FAILED")
    }
    return result.client.state == RemoteRoleRegistrationState.REGISTERED
}

internal suspend fun RemoteRuntime.runtimeCompletePairing(value: com.openandroidintelligence.gateway.remote.auth.RemotePairingImport, hostId: String) {
    beginAccountReset {
        accountRuntime.importPairing(value)
        false
    }
}

internal fun RemoteRuntime.runtimeRefreshPairedHost(hostId: String) = scope.launch {
    runWorkspaceOperation(onFailure = ::fail) {
        refreshHostsInternal()
        currentCoroutineContext().ensureActive()
        val host = agentConnection.value.hosts.firstOrNull { it.deviceId == hostId } ?: error("PAIRING_DEVICE_CONFLICT")
        discover(host).join()
    }
}

internal fun RemoteRuntime.runtimeDismissConnectionError() {
    updateLayerStates(agentTransform = { it.copy(errorCode = null) })
}

internal fun RemoteRuntime.runtimeRefreshHosts() = scope.launch {
    runWorkspaceOperation(onFailure = ::fail) {
        refreshHostsInternal()
    }
}

internal suspend fun RemoteRuntime.refreshHostsInternal() {
    val active = accountRuntime.account.value ?: return
    val generation = accountRuntime.clientControlGeneration.value
    val devices = accountRuntime.listHosts()
    if (accountRuntime.account.value == active && agentConnection.value.account == active) {
        updateLayerStates(
            agentTransform = { current ->
                if (accountRuntime.clientControlGeneration.value != generation || current.account != active) {
                    return@updateLayerStates current
                }
                current.withHostDirectory(devices).copy(errorCode = null)
            },
        )
    }
}

internal fun AgentConnectionState.withHostDirectory(devices: List<RemoteHostDevice>): AgentConnectionState {
    val onlineById = devices.associate { it.deviceId to it.online }
    return copy(hosts = devices, agents = agents.map { agent ->
        agent.copy(hostOnline = onlineById[agent.key.hostId] ?: agent.hostOnline)
    })
}

internal fun RemoteRuntime.runtimeLogout() = scope.launch {
    connectionTrace.closeRequested(channel, CloseReason.LOGOUT)
    historyPrefetch?.clear()
    mainSessionDiagnostics?.retire(clearSelection = true)
    quickControl.clearQuickControlBinding()
    switchGeneration.incrementAndGet()
    handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
    startupRecoveryJob?.cancel()
    reconnectWorker.stop()
    activeOperationJob?.cancel()
    workspaceHydration.invalidate()?.cancel()
    loginEntryBridge.cancelLocal()
    var failure: Throwable? = null
    runWorkspaceOperation(onFailure = { failure = it }) { accountRuntime.logout() }
    selection.withLock {
        runWorkspaceOperation(onFailure = { failure = it }) { retireAllAndClearController() }
        val retired = synchronized(registrationLock) { registered.values.toList().also { registered.clear() } }
        runWorkspaceOperation(onFailure = { failure = it }) {
            closeRemoteConnectionResources(
                *retired.map { old -> { old.registration.close() } }.toTypedArray(),
                { nativeConversationNotifications.leave() },
            )
        }
        clearCachedWorkspaces()
        acpCarrierFactory.clear()
        coldStartBootstrapped = false
        if (failure == null && accountRuntime.account.value == null) {
            updateLayerStates(
                agentTransform = { AgentConnectionState() },
                workspaceTransform = { WorkspaceContextState() },
            )
        } else {
            updateLayerStates(agentTransform = { it.copy(busy = false, errorCode = "REMOTE_LOGOUT_INCOMPLETE") })
        }
    }
}

internal suspend fun RemoteRuntime.runtimeCloseRuntimeWithoutClearingCacheForTest() {
    switchGeneration.incrementAndGet()
    handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
    startupRecoveryJob?.cancelAndJoin()
    reconnectWorker.stop()?.cancelAndJoin()
    workspaceHydration.invalidate()?.cancelAndJoin()
    activeOperationJob?.cancelAndJoin()
    selection.withLock {
        connectionTrace.closeRequested(channel, CloseReason.RUNTIME_STOPPED)
        retireAllAndClearController()
        val retired = synchronized(registrationLock) { registered.values.toList().also { registered.clear() } }
        closeRemoteConnectionResources(
            *retired.map { old -> { old.registration.close() } }.toTypedArray(),
            { nativeConversationNotifications.leave() },
        )
        coldStartBootstrapped = false
    }
}

internal fun RemoteRuntime.currentWorkspaceClientFailure(): RemoteClientFailure? {
    val active = accountRuntime.account.value
    return accountRuntime.clientFailureSnapshot.value?.takeIf { failure ->
        failure.account == agentConnection.value.account && (active == null || active == failure.account)
    }
}

internal fun RemoteRuntime.workspaceAuthorizationFailure(code: String): String? {
    currentWorkspaceClientFailure()?.let { return it.code }
    // 控制面可以用新访问票恢复，这两类失败要等角色的最终结论。
    return code.takeIf { it != "AUTH_INVALID" && it != "TOKEN_EXPIRED" && isAuthRevokedError(it) }
}

internal suspend fun RemoteRuntime.handleAuthRevoked(code: String) = withContext(NonCancellable) {
    connectionTrace.closeRequested(channel, CloseReason.CLIENT_ROLE_REVOKED)
    switchGeneration.incrementAndGet()
    handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
    reconnectWorker.stop()
    workspaceHydration.invalidate()?.cancel()
    workspaceHydration.clearFreshness()
    runCatching { retireAllAndClearController() }
    updateLayerStates(
        agentTransform = {
            it.copy(
                activeAgent = null,
                activeHostName = null,
                activeAgentName = null,
                browsedHostId = null,
                backendFailures = emptyMap(),
                phase = AgentConnectionPhase.AUTH_REVOKED,
                busy = false,
                reconnectingInPlace = false,
                offlineConfirmed = false,
                switchingAgent = null,
                switchingHostId = null,
                errorCode = code,
            )
        },
        workspaceTransform = { WorkspaceContextState() },
    )
}
