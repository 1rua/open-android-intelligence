package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun RemoteRuntime.putCachedWorkspaces(agentKey: AgentKey, workspaces: List<RemoteWorkspace>) {
    synchronized(stateLock) {
        cachedWorkspacesByAgent[agentKey] = workspaces
    }
}

internal fun RemoteRuntime.clearCachedWorkspaces() {
    synchronized(stateLock) {
        cachedWorkspacesByAgent.clear()
        workspaceMetadata.clear()
    }
}

/** 目录落盘与内存发布分开。断网观察者可同步发起发现，持有持久化锁时不能反向等待状态锁。 */
internal fun RemoteRuntime.persistAgentWorkspacesIfCurrent(
    agentKey: AgentKey,
    workspaces: List<RemoteWorkspace>,
    stillCurrent: () -> Boolean = { true },
): Boolean {
    synchronized(workspaceCachePersistenceLock) {
        if (!stillCurrent()) return false
        workspaceCatalogCache.saveAgentWorkspaces(agentKey, workspaces)
    }
    // 选择和发现由选择锁串行化，后台目录刷新须再次确认当前请求代际。
    return synchronized(stateLock) {
        if (!stillCurrent()) return@synchronized false
        cachedWorkspacesByAgent[agentKey] = workspaces
        true
    }
}

/** 是否存在尚未在 selection 锁内完成拆线的断网代际。 */
internal fun RemoteRuntime.hasPendingNetworkLoss(): Boolean = networkLossEpoch.get() > handledNetworkLossEpoch.get()

/** 在 selection 锁内原子消费截至 targetEpoch 的断网清理，避免被取消时半拆线却提前吞掉断网代际。 */
internal suspend fun RemoteRuntime.consumePendingNetworkLossLocked(targetEpoch: Long = networkLossEpoch.get()): Boolean {
    if (targetEpoch <= handledNetworkLossEpoch.get()) return false
    withContext(NonCancellable) {
        try {
            retireDataConnectionForRecovery("NETWORK_LOSS_CLEANUP_FAILED")
        } finally {
            handledNetworkLossEpoch.updateAndGet { current -> maxOf(current, targetEpoch) }
        }
    }
    currentCoroutineContext().ensureActive()
    return true
}

internal fun Throwable.isTrueCancellation(): Boolean =
    this is CancellationException && this !is TimeoutCancellationException

internal fun RemoteRuntime.updateLayerStates(
    agentTransform: (AgentConnectionState) -> AgentConnectionState = { it },
    workspaceTransform: (WorkspaceContextState) -> WorkspaceContextState = { it },
) {
    synchronized(stateLock) {
        val prevWorkspace = mutableWorkspaceContext.value
        val prevAgent = mutableAgentConnection.value
        val transformed = agentTransform(prevAgent)
        val nextWorkspace = workspaceTransform(prevWorkspace)
        val nextAgent = if (shouldClearWorkbenchDataLoss(prevAgent, transformed, prevWorkspace, nextWorkspace)) {
            transformed.copy(dataLossStartedAtMs = null, dataLossReason = null)
        } else transformed
        val agentKey = nextWorkspace.agentKey
        val workspaceCatalogChanged = nextWorkspace.agentKey != prevWorkspace.agentKey ||
            nextWorkspace.workspaces != prevWorkspace.workspaces ||
            nextWorkspace.catalogPhase != prevWorkspace.catalogPhase
        if (workspaceCatalogChanged &&
            agentKey != null &&
            agentKey == nextAgent.activeAgent &&
            (nextWorkspace.workspaces.isNotEmpty() || nextWorkspace.catalogPhase == WorkspaceCatalogPhase.READY)
        ) {
            cachedWorkspacesByAgent[agentKey] = nextWorkspace.workspaces
        }
        mutableAgentConnection.value = nextAgent
        mutableWorkspaceContext.value = nextWorkspace
        mutableState.value = synthesizeLegacyState(nextAgent, nextWorkspace)
    }
}

// 切换账号、工作区或结束会话时丢弃旧计时。相同工作区的成功发布由 withConnectedWorkspace 处理。
private fun shouldClearWorkbenchDataLoss(previous: AgentConnectionState, next: AgentConnectionState,
    previousWorkspace: WorkspaceContextState, nextWorkspace: WorkspaceContextState): Boolean =
    next.account != previous.account || previousWorkspace.activeWorkspace != nextWorkspace.activeWorkspace ||
        next.phase == AgentConnectionPhase.AUTH_REVOKED || next.phase == AgentConnectionPhase.DISCONNECTED

/** 只记录当前工作区首次真正失联，自动退避和手动重试不得重新计算宽限期。 */
internal fun RemoteRuntime.noteWorkbenchDataLoss(
    expectedChannel: RemoteRpcChannel? = null,
    reason: String? = null,
    probeStartedAtMs: Long? = null,
) {
    synchronized(stateLock) {
        if (expectedChannel != null && channel !== expectedChannel) return
        if (mutableWorkspaceContext.value.activeWorkspace == null || controller.value == null) return
        updateLayerStates(agentTransform = { current ->
            if (current.dataLossStartedAtMs == null && current.hasEstablishedWorkbenchConnection(hotRepository?.isOnline == true)) {
                // 多个入口同时探测同一通道，取最早的异常时刻，避免确认耗时延长静默期。
                val started = listOfNotNull(networkContinuity.checkingSince(channel), probeStartedAtMs).minOrNull()
                    ?: workbenchElapsedRealtime()
                current.copy(dataLossStartedAtMs = started, dataLossReason = reason)
            } else current
        })
    }
}

private fun AgentConnectionState.hasEstablishedWorkbenchConnection(repositoryOnline: Boolean) =
    phase == AgentConnectionPhase.CONNECTED || phase == AgentConnectionPhase.RECONNECTING && repositoryOnline

private fun RemoteRuntime.synthesizeLegacyState(
    agent: AgentConnectionState,
    workspace: WorkspaceContextState,
): RemoteWorkspaceState {
    val mergedEndpoints = linkedMapOf<EndpointKey, RemoteWorkspace>()
    cachedWorkspacesByAgent.values.flatten().forEach { ws ->
        mergedEndpoints[ws.endpoint.key] = ws
    }
    workspace.workspaces.forEach { ws ->
        mergedEndpoints[ws.endpoint.key] = ws
    }
    return RemoteWorkspaceState(
        account = agent.account,
        hosts = agent.hosts,
        endpoints = mergedEndpoints.values.toList(),
        selected = workspace.activeWorkspace,
        busy = agent.busy,
        errorCode = agent.errorCode,
        models = workspace.models,
        modelBusy = workspace.modelBusy,
        accountAvatarBase64 = agent.accountAvatarBase64,
        backendFailures = agent.backendFailures,
    )
}

internal fun RemoteRuntime.loadCachedWorkspaceSessionsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, Loadable<List<ConversationSummary>>> {
    val result = linkedMapOf<EndpointKey, Loadable<List<ConversationSummary>>>()
    val current = localWorkspace
    workspaces.forEach { ws ->
        val cached = runWorkspaceOperation(onFailure = { failure ->
            logRemoteRuntimeFailure("WORKSPACE_MIRROR_READ_FAILED", failure)
            null
        }) {
            val local = conversationScope(ws.endpoint.key)
            if (current?.scope == local) {
                current.mirror.threads()
            } else {
                val mirror = EncryptedConversationMirror(context, local, localDocumentKeyProvider)
                try {
                    mirror.threads()
                } finally {
                    logWorkspaceCleanupFailure("WORKSPACE_MIRROR_CLOSE_FAILED") { mirror.closeNativeStore() }
                }
            }
        }
        result[ws.endpoint.key] = if (cached != null) {
            Loadable.Ready(cached.map { it.copy(title = ContextInjectionFilter.sanitizeSummaryText(it.title)) })
        } else {
            Loadable.Empty
        }
    }
    return result
}

internal fun RemoteRuntime.endpointForNotification(target: ReplyNotificationTarget): RemoteWorkspace? {
    val account = agentConnection.value.account ?: return null
    if (target.profileId != profileId(account.origin) || target.accountId != account.accountId || target.agentId == null) return null
    val knownWorkspaces = workspaceContext.value.workspaces + synchronized(stateLock) {
        cachedWorkspacesByAgent.values.flatten()
    }
    knownWorkspaces.firstOrNull { endpointId(it.endpoint.key) == target.agentId }?.let { return it }
    return workspaceCatalogCache.endpointById(account, target.agentId)?.takeIf { endpointId(it.endpoint.key) == target.agentId }
}

internal fun RemoteRuntime.errorCodeOf(failure: Throwable): String = when (failure) {
    is TimeoutCancellationException -> "CONNECT_TIMEOUT"
    is RemoteRpcException -> failure.code
    is RemoteSessionException -> failure.code
    else -> failure.message?.takeIf { Regex("[A-Z0-9_]{3,128}").matches(it) } ?: "REMOTE_CONNECTION_FAILED"
}

/** 诊断正文仅供权限面板展示，日志和连接状态仍使用分类码。 */
internal fun permissionFailureText(failure: Throwable, fallback: String): String {
    val detail = failure.permissionFailureDetails()
    val code = detail?.code?.takeIf(String::isNotBlank) ?: fallback
    return listOfNotNull(detail?.message, detail?.reason, detail?.rawText, code)
        .filter(String::isNotBlank).distinct().joinToString("\n")
}

internal fun RemoteRuntime.fail(failure: Throwable) {
    val code = errorCodeOf(failure)
    updateLayerStates(agentTransform = { it.copy(errorCode = code) })
}

internal fun RemoteRuntime.lastHostBackendKey(account: RemoteActiveAccount, hostId: String): String =
    "last-host-backend:${profileId(account.origin)}:${account.accountId}:$hostId"

internal fun RemoteRuntime.mergeHostAgents(
    current: AgentConnectionState,
    account: RemoteActiveAccount,
    hostId: String,
    discovered: List<DiscoveredAgent>,
): AgentConnectionState {
    val merged = (current.agents.filterNot { it.key.hostId == hostId && it.key.accountId == account.accountId &&
        it.key.origin.value == account.origin } + discovered).distinctBy { it.key }
    workspaceCatalogCache.saveDiscoveredAgents(account, merged)
    return current.copy(agents = merged)
}

internal fun RemoteRuntime.carriers(channel: RemoteRpcChannel) = remoteSessionCarriers(channel, acpCarrierFactory::create)

internal fun RemoteRuntime.conversationScope(key: EndpointKey) =
    ConversationScope(profileId(key.origin.value), endpointId(key), key.accountId, installationId())

private fun RemoteRuntime.installationId(): String = preferences.getString("installation-id", null)
    ?: java.util.UUID.randomUUID().toString().also {
        check(preferences.edit().putString("installation-id", it).commit()) { "LOCAL_SAVE_FAILED" }
    }

internal fun RemoteRuntime.profileId(origin: String) = "remote_" + digest(origin)

internal fun RemoteRuntime.avatar(account: RemoteActiveAccount): String? =
    preferences.getString("avatar:${profileId(account.origin)}:${account.accountId}", null)

internal fun RemoteRuntime.runtimeSetAccountAvatar(owner: String, bytes: ByteArray) {
    val account = agentConnection.value.account ?: return
    val expected = "${profileId(account.origin)}:${account.accountId}"
    check(owner == expected && bytes.isNotEmpty() && bytes.size <= ACCOUNT_AVATAR_MAX_BYTES) { "REMOTE_AVATAR_OWNER_CHANGED" }
    val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
    check(preferences.edit().putString("avatar:$expected", encoded).commit()) { "LOCAL_SAVE_FAILED" }
    if (agentConnection.value.account == account) {
        updateLayerStates(agentTransform = { it.copy(accountAvatarBase64 = encoded) })
    }
}

internal fun RemoteRuntime.digest(value: String) =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
