package com.openandroidintelligence.mobile.phone.transport

import com.openandroidintelligence.gateway.remote.authproduction.RemoteAccountRecords
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault

/** 电脑选择与脚本密钥均跟随当前登录，退出时由同一加密凭据事务撤销。 */
internal class RemotePhoneCredentials(vault: RemoteCredentialVault) {
    private val records = RemoteAccountRecords(vault, "phone")

    fun selectedHost(active: RemoteActiveAccount): String? =
        records.read(active, "host")?.decodeToString()?.takeIf(String::isNotBlank)

    fun selectHost(active: RemoteActiveAccount, hostId: String) {
        require(hostId.isNotBlank())
        records.write(active, "host", hostId.encodeToByteArray())
    }

    fun binding(active: RemoteActiveAccount, owner: String): ByteArray? =
        records.read(active, "binding:$owner")?.also { check(it.size == 32) }

    /** 后续探测只能验证原密钥，不能改写已绑定的电脑。 */
    suspend fun bind(active: RemoteActiveAccount, owner: String, key: ByteArray) {
        require(key.size == 32)
        records.bind(active, "binding:$owner", key)
    }
}
