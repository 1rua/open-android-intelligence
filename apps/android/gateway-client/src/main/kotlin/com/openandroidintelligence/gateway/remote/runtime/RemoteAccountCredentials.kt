package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotationResult
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotator
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.network.RemoteAuthorizedPeer
import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException

/** 账号、控制连接和认证票的有效性必须在同一凭据事务内复核。 */
internal class RemoteAccountCredentials(
    private val vault: RemoteCredentialVault,
    private val store: RemoteIdentityStore,
    private val server: () -> RemoteServerApi?,
    private val requireActive: (RemoteActiveAccount) -> Unit,
    private val rejected: (RemoteActiveAccount, RemoteRole, String) -> Unit,
) {
    suspend fun load(
        active: RemoteActiveAccount, role: RemoteRole, rejectedToken: String? = null, current: () -> Boolean = { true },
    ): RemoteRoleCredential {
        requireActive(active)
        val identity = RemoteIdentityScope(active.origin, active.accountId, role)
        return vault.credentialTransaction {
            requireActive(active)
            val failures = vault.roleFailures(active)
            val stopped = if (role == RemoteRole.CLIENT) failures.clientStop else failures.hostStop?.code
            if (stopped != null) throw RemoteRpcException(stopped)
            val existing = store.load(identity) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            // 迟到的目录拒绝不能用新控制代际的刷新票换票，否则服务器会关闭仍有效的连接。
            if (!current()) throw RemoteRpcException("CLIENT_CLOSED")
            if (existing.tokens.accessToken != rejectedToken && existing.tokens.accessTokenExpiresAt > System.currentTimeMillis() + 30_000) {
                existing
            } else rotate(active, identity)
        }
    }

    private suspend fun rotate(active: RemoteActiveAccount, identity: RemoteIdentityScope): RemoteRoleCredential {
        val api = server() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
        val result = RemoteTokenRotator(store, api).rotate(identity)
        requireActive(active)
        return when (result) {
            is RemoteTokenRotationResult.Rotated -> result.credential
            is RemoteTokenRotationResult.Failed -> {
                // 放开事务前发布角色终态，等待者不能再次提交同一张旧票。
                if (result.code in terminalCodes) rejected(active, identity.role, result.code)
                throw RemoteRpcException(result.code)
            }
        }
    }

    /** 仅幂等的目录和中继配置读取允许针对被拒票据续期一次。 */
    suspend fun <T> read(
        active: RemoteActiveAccount, role: RemoteRole, current: () -> Boolean = { true },
        lookup: suspend (RemoteServerApi, String) -> T,
    ): T {
        val api = server() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
        val token = load(active, role, current = current).tokens.accessToken
        val result = try {
            lookup(api, token)
        } catch (failure: RemoteRpcException) {
            if (failure.code !in clientReauthorizationCodes) throw failure
            lookup(api, load(active, role, token, current).tokens.accessToken)
        }
        requireActive(active)
        return result
    }

    suspend fun authorize(active: RemoteActiveAccount, localRole: RemoteRole, id: String, expectedRole: RemoteRole): RemoteAuthorizedPeer {
        val descriptor = read(active, localRole) { api, token -> api.peer(token, id) }
        requireActive(active)
        vault.bindAuthorizedPeer(store, active, localRole, id, expectedRole, descriptor) { requireActive(active) }
        requireActive(active)
        return descriptor
    }

    private companion object {
        val terminalCodes = setOf("TOKEN_REUSED", "DEVICE_REVOKED", "TOKEN_EXPIRED", "AUTH_INVALID", "REMOTE_REFRESH_PERSISTENCE_FAILED")
    }
}
