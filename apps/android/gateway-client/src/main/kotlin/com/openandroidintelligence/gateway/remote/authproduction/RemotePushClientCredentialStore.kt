package com.openandroidintelligence.gateway.remote.authproduction

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityRecordCodec
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentity
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.schema.Json
import java.util.UUID

/** 与工作台 Client 分槽保存推送主体。退出时删除凭据，登记所用安装密钥仍可复用。 */
internal class RemotePushClientCredentialStore(private val vault: RemoteCredentialVault) {
    fun load(account: RemoteActiveAccount): RemoteRoleCredential? = read(account, credentialKey(account), RemoteIdentityRecordCodec::decode)

    internal fun save(account: RemoteActiveAccount, value: RemoteRoleCredential) =
        write(account, credentialKey(account), RemoteIdentityRecordCodec.encode(value))

    fun matches(account: RemoteActiveAccount, client: String, clientKey: String, host: String, hostKey: String): Boolean {
        val credential = load(account) ?: return false
        val pin = credential.peers.firstOrNull { it.peerRole == RemoteRole.HOST && it.peerDeviceId.value == host }
            ?: return false
        return credential.identity.deviceId.value == client && fingerprint(credential.identity.publicKey) == clientKey &&
            fingerprint(pin.publicKey) == hostKey
    }

    /** 在网络登记前保存独立安装身份；超时和重启仍只会使用同一设备 ID。 */
    internal fun reserveIdentity(account: RemoteActiveAccount): RemoteStaticIdentity {
        val key = "push-client-seed:${scope(account).storageKey}"
        read(account, key, ::decodeIdentity)?.let { return it }
        val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        write(account, key, encodeIdentity(identity))
        return identity
    }

    private fun <T> read(account: RemoteActiveAccount, key: String, decode: (ByteArray) -> T): T? {
        val bytes = vault.readActiveRecord(account, key) ?: return null
        return try { decode(bytes) } finally { bytes.fill(0) }
    }

    private fun write(account: RemoteActiveAccount, key: String, bytes: ByteArray) {
        try { vault.writeActiveRecord(account, key, bytes) } finally { bytes.fill(0) }
    }

    private fun encodeIdentity(identity: RemoteStaticIdentity): ByteArray {
        val privateKey = identity.privateKeyCopy()
        return try {
            Json.canonical(obj("deviceId" to identity.deviceId.value, "privateKey" to RemoteBase64Url.encode(privateKey),
                "publicKey" to RemoteBase64Url.encode(identity.publicKey))).encodeToByteArray()
        } finally { privateKey.fill(0) }
    }

    private fun decodeIdentity(bytes: ByteArray): RemoteStaticIdentity {
        val row = Json.parse(bytes.decodeToString()).objectValue()
        val privateKey = RemoteBase64Url.decode(row.requiredText("privateKey"))
        return try {
            RemoteStaticIdentity(RemoteDeviceId(row.requiredText("deviceId")), privateKey, RemoteBase64Url.decode(row.requiredText("publicKey")))
        } finally { privateKey.fill(0) }
    }

    companion object {
        internal fun scope(account: RemoteActiveAccount) = RemoteIdentityScope(account.origin, account.accountId, RemoteRole.CLIENT)
        internal fun credentialKey(account: RemoteActiveAccount) = "push-client:${scope(account).storageKey}"
    }
}

private fun fingerprint(bytes: ByteArray): String = "sha256:" + java.security.MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
