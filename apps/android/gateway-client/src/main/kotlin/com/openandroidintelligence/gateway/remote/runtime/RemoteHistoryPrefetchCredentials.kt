package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityPersistence
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRefresher
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotationResult
import com.openandroidintelligence.gateway.remote.auth.RemoteTokenRotator
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 仅在预缓存租约内轮换当前账号已保存的普通 Client 票据。 */
internal class RemoteHistoryPrefetchCredentials(
    private val vault: RemoteCredentialVault,
    private val store: RemoteIdentityStore,
    private val protector: RemoteIdentityProtector,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    suspend fun load(
        account: RemoteActiveAccount,
        refresher: RemoteTokenRefresher,
        requireLease: () -> Unit,
    ): RemoteRoleCredential = vault.credentialTransaction {
        val jobContext = currentCoroutineContext()
        val requireCurrent = {
            jobContext.ensureActive()
            requireLease()
            vault.requireCurrent(account)
            vault.roleFailures(account).clientDenial?.let { throw RemoteRpcException(it) }
            jobContext.ensureActive()
        }
        requireCurrent()
        val scope = RemoteIdentityScope(account.origin, account.accountId, RemoteRole.CLIENT)
        val existing = store.load(scope) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
        if (existing.tokens.accessTokenExpiresAt > nowMillis() + PREFETCH_ACCESS_MARGIN_MS) return@credentialTransaction existing
        if (existing.tokens.refreshTokenExpiresAt <= nowMillis()) throw RemoteRpcException("TOKEN_EXPIRED")

        val scopedStore = RemoteIdentityStore(PrefetchClientRecord(vault, account, scope.storageKey, requireCurrent), protector)
        val rotator = RemoteTokenRotator(scopedStore) { identity, deviceId, refreshToken ->
            requireCurrent()
            val tokens = refresher.refresh(identity, deviceId, refreshToken)
            jobContext.ensureActive()
            if (tokens.refreshToken == refreshToken) throw RemoteRpcException("INVALID_MESSAGE")
            if (tokens.refreshTokenExpiresAt <= nowMillis()) throw RemoteRpcException("TOKEN_EXPIRED")
            tokens
        }
        val renewed = rotate(scope, rotator, requireCurrent)
        if (renewed.tokens.accessTokenExpiresAt > nowMillis()) return@credentialTransaction renewed
        // 恢复回执可能带已过期的访问票。先保存仍有效的直接后继，再用它正常轮换一次。
        val usable = rotate(scope, rotator, requireCurrent)
        if (usable.tokens.accessTokenExpiresAt <= nowMillis()) throw RemoteRpcException("TOKEN_EXPIRED")
        usable
    }

    private suspend fun rotate(
        scope: RemoteIdentityScope,
        rotator: RemoteTokenRotator,
        requireCurrent: () -> Unit,
    ): RemoteRoleCredential {
        val result = rotator.rotate(scope)
        requireCurrent()
        return when (result) {
            is RemoteTokenRotationResult.Rotated -> result.credential
            is RemoteTokenRotationResult.Failed -> throw RemoteRpcException(result.code)
        }
    }

    private companion object {
        const val PREFETCH_ACCESS_MARGIN_MS = 180_000L
    }
}

/** 保留原有角色记录的加密和版本检查，写入时由保险库原子校验账号代次。 */
private class PrefetchClientRecord(
    private val vault: RemoteCredentialVault,
    private val account: RemoteActiveAccount,
    private val clientKey: String,
    private val requireCurrent: () -> Unit,
) : RemoteIdentityPersistence {
    override fun read(scopeKey: String): ByteArray? {
        check(scopeKey == clientKey) { "HISTORY_PREFETCH_CREDENTIAL_SCOPE_MISMATCH" }
        return vault.readActiveRecord(account, scopeKey)
    }

    override fun writeAtomic(scopeKey: String, value: ByteArray) {
        check(scopeKey == clientKey) { "HISTORY_PREFETCH_CREDENTIAL_SCOPE_MISMATCH" }
        requireCurrent()
        vault.writeActiveRecord(account, scopeKey, value)
    }

    override fun clear(scopeKey: String): Unit = error("HISTORY_PREFETCH_CREDENTIAL_CLEAR_FORBIDDEN")
}
