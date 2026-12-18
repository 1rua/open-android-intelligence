package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault.Companion.RETRYABLE_HOST_REGISTRATION_ERRORS
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*

/** 首次 Host 注册的网络失败只做有界退避，网络回调通过同一入口唤醒，不能叠加任务。 */
internal fun RemoteAccountRuntime.scheduleHostRegistrationRecovery(active: RemoteActiveAccount) {
    synchronized(selectionLock) {
        if (mutableAccount.value != active) return
        if (standbyAwaitingForeground == active || mutableClientFailure.value != null) return
        val failure = mutableHostFailure.value
        if (failure?.stage != RemoteHostFailureStage.REGISTRATION || failure.code !in hostRegistrationCredentialRetryCodes) return
        if (hostRegistrationRecoveryJob?.isActive == true) {
            if (hostRegistrationRecoveryEpoch == active) {
                hostRegistrationWake.trySend(Unit)
                return
            }
            hostRegistrationRecoveryJob?.cancel()
        }
        while (hostRegistrationWake.tryReceive().isSuccess) Unit
        val owner = scope.launch(start = CoroutineStart.LAZY) {
            recoverOwnedHost(active)
        }
        hostRegistrationRecoveryJob = owner
        hostRegistrationRecoveryEpoch = active
        owner.start()
    }
}
private suspend fun RemoteAccountRuntime.recoverOwnedHost(active: RemoteActiveAccount) {
    val runningJob = currentCoroutineContext()[Job]
    try {
        remoteOperation { retryRegistration(active) }.onFailure {
            recordRemoteFailure("HOST_REGISTRATION_FAILED", it)
            if (isCurrentAccount(active)) stopHostRegistrationRecovery(active, "REMOTE_CREDENTIAL_MISSING")
        }
    } finally {
        synchronized(selectionLock) {
            if (hostRegistrationRecoveryJob === runningJob) {
                hostRegistrationRecoveryJob = null
                hostRegistrationRecoveryEpoch = null
            }
        }
    }
}

private suspend fun RemoteAccountRuntime.retryRegistration(active: RemoteActiveAccount) {
    var retry = 1_000L
    var pendingCommit: RemoteRoleCredential? = null
    while (currentCoroutineContext().isActive) {
        currentCoroutineContext().ensureActive()
        val outcome = pendingCommit?.let { commitOwnedHostRegistration(active, it) }
            ?: attemptOwnedHostRegistration(active)
        when (outcome) {
            HostRegistrationAttempt.Done -> return
            is HostRegistrationAttempt.Stop -> {
                stopHostRegistrationRecovery(active, outcome.code)
                return
            }
            is HostRegistrationAttempt.Retry -> {
                pendingCommit = outcome.pendingCommit
                publishHostRegistrationFailure(active, outcome.code)
                withTimeoutOrNull(retry) { hostRegistrationWake.receive() }
                retry = (retry * 2).coerceAtMost(30_000L)
            }
        }
    }
}

private fun RemoteAccountRuntime.hostRegistrationAccountBlocked(active: RemoteActiveAccount): HostRegistrationAttempt? = try {
    requireActive(active)
    null
} catch (failure: RemoteIdentityLockedException) {
    recordRemoteFailure("HOST_AUTH_LOCKED", failure)
    HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: IllegalStateException) {
    recordRemoteFailure("HOST_ACCOUNT_RETIRED", failure)
    HostRegistrationAttempt.Done
}

private fun RemoteAccountRuntime.registrationBlocked(active: RemoteActiveAccount): HostRegistrationAttempt? {
    hostRegistrationAccountBlocked(active)?.let { return it }
    if (standbyAwaitingForeground == active || mutableClientFailure.value != null) return HostRegistrationAttempt.Done
    val failures = remoteOperation { vault.roleFailures(active) }.getOrElse { error ->
        hostRegistrationAccountBlocked(active)?.let { return it }
        return if (error is RemoteIdentityLockedException) HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
        else HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
    }
    if (!failures.permitsRecovery()) return HostRegistrationAttempt.Done
    storedHostRegistrationBlock(active)?.let { return HostRegistrationAttempt.Stop(it) }
    return null
}

private fun RemoteCredentialVault.RoleFailures.permitsRecovery() =
    hostRegistration in RETRYABLE_HOST_REGISTRATION_ERRORS && hostStop == null && clientRegistration == null && clientStop == null

private suspend fun RemoteAccountRuntime.attemptOwnedHostRegistration(active: RemoteActiveAccount): HostRegistrationAttempt {
    registrationBlocked(active)?.let { return it }
    val server = api ?: return HostRegistrationAttempt.Done
    val client = remoteOperation { credentials.load(active, RemoteRole.CLIENT) }.getOrElse {
        return clientRegistrationFailure(active, it)
    }
    hostRegistrationAccountBlocked(active)?.let { return it }
    currentCoroutineContext().ensureActive()
    val identity = remoteOperation { installation.loadOrCreate(client.identity, null).host }.getOrElse { error ->
        hostRegistrationAccountBlocked(active)?.let { return it }
        return hostIdentityFailure(error)
    }
    storedHostRegistrationBlock(active)?.let { return HostRegistrationAttempt.Stop(it) }
    val hostScope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST)
    // 本次尝试发起前排空更早的唤醒信号；请求飞行期间新到达的网络事件仍可唤醒下次重试。
    while (hostRegistrationWake.tryReceive().isSuccess) Unit
    val issued = remoteOperation {
        // 网络请求不持有 lifecycle 锁；提交前由 vault 的活动账号与 epoch 共同校验迟到结果。
        try {
            server.registerOwnedHost(hostScope, identity, client.tokens.accessToken)
        } catch (authorization: RemoteRpcException) {
            if (authorization.code !in clientReauthorizationCodes) throw authorization
            // 与 Host 控制连接相同：只按既有存储规则续期一次，连续拒绝转为持久终态。
            val refreshed = credentials.load(active, RemoteRole.CLIENT, client.tokens.accessToken)
            server.registerOwnedHost(hostScope, identity, refreshed.tokens.accessToken)
        }
    }.getOrElse { failure -> return issuanceFailure(active, failure) }
    return commitOwnedHostRegistration(active, issued)
}

private fun hostIdentityFailure(error: Throwable) = when (error) {
    is RemoteIdentityLockedException -> HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
    is RemoteIdentityCorruptedException -> HostRegistrationAttempt.Stop("REMOTE_IDENTITY_CORRUPTED")
    else -> HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
}

private fun RemoteAccountRuntime.clientRegistrationFailure(active: RemoteActiveAccount, error: Throwable): HostRegistrationAttempt {
    hostRegistrationAccountBlocked(active)?.let { return it }
    // Client 密钥暂锁属于可恢复暂态，不得落盘为 Host 永久缺票终态。
    if (error is RemoteIdentityLockedException) return HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
    val code = when (error) {
        is RemoteIdentityCorruptedException -> "REMOTE_IDENTITY_CORRUPTED"
        is RemoteRpcException -> error.code
        else -> null
    }
    if (code in hostRegistrationCredentialRetryCodes) return HostRegistrationAttempt.Retry(requireNotNull(code))
    // 客户端已落盘终态时不再叠加覆盖 Host 终态；其余不可恢复缺票停止 Host 补偿。
    return if (runCatching { vault.roleFailures(active).clientStop }.getOrNull() == null) {
        HostRegistrationAttempt.Stop(code ?: "REMOTE_CREDENTIAL_MISSING")
    } else HostRegistrationAttempt.Done
}

private fun RemoteAccountRuntime.issuanceFailure(active: RemoteActiveAccount, failure: Throwable): HostRegistrationAttempt {
    hostRegistrationAccountBlocked(active)?.let { return it }
    return when (failure) {
        is RemoteIdentityLockedException -> HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
        is RemoteIdentityCorruptedException -> HostRegistrationAttempt.Stop("REMOTE_IDENTITY_CORRUPTED")
        is RemoteRpcException -> {
            if (failure.code in hostRegistrationCredentialRetryCodes) HostRegistrationAttempt.Retry(failure.code)
            else HostRegistrationAttempt.Stop(failure.code)
        }
        else -> HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
    }
}

private suspend fun RemoteAccountRuntime.commitOwnedHostRegistration(active: RemoteActiveAccount, issued: RemoteRoleCredential): HostRegistrationAttempt {
    if (mutableAccount.value != active) return HostRegistrationAttempt.Done
    val server = api ?: return HostRegistrationAttempt.Done
    val hostScope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST)
    currentCoroutineContext().ensureActive()
    return when (vault.completeHostRegistration(active, issued)) {
        RemoteCredentialVault.HostRegistrationCommitResult.Committed -> {
            publishRegisteredHost(active, server, hostScope)
            HostRegistrationAttempt.Done
        }
        RemoteCredentialVault.HostRegistrationCommitResult.ExistingHostConflict ->
            HostRegistrationAttempt.Stop(storedHostRegistrationBlock(active) ?: OLD_HOST_REGISTRATION_CONFLICT)
        RemoteCredentialVault.HostRegistrationCommitResult.IdentityConflict ->
            HostRegistrationAttempt.Stop(OLD_HOST_REGISTRATION_CONFLICT)
        RemoteCredentialVault.HostRegistrationCommitResult.CredentialsLocked ->
            // 服务端已完成注册。解锁后提交原响应，避免重复发起注册。
            HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED", pendingCommit = issued)
        RemoteCredentialVault.HostRegistrationCommitResult.NotEligible -> HostRegistrationAttempt.Done
    }
}

private fun RemoteAccountRuntime.publishRegisteredHost(active: RemoteActiveAccount, server: RemoteServerApi, hostScope: RemoteIdentityScope) {
    // 与 revokeLocal/importPairing 共用 selectionLock，闭合解除撤销标记与注销/配对之间的 TOCTOU 窗口。
    val readyToStart = synchronized(selectionLock) {
        if (!isCurrentAccount(active)) false else {
            store.restoreCommitted(hostScope)
            true
        }
    }
    if (readyToStart) {
        android.util.Log.i(RemoteHostControl.TAG, "REGISTERED")
        startHost(active, server)
    }
}

private fun RemoteAccountRuntime.storedHostRegistrationBlock(active: RemoteActiveAccount): String? {
    val receipt = store.readStoredRole(active, RemoteRole.HOST)
    return when {
        receipt.first != null -> OLD_HOST_REGISTRATION_CONFLICT
        receipt.second != null -> receipt.second
        else -> null
    }
}
private fun RemoteAccountRuntime.isCurrentAccount(active: RemoteActiveAccount): Boolean =
    mutableAccount.value == active && runCatching { vault.requireCurrent(active) }.isSuccess
private fun RemoteAccountRuntime.stopHostRegistrationRecovery(active: RemoteActiveAccount, code: String) {
    if (!isCurrentAccount(active)) return
    val safe = safeRoleErrorCode(code, "CONTROL_CONNECTION_FAILED")
    remoteOperation { vault.stopHostUntilLogin(active, RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, safe)) }
        .onFailure { recordRemoteFailure("HOST_TERMINAL_WRITE_FAILED", it); failClosedActive(active); return }
    publishHostRegistrationFailure(active, safe)
}
private fun RemoteAccountRuntime.publishHostRegistrationFailure(active: RemoteActiveAccount, code: String) {
    synchronized(selectionLock) {
        if (mutableAccount.value != active) return
        val current = mutableHostFailure.value
        if (current?.stage == RemoteHostFailureStage.REGISTRATION && current.code == code) return
        publishHost(RemoteHostConnectionState.FAILED, RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, code))
    }
}
internal fun RemoteAccountRuntime.startHost(active: RemoteActiveAccount, server: RemoteServerApi) {
    val handler = hostHandler ?: return
    synchronized(selectionLock) {
        requireActive(active)
        if (host != null) return
        hostStandbyPolicy.publish(active.takeIf(hostStandbyPolicy::hasStoredStandby))
        if (!hostStandbyPolicy.mayRun(active)) return
        val owner = createHostControl(active, server, handler)
        host = owner
        mutableHostStandby.value = true
        owner.start()
    }
}

internal suspend fun RemoteAccountRuntime.stopIdleHost(active: RemoteActiveAccount) {
    val closing = synchronized(selectionLock) {
        if (mutableAccount.value != active || hostStandbyPolicy.mayRun(active) || host == null) return
        host.also {
            host = null
            mutableHostStandby.value = false
            if (mutableHostState.value != RemoteHostConnectionState.FAILED) publishHost(RemoteHostConnectionState.STOPPED, null)
        }
    }
    closing?.stopAndAwaitCleanup()
}

internal fun RemoteAccountRuntime.resetHostStandby() {
    mutableHostStandby.value = false
    hostStandbyPolicy.serviceActive = false
    hostStandbyPolicy.publish(null)
}

private fun RemoteAccountRuntime.requireHostWork(active: RemoteActiveAccount) {
    if (!hostStandbyPolicy.mayRun(active)) throw RemoteRpcException("CLIENT_CLOSED")
    requireActive(active)
}

private fun RemoteAccountRuntime.createHostControl(active: RemoteActiveAccount, server: RemoteServerApi, handler: RemoteRpcHostHandler) =
    createAccountHostControl(
        context, scope, server, active, handler, reconnectPolicy, reconnectRandom,
        requireCurrent = { requireHostWork(active) }, credential = { credentials.load(active, RemoteRole.HOST, it) },
        authorize = { id, role -> credentials.authorize(active, RemoteRole.HOST, id, role) },
        onPeer = { peer -> synchronized(selectionLock) { requireHostWork(active); peers.register(peer) } },
        onPeerClosed = ::peerClosed, iceServers = { id ->
            credentials.read(active, RemoteRole.HOST) { api, token -> api.iceServers(token, id) }
        },
        onTerminal = { failure, requiresLogin -> hostTerminal(active, failure, requiresLogin) },
        publish = { source, state, failure -> synchronized(selectionLock) {
            if (mutableAccount.value == active && host === source) publishHost(state, failure)
        } },
    )

internal fun RemoteAccountRuntime.hostTerminal(active: RemoteActiveAccount, failure: RemoteHostFailure, persist: Boolean): RemoteTerminalPersistence {
    synchronized(selectionLock) { if (mutableAccount.value == active) resetHostStandby() }
    return persistHostTerminal(vault, active, failure, persist, ::failClosedActive)
}

internal fun RemoteAccountRuntime.publishHost(state: RemoteHostConnectionState, failure: RemoteHostFailure?) =
    publishHostControlState(mutableHostState, mutableHostFailure, state, failure)
