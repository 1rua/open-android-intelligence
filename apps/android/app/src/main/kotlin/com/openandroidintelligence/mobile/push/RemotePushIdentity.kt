package com.openandroidintelligence.mobile.push

import android.content.Context
import com.openandroidintelligence.control.remote.ControlAccessBinding
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.AndroidRemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentity
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException

private val pushIdentityLogger = Logger.getLogger("RemotePushIdentity")

/** 目标绑定已登记的推送 Client、Virtual Host 和已认证的远程 Host。 */
class RemotePushIdentity internal constructor(
    private val vault: RemoteCredentialVault,
    protector: RemoteIdentityProtector,
) {
    constructor(context: Context) : this(RemoteCredentialVault(context), AndroidRemoteIdentityProtector())

    private val store = RemoteIdentityStore(vault, protector)
    fun active(): RemoteActiveAccount? = vault.activeAccount()
    fun target(
        peer: AuthenticatedRemotePeer,
        backend: String,
        workspaceId: String,
        sessionId: String,
        names: RemotePushTargetNames = RemotePushTargetNames(),
    ): RemotePushTarget {
        val active=active() ?: error("PUSH_ACCOUNT_REQUIRED")
        val scope=peer.scope
        check(peer.role == RemoteRole.CLIENT && scope.origin == active.origin && scope.accountId == active.accountId) { "PUSH_PEER_MISMATCH" }
        val host=store.load(RemoteIdentityScope(active.origin,active.accountId,RemoteRole.HOST)) ?: error("PUSH_PHONE_IDENTITY_REQUIRED")
        return RemotePushTarget(active.origin,active.accountId,active.epoch,scope.clientDeviceId,peer.localFingerprint,
            scope.hostDeviceId,peer.peerFingerprint,host.identity.deviceId.value,fingerprint(host.identity.publicKey),backend,workspaceId,sessionId,names)
            .also { check(isCurrent(it)) { "PUSH_AUTHORIZATION_CHANGED" } }
    }

    /** 认证通道必须和持久目标的双端设备与公钥一致。 */
    fun matches(target: RemotePushTarget, peer: AuthenticatedRemotePeer): Boolean =
        peer.role == RemoteRole.CLIENT && target.origin == peer.scope.origin &&
            target.accountId == peer.scope.accountId && target.clientDeviceId == peer.scope.clientDeviceId &&
            target.hostDeviceId == peer.scope.hostDeviceId && target.clientKeyFingerprint == peer.localFingerprint &&
            target.hostKeyFingerprint == peer.peerFingerprint && isCurrent(target)
    fun isCurrent(target: RemotePushTarget): Boolean = try {
        hasCurrentIdentity(target)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        trustUnavailable(failure)
    } catch (failure: IllegalArgumentException) {
        trustUnavailable(failure)
    } catch (failure: GeneralSecurityException) {
        trustUnavailable(failure)
    } catch (failure: IOException) {
        trustUnavailable(failure)
    }

    private fun hasCurrentIdentity(target: RemotePushTarget): Boolean {
        val active = active()?.takeIf { it.matches(target) } ?: return false
        val host = store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST)) ?: return false
        val correctClient = vault.matchesPushClientTrust(active, target.clientDeviceId, target.clientKeyFingerprint,
            target.hostDeviceId, target.hostKeyFingerprint)
        return host.identity.matches(target.phoneHostDeviceId, target.phoneHostKeyFingerprint) && correctClient
    }

    private fun trustUnavailable(failure: Exception): Boolean {
        pushIdentityLogger.warning("PUSH_IDENTITY_CHECK_FAILED:${failure.javaClass.simpleName}")
        return false
    }

    private fun RemoteActiveAccount.matches(target: RemotePushTarget): Boolean =
        origin == target.origin && accountId == target.accountId && epoch == target.accountEpoch

    private fun RemoteStaticIdentity.matches(device: String, key: String): Boolean =
        deviceId.value == device && fingerprint(publicKey) == key

    /** 这里只核对手机账号与Virtual Host；桌面收件主体须另经本机明确批准绑定完整目标。 */
    fun accepts(access: ControlAccessBinding,target: RemotePushTarget): Boolean = isCurrent(target) &&
        access.authorizationEpoch == target.accountEpoch && access.principal.origin.value == target.origin &&
        access.principal.accountId == target.accountId && access.principal.hostDeviceId == target.phoneHostDeviceId &&
        access.principal.hostKeyFingerprint == target.phoneHostKeyFingerprint

    private fun fingerprint(bytes: ByteArray)="sha256:"+MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
