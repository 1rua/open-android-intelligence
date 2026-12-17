package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.util.concurrent.ConcurrentHashMap

/** Noise 验证后的主体事实来自账号目录和握手，业务参数不能覆盖它。 */
data class AuthenticatedRemotePeer(val scope: RemoteRpcConnectionScope, val localFingerprint: String,
    val peerFingerprint: String, val role: RemoteRole) {
    // 有效期不属于身份等值比较，且不引用隧道、票据、密钥或业务回调。
    internal val authority = RemotePeerAuthority()
}

/** 手机控制执行前再次查询原连接。迟到的注销只移除自己的代次。 */
internal class AuthenticatedRemotePeers {
    private val current = ConcurrentHashMap<String, AuthenticatedRemotePeer>()
    val values get() = current.values

    fun register(peer: AuthenticatedRemotePeer) {
        current[peer.scope.connectionId] = peer
    }

    fun remove(scope: RemoteRpcConnectionScope) {
        current.computeIfPresent(scope.connectionId) { _, peer -> peer.takeUnless { it.scope == scope } }
    }

    fun requireCurrent(connectionId: String): AuthenticatedRemotePeer =
        current[connectionId]?.takeIf { it.authority.valid() } ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
}
