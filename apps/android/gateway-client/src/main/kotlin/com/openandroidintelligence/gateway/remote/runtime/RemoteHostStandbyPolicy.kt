package com.openandroidintelligence.gateway.remote.runtime

import android.util.Log
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.REMOTE_HOST_STANDBY_RECORD
import com.openandroidintelligence.gateway.remote.authproduction.RemoteInstallationIdentityStore
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 待命许可跟随本次账号授权，进入 Android 后台后还需要服务已经接管。 */
internal class RemoteHostStandbyPolicy(
    private val vault: RemoteCredentialVault, private val store: RemoteIdentityStore,
) {
    @Volatile var foregroundVisible = true
    @Volatile var serviceActive = false
    @Volatile private var grantedAccount: RemoteActiveAccount? = null
    private val mutableEnabled = MutableStateFlow(false)
    val enabled = mutableEnabled.asStateFlow()

    fun mayRun(active: RemoteActiveAccount) = foregroundVisible || serviceActive && grantedAccount == active

    fun canRestore() = readOrDeny { vault.activeAccount()?.let(::hasStoredStandby) == true }

    /** 仅在旧版安装身份尚未迁移时读取两角色，暂锁时不生成替代密钥。 */
    fun ensureInstallation(active: RemoteActiveAccount, installation: RemoteInstallationIdentityStore): Boolean {
        if (installation.existingIdentities() != null) return true
        val host = store.readStoredRole(active, RemoteRole.HOST).first ?: return false
        val client = store.readStoredRole(active, RemoteRole.CLIENT)
        client.second?.let { throw RemoteRpcException(it) }
        installation.loadOrCreate(client.first?.identity, host.identity)
        return true
    }

    fun hasStoredStandby(active: RemoteActiveAccount) = readOrDeny {
        vault.readActiveRecord(active, REMOTE_HOST_STANDBY_RECORD)?.decodeToString() == active.epoch.toString() &&
            hasHostRole(active)
    }

    fun hasHostRole(active: RemoteActiveAccount, allowTemporarilyLocked: Boolean = true): Boolean = readOrDeny {
        val failures = vault.roleFailures(active)
        if (failures.hostStop != null || failures.hostRegistration != null) return@readOrDeny false
        val (credential, error) = store.readStoredRole(active, RemoteRole.HOST)
        vault.requireCurrent(active)
        credential != null || (allowTemporarilyLocked && error == "REMOTE_IDENTITY_LOCKED")
    }

    fun save(active: RemoteActiveAccount, enable: Boolean): Boolean = readOrDeny {
        if (enable && !hasHostRole(active, allowTemporarilyLocked = false)) return@readOrDeny false
        vault.writeActiveRecord(active, REMOTE_HOST_STANDBY_RECORD,
            if (enable) active.epoch.toString().encodeToByteArray() else "disabled".encodeToByteArray())
        true
    }

    fun publish(active: RemoteActiveAccount?) {
        grantedAccount = active
        mutableEnabled.value = active != null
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
        Log.w(RemoteHostControl.TAG, "STANDBY_UNAVAILABLE ${failure.javaClass.simpleName}")
        return false
    }
}
