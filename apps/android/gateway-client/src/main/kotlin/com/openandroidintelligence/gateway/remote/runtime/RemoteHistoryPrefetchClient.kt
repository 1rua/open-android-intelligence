package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.network.RemoteAuthorizedPeer
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchRoute
import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.network.RemoteSignalService
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 普通 Client 的短时后台连接，只读已授权身份和已固定的 Host 公钥。 */
internal class RemoteHistoryPrefetchClient(
    private val context: Context,
    private val vault: RemoteCredentialVault,
    private val store: RemoteIdentityStore,
) {
    suspend fun run(
        account: RemoteActiveAccount,
        hostId: String,
        network: RemotePrefetchNetwork,
        stillCurrent: () -> Boolean,
        read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
    ) = coroutineScope {
        val identity = RemoteIdentityScope(account.origin, account.accountId, RemoteRole.CLIENT)
        val http = network.httpClient()
        val api = RemoteServerApi(account.origin, http)
        val task = requireNotNull(coroutineContext[Job])
        fun current() = task.isActive && stillCurrent()
        val requireCurrent = {
            coroutineContext.ensureActive()
            if (!current()) throw CancellationException("HISTORY_PREFETCH_SUPERSEDED")
            vault.requireCurrent(account)
            network.requireAvailable()
        }
        val closing = AtomicBoolean()
        var service: RemoteSignalService? = null
        try {
            requireCurrent()
            val local = loadCredential(account, identity)
            val peer = resolveHost(api, local, hostId)
            requireCurrent()
            val connectionScope = CoroutineScope(coroutineContext + RemotePrefetchRoute(network))
            val signal = RemoteSignalService(context, connectionScope, api, identity, local, requireCurrent,
                authorizePeer = { _, _ -> throw RemoteRpcException("MEMBERSHIP_REQUIRED") },
                onPeerClosed = { _, _ -> if (!closing.get()) cancel("HISTORY_PREFETCH_PEER_CLOSED") },
                onClosed = { if (!closing.get()) cancel("HISTORY_PREFETCH_CONTROL_CLOSED") },
            ).also { service = it }
            val opened = signal.connect(peer) { requireCurrent() }.withRemoteCapabilities()
            requireCurrent()
            read(opened, ::current)
        } finally {
            closing.set(true)
            withContext(NonCancellable) {
                try { service?.closeAndAwaitCleanup() } finally {
                    http.dispatcher.cancelAll()
                    http.connectionPool.evictAll()
                }
            }
        }
    }

    private suspend fun loadCredential(account: RemoteActiveAccount, identity: RemoteIdentityScope): RemoteRoleCredential =
        vault.credentialTransaction {
            vault.requireCurrent(account)
            vault.roleFailures(account).clientStop?.let { throw RemoteRpcException(it) }
            val local = store.load(identity) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            // 续票交给正常 Client，避免后台任务改变账号或其他角色生命周期。
            if (local.tokens.accessTokenExpiresAt <= System.currentTimeMillis() + 180_000L) {
                throw RemoteRpcException("TOKEN_EXPIRED")
            }
            local
        }

    private suspend fun resolveHost(api: RemoteServerApi, local: RemoteRoleCredential, hostId: String): RemoteAuthorizedPeer {
        val token = local.tokens.accessToken
        if (!api.presence(token, hostId)) throw RemoteRpcException("HOST_OFFLINE")
        val peer = api.peer(token, hostId)
        if (peer.role != RemoteRole.HOST || peer.device.deviceId != hostId) throw RemoteRpcException("MEMBERSHIP_REQUIRED")
        val pin = local.peers.firstOrNull { it.peerRole == RemoteRole.HOST && it.peerDeviceId == RemoteDeviceId(hostId) }
            ?: throw RemoteRpcException("MEMBERSHIP_REQUIRED")
        if (!pin.matches(peer.publicKey)) throw RemoteRpcException("PEER_IDENTITY_MISMATCH")
        return peer
    }
}

internal suspend fun retirePrefetchPredecessor(signal: RemoteSignalService?, supervisor: kotlinx.coroutines.Job?) =
    withContext(NonCancellable) {
        supervisor?.cancelAndJoin()
        signal?.closeAndAwaitCleanup()
        Unit
    }
