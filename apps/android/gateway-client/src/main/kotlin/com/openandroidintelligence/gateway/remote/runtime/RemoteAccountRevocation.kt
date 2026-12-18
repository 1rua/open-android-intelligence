package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*

internal fun RemoteAccountRuntime.revokeLocal() {
    pushClient.cancel()
    var old = mutableAccount.value
    val closingHost = synchronized(selectionLock) {
        hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
        standbyAwaitingForeground = null
        selectionGeneration.incrementAndGet(); pendingConnect?.cancel(); pendingConnect = null
        resetHostStandby()
        mutableAccount.value = null
        mutableClientFailure.value = null
        mutableState.value = RemoteAccountConnectionState.DISCONNECTED
        publishHost(RemoteHostConnectionState.STOPPED, null)
        host.also { host = null }
    }
    val closingClient = synchronized(selectionLock) {
        val closingSupervisor = detachClientControlLocked()
        clientAvailable.completeExceptionally(RemoteRpcException("CLIENT_CLOSED"))
        clientAvailable = CompletableDeferred()
        client.also { client = null } to closingSupervisor
    }
    mutableHosts.value = emptyList()
    val closingPeers = peers.values.toList()
    api = null
    val preserved = remoteOperation {
        // 冷启动尚未 restore 时仍须清理磁盘活动账号，并先保住升级前唯一的安装密钥。
        if (old == null) old = vault.activeAccount()
        old?.takeIf { installation.existingIdentities() == null }?.let { active ->
            installation.loadOrCreate(
                store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT))?.identity,
                store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST))?.identity,
            )
        }
    }.onFailure { recordRemoteFailure("ACCOUNT_IDENTITY_PRESERVATION_FAILED", it) }.isSuccess
    // 身份保存失败仍须撤权和断开连接。只有撤权落盘且唯一安装密钥已保存，才可清除旧角色。
    val revoked = remoteOperation { vault.revokeActive() }
        .onFailure { recordRemoteFailure("ACCOUNT_REVOCATION_FAILED", it) }.isSuccess
    val closed = remoteOperation {
        closeRemoteConnectionResources(
            { closingHost?.stop(); Unit },
            { closingClient?.first?.close(); Unit },
            { closingClient?.second?.cancel(); Unit },
            *closingPeers.map { peer -> { peerClosed(peer.scope, "CLIENT_CLOSED") } }.toTypedArray(),
            { if (revoked && preserved) old?.let { store.clearAccount(it.origin, it.accountId) } },
        )
    }.onFailure { recordRemoteFailure("ACCOUNT_CLEANUP_FAILED", it) }.isSuccess
    if (false in listOf(revoked, preserved, closed)) throw RemoteRpcException("REMOTE_LOGOUT_INCOMPLETE")
    mutableState.value = RemoteAccountConnectionState.SIGNED_OUT
}

internal fun RemoteAccountRuntime.persistClientTerminal(active: RemoteActiveAccount, code: String) {
    if (mutableAccount.value != active) return
    remoteOperation {
        vault.stopClientUntilLogin(active, code)
        synchronized(selectionLock) {
            if (mutableAccount.value == active) {
                mutableClientFailure.value = RemoteClientFailure(active, code)
                mutableState.value = RemoteAccountConnectionState.DISCONNECTED
                if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
                clientAvailable.completeExceptionally(RemoteRpcException(code))
            }
        }
    }.onFailure {
        recordRemoteFailure("CLIENT_TERMINAL_WRITE_FAILED", it)
        failClosedActive(active)
    }
}
/** 角色围栏与账号级撤销都不可写时，只能立即关闭两个角色，避免内存状态放开未持久化终态。 */
internal fun RemoteAccountRuntime.failClosedActive(active: RemoteActiveAccount) {
    runCatching { vault.failClosed(active) }
    var closingHost: RemoteHostControl? = null
    var closingClient: RemoteSignalService? = null
    var closingClientSupervisor: CompletableJob? = null
    var closingPeers: List<AuthenticatedRemotePeer> = emptyList()
    synchronized(selectionLock) {
        if (mutableAccount.value == active) {
            hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
            standbyAwaitingForeground = null
            selectionGeneration.incrementAndGet()
            pendingConnect?.cancel(); pendingConnect = null
            mutableAccount.value = null
            mutableClientFailure.value = RemoteClientFailure(active, "REMOTE_CREDENTIAL_PERSISTENCE_FAILED")
            mutableState.value = RemoteAccountConnectionState.SIGNED_OUT
            mutableHosts.value = emptyList()
            resetHostStandby()
            publishHost(RemoteHostConnectionState.FAILED,
                RemoteHostFailure(RemoteHostFailureStage.CONTROL, "REMOTE_CREDENTIAL_PERSISTENCE_FAILED"))
            closingHost = host.also { host = null }
            closingClient = client.also { client = null }
            closingClientSupervisor = detachClientControlLocked()
            if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
            clientAvailable.completeExceptionally(RemoteRpcException("REMOTE_CREDENTIAL_PERSISTENCE_FAILED"))
            closingPeers = peers.values.toList()
            api = null
        }
    }
    runCatching {
        closeRemoteConnectionResources(
            { closingClientSupervisor?.cancel(); Unit },
            { closingHost?.stop(); Unit },
            { closingClient?.close(); Unit },
            *closingPeers.map { peer -> { peerClosed(peer.scope, "CLIENT_CLOSED") } }.toTypedArray(),
        )
    }
}

/** 必须在 selectionLock 内调用；返回的 supervisor 由调用方在锁外取消。 */
internal fun RemoteAccountRuntime.detachClientControlLocked(): CompletableJob? {
    clientJob = null
    clientWake.close()
    val closing = clientSupervisor
    clientSupervisor = null
    clientWorker = null
    return closing
}

internal fun RemoteAccountRuntime.requireActive(active: RemoteActiveAccount) {
    check(mutableAccount.value == active) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
    vault.requireCurrent(active)
}
internal fun RemoteAccountRuntime.current(): RemoteActiveAccount = mutableAccount.value?.also(::requireActive) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
internal fun RemoteAccountRuntime.rejectRole(active: RemoteActiveAccount, role: RemoteRole, code: String) {
    if (role == RemoteRole.CLIENT) {
        persistClientTerminal(active, code)
        synchronized(selectionLock) { client.takeIf { mutableAccount.value == active } }?.credentialRejected(code)
    } else {
        val failure = RemoteHostFailure(RemoteHostFailureStage.CREDENTIAL, code)
        if (hostTerminal(active, failure, persist = true) == RemoteTerminalPersistence.FAILED_CLOSED) {
            throw RemoteRpcException("REMOTE_CREDENTIAL_PERSISTENCE_FAILED")
        }
        synchronized(selectionLock) { host.takeIf { mutableAccount.value == active } }?.credentialRejected(code)
    }
}
