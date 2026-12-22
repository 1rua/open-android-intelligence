package com.openandroidintelligence.gateway.remote.runtime

import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.REMOTE_HOST_STANDBY_RECORD
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 待命许可跟随本次账号授权，进入 Android 后台后还需要服务已经接管。 */
internal class RemoteHostStandbyPolicy(
    private val vault: RemoteCredentialVault, private val store: RemoteIdentityStore,
) {
    private val mutableEnabled = MutableStateFlow(false)
    val enabled = mutableEnabled.asStateFlow()
    private val mutableActive = MutableStateFlow(false)
    val active = mutableActive.asStateFlow()

    fun publish(enabled: Boolean) {
        if (!enabled) mutableActive.value = false
        mutableEnabled.value = enabled
    }

    fun serviceRunning(running: Boolean) {
        mutableActive.value = running && mutableEnabled.value
    }

    fun canRestore() = readOrDeny { vault.activeAccount()?.let(::readStoredStandby) == true }

    fun hasStoredStandby(active: RemoteActiveAccount) = readOrDeny { readStoredStandby(active) }

    /** 服务重新接管时保留读取失败类型，让暂时失败仍能重新核验原授权。 */
    fun readStoredStandby(active: RemoteActiveAccount): Boolean =
        vault.readActiveRecord(active, REMOTE_HOST_STANDBY_RECORD)?.decodeToString() == active.epoch.toString() &&
            hasClient(active)

    private fun hasClient(active: RemoteActiveAccount): Boolean {
        val failures = vault.roleFailures(active)
        if (failures.clientStop != null || failures.clientRegistration != null) return false
        val credential = store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT))
        vault.requireCurrent(active)
        return credential != null
    }

    fun save(active: RemoteActiveAccount, enable: Boolean): Boolean = readOrDeny {
        if (enable && !hasClient(active)) return@readOrDeny false
        vault.writeActiveRecord(active, REMOTE_HOST_STANDBY_RECORD,
            if (enable) active.epoch.toString().encodeToByteArray() else "disabled".encodeToByteArray())
        true
    }

    private inline fun readOrDeny(action: () -> Boolean): Boolean = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        deny(failure)
    } catch (failure: IllegalArgumentException) {
        deny(failure)
    } catch (failure: IOException) {
        deny(failure)
    } catch (failure: SecurityException) {
        deny(failure)
    }

    private fun deny(failure: Exception): Boolean {
        Log.w("OAI-Remote-Client", "STANDBY_UNAVAILABLE ${failure.javaClass.simpleName}")
        return false
    }
}
