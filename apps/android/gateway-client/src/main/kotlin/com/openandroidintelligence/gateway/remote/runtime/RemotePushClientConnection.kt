package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotationResult
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotator
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.RemotePushClientCredentialStore
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemotePeerPin
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteAuthorizedPeer
import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 对独立推送通道的短租约，使用前须核对该通道和账号仍有效。 */
class RemotePushPeerChannel internal constructor(
    val channel: RemoteRpcChannel,
    val peer: AuthenticatedRemotePeer,
    val isCurrent: () -> Boolean,
)

/** 单个推送 Client 顺序访问多个 Host，连接生命周期归目录或投递操作管理。 */
internal class RemotePushClientConnection(
    private val context: Context,
    private val vault: RemoteCredentialVault,
    private val ordinaryIdentities: RemoteIdentityStore,
    private val server: (String) -> RemoteServerApi,
) {
    private val credentials = RemotePushClientCredentialStore(vault)
    private val selection = Mutex()
    private val activeOperation = AtomicReference<Job?>(null)
    private val logger = Logger.getLogger("RemotePushClient")

    fun cancel() { activeOperation.get()?.cancel() }

    suspend fun <T> withHost(
        account: RemoteActiveAccount,
        hostId: String,
        action: suspend (RemotePushPeerChannel) -> T,
    ): T = selection.withLock {
        coroutineScope {
            val job = requireNotNull(coroutineContext[Job])
            activeOperation.set(job)
            try {
                connected(account, hostId, action)
            } catch (failure: RemoteRpcException) {
                logger.warning("REMOTE_PUSH_CHANNEL_FAILED:${failure.pushLogCode()}")
                throw failure
            } finally {
                activeOperation.compareAndSet(job, null)
            }
        }
    }

    private suspend fun <T> CoroutineScope.connected(
        account: RemoteActiveAccount,
        hostId: String,
        action: suspend (RemotePushPeerChannel) -> T,
    ): T {
        val api = server(account.origin)
        val (local, remote) = authorizeHost(account, api, hostId)
        val authenticated = AtomicReference<AuthenticatedRemotePeer?>(null)
        val signal = signal(account, api, local, authenticated)
        return try {
            val channel = signal.connect(remote) {
                // 等待控制握手期间 Host 可能重连；发出连接请求前复核在线版本和已绑定公钥。
                val live = eligibleHost(api, local, hostId)
                if (!live.publicKey.contentEquals(remote.publicKey)) throw RemoteRpcException("PEER_IDENTITY_MISMATCH")
            }.withRemoteCapabilities()
            checkNotNull(authenticated.get()).let { peer ->
                check(peer.scope == channel.scope) { "REMOTE_PUSH_PEER_MISMATCH" }
                val lease = RemotePushPeerChannel(channel, peer) { isCurrent(account, signal, authenticated, peer) }
                check(lease.isCurrent()) { "REMOTE_PUSH_CONNECTION_CHANGED" }
                action(lease)
            }
        } finally {
            withContext(NonCancellable) { closeSignal(signal) }
        }
    }

    private fun isCurrent(
        account: RemoteActiveAccount,
        signal: RemoteSignalService,
        authenticated: AtomicReference<AuthenticatedRemotePeer?>,
        peer: AuthenticatedRemotePeer,
    ): Boolean = signal.connected && authenticated.get() == peer && vault.activeAccount() == account

    private suspend fun closeSignal(signal: RemoteSignalService) {
        try {
            signal.closeAndAwaitCleanup()
        } catch (cancelled: CancellationException) {
            logger.warning("REMOTE_PUSH_CONNECTION_CLEANUP_CANCELLED:${cancelled.javaClass.simpleName}")
            throw cancelled
        } catch (failure: RemoteRpcException) {
            logger.warning("REMOTE_PUSH_CONNECTION_CLEANUP_FAILED:${safeRoleErrorCode(failure.code, "CONNECTION_FAILED")}")
        }
    }

    private fun CoroutineScope.signal(
        account: RemoteActiveAccount,
        api: RemoteServerApi,
        local: RemoteRoleCredential,
        authenticated: AtomicReference<AuthenticatedRemotePeer?>,
    ): RemoteSignalService = RemoteSignalService(
        context, this, api, RemotePushClientCredentialStore.scope(account), local,
        requireCurrent = { coroutineContext.ensureActive(); vault.requireCurrent(account) },
        authorizePeer = { _, _ -> throw RemoteRpcException("REMOTE_PUSH_UNEXPECTED_INCOMING") },
        push = true,
        onAuthenticatedPeer = authenticated::set,
        onPeerClosed = { _, _ -> authenticated.set(null) },
        iceServers = { id -> api.iceServers(local.tokens.accessToken, id) },
    )

    private suspend fun credential(
        account: RemoteActiveAccount,
        api: RemoteServerApi,
        rejectedAccess: String? = null,
    ): RemoteRoleCredential = vault.credentialTransaction {
        vault.requireCurrent(account)
        val stored = credentials.load(account)
        if (stored != null && stored.tokens.accessToken != rejectedAccess && stored.tokens.accessTokenExpiresAt > System.currentTimeMillis() + 30_000) {
            return@credentialTransaction stored
        }
        val scope = RemotePushClientCredentialStore.scope(account)
        val fresh = if (stored == null) provision(account, api, scope) else stored.copy(
            tokens = api.refresh(scope, stored.identity.deviceId.value, stored.tokens.refreshToken),
        )
        credentials.save(account, fresh)
        fresh
    }

    private suspend fun provision(account: RemoteActiveAccount, api: RemoteServerApi, scope: RemoteIdentityScope): RemoteRoleCredential {
        val hostScope = scope.copy(role = RemoteRole.HOST)
        vault.roleFailures(account).hostStop?.let { throw RemoteRpcException(it.code) }
        val identity = credentials.reserveIdentity(account)
        val host = hostCredential(api, hostScope)
        vault.requireCurrent(account)
        return try {
            api.registerOwnedPushClient(scope, identity, host.tokens.accessToken)
        } catch (failure: RemoteRpcException) {
            if (!failure.isAccessTokenRejected()) throw failure
            val refreshed = hostCredential(api, hostScope, forceRefresh = true)
            vault.requireCurrent(account)
            api.registerOwnedPushClient(scope, identity, refreshed.tokens.accessToken)
        }
    }

    private suspend fun hostCredential(api: RemoteServerApi, scope: RemoteIdentityScope, forceRefresh: Boolean = false): RemoteRoleCredential {
        val host = ordinaryIdentities.load(scope) ?: throw RemoteRpcException("REMOTE_PUSH_HOST_AUTH_REQUIRED")
        if (!forceRefresh && host.tokens.accessTokenExpiresAt > System.currentTimeMillis() + 30_000) return host
        return when (val result = RemoteTokenRotator(ordinaryIdentities, api).rotate(scope)) {
            is RemoteTokenRotationResult.Rotated -> result.credential
            is RemoteTokenRotationResult.Failed -> throw RemoteRpcException(result.code)
        }
    }

    private suspend fun authorizeHost(account: RemoteActiveAccount, api: RemoteServerApi, id: String): Pair<RemoteRoleCredential, RemoteAuthorizedPeer> {
        val local = credential(account, api)
        return try {
            local to resolveHost(account, api, local, id)
        } catch (failure: RemoteRpcException) {
            if (!failure.isAccessTokenRejected()) throw failure
            val refreshed = credential(account, api, local.tokens.accessToken)
            refreshed to resolveHost(account, api, refreshed, id)
        }
    }

    private suspend fun resolveHost(
        account: RemoteActiveAccount,
        api: RemoteServerApi,
        local: RemoteRoleCredential,
        id: String,
    ): RemoteAuthorizedPeer {
        val remote = eligibleHost(api, local, id)
        bindHost(account, local, remote)
        return remote
    }

    private suspend fun eligibleHost(api: RemoteServerApi, local: RemoteRoleCredential, id: String): RemoteAuthorizedPeer {
        // 详情的在线字段可缺省，连接前与主机目录使用同一个在线状态端点。
        if (!api.presence(local.tokens.accessToken, id)) throw RemoteRpcException("HOST_OFFLINE")
        val remote = api.peer(local.tokens.accessToken, id)
        if (remote.role != RemoteRole.HOST || remote.device.deviceId != id) throw RemoteRpcException("MEMBERSHIP_REQUIRED")
        if (!supportsConcurrentRemoteClients(remote.device.clientVersion)) throw RemoteRpcException("REMOTE_PUSH_HOST_UNAVAILABLE")
        return remote
    }

    private suspend fun bindHost(account: RemoteActiveAccount, local: RemoteRoleCredential, remote: RemoteAuthorizedPeer) {
        val pin = RemotePeerPin(RemoteRole.HOST, RemoteDeviceId(remote.device.deviceId), remote.publicKey)
        vault.credentialTransaction {
            val latest = credentials.load(account) ?: throw RemoteRpcException("REMOTE_PUSH_AUTH_REQUIRED")
            check(latest.identity.sameIdentity(local.identity)) { "REMOTE_PUSH_AUTH_CHANGED" }
            val ordinaryPin = ordinaryIdentities.load(RemotePushClientCredentialStore.scope(account))?.peers?.firstOrNull {
                it.peerRole == pin.peerRole && it.peerDeviceId == pin.peerDeviceId
            }
            if (ordinaryPin != null && !ordinaryPin.matches(remote.publicKey)) throw RemoteRpcException("PEER_IDENTITY_MISMATCH")
            val updated = latest.pin(pin)
            if (latest !== updated) credentials.save(account, updated)
        }
    }
}

private fun RemoteRpcException.isAccessTokenRejected(): Boolean = code == "TOKEN_EXPIRED" || code == "AUTH_INVALID"

/** 只记录固定错误码，不记录远端错误详情、设备信息或凭据。 */
private fun RemoteRpcException.pushLogCode(): String = when (code) {
    "HOST_OFFLINE", "REMOTE_PUSH_HOST_UNAVAILABLE", "REMOTE_PUSH_HOST_AUTH_REQUIRED", "REMOTE_PUSH_AUTH_REQUIRED" -> code
    else -> safeRoleErrorCode(code, "CONNECTION_FAILED")
}

private val concurrentHostVersion = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:\\+.*)?$")

/** 对齐固定版 Remote Server 自 v0.2.15 开始允许 Host 持有多个 Client 的规则。 */
fun supportsConcurrentRemoteClients(version: String?): Boolean {
    val parts = version?.let(concurrentHostVersion::matchEntire)?.groupValues ?: return false
    val major = parts[1].toIntOrNull() ?: return false
    val minor = parts[2].toIntOrNull() ?: return false
    val patch = parts[3].toIntOrNull() ?: return false
    return major > 0 || minor > 2 || minor == 2 && patch >= 15
}
