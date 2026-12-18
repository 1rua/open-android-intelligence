package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

/** 冷启动缓存优先同步引导：命中本地账号与上次工作区缓存时首帧即进入会话页，后台静默建链与宽限期重试。 */
internal fun RemoteRuntime.bootstrapColdStartCacheFirst() {
    val cachedAccount = accountRuntime.peekRestorableAccount() ?: return
    val avatarBase64 = avatar(cachedAccount)
    val cachedAgents = workspaceCatalogCache.loadDiscoveredAgents(cachedAccount)
    cachedAgents.forEach { agent ->
        val list = workspaceCatalogCache.loadCachedAgentWorkspaces(agent.key)
        if (list.isNotEmpty()) putCachedWorkspaces(agent.key, list)
    }
    val savedWorkspace = workspaceCatalogCache.loadSavedSelection(cachedAccount)
    if (savedWorkspace == null) {
        updateLayerStates(agentTransform = {
            it.copy(account = cachedAccount, agents = cachedAgents, accountAvatarBase64 = avatarBase64)
        })
        // 无上次工作区时，复用账号恢复入口；先标记冷启动已完成引导再触发恢复，避免竞态重入。
        coldStartBootstrapped = true
        startupRecoveryJob = restoreSessionIfAvailable()
        return
    }
    val agentKey = AgentKey.fromEndpointKey(savedWorkspace.endpoint.key)
    val cachedAgentWorkspaces = cacheSelectedWorkspace(savedWorkspace, agentKey)
    val matchedAgent = cachedAgents.firstOrNull { it.key == agentKey }
    val cachedSessions = loadCachedWorkspaceSessionsSnapshot(listOf(savedWorkspace))
    // 为消除冷启动首帧闪烁登录页与短暂 DISCONNECTED 状态，先构造句柄与会话快照并原子发布 CONNECTING，
    // 再发布控制器并使用惰性协程先行登记 startupRecoveryJob，防止首帧网络回调提前打断宽限期。
    if (!mountOfflineWorkspaceSynchronously(
            workspace = savedWorkspace,
            cachedAgentWorkspaces = cachedAgentWorkspaces,
            cachedSessions = cachedSessions,
            activeHostName = matchedAgent?.hostName,
            activeAgentName = matchedAgent?.displayName ?: savedWorkspace.endpoint.key.backendId.value,
            extraAgentTransform = { current ->
                current.copy(
                    account = cachedAccount,
                    agents = cachedAgents,
                    accountAvatarBase64 = avatarBase64,
                )
            },
        )
    ) {
        return
    }
    val recoveryJob = scope.launch(start = CoroutineStart.LAZY) {
        runColdStartGracefulRecovery(cachedAccount, savedWorkspace)
    }
    synchronized(stateLock) {
        startupRecoveryJob = recoveryJob
        coldStartBootstrapped = true
    }
    recoveryJob.start()
}

/** 原子构造离线工作区句柄与缓存会话快照，发布 CONNECTING 状态后再挂载控制器。 */
internal fun RemoteRuntime.mountOfflineWorkspaceSynchronously(
    workspace: RemoteWorkspace,
    cachedAgentWorkspaces: List<RemoteWorkspace>,
    cachedSessions: Map<EndpointKey, Loadable<List<ConversationSummary>>>,
    activeHostName: String? = null,
    activeAgentName: String = workspace.endpoint.key.backendId.value,
    extraAgentTransform: (AgentConnectionState) -> AgentConnectionState = { it },
): Boolean {
    val agentKey = AgentKey.fromEndpointKey(workspace.endpoint.key)
    val offlineHandle = runCatching {
        buildOfflineWorkspaceHandle(workspace, StreamHealth.CONNECTING)
    }.getOrNull() ?: return false
    val activeOrganization = readWorkspaceOrganizationsSnapshot(listOf(workspace))
    updateLayerStates(
        agentTransform = { current ->
            extraAgentTransform(current).copy(
                activeAgent = agentKey,
                activeHostName = activeHostName ?: current.activeHostName,
                activeAgentName = activeAgentName,
                phase = AgentConnectionPhase.CONNECTING,
                busy = false,
                offlineConfirmed = false,
                reconnectingInPlace = false,
                errorCode = null,
            )
        },
        workspaceTransform = {
            WorkspaceContextState(
                agentKey = agentKey,
                workspaces = cachedAgentWorkspaces,
                catalogPhase = WorkspaceCatalogPhase.READY,
                activeWorkspace = workspace.endpoint.key,
                sessionsByWorkspace = cachedSessions,
                organizationsByWorkspace = activeOrganization,
            )
        },
    )
    publishOfflineWorkspaceHandle(offlineHandle)
    scope.launch {
        val organizations = loadWorkspaceOrganizationsSnapshot(cachedAgentWorkspaces)
        updateLayerStates(workspaceTransform = { current ->
            if (current.agentKey != agentKey) current else current.copy(
                organizationsByWorkspace = mergeWorkspaceOrganizations(
                    current.organizationsByWorkspace,
                    organizations.filterKeys { key -> current.workspaces.any { it.endpoint.key == key } },
                ),
            )
        })
    }
    return true
}

internal fun RemoteRuntime.buildOfflineWorkspaceHandle(workspace: RemoteWorkspace, initialHealth: StreamHealth): PreparedWorkspaceHandles {
    val preparation = RemoteWorkspacePreparation(context, localDocumentKeyProvider, conversationScope(workspace.endpoint.key), scope)
    var ready = false
    try {
        val mirror = preparation.openMirror()
        mirror.updateCheckpointOrganization(readLocalOrganization(preparation.localScope))
        val local = preparation.openLocalHandles(mirror)
        val swappable = preparation.openSwappableHandles(local, initialHealth)
        val controller = createPrimaryController(preparation, local, swappable, initialOnline = false)
        return preparation.ready(local, swappable, controller).also { ready = true }
    } finally {
        if (!ready) preparation.discardOffline()
    }
}

internal fun RemoteRuntime.publishOfflineWorkspaceHandle(handle: PreparedWorkspaceHandles, initialThreadId: String? = null) {
    installWorkspaceHandles(handle)
    observeBackgroundWork()
    mainSessionDiagnostics.applyPublishedWorkspaceSelection(scope, handle, initialThreadId)
}

internal fun RemoteRuntime.installWorkspaceHandles(handle: PreparedWorkspaceHandles, online: OnlineWorkspaceBinding? = null) {
    val local = handle.local
    workspaceOwnerJob = local.owner
    if (online != null) {
        ownerMediaSource = online.mediaSource
        ownerAttachmentDraftState = online.attachmentDraftState
    }
    ownerMirror = local.mirror
    ownerMedia = local.media
    ownerConversationScope = local.scope
    if (online != null) {
        repository = online.repo
        surfaceRepository = online.repo
    }
    swappableWorkspace = handle.swappable
    activeThreadRef = local.activeThread
    nativeConversationNotifications.bind(local.scope.profileId, local.scope.accountId)
    mutableController.value = handle.controller
}

internal suspend fun RemoteRuntime.runColdStartGracefulRecovery(
    expectedAccount: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
) {
    val ticket = switchGeneration.get()
    val deadline = clock() + recoveryPolicy.offlineGracePeriodMillis
    val maxAttempts = (recoveryPolicy.graceRetryAttempts + 1).coerceAtLeast(1)
    var lastErrorCode: String? = null
    for (attempt in 0 until maxAttempts) {
        currentCoroutineContext().ensureActive()
        if (switchGeneration.get() != ticket) return
        val result = restoreColdStartAttempt(expectedAccount, targetWorkspace, ticket) { lastErrorCode = it }
        when (result) {
            AttemptResult.SUCCESS -> {
                hydrateWorkspaces(force = true)
                refreshModels()
                return
            }
            AttemptResult.CANCELLED -> return
            AttemptResult.AUTH_REVOKED -> return
            AttemptResult.FAILED -> {
                val hasMore = attempt + 1 < maxAttempts && clock() < deadline
                if (hasMore) {
                    delayFn(recoveryPolicy.graceRetryDelayMillis)
                }
            }
        }
    }
    finishOfflineRecovery(ticket, targetWorkspace, lastErrorCode)
}

private fun RemoteRuntime.finishOfflineRecovery(ticket: Long, targetWorkspace: RemoteWorkspace, lastErrorCode: String?) {
    // 宽限期耗尽仍不可达：优雅降级至已确认离线态并启动后台静默重连
    if (switchGeneration.get() == ticket &&
        workspaceContext.value.activeWorkspace == targetWorkspace.endpoint.key &&
        agentConnection.value.phase != AgentConnectionPhase.CONNECTED
    ) {
        hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
        updateLayerStates(
            agentTransform = {
                it.copy(
                    phase = AgentConnectionPhase.OFFLINE,
                    offlineConfirmed = true,
                    reconnectingInPlace = false,
                    errorCode = lastErrorCode ?: "REMOTE_CONNECTION_FAILED",
                )
            },
        )
        startBackgroundReconnectLoop(targetWorkspace, ticket)
    }
}

internal enum class AttemptResult { SUCCESS, FAILED, AUTH_REVOKED, CANCELLED }

private suspend fun RemoteRuntime.restoreColdStartAttempt(
    expectedAccount: RemoteActiveAccount,
    targetWorkspace: RemoteWorkspace,
    ticket: Long,
    saveErrorCode: (String) -> Unit,
): AttemptResult {
    val lossEpoch = networkLossEpoch.get()
    return selection.withLock {
        if (switchGeneration.get() != ticket) return@withLock AttemptResult.CANCELLED
        if (workspaceContext.value.activeWorkspace != targetWorkspace.endpoint.key) return@withLock AttemptResult.CANCELLED
        consumePendingNetworkLossLocked(lossEpoch)
        runWorkspaceOperation(onFailure = { failure ->
            if (switchGeneration.get() != ticket) return@withLock AttemptResult.CANCELLED
            val code = errorCodeOf(failure)
            saveErrorCode(code)
            val terminal = workspaceAuthorizationFailure(code) ?: return@withLock AttemptResult.FAILED
            handleAuthRevoked(terminal)
            AttemptResult.AUTH_REVOKED
        }) {
            val restored = accountRuntime.restore() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            if (restored != expectedAccount && accountRuntime.account.value != restored) {
                throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            }
            refreshRecoveryDirectory(channel?.scope?.generation ?: 0L) { refreshHostsInternal() }
            connectAndUpgradeCurrentWorkspaceLocked(restored, targetWorkspace)
            AttemptResult.SUCCESS
        }
    }
}
