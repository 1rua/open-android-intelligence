package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import kotlinx.coroutines.flow.Flow

data class PushTargetHosts(val account: RemoteActiveAccount?, val hosts: List<PushTargetHost> = emptyList())

data class PushTargetHost(
    val account: RemoteActiveAccount,
    val deviceId: String,
    val name: String?,
    val online: Boolean,
    val networkGeneration: Long = 0L,
)

data class PushTargetAgent(
    val host: PushTargetHost,
    val backend: String,
    val name: String?,
    val hostFingerprint: String,
) {
    val key: RemotePushAgentKey
        get() = RemotePushAgentKey(host.account.origin, host.account.accountId, host.deviceId, backend)
}

data class PushTargetWorkspace(val agent: PushTargetAgent, val workspace: RemoteWorkspace, val name: String?) {
    val id: String get() = workspace.endpoint.key.workspaceId
}

/** 目录只公开当前账号已知的 Host，每个子层由调用方展开后单独读取。 */
interface PushTargetDirectory {
    val hosts: Flow<PushTargetHosts>
    fun currentHosts(): PushTargetHosts
    suspend fun agents(host: PushTargetHost): List<PushTargetAgent>
    suspend fun workspaces(agent: PushTargetAgent): List<PushTargetWorkspace>
    suspend fun sessions(workspace: PushTargetWorkspace): List<RemotePushTarget>
}

/** 断网前取得的分支不能在网络恢复后直接继续使用。 */
internal fun PushTargetHosts.isCurrentOnline(host: PushTargetHost): Boolean =
    host.online && account == host.account && hosts.any {
        it.account == host.account && it.deviceId == host.deviceId && it.online &&
            it.networkGeneration == host.networkGeneration
    }

/** 目录读取失败与 Host 成功返回空目录是两个不同结果。 */
internal class PushDirectoryUnavailable(cause: Throwable? = null) : IllegalStateException("PUSH_TARGET_DIRECTORY_UNAVAILABLE", cause)

private val rawUuid = Regex("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")

/** 远端可能用内部标识填充缺省名称，界面只采用可读标题。 */
internal fun pushTargetName(candidate: String?, vararg identifiers: String): String? =
    ContextInjectionFilter.sanitizeTitleText(candidate).trim().take(256).takeIf { name ->
        name.isNotEmpty() && name !in identifiers && !rawUuid.containsMatchIn(name) &&
            "org.openandroidintelligence." !in name
    }

internal fun Set<PushEndpoint>.withPushTarget(target: RemotePushTarget): Set<PushEndpoint> {
    val endpoint = target.endpoint()
    if (endpoint in this) return this - endpoint
    return filterNot { it.remoteTarget?.agentKey == target.agentKey }.toSet() + endpoint
}
