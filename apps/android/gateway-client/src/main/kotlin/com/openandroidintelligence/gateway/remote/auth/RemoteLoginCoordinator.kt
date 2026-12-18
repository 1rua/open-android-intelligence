package com.openandroidintelligence.gateway.remote.auth

import com.openandroidintelligence.gateway.remote.identity.RemoteAccountAuthorizationToken
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentity
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.identity.RemoteTokenPair
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.UUID
import kotlinx.coroutines.CancellationException

/** 注册、续期和控制面只公开已知语义，服务端扩展字段及原始异常正文留在边界内。 */
private val roleErrorCodes = setOf(
    "ACCOUNT_AUTH_REQUIRED", "AUTH_INVALID", "AUTH_REQUIRED", "TOKEN_EXPIRED", "TOKEN_REUSED", "DEVICE_REVOKED", "DEVICE_NOT_FOUND",
    "DEVICE_OWNERSHIP_REQUIRED", "MEMBERSHIP_REQUIRED", "PEER_IDENTITY_MISMATCH", "PERMISSION_DENIED", "RATE_LIMITED",
    "INVALID_MESSAGE", "UNSUPPORTED_VERSION", "HARNESS_VERSION_INCOMPATIBLE", "SECURE_CHANNEL_FAILED", "RTC_NEGOTIATION_FAILED", "INTERNAL_ERROR", "CONNECTION_REPLACED",
    "CONNECTION_FAILED", "CONTROL_CONNECTION_FAILED", "TRANSPORT_CLOSED", "HEARTBEAT_TIMEOUT", "HELLO_TIMEOUT", "SERVER_SHUTDOWN", "REMOTE_REFRESH_FAILED",
    "REMOTE_REFRESH_CONFLICT", "REMOTE_REFRESH_PERSISTENCE_FAILED", "REMOTE_CREDENTIAL_PERSISTENCE_FAILED", "REMOTE_CREDENTIAL_MISSING", "REMOTE_IDENTITY_LOCKED",
    "REMOTE_IDENTITY_CORRUPTED", "REMOTE_HOST_REGISTRATION_CONFLICT",
)
internal fun safeRoleErrorCode(code: String, fallback: String): String = code.takeIf { it in roleErrorCodes } ?: fallback

enum class RemoteRoleRegistrationState { REGISTERED, FAILED }

data class RemoteRoleRegistration(
    val role: RemoteRole,
    val state: RemoteRoleRegistrationState,
    val credential: RemoteRoleCredential? = null,
    val errorCode: String? = null,
)

data class RemoteLoginResult(
    val accountId: String,
    val client: RemoteRoleRegistration,
    val host: RemoteRoleRegistration,
)

/** 仅显式账号登录提供。新身份须经服务端授权，提交前仍须属于同一登录。 */
class RemoteHostReauthorization internal constructor(
    internal val requireCurrent: suspend () -> Unit,
    internal val persist: (RemoteStaticIdentity) -> Unit,
)

interface RemoteRoleRegistrar {
    suspend fun registerAccountRole(
        scope: RemoteIdentityScope,
        identity: RemoteStaticIdentity,
        accountToken: RemoteAccountAuthorizationToken,
    ): RemoteRoleCredential
}

/**
 * 登录只在内存中持有短期 account token，并独立提交 Client/Host 注册。
 * 一侧失败只留下该角色的失败状态，不能覆盖另一侧已保存的凭据。
 */
class RemoteLoginCoordinator(
    private val store: RemoteIdentityStore,
    private val registrar: RemoteRoleRegistrar,
) {
    suspend fun registerRoles(
        origin: String,
        accountId: String,
        accountToken: RemoteAccountAuthorizationToken,
        clientIdentity: RemoteStaticIdentity,
        hostIdentity: RemoteStaticIdentity,
        reauthorization: RemoteHostReauthorization? = null,
    ): RemoteLoginResult {
        require(clientIdentity.deviceId != hostIdentity.deviceId && !clientIdentity.publicKey.contentEquals(hostIdentity.publicKey)) {
            "REMOTE_ROLE_IDENTITIES_MUST_DIFFER"
        }
        val ticket = try { store.beginRegistration(origin, accountId) }
        catch (failure: RemoteCredentialCleanupException) {
            return failedLogin(accountId, requireNotNull(failure.message))
        }
        val client = registerOne(ticket, RemoteIdentityScope(origin, accountId, RemoteRole.CLIENT), clientIdentity, accountToken)
        val hostScope = RemoteIdentityScope(origin, accountId, RemoteRole.HOST)
        val first = if (client.errorCode == "REMOTE_REGISTRATION_SUPERSEDED") failed(RemoteRole.HOST, "REMOTE_REGISTRATION_SUPERSEDED")
            else registerOne(ticket, hostScope, hostIdentity, accountToken)
        val host = if (first.errorCode == "DEVICE_REVOKED" && reauthorization != null) {
            val replacement = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()), hostIdentity.generation + 1)
            val candidate = registerOne(ticket, hostScope, replacement, accountToken, reauthorization)
            // 新主机没有登记成功时，原主机仍被撤销。不能按首次注册失败在后台重试。
            if (candidate.state == RemoteRoleRegistrationState.REGISTERED) candidate else first
        } else first
        try { store.requireRegistrationCurrent(ticket) }
        catch (failure: RemoteRegistrationSupersededException) {
            return failedLogin(accountId, requireNotNull(failure.message))
        }
        return RemoteLoginResult(accountId, client, host)
    }

    private suspend fun registerOne(
        ticket: RemoteRegistrationTicket,
        scope: RemoteIdentityScope,
        identity: RemoteStaticIdentity,
        accountToken: RemoteAccountAuthorizationToken,
        reauthorization: RemoteHostReauthorization? = null,
    ): RemoteRoleRegistration {
        val role = scope.role
        return try {
            store.requireRegistrationCurrent(ticket)
            reauthorization?.requireCurrent?.invoke()
            val credential = registrar.registerAccountRole(scope, identity, accountToken)
            store.requireRegistrationCurrent(ticket)
            if (!identity.sameIdentity(credential.identity)) {
                return failed(role, "REMOTE_REGISTERED_IDENTITY_MISMATCH")
            }
            reauthorization?.requireCurrent?.invoke()
            val saved = store.commitRegistration(ticket, scope, credential)
            if (reauthorization != null) {
                reauthorization.requireCurrent()
                reauthorization.persist(identity)
            }
            RemoteRoleRegistration(role, RemoteRoleRegistrationState.REGISTERED, saved)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            registrationFailure(role, failure)
        } catch (failure: IllegalArgumentException) {
            registrationFailure(role, failure)
        } catch (failure: IOException) {
            registrationFailure(role, failure)
        } catch (failure: GeneralSecurityException) {
            registrationFailure(role, failure)
        }
    }

    /** 只使用本地固定异常和允许的服务端错误码，未知错误不透传正文。 */
    private fun registrationFailure(role: RemoteRole, failure: Exception): RemoteRoleRegistration {
        val code = when (failure) {
            is RemoteRegistrationSupersededException -> "REMOTE_REGISTRATION_SUPERSEDED"
            is RemoteRegistrationPeerPinMismatchException -> "REMOTE_PEER_PIN_MISMATCH"
            is RemoteRpcException -> safeRoleErrorCode(failure.code, "REMOTE_ROLE_REGISTRATION_FAILED")
            else -> "REMOTE_ROLE_REGISTRATION_FAILED"
        }
        return failed(role, code)
    }

    private fun failedLogin(accountId: String, code: String) =
        RemoteLoginResult(accountId, failed(RemoteRole.CLIENT, code), failed(RemoteRole.HOST, code))

    private fun failed(role: RemoteRole, code: String) = RemoteRoleRegistration(role, RemoteRoleRegistrationState.FAILED, errorCode = code)
}

sealed interface RemoteTokenRotationResult {
    data class Rotated(val credential: RemoteRoleCredential) : RemoteTokenRotationResult
    data class Failed(val code: String) : RemoteTokenRotationResult
}

fun interface RemoteTokenRefresher {
    suspend fun refresh(scope: RemoteIdentityScope, deviceId: String, refreshToken: String): RemoteTokenPair
}

class RemoteTokenRotator(
    private val store: RemoteIdentityStore,
    private val refresher: RemoteTokenRefresher,
) {
    suspend fun rotate(scope: RemoteIdentityScope): RemoteTokenRotationResult {
        val current = try { store.load(scope) }
        catch (failure: RemoteIdentityLockedException) { return RemoteTokenRotationResult.Failed(failure.message!!) }
        catch (failure: RemoteIdentityCorruptedException) { return RemoteTokenRotationResult.Failed(failure.message!!) }
            ?: return RemoteTokenRotationResult.Failed("REMOTE_CREDENTIAL_MISSING")
        val nextTokens = remoteOperation {
            refresher.refresh(scope, current.identity.deviceId.value, current.tokens.refreshToken)
        }.getOrElse { failure ->
            val code = (failure as? RemoteRpcException)?.code?.let { safeRoleErrorCode(it, "REMOTE_REFRESH_FAILED") }
            recordRemoteFailure("REMOTE_REFRESH_FAILED", failure)
            return RemoteTokenRotationResult.Failed(code ?: "REMOTE_REFRESH_FAILED")
        }
        val next = current.copy(tokens = nextTokens)
        return remoteOperation {
            val saved = store.rotateTokens(scope, current, next)
            if (saved != null) {
                RemoteTokenRotationResult.Rotated(saved)
            } else {
                RemoteTokenRotationResult.Failed("REMOTE_REFRESH_CONFLICT")
            }
        }.getOrElse { failure ->
            recordRemoteFailure("REMOTE_REFRESH_PERSISTENCE_FAILED", failure)
            RemoteTokenRotationResult.Failed("REMOTE_REFRESH_PERSISTENCE_FAILED")
        }
    }
}
