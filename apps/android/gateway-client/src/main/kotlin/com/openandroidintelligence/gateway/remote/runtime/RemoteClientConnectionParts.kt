package com.openandroidintelligence.gateway.remote.runtime

import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityCorruptedException
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemotePeerPin
import com.openandroidintelligence.gateway.remote.identity.RemotePeerPinMismatchException
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.network.RemoteAuthorizedPeer
import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Client 的前台启动判定；暂锁、终态与缺凭据的优先级只在这里维护。 */
internal fun clientRoleError(
    failures: RemoteCredentialVault.RoleFailures,
    client: Pair<RemoteRoleCredential?, String?>,
): String? = failures.clientStop ?: when {
    client.first != null -> null
    client.second == "REMOTE_IDENTITY_LOCKED" -> failures.clientRegistration
    else -> client.second ?: failures.clientRegistration ?: "REMOTE_CREDENTIAL_MISSING"
}
internal fun RemoteIdentityStore.readStoredRole(active: RemoteActiveAccount, role: RemoteRole): Pair<RemoteRoleCredential?, String?> = try {
    load(RemoteIdentityScope(active.origin, active.accountId, role)) to null
} catch (failure: RemoteIdentityLockedException) {
    null to requireNotNull(failure.message)
} catch (failure: RemoteIdentityCorruptedException) {
    null to requireNotNull(failure.message)
}

/** 仅在仍持有选择代际时交付普通 Client 的候选通道。 */
internal suspend fun connectAuthorizedClientTunnel(
    peer: RemoteAuthorizedPeer,
    service: RemoteSignalService,
    requireSelection: () -> Unit,
    onClosed: (RemoteRpcConnectionScope, String) -> Unit,
): RemoteRpcChannel {
    var channel: RemoteRpcChannel? = null
    var handedOff = false
    try {
        val opened = service.connect(peer).also { channel = it }
        currentCoroutineContext().ensureActive(); requireSelection()
        val described = opened.withRemoteCapabilities()
        currentCoroutineContext().ensureActive(); requireSelection()
        val selected = object : RemoteRpcChannel by described {
            override suspend fun close() {
                try {
                    opened.close()
                } finally {
                    onClosed(opened.scope, "CLIENT_CLOSED")
                }
            }
        }
        handedOff = true
        return selected
    } finally {
        if (!handedOff) channel?.close()
    }
}

/** 经当前账号校验后固定授权对端公钥，保留原有钥匙更换保护。 */
internal suspend fun RemoteCredentialVault.bindAuthorizedPeer(
    store: RemoteIdentityStore, active: RemoteActiveAccount, localRole: RemoteRole,
    id: String, expectedRole: RemoteRole, descriptor: RemoteAuthorizedPeer, requireActive: () -> Unit,
) {
    if (descriptor.role != expectedRole || descriptor.device.deviceId != id) throw RemoteRpcException("MEMBERSHIP_REQUIRED")
    val identityScope = RemoteIdentityScope(active.origin, active.accountId, localRole)
    credentialTransaction {
        requireActive()
        val current = store.load(identityScope) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
        val pin = RemotePeerPin(expectedRole, RemoteDeviceId(id), descriptor.publicKey)
        val updated = try { current.pin(pin) } catch (failure: RemotePeerPinMismatchException) {
            Log.w("RemoteAccountRuntime", failure.javaClass.simpleName)
            throw RemoteRpcException("PEER_IDENTITY_MISMATCH")
        }
        if (updated !== current) store.save(identityScope, updated)
    }
}

internal val clientReauthorizationCodes = setOf("TOKEN_EXPIRED", "AUTH_INVALID")
internal fun safeClientErrorCode(code: String, fallback: String) =
    if (code == "CLIENT_CLOSED") code else safeRoleErrorCode(code, fallback)

enum class RemoteAccountConnectionState { SIGNED_OUT, READY, CONNECTING, CONNECTED, DISCONNECTED }
enum class RemoteHostConnectionState { STOPPED, CONNECTING, ONLINE, FAILED }

internal fun clientTunnelClosure(connection: RemoteRpcConnectionScope, code: String) =
    RemoteDataConnectionClosure(connection, safeRoleErrorCode(code, "TRANSPORT_CLOSED"))

internal enum class ClientControlRetirement(val phase: RemoteAccountConnectionState, val requestCode: String, val cleanupCode: String) {
    IDLE(RemoteAccountConnectionState.DISCONNECTED, "CLIENT_CLOSED", "CLIENT_IDLE_CLOSE_FAILED"),
    FORCED(RemoteAccountConnectionState.CONNECTING, "CONNECTION_REPLACED", "CLIENT_FORCED_RECONNECT_CLOSE_FAILED"),
}

internal fun CoroutineScope.retireClientControl(
    signal: RemoteSignalService?, supervisor: Job?, reason: ClientControlRetirement,
    finished: (Job, Boolean) -> Unit,
) = launch(start = CoroutineStart.LAZY) {
    try {
        withContext(NonCancellable) {
            supervisor?.cancelAndJoin()
            try {
                signal?.closeAndAwaitCleanup()
            } catch (failure: RemoteRpcException) {
                if (failure.code != "CONNECTION_CLEANUP_FAILED") throw failure
                Log.w("RemoteAccountRuntime", reason.cleanupCode)
            }
        }
    } finally {
        finished(coroutineContext.job, isActive)
    }
}
