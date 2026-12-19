package com.openandroidintelligence.gateway.remote.authproduction

import java.security.MessageDigest

internal const val ACCOUNT_RECORD_PREFIX = "authorized-record-v1:"

/** 只给调用方开放其所在命名空间的账号记录，不暴露身份、票据或其他凭据仓库键。 */
class RemoteAccountRecords(private val vault: RemoteCredentialVault, namespace: String) {
    private val prefix = ACCOUNT_RECORD_PREFIX + namespace + ":"

    init {
        require(namespace.isNotBlank() && ':' !in namespace)
    }

    fun read(active: RemoteActiveAccount, name: String): ByteArray? =
        vault.readActiveRecord(active, "$prefix${active.epoch}:$name")

    fun write(active: RemoteActiveAccount, name: String, value: ByteArray) =
        vault.writeActiveRecord(active, "$prefix${active.epoch}:$name", value)

    suspend fun bind(active: RemoteActiveAccount, name: String, value: ByteArray) = vault.credentialTransaction {
        val previous = read(active, name)
        if (previous == null) write(active, name, value)
        else check(MessageDigest.isEqual(previous, value)) { "REMOTE_BINDING_CONFLICT" }
    }
}
