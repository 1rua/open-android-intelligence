package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope

/** Noise 验证后的主体事实来自账号目录和握手，业务参数不能覆盖它。 */
data class AuthenticatedRemotePeer(val scope: RemoteRpcConnectionScope, val localFingerprint: String,
    val peerFingerprint: String, val role: RemoteRole)
