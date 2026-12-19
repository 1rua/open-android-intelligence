package com.openandroidintelligence.gateway.remote.auth

import com.openandroidintelligence.gateway.remote.identity.RemoteAccountAuthorizationToken
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentity
import com.openandroidintelligence.gateway.remote.identity.RemoteTokenPair
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.remoteOperation
import com.openandroidintelligence.gateway.remote.rpc.recordRemoteFailure
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CancellationException

/** 注册、续期和控制面只公开已知语义，服务端扩展字段及原始异常正文留在边界内。 */
private val roleErrorCodes = setOf(
    "ACCOUNT_AUTH_REQUIRED", "AUTH_INVALID", "AUTH_REQUIRED", "TOKEN_EXPIRED", "TOKEN_REUSED", "DEVICE_REVOKED", "DEVICE_NOT_FOUND",
    "DEVICE_OWNERSHIP_REQUIRED", "MEMBERSHIP_REQUIRED", "PEER_IDENTITY_MISMATCH", "PERMISSION_DENIED", "RATE_LIMITED",
    "INVALID_MESSAGE", "UNSUPPORTED_VERSION", "HARNESS_VERSION_INCOMPATIBLE", "SECURE_CHANNEL_FAILED", "RTC_NEGOTIATION_FAILED", "INTERNAL_ERROR", "CONNECTION_REPLACED",
    "CONNECTION_FAILED", "CONTROL_CONNECTION_FAILED", "TRANSPORT_CLOSED", "HEARTBEAT_TIMEOUT", "HELLO_TIMEOUT", "SERVER_SHUTDOWN", "REMOTE_REFRESH_FAILED",
    "REMOTE_REFRESH_CONFLICT", "REMOTE_REFRESH_PERSISTENCE_FAILED", "REMOTE_CREDENTIAL_PERSISTENCE_FAILED", "REMOTE_CREDENTIAL_MISSING", "REMOTE_IDENTITY_LOCKED",
    "REMOTE_IDENTITY_CORRUPTED",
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
)

interface RemoteRoleRegistrar {
    suspend fun registerAccountRole(
        scope: RemoteIdentityScope,
        identity: RemoteStaticIdentity,
        accountToken: RemoteAccountAuthorizationToken,
    ): RemoteRoleCredential
}

/** 仅登记用于控制电脑和会话的普通 Client，短期账号票据不落盘。 */
class RemoteLoginCoordinator(
    private val store: RemoteIdentityStore,
    private val registrar: RemoteRoleRegistrar,
) {
    suspend fun registerClient(
        origin: String,
        accountId: String,
        accountToken: RemoteAccountAuthorizationToken,
        clientIdentity: RemoteStaticIdentity,
    ): RemoteLoginResult {
        val ticket = try { store.beginRegistration(origin, accountId) }
        catch (failure: RemoteCredentialCleanupException) {
            return failedLogin(accountId, requireNotNull(failure.message))
        }
        val client = registerOne(ticket, RemoteIdentityScope(origin, accountId, RemoteRole.CLIENT), clientIdentity, accountToken)
        try { store.requireRegistrationCurrent(ticket) }
        catch (failure: RemoteRegistrationSupersededException) {
            return failedLogin(accountId, requireNotNull(failure.message))
        }
        return RemoteLoginResult(accountId, client)
    }

    private suspend fun registerOne(
        ticket: RemoteRegistrationTicket,
        scope: RemoteIdentityScope,
        identity: RemoteStaticIdentity,
        accountToken: RemoteAccountAuthorizationToken,
    ): RemoteRoleRegistration {
        val role = scope.role
        return try {
            store.requireRegistrationCurrent(ticket)
            val credential = registrar.registerAccountRole(scope, identity, accountToken)
            store.requireRegistrationCurrent(ticket)
            if (!identity.sameIdentity(credential.identity)) {
                return failed(role, "REMOTE_REGISTERED_IDENTITY_MISMATCH")
            }
            val saved = store.commitRegistration(ticket, scope, credential)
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
        RemoteLoginResult(accountId, failed(RemoteRole.CLIENT, code))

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
