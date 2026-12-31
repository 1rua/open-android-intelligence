package com.openandroidintelligence.mobile

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.openandroidintelligence.conversation.composer.ComposerEffortOption
import com.openandroidintelligence.conversation.composer.ComposerModelOption
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.data.remote.RemoteModelCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteModelSelection
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.ModelKey
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.DrawerAgentMenuState
import com.openandroidintelligence.conversation.workbench.DrawerAgentOption
import com.openandroidintelligence.conversation.workbench.DrawerHostMenuState
import com.openandroidintelligence.conversation.workbench.DrawerHostOption
import com.openandroidintelligence.conversation.workbench.SessionQuickControlCallbacks
import com.openandroidintelligence.conversation.workbench.SessionQuickControlUiState
import com.openandroidintelligence.conversation.workbench.WorkspaceConversationGroup
import com.openandroidintelligence.conversation.workbench.WorkspaceMenuState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal data class WorkbenchBannerUiState(
    val offlineBannerVisible: Boolean,
    val sessionReady: Boolean,
    val bannerError: String?,
    val connectionHealth: StreamHealth?,
    val showConnectionStatus: Boolean,
    val offlineReason: String?,
)

/** 将运行时快捷控制状态映射为纯 UI 状态，透传任务停止错误与防连点集合。 */
@Composable
internal fun rememberQuickControlUiState(quickControl: SessionQuickControlState): SessionQuickControlUiState =
    remember(quickControl) {
        val snapshot = if (quickControl.permissionError != null && quickControl.snapshot.permission?.error == null) {
            quickControl.snapshot.copy(
                permission = quickControl.snapshot.permission?.copy(error = quickControl.permissionError),
            )
        } else {
            quickControl.snapshot
        }
        SessionQuickControlUiState(
            snapshot = snapshot,
            activeJobLog = quickControl.activeJobLog,
            subagentPreviewTitle = quickControl.subagentPreviewTitle,
            subagentPreviewLines = quickControl.subagentPreviewLines,
            subagentPreviewLoading = quickControl.subagentPreviewLoading,
            jobError = quickControl.jobError,
            permissionError = quickControl.permissionError,
            killingJobIds = quickControl.killingJobIds,
            jobErrorsById = quickControl.jobErrorsById,
        )
    }

/** 构造快捷控制栏与底表的运行时操作回调集合。 */
@Composable
internal fun rememberQuickControlCallbacks(runtime: RemoteRuntime): SessionQuickControlCallbacks =
    remember(runtime) {
        SessionQuickControlCallbacks(
            onOpenJobLog = { jobId -> runtime.followBackgroundJob(jobId) },
            onCloseJobLog = { runtime.stopFollowingBackgroundJob() },
            onKillJob = { jobId -> runtime.killBackgroundJob(jobId) },
            onClearJobError = { jobId -> runtime.clearJobError(jobId) },
            onToggleAgentTeams = { enabled -> runtime.setAgentTeamsEnabled(enabled) },
            onOpenSubagent = { childSessionId -> runtime.openSubagentPreview(childSessionId) },
            onCloseSubagent = { runtime.closeSubagentPreview() },
            onSelectPermissionPreset = { preset -> runtime.selectPermissionPreset(preset) },
        )
    }

@Composable
internal fun rememberComposerModelSelector(
    workspaceCtx: WorkspaceContextState,
    runtime: RemoteRuntime,
    controller: WorkbenchController,
): ComposerModelSelectorState? {
    val isDraft by remember(controller) {
        controller.state.map { it.isDraftSession }.distinctUntilChanged()
    }.collectAsState(initial = controller.state.value.isDraftSession)
    return remember(workspaceCtx.models, workspaceCtx.modelBusy, runtime, isDraft) {
        buildComposerModelSelectorState(workspaceCtx.models, workspaceCtx.modelBusy, isDraft) {
            runtime.selectModel(it)
        }
    }
}

@Composable
internal fun rememberDrawerHostMenu(
    agentConn: AgentConnectionState,
    runtime: RemoteRuntime,
): DrawerHostMenuState {
    val uiScope = rememberCoroutineScope()
    var hostRefreshing by remember(runtime) { mutableStateOf(false) }
    val activeHostId = agentConn.activeAgent?.hostId ?: agentConn.selectedHostId
    val activeHostName = resolveActiveHostName(agentConn, activeHostId)
    return remember(agentConn.hosts, activeHostId, activeHostName, agentConn.switchingHostId, hostRefreshing, runtime) {
        DrawerHostMenuState(
            activeHostName = activeHostName,
            hosts = agentConn.hosts.map { host ->
                DrawerHostOption(
                    id = host.deviceId,
                    name = host.name.ifBlank { host.deviceId },
                    online = host.online,
                    selected = host.deviceId == activeHostId,
                )
            },
            switchingHostId = agentConn.switchingHostId,
            refreshing = hostRefreshing,
            onRefreshHosts = {
                if (!hostRefreshing) {
                    uiScope.launch {
                        hostRefreshing = true
                        try {
                            runtime.refreshHosts().join()
                        } finally {
                            hostRefreshing = false
                        }
                    }
                }
            },
            onSelectHost = { hostId -> runtime.switchHost(hostId) },
        )
    }
}

private fun resolveActiveHostName(agentConn: AgentConnectionState, activeHostId: String?): String? =
    agentConn.activeHostName?.takeIf(String::isNotBlank)
        ?: activeHostId?.let { id -> agentConn.hosts.firstOrNull { it.deviceId == id }?.name?.takeIf(String::isNotBlank) }

@Composable
internal fun rememberDrawerAgentMenu(
    agentConn: AgentConnectionState,
    runtime: RemoteRuntime,
): DrawerAgentMenuState {
    val activeHostId = agentConn.activeAgent?.hostId ?: agentConn.selectedHostId
    val hostAgents = remember(agentConn, activeHostId) { agentConn.agentsForHost(activeHostId) }
    val hostAgentsByBackendId = remember(hostAgents) { hostAgents.associateBy { it.key.backendId.value } }
    return remember(hostAgents, hostAgentsByBackendId, agentConn.activeAgent, agentConn.activeAgentName, agentConn.switchingAgent, agentConn.switchingHostId, activeHostId, runtime) {
        DrawerAgentMenuState(
            activeAgentLabel = resolveActiveAgentLabel(hostAgents, agentConn),
            agents = hostAgents.map { agent ->
                DrawerAgentOption(
                    id = agent.key.backendId.value,
                    label = agent.backendName.ifBlank { agent.displayName.ifBlank { agent.key.backendId.value } },
                    online = agent.hostOnline && agent.availability != EndpointAvailability.UNAVAILABLE,
                    selected = agent.key == agentConn.activeAgent,
                )
            },
            switchingAgentId = resolveSwitchingAgentId(agentConn.switchingAgent, activeHostId),
            enabled = agentConn.switchingHostId == null,
            onSelectAgent = { backendId -> hostAgentsByBackendId[backendId]?.let { runtime.selectAgent(it) } },
        )
    }
}

private fun resolveActiveAgentLabel(
    hostAgents: List<DiscoveredAgent>,
    agentConn: AgentConnectionState,
): String? = hostAgents.firstOrNull { it.key == agentConn.activeAgent }
    ?.let { it.backendName.ifBlank { it.displayName } }
    ?: agentConn.activeAgentName?.substringAfterLast(" · ")?.takeIf(String::isNotBlank)
    ?: agentConn.activeAgentName?.takeIf(String::isNotBlank)

private fun resolveSwitchingAgentId(target: AgentKey?, activeHostId: String?): String? = target?.let {
    if (activeHostId == null || it.hostId == activeHostId) it.backendId.value else "${it.hostId}:${it.backendId.value}"
}

@Composable
internal fun rememberWorkspaceMenu(
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    workbenchThreads: Loadable<List<ConversationSummary>>,
    workbenchOrganization: ConversationOrganization,
    runtime: RemoteRuntime,
): WorkspaceMenuState {
    val workspacesByMenuKey = remember(runtime, workspaceCtx.workspaces) {
        workspaceCtx.workspaces.associateBy { runtime.endpointId(it.endpoint.key) }
    }
    return remember(runtime, agentConn.activeAgentName, workspaceCtx, workbenchThreads, workbenchOrganization, workspacesByMenuKey) {
        WorkspaceMenuState(
            agentTitle = agentConn.activeAgentName,
            groups = workspaceCtx.workspaces.map { ws ->
                buildWorkspaceConversationGroup(ws, workspaceCtx, workbenchThreads, workbenchOrganization, runtime)
            },
            catalogLoading = workspaceCtx.catalogPhase == WorkspaceCatalogPhase.LOADING,
            catalogError = workspaceCtx.catalogPhase == WorkspaceCatalogPhase.FAILED,
            onHydrate = { runtime.hydrateWorkspaces(force = false) },
            onRefreshCatalog = { runtime.hydrateWorkspaces(force = true) },
            onRefreshActiveConversations = { runtime.refreshActiveConversations() },
            onOpenWorkspaceThread = { wsKey, threadId ->
                workspacesByMenuKey[wsKey]?.let { runtime.selectWorkspace(it, initialThreadId = threadId) }
            },
            onCreateWorkspaceThread = { wsKey ->
                workspacesByMenuKey[wsKey]?.let { runtime.createSessionInWorkspace(it) }
            },
            onSelectWorkspace = { wsKey ->
                workspacesByMenuKey[wsKey]?.let { runtime.selectWorkspace(it) }
            },
            onReorderWorkspaceThreads = { wsKey, ids -> runtime.reorderWorkspaceThreads(wsKey, ids) },
        )
    }
}

private fun buildWorkspaceConversationGroup(
    ws: com.openandroidintelligence.conversation.data.remote.RemoteWorkspace,
    workspaceCtx: WorkspaceContextState,
    workbenchThreads: Loadable<List<ConversationSummary>>,
    workbenchOrganization: ConversationOrganization,
    runtime: RemoteRuntime,
): WorkspaceConversationGroup {
    val isActive = ws.endpoint.key == workspaceCtx.activeWorkspace
    val shortTitle = ws.endpoint.displayName.substringAfterLast(" · ").ifBlank { ws.endpoint.displayName }
    val threads = if (isActive && workbenchThreads != Loadable.Idle) {
        workbenchThreads
    } else {
        workspaceCtx.sessionsByWorkspace[ws.endpoint.key] ?: Loadable.Idle
    }
    val organization = if (isActive) {
        workbenchOrganization
    } else {
        workspaceCtx.organizationsByWorkspace[ws.endpoint.key] ?: ConversationOrganization()
    }
    return WorkspaceConversationGroup(
        workspaceKey = runtime.endpointId(ws.endpoint.key),
        title = shortTitle,
        subtitle = ws.path.takeIf { it.isNotBlank() },
        isActive = isActive,
        threads = threads,
        organization = organization,
    )
}

internal fun rememberWorkbenchBannerState(
    agentConn: AgentConnectionState,
    workspaceCtx: WorkspaceContextState,
    workbenchThreads: Loadable<List<ConversationSummary>>,
    dismissedError: Boolean,
    recovering: Boolean,
): WorkbenchBannerUiState {
    val weak = recovering && agentConn.phase != AgentConnectionPhase.AUTH_REVOKED
    val offline = agentConn.canShowOfflineBanner()
    val offlineBannerVisible = !weak && offline
    val hasWorkspaceSessions = workspaceCtx.activeWorkspace?.let {
        workspaceCtx.sessionsByWorkspace[it] is Loadable.Ready
    } == true
    val sessionReady = workspaceCtx.activeWorkspace != null &&
        (workbenchThreads is Loadable.Ready || hasWorkspaceSessions)
    val bannerError = resolveWorkbenchBannerError(
        agentConn = agentConn,
        offlineBannerVisible = offlineBannerVisible,
        dismissedError = dismissedError || weak,
        sessionReady = sessionReady,
    )
    // 已确认数据失联时，异步清理前仍可能保留旧的连接阶段。
    val health = if (offline && agentConn.phase == AgentConnectionPhase.CONNECTED) StreamHealth.FAILED else mapConnectionHealth(agentConn.phase)
    val reason = (agentConn.errorCode ?: agentConn.dataLossReason).takeIf { offlineBannerVisible }
    return WorkbenchBannerUiState(offlineBannerVisible, sessionReady, bannerError, health, !weak, reason)
}

// 明确撤权直接走登录引导，不与离线重试横幅一起展示。
private fun AgentConnectionState.canShowOfflineBanner(): Boolean =
    phase != AgentConnectionPhase.AUTH_REVOKED && (dataLossStartedAtMs != null ||
        offlineConfirmed && phase in setOf(AgentConnectionPhase.OFFLINE, AgentConnectionPhase.RECONNECTING))

internal fun mapConnectionHealth(phase: AgentConnectionPhase): StreamHealth? = when (phase) {
    AgentConnectionPhase.CONNECTING -> StreamHealth.CONNECTING
    AgentConnectionPhase.RECONNECTING -> StreamHealth.RECONNECTING
    AgentConnectionPhase.OFFLINE, AgentConnectionPhase.AUTH_REVOKED -> StreamHealth.FAILED
    AgentConnectionPhase.CONNECTED -> StreamHealth.LIVE
    AgentConnectionPhase.DISCONNECTED -> null
}

private fun encodeComposerModelKey(key: ModelKey): String =
    "${key.providerId.orEmpty()}\u0000${key.modelId}"

/** 将远端模型目录与当前选择映射为底部输入框的模型/思考强度选择状态。 */
internal fun buildComposerModelSelectorState(
    catalog: RemoteModelCatalog?,
    busy: Boolean,
    followBackendDefault: Boolean = false,
    onSelect: (RemoteModelSelection) -> Unit,
): ComposerModelSelectorState? {
    val selected = catalog?.selected
    val modelEntries = catalog?.models.orEmpty().map { option -> encodeComposerModelKey(option.key) to option }
    val modelByEncodedKey = modelEntries.toMap()
    val modelOptions = modelEntries.map { (encodedKey, option) ->
        ComposerModelOption(
            key = encodedKey,
            label = option.displayName.ifBlank { option.key.modelId },
            providerId = option.key.providerId,
            providerName = option.providerName,
        )
    }
    val activeEfforts = selected?.let { catalog?.efforts?.get(it.key) }.orEmpty()
    val effortOptions = activeEfforts.map { effort ->
        ComposerEffortOption(id = effort.id, label = effort.displayName.ifBlank { effort.id })
    }
    if (modelOptions.isEmpty() && effortOptions.isEmpty() && !followBackendDefault) return null
    return ComposerModelSelectorState(
        currentModelLabel = catalog?.let { resolveSelectedModelLabel(it, selected) },
        currentModelKey = selected?.key?.let(::encodeComposerModelKey),
        models = modelOptions,
        currentEffortLabel = resolveSelectedEffortLabel(activeEfforts, selected),
        currentEffortId = selected?.effortId,
        efforts = effortOptions,
        busy = busy,
        followBackendDefault = followBackendDefault,
        onSelectModel = { encodedKey ->
            modelByEncodedKey[encodedKey]?.let { option -> onSelect(RemoteModelSelection(option.key)) }
        },
        onSelectEffort = { effortId ->
            selected?.let { current -> onSelect(current.copy(effortId = effortId)) }
        },
    )
}

private fun resolveSelectedModelLabel(
    catalog: RemoteModelCatalog,
    selected: RemoteModelSelection?,
): String? = selected?.let { current ->
    catalog.models.firstOrNull { it.key == current.key }?.displayName?.takeIf(String::isNotBlank)
        ?: current.key.modelId.takeIf(String::isNotBlank)
}

private fun resolveSelectedEffortLabel(
    activeEfforts: List<com.openandroidintelligence.conversation.remote.ReasoningEffortOption>,
    selected: RemoteModelSelection?,
): String? = selected?.effortId?.let { effortId ->
    activeEfforts.firstOrNull { it.id == effortId }?.displayName?.takeIf(String::isNotBlank)
        ?: effortId.takeIf(String::isNotBlank)
}
