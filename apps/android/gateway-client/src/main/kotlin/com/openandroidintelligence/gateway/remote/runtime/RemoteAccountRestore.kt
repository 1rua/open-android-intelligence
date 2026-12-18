package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault.Companion.RETRYABLE_HOST_REGISTRATION_ERRORS
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

internal fun RemoteAccountRuntime.restoreHostRole(
    active: RemoteActiveAccount, server: RemoteServerApi, failures: RemoteCredentialVault.RoleFailures,
    hostReceipt: Pair<RemoteRoleCredential?, String?>, clientError: String?,
) {
    val hostCredential = hostReceipt.first
    // 旧 Host 记录与本次待补注册不能共存：先持久终止，等待显式重新登录或后续迁移切片。
    val oldHostRegistration = hostCredential != null && failures.canRetryHostRegistration()
    if (oldHostRegistration) {
        val failure = RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, OLD_HOST_REGISTRATION_CONFLICT)
        remoteOperation { vault.stopHostUntilLogin(active, failure) }.onFailure {
            recordRemoteFailure("HOST_CONFLICT_PERSIST_FAILED", it)
            failClosedActive(active)
            return
        }
        publishHost(RemoteHostConnectionState.FAILED, failure)
        return
    }
    when {
        failures.hostStop != null -> publishHost(RemoteHostConnectionState.FAILED, failures.hostStop)
        hostCredential != null || hostReceipt.second == "REMOTE_IDENTITY_LOCKED" -> startHost(active, server)
        hostReceipt.second != null -> publishHost(RemoteHostConnectionState.FAILED,
            RemoteHostFailure(RemoteHostFailureStage.CREDENTIAL, requireNotNull(hostReceipt.second)))
        failures.hostRegistration != null -> publishHost(RemoteHostConnectionState.FAILED,
            RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, failures.hostRegistration))
    }
    if (hostReceipt.shouldRegister(failures, clientError)) {
        scheduleHostRegistrationRecovery(active)
    }
}

private fun RemoteCredentialVault.RoleFailures.canRetryHostRegistration() =
    hostStop == null && hostRegistration in RETRYABLE_HOST_REGISTRATION_ERRORS

private fun Pair<RemoteRoleCredential?, String?>.shouldRegister(
    failures: RemoteCredentialVault.RoleFailures, clientError: String?,
) = first == null && second == null && failures.canRetryHostRegistration() && clientError == null

internal fun RemoteAccountRuntime.refreshHostWork() {
    scope.launch {
        lifecycle.withLock {
            val active = mutableAccount.value ?: return@withLock
            if (hostStandbyPolicy.mayRun(active)) {
                if (hostStandbyPolicy.hasHostRole(active)) api?.let { startHost(active, it) }
            } else stopIdleHost(active)
        }
    }
}

internal fun RemoteAccountRuntime.startClientRole(active: RemoteActiveAccount, error: String?) = synchronized(selectionLock) {
    requireActive(active)
    mutableClientFailure.value = error?.let { RemoteClientFailure(active, it) }
    if (error != null) android.util.Log.w("RemoteAccountRuntime", "CLIENT_UNAVAILABLE $error")
    mutableState.value = if (error == null) RemoteAccountConnectionState.READY else RemoteAccountConnectionState.DISCONNECTED
    if (error == null) startClientWhenIdle(active)
}
