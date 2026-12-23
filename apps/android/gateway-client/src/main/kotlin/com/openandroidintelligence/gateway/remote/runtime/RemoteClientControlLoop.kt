package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*

internal fun RemoteAccountRuntime.startClientWhenIdle(
    active: RemoteActiveAccount,
    authorizationVerified: Boolean = false,
) = synchronized(selectionLock) {
    if (clientWorkEnabled && !hasHistoryPrefetchLease) startClient(active, authorizationVerified)
}
/** 账号控制面与 Host 业务隧道分别拥有生命周期；登录后不等待选工作区才上线。 */
private fun RemoteAccountRuntime.startClient(active: RemoteActiveAccount, authorizationVerified: Boolean): Unit = synchronized(selectionLock) {
    if (clientJob?.isCompleted == false || mutableClientFailure.value != null) {
        return@synchronized
    }
    // 冷恢复在同一把锁内已校验授权，避免账号发布后再读盘导致恢复只完成一半。
    if (!authorizationVerified) requireActive(active)
    val worker = clientWorker?.takeIf { clientSupervisor?.isActive == true } ?: run {
        val supervisor = SupervisorJob(scope.coroutineContext[Job])
        clientSupervisor = supervisor
        clientWake = RemoteReconnectSignal()
        CoroutineScope(scope.coroutineContext + supervisor).also { clientWorker = it }
    }
    val retiring = clientControlRestartJob
    val wake = clientWake
    val job = worker.launch(start = CoroutineStart.LAZY) {
        val owner = ClientControlOwner(active, worker, wake, coroutineContext.job)
        maintainClientControl(owner, retiring)
    }
    clientJob = job
    job.start()
    Unit
}

private class ClientControlOwner(
    val account: RemoteActiveAccount,
    val worker: CoroutineScope,
    val wake: RemoteReconnectSignal,
    val job: Job,
) {
    var retryAttempt = 0
    var rejectedToken: String? = null
    var refreshedAfterRejection = false
}

private class ClientControlAttempt {
    var service: RemoteSignalService? = null
    var usedToken: String? = null
    var failureCode: String? = null
}

private fun RemoteAccountRuntime.ownsControl(owner: ClientControlOwner) =
    clientJob === owner.job && mutableAccount.value == owner.account

private suspend fun RemoteAccountRuntime.maintainClientControl(owner: ClientControlOwner, retiring: Job?) {
    try {
        remoteOperation {
            retiring?.join()
            while (currentCoroutineContext().isActive && ownsControl(owner) && mutableClientFailure.value == null) {
                val attempt = ClientControlAttempt()
                try {
                    remoteOperation { openClientControl(owner, attempt) }.onFailure { error ->
                        attempt.failureCode = clientControlFailure(error)
                    }
                } finally {
                    withContext(NonCancellable) { retireAttempt(owner, attempt) }
                }
                if (!ownsControl(owner) || mutableClientFailure.value != null) return
                owner.wake.await(nextClientRetryDelay(owner.retryAttempt++))
            }
        }.onFailure { failure ->
            recordRemoteFailure("CLIENT_RECONNECT_LOOP_RECOVERED", failure)
            synchronized(selectionLock) {
                if (ownsControl(owner) && mutableClientFailure.value == null) {
                    clientJob = null
                    startClientWhenIdle(owner.account)
                }
            }
        }
    } finally {
        synchronized(selectionLock) {
            if (clientJob === owner.job) clientJob = null
        }
    }
}

private fun clientControlFailure(error: Throwable): String = when (error) {
    is RemoteIdentityLockedException -> "REMOTE_IDENTITY_LOCKED"
    is RemoteIdentityCorruptedException -> "REMOTE_IDENTITY_CORRUPTED"
    is RemoteRpcException -> safeClientErrorCode(error.code, "CONTROL_CONNECTION_FAILED")
    else -> "CONTROL_CONNECTION_FAILED"
}

private suspend fun RemoteAccountRuntime.openClientControl(owner: ClientControlOwner, attempt: ClientControlAttempt) {
    val active = owner.account
    val server = api ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
    val credential = credentials.load(active, RemoteRole.CLIENT, owner.rejectedToken)
    attempt.usedToken = credential.tokens.accessToken
    if (owner.rejectedToken != null) owner.refreshedAfterRejection = true
    owner.rejectedToken = null
    val ended = CompletableDeferred<String>()
    val requireCurrentControl = {
        if (!ownsControl(owner) || client !== attempt.service) throw RemoteRpcException("CLIENT_CLOSED")
        requireActive(active)
    }
    val current = RemoteSignalService(context, owner.worker, server,
        RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT), credential,
        requireCurrentControl, { id, role -> credentials.authorize(active, RemoteRole.CLIENT, id, role) },
        onAuthenticatedPeer = { authenticated -> synchronized(selectionLock) {
            requireCurrentControl(); peers.register(authenticated)
        } }, onPeerClosed = ::peerClosed,
        onClosed = { ended.complete(it) },
        onHeartbeat = { attempt.service?.let { source -> presenceQuery.request(active, source) } },
        iceServers = { id -> credentials.read(active, RemoteRole.CLIENT) { api, token -> api.iceServers(token, id) } })
    attempt.service = current
    synchronized(selectionLock) {
        if (!ownsControl(owner)) return
        requireActive(active); client = current
        mutableState.value = RemoteAccountConnectionState.CONNECTING
    }
    current.startClient()
    if (publishClientControl(current, owner, requireCurrentControl)) {
        android.util.Log.d("OAI-Remote-Client", "CONTROL_ONLINE")
        owner.retryAttempt = 0
        owner.wake.clear()
        owner.refreshedAfterRejection = false
        presenceQuery.request(active, current)
    }
    // 握手确认后仍可能立即被接管，按该连接首次关闭原因判断是否重连。
    attempt.failureCode = safeClientErrorCode(ended.await(), "TRANSPORT_CLOSED")
    android.util.Log.d("OAI-Remote-Client", "CONTROL_CLOSED ${attempt.failureCode}")
}

private fun RemoteAccountRuntime.publishClientControl(
    current: RemoteSignalService,
    owner: ClientControlOwner,
    requireCurrentControl: () -> Unit,
): Boolean = synchronized(selectionLock) {
    requireCurrentControl()
    if (!current.connected || mutableClientFailure.value != null) return@synchronized false
    mutableState.value = RemoteAccountConnectionState.CONNECTED
    if (!ownsControl(owner)) return@synchronized false
    clientAvailable.complete(current)
    if (!ownsControl(owner)) return@synchronized false
    mutableClientControlGeneration.value += 1
    true
}

private suspend fun RemoteAccountRuntime.retireAttempt(owner: ClientControlOwner, attempt: ClientControlAttempt) {
    val service = attempt.service
    remoteOperation { service?.closeAndAwaitCleanup() }.onFailure {
        recordRemoteFailure("CLIENT_CONNECTION_CLEANUP_FAILED", it)
    }
    // 取消可能先于握手完成的回调，保留服务端已经确认的关闭原因。
    val code = service?.closeCode?.takeUnless { it == "CLIENT_CLOSED" }
        ?.let { safeClientErrorCode(it, "TRANSPORT_CLOSED") } ?: attempt.failureCode
    val refresh = code in clientReauthorizationCodes && !owner.refreshedAfterRejection && attempt.usedToken != null
    if (code != null && code in remoteTerminalControlCodes && !refresh && mutableClientFailure.value == null) {
        persistClientTerminal(owner.account, code)
    }
    resetDisconnectedClient(owner, service)
    if (refresh) owner.rejectedToken = attempt.usedToken
}

private fun RemoteAccountRuntime.resetDisconnectedClient(owner: ClientControlOwner, service: RemoteSignalService?) {
    synchronized(selectionLock) {
        if (!ownsControl(owner)) return
        if (client === service) client = null
        if (mutableClientFailure.value == null) {
            if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
            mutableState.value = RemoteAccountConnectionState.DISCONNECTED
        }
    }
}

/** 带 ±20% 对称抖动的 1、2、4…30 秒退避；随机源可注入以保证测试确定性。 */
private fun RemoteAccountRuntime.nextClientRetryDelay(attempt: Int): Long = reconnectPolicy.delayMs(attempt, reconnectRandom)

internal fun RemoteAccountRuntime.wakeClientReconnect(forceImmediate: Boolean) {
    if (forceImmediate || mutableState.value != RemoteAccountConnectionState.CONNECTED) {
        clientWake.wake()
    }
}
