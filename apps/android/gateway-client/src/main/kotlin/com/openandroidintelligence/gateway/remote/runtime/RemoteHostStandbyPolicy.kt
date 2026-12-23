package com.openandroidintelligence.gateway.remote.runtime

import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.REMOTE_HOST_STANDBY_RECORD
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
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

    // 开机广播持有短暂的重试窗口，必须能区分暂时读不到与明确拒绝。
    fun canRestore() = vault.activeAccount()?.let(::readStoredStandby) != null

    fun hasStoredStandby(active: RemoteActiveAccount) = readOrDeny { readStoredStandby(active) != null }

    /** 仅供已核验角色的前台恢复使用；临时 IO 失败交给恢复流程重试。 */
    fun readStoredStandbyGrant(active: RemoteActiveAccount) =
        vault.readActiveRecord(active, REMOTE_HOST_STANDBY_RECORD)?.decodeToString() == active.epoch.toString()

    /** 核验本次持久授权，保留读取失败的类型，并将已核验的凭据交给冷恢复。 */
    fun readStoredStandby(active: RemoteActiveAccount): RemoteRoleCredential? {
        if (!readStoredStandbyGrant(active)) return null
        return readClient(active)
    }

    private fun readClient(active: RemoteActiveAccount): RemoteRoleCredential? {
        val failures = vault.roleFailures(active)
        if (failures.clientDenial != null) return null
        val credential = store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT))
        vault.requireCurrent(active)
        return credential
    }

    fun save(active: RemoteActiveAccount, enable: Boolean): Boolean = readOrDeny {
        if (enable && readClient(active) == null) return@readOrDeny false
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
