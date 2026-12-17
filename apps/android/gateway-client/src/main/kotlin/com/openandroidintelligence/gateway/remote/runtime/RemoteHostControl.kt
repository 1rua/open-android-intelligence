package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityCorruptedException
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault.Companion.RETRYABLE_HOST_REGISTRATION_ERRORS
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteAuthorizedPeer
import com.openandroidintelligence.gateway.remote.network.RemoteIceServer
import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.random.Random

/** 诊断仅记录故障阶段和固定错误码。 */
enum class RemoteHostFailureStage { REGISTRATION, CREDENTIAL, CONTROL }
data class RemoteHostFailure(val stage: RemoteHostFailureStage, val code: String)
internal enum class RemoteTerminalPersistence { PERSISTED, FAILED_CLOSED }

internal val hostRegistrationCredentialRetryCodes = RETRYABLE_HOST_REGISTRATION_ERRORS + setOf(
    "REMOTE_REFRESH_FAILED", "REMOTE_REFRESH_CONFLICT", "REMOTE_IDENTITY_LOCKED",
)
internal const val OLD_HOST_REGISTRATION_CONFLICT = "REMOTE_HOST_REGISTRATION_CONFLICT"

internal sealed interface HostRegistrationAttempt {
    data object Done : HostRegistrationAttempt
    data class Retry(val code: String, val pendingCommit: RemoteRoleCredential? = null) : HostRegistrationAttempt
    data class Stop(val code: String) : HostRegistrationAttempt
}

internal fun createAccountHostControl(
    context: Context, scope: CoroutineScope, server: RemoteServerApi, active: RemoteActiveAccount,
    handler: RemoteRpcHostHandler, policy: RemoteReconnectPolicy, random: () -> Double,
    requireCurrent: () -> Unit, credential: suspend (String?) -> RemoteRoleCredential,
    authorize: suspend (String, RemoteRole) -> RemoteAuthorizedPeer, onPeer: (AuthenticatedRemotePeer) -> Unit,
    onPeerClosed: (RemoteRpcConnectionScope, String) -> Unit, iceServers: suspend (String) -> List<RemoteIceServer>,
    onTerminal: (RemoteHostFailure, Boolean) -> RemoteTerminalPersistence,
    publish: (RemoteHostControl, RemoteHostConnectionState, RemoteHostFailure?) -> Unit,
): RemoteHostControl {
    lateinit var owner: RemoteHostControl
    owner = RemoteHostControl(
        scope, credential = { rejected -> requireCurrent(); credential(rejected) },
        connect = { ticket, closed ->
            RemoteSignalService(context, scope, server, RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST),
                ticket, requireCurrent, authorize, handler, onAuthenticatedPeer = onPeer,
                onPeerClosed = onPeerClosed, onClosed = closed, iceServers = iceServers)
        },
        onTerminal = onTerminal, publish = { state, failure -> publish(owner, state, failure) },
        reconnectPolicy = policy, reconnectRandom = random,
    )
    return owner
}

internal fun persistHostTerminal(
    vault: RemoteCredentialVault, active: RemoteActiveAccount, failure: RemoteHostFailure, persist: Boolean,
    failClosed: (RemoteActiveAccount) -> Unit,
): RemoteTerminalPersistence {
    if (!persist) return RemoteTerminalPersistence.PERSISTED
    fun failed(cause: Exception): RemoteTerminalPersistence {
        Log.w(RemoteHostControl.TAG, "HOST_TERMINAL_FAILED ${cause.javaClass.simpleName}")
        failClosed(active)
        return RemoteTerminalPersistence.FAILED_CLOSED
    }
    return try {
        vault.stopHostUntilLogin(active, failure)
        RemoteTerminalPersistence.PERSISTED
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (cause: IllegalStateException) {
        failed(cause)
    } catch (cause: IOException) {
        failed(cause)
    } catch (cause: SecurityException) {
        failed(cause)
    }
}

internal fun publishHostControlState(
    stateFlow: MutableStateFlow<RemoteHostConnectionState>, failureFlow: MutableStateFlow<RemoteHostFailure?>,
    state: RemoteHostConnectionState, failure: RemoteHostFailure?,
) {
    failureFlow.value = failure
    stateFlow.value = state
    if (failure != null) Log.w(RemoteHostControl.TAG, "${failure.stage} ${failure.code}")
    else Log.i(RemoteHostControl.TAG, state.name)
}

/** 一个已获授权的 Host 角色拥有一个保持任务。每轮从凭据仓库重新取票，旧隧道随旧连接关闭。 */
internal class RemoteHostControl(
    scope: CoroutineScope,
    private val credential: suspend (rejectedToken: String?) -> RemoteRoleCredential,
    private val connect: (RemoteRoleCredential, (String) -> Unit) -> RemoteSignalService,
    private val onTerminal: (RemoteHostFailure, Boolean) -> RemoteTerminalPersistence,
    private val publish: (RemoteHostConnectionState, RemoteHostFailure?) -> Unit,
    private val reconnectPolicy: RemoteReconnectPolicy = RemoteReconnectPolicy(),
    private val reconnectRandom: () -> Double = { Random.nextDouble() },
) {
    private val retryNow = RemoteReconnectSignal()
    private val supervisor = SupervisorJob(scope.coroutineContext[Job])
    private val worker = CoroutineScope(scope.coroutineContext + supervisor)
    private val lock = Any()
    private var socket: RemoteSignalService? = null
    private var stopped = false
    private val job = worker.launch(start = CoroutineStart.LAZY) { maintain() }

    fun start() { job.start() }
    fun wake() { retryNow.wake() }
    fun credentialRejected(code: String) = synchronized(lock) { socket }?.credentialRejected(code)
    fun stop() {
        val closing = synchronized(lock) {
            stopped = true
            socket.also { socket = null }
        }
        job.cancel()
        retryNow.close()
        supervisor.cancel()
        releaseSignal(closing)
    }

    /** 先前待命任务处理完已收到的授权终态，才允许同一账号重新创建 Host。 */
    suspend fun stopAndAwaitCleanup() {
        stop()
        job.join()
    }

    private fun recordCancelledTerminal(service: RemoteSignalService?, refreshed: Boolean) {
        if (service == null) return
        try {
            releaseSignal(service)
        } finally {
            persistCancelledTerminal(service, refreshed)
        }
    }

    private fun persistCancelledTerminal(service: RemoteSignalService, refreshed: Boolean) {
        val code = service.closeCode ?: return
        if (code !in authorizationStops || code in clientReauthorizationCodes && !refreshed) return
        onTerminal(RemoteHostFailure(RemoteHostFailureStage.CONTROL, code), true)
    }

    private class Retry {
        var attempt = 0
        var rejectedToken: String? = null
        var refreshed = false
        var usedToken: String? = null
    }

    private suspend fun maintain() {
        val retry = Retry()
        while (currentCoroutineContext().isActive) {
            val failure = connectOnce(retry)
            // 服务端可先于本机时钟判票失效。只轮换本轮的票一次，连续拒绝交回本机登录处理。
            if (failure.stage == RemoteHostFailureStage.CONTROL && failure.code in clientReauthorizationCodes && !retry.refreshed) {
                retry.rejectedToken = retry.usedToken
            } else if (failure.code in remoteTerminalControlCodes) {
                publishTerminal(failure)
                return
            }
            publish(RemoteHostConnectionState.FAILED, failure)
            retryNow.await(reconnectPolicy.delayMs(retry.attempt++, reconnectRandom))
        }
    }

    private suspend fun connectOnce(retry: Retry): RemoteHostFailure {
        var service: RemoteSignalService? = null
        var stage = RemoteHostFailureStage.CREDENTIAL
        try {
            publish(RemoteHostConnectionState.CONNECTING, null)
            val ticket = credential(retry.rejectedToken)
            retry.usedToken = ticket.tokens.accessToken
            if (retry.rejectedToken != null) retry.refreshed = true
            retry.rejectedToken = null
            currentCoroutineContext().ensureActive()
            stage = RemoteHostFailureStage.CONTROL
            val ended = CompletableDeferred<String>()
            val current = synchronized(lock) {
                if (stopped) throw CancellationException("CLIENT_CLOSED")
                connect(ticket) { ended.complete(it) }.also { socket = it }
            }
            service = current
            current.startHost()
            if (current.connected) {
                publish(RemoteHostConnectionState.ONLINE, null)
                retry.attempt = 0
                retryNow.clear()
                retry.refreshed = false
            }
            return RemoteHostFailure(stage, safeRoleErrorCode(ended.await(), "CONTROL_CONNECTION_FAILED"))
        } catch (cancelled: CancellationException) {
            recordCancelledTerminal(service, retry.refreshed)
            throw cancelled
        } catch (failure: IllegalStateException) {
            return RemoteHostFailure(stage, classify(failure))
        } catch (failure: IOException) {
            return RemoteHostFailure(stage, classify(failure))
        } catch (failure: IllegalArgumentException) {
            return RemoteHostFailure(stage, classify(failure))
        } catch (failure: SecurityException) {
            // 系统取票或建连受限时沿用原退避。远端明确拒绝仍走授权终态。
            return RemoteHostFailure(stage, classify(failure))
        } finally {
            release(service)
        }
    }

    private fun classify(error: Exception) = when (error) {
        is RemoteIdentityLockedException -> "REMOTE_IDENTITY_LOCKED"
        is RemoteIdentityCorruptedException -> "REMOTE_IDENTITY_CORRUPTED"
        is RemoteRpcException -> safeRoleErrorCode(error.code, "CONTROL_CONNECTION_FAILED")
        else -> "CONTROL_CONNECTION_FAILED"
    }

    private fun publishTerminal(failure: RemoteHostFailure) {
        val persistence = runCatching { onTerminal(failure, failure.code in authorizationStops) }.getOrElse {
            if (it !is Exception || it is CancellationException) throw it
            RemoteTerminalPersistence.FAILED_CLOSED
        }
        // 围栏和账号级失败关闭都不可用时不能把未持久化终态当作可恢复失败继续尝试。
        val published = if (persistence == RemoteTerminalPersistence.FAILED_CLOSED)
            failure.copy(code = "REMOTE_CREDENTIAL_PERSISTENCE_FAILED") else failure
        publish(RemoteHostConnectionState.FAILED, published)
    }

    private suspend fun release(service: RemoteSignalService?) {
        synchronized(lock) { if (socket === service) socket = null }
        withContext(NonCancellable) {
            // 旧 WS/Relay/Noise 清理失败只记录固定分类，不能杀死 Host 保持循环。
            releaseSignal(service)
        }
    }

    private fun releaseSignal(service: RemoteSignalService?) {
        try {
            service?.close()
        } catch (failure: RemoteRpcException) {
            if (failure.code != "CONNECTION_CLEANUP_FAILED") throw failure
            Log.w(TAG, "CONNECTION_CLEANUP_FAILED")
        }
    }

    companion object {
        const val TAG = "OAI-Virtual-Host"
        private val authorizationStops = setOf("CONNECTION_REPLACED", "DEVICE_REVOKED", "TOKEN_REUSED", "TOKEN_EXPIRED", "AUTH_INVALID",
            "REMOTE_CREDENTIAL_PERSISTENCE_FAILED", "REMOTE_REFRESH_PERSISTENCE_FAILED")
    }
}
