package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.data.remote.RemoteModelCatalog
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.remote.BackendId
import com.openandroidintelligence.conversation.remote.BackgroundJobLogState
import com.openandroidintelligence.conversation.remote.EndpointAvailability
import com.openandroidintelligence.conversation.remote.EndpointKey
import com.openandroidintelligence.conversation.remote.RemoteServiceOrigin
import com.openandroidintelligence.conversation.remote.SessionQuickControlSnapshot
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType

data class RemoteWorkspaceState(
    val account: RemoteActiveAccount? = null,
    val hosts: List<RemoteHostDevice> = emptyList(),
    val endpoints: List<RemoteWorkspace> = emptyList(),
    val selected: EndpointKey? = null,
    val busy: Boolean = false,
    val errorCode: String? = null,
    val models: RemoteModelCatalog? = null,
    val modelBusy: Boolean = false,
    val accountAvatarBase64: String? = null,
    val backendFailures: Map<String, String> = emptyMap(),
)

internal fun RemoteTransportType.toDomainRoute(): RemoteTransportRoute = when (this) {
    RemoteTransportType.LAN -> RemoteTransportRoute.LAN
    RemoteTransportType.P2P -> RemoteTransportRoute.P2P
    RemoteTransportType.TURN -> RemoteTransportRoute.TURN
    RemoteTransportType.RELAY -> RemoteTransportRoute.RELAY
}

internal fun AgentConnectionState.finishInPlaceReconnect(): AgentConnectionState {
    val recoveredPhase = if (reconnectingInPlace && phase == AgentConnectionPhase.RECONNECTING && activeAgent != null) {
        AgentConnectionPhase.OFFLINE
    } else {
        phase
    }
    return copy(phase = recoveredPhase, reconnectingInPlace = false)
}

/**
 * 扁平 Agent 身份标识（Host + 后端），与工作区选择严格分层。
 * 同一 Agent 下切换不同工作区时该标识不变，底层连接通道保持复用。
 */
data class AgentKey(
    val origin: RemoteServiceOrigin,
    val accountId: String,
    val hostId: String,
    val backendId: BackendId,
) {
    /** 判断指定工作区端点是否归属于当前 Agent。 */
    fun matches(endpointKey: EndpointKey): Boolean =
        origin == endpointKey.origin &&
            accountId == endpointKey.accountId &&
            hostId == endpointKey.hostId &&
            backendId == endpointKey.backendId

    companion object {
        fun fromEndpointKey(key: EndpointKey): AgentKey =
            AgentKey(key.origin, key.accountId, key.hostId, key.backendId)
    }
}

/** 已发现的可连接 Agent 选项。 */
data class DiscoveredAgent(
    val key: AgentKey,
    val hostName: String,
    val backendName: String,
    val displayName: String,
    val hostOnline: Boolean = true,
    val availability: EndpointAvailability = EndpointAvailability.AVAILABLE,
)

/** Host / Agent 连接层生命周期阶段。 */
enum class AgentConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    OFFLINE,
    AUTH_REVOKED,
}

/** 第一层状态：Host/Agent 连接通道、认证凭据、连接健康与重连状态。 */
data class AgentConnectionState(
    val account: RemoteActiveAccount? = null,
    val hosts: List<RemoteHostDevice> = emptyList(),
    val agents: List<DiscoveredAgent> = emptyList(),
    val activeAgent: AgentKey? = null,
    val activeHostName: String? = null,
    val activeAgentName: String? = null,
    val phase: AgentConnectionPhase = AgentConnectionPhase.DISCONNECTED,
    val busy: Boolean = false,
    val switchingAgent: AgentKey? = null,
    val reconnectingInPlace: Boolean = false,
    val offlineConfirmed: Boolean = false,
    val errorCode: String? = null,
    val backendFailures: Map<String, String> = emptyMap(),
    val accountAvatarBase64: String? = null,
    /** 正在浏览的 Host，只决定选择页的列表，与当前会话的连接目标独立。 */
    val browsedHostId: String? = null,
    /** 当前主通道实际承载的传输路由；未选路或通道关闭时为 null。 */
    val activeTransport: RemoteTransportRoute? = null,
    /** 正在切换的目标 Host 身份；仅用于切换期间的界面反馈。 */
    val switchingHostId: String? = null,
    /** 当前工作区首次确认数据通道失效的单调时刻，重试期间不延长。 */
    val dataLossStartedAtMs: Long? = null,
    val dataLossReason: String? = null,
) {
    internal val selectedHostId: String?
        get() = browsedHostId?.takeIf { id -> hosts.any { it.deviceId == id } }
            ?: activeAgent?.hostId?.takeIf { id -> hosts.any { it.deviceId == id } }

    internal fun agentsForHost(hostId: String?): List<DiscoveredAgent> {
        val activeAccount = account ?: return emptyList()
        return agents.filter {
            it.key.hostId == hostId && it.key.accountId == activeAccount.accountId &&
                it.key.origin.value == activeAccount.origin
        }
    }
}

/** 当前 Agent 工作区目录水合阶段。 */
enum class WorkspaceCatalogPhase {
    IDLE,
    LOADING,
    READY,
    FAILED,
}

/** 第二层状态：挂靠在当前 Agent 下的工作区目录、激活工作区与各工作区会话缓存。 */
data class WorkspaceContextState(
    val agentKey: AgentKey? = null,
    val workspaces: List<RemoteWorkspace> = emptyList(),
    val catalogPhase: WorkspaceCatalogPhase = WorkspaceCatalogPhase.IDLE,
    val catalogErrorCode: String? = null,
    val activeWorkspace: EndpointKey? = null,
    val sessionsByWorkspace: Map<EndpointKey, Loadable<List<ConversationSummary>>> = emptyMap(),
    val models: RemoteModelCatalog? = null,
    val modelBusy: Boolean = false,
    /** 各工作区最近读取的会话组织信息，供全局排序与离线切换一致使用。 */
    val organizationsByWorkspace: Map<EndpointKey, ConversationOrganization> = emptyMap(),
    /** 已确认模型目录只属于该会话。空值用于尚未绑定的草稿。 */
    val modelConversationId: String? = null,
)

/** 会话级快捷控制独立状态（与输入草稿物理隔离，避免打字与键盘动画重组）。 */
data class SessionQuickControlState(
    val conversationId: String? = null,
    val snapshot: SessionQuickControlSnapshot = SessionQuickControlSnapshot(),
    val activeJobLog: BackgroundJobLogState? = null,
    val subagentPreviewId: String? = null,
    val subagentPreviewTitle: String? = null,
    val subagentPreviewLines: List<String> = emptyList(),
    val subagentPreviewLoading: Boolean = false,
    val permissionError: String? = null,
    val jobError: String? = null,
    val killingJobIds: Set<String> = emptySet(),
    val jobErrorsById: Map<String, String> = emptyMap(),
)

/** 冷启动宽限期与后台静默重连策略（支持测试注入）。 */
data class ConnectionRecoveryPolicy(
    val offlineGracePeriodMillis: Long = 6_000L,
    val graceRetryAttempts: Int = 2,
    val graceRetryDelayMillis: Long = 1_500L,
    val backgroundReconnectInitialDelayMillis: Long = 1_000L,
    val backgroundReconnectMaxDelayMillis: Long = 30_000L,
    val backgroundReconnectJitterRatio: Double = 0.2,
)

private val AUTH_REVOKED_ERROR_CODES = setOf(
    "ACCOUNT_AUTH_REQUIRED",
    "TOKEN_EXPIRED",
    "AUTH_INVALID",
    "DEVICE_REVOKED",
    "SESSION_REVOKED",
    "REFRESH_TOKEN_REUSED",
    "TOKEN_REUSED",
    "UNAUTHORIZED",
    "SESSION_EXPIRED",
)

/** 仅识别明确的凭据撤销或认证拒绝；普通网络中断、超时与 Host 离线一律返回 false。 */
internal fun isAuthRevokedError(code: String?): Boolean {
    val normalized = code?.trim()?.uppercase() ?: return false
    return normalized
        .split(':', ' ', ',', ';', '\t', '\n')
        .any { token -> token.isNotEmpty() && token in AUTH_REVOKED_ERROR_CODES }
}
