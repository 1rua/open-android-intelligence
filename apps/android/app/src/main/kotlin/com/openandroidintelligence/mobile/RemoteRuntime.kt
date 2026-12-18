package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace
import com.openandroidintelligence.mobile.diagnostics.WorkbenchConnectionTrace.ReconnectReason
import android.os.SystemClock
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.AssistantDraftSnapshot
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.facade.PhoneRemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import com.openandroidintelligence.mobile.plugins.DeviceCapabilitySyncState
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.RemotePhoneControlComposition
import com.openandroidintelligence.mobile.push.PushDirectoryNetwork
import com.openandroidintelligence.mobile.push.RemotePushDirectory
import com.openandroidintelligence.mobile.push.RemotePushIdentity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/** App 的 Remote 装配面：Host/Agent 连接层与 Workspace 上下文层双层解耦，各自独立演化。 */
class RemoteRuntime(
    internal val context: Context,
    internal val scope: CoroutineScope,
    private val pluginHost: ProductionPluginHost,
    private val grants: PairingGrantStateHolder,
    private val confirmLocally: (suspend (String, String, String) -> Boolean)? = null,
    accountFactory: (RemoteRpcHostHandler) -> RemoteAccountConnection = { ProductionRemoteAccountConnection(context, scope, it) },
    internal val localDocumentKeyProvider: AesGcmKeyProvider? = null,
    internal val recoveryPolicy: ConnectionRecoveryPolicy = ConnectionRecoveryPolicy(),
    internal val clock: () -> Long = System::currentTimeMillis,
    internal val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val reconnectRandom: () -> Double = { Random.nextDouble() },
    internal val coldStartOnInit: Boolean = true,
) {
    internal val stateLock = Any()
    internal val diagnostics = RuntimeDiagnostics.from(context)
    internal val connectionTrace = WorkbenchConnectionTrace()
    internal val mutableAgentConnection = MutableStateFlow(AgentConnectionState())
    val agentConnection: StateFlow<AgentConnectionState> = mutableAgentConnection.asStateFlow()

    internal val mutableWorkspaceContext = MutableStateFlow(WorkspaceContextState())
    val workspaceContext: StateFlow<WorkspaceContextState> = mutableWorkspaceContext.asStateFlow()

    internal val mutableState = MutableStateFlow(RemoteWorkspaceState())
    val state: StateFlow<RemoteWorkspaceState> = mutableState.asStateFlow()

    internal val mutableController = MutableStateFlow<WorkbenchController?>(null)
    val controller: StateFlow<WorkbenchController?> = mutableController.asStateFlow()

    val deviceCapabilityState = MutableStateFlow(DeviceCapabilitySyncState())

    internal val selection = Mutex()
    internal val selectionRequestLock = Any()
    internal val switchGeneration = AtomicLong(0L)
    internal val workspaceCachePersistenceLock = Any()
    @Volatile internal var activeOperationJob: Job? = null
    internal var userSelectionJob: Job? = null
    internal var forcedReconnectJob: Job? = null
    @Volatile
    internal var startupRecoveryJob: Job? = null
    internal val reconnectWorker = RemoteRuntimeReconnectWorker(scope, recoveryPolicy, reconnectRandom, delayFn)
    @Volatile
    internal var coldStartBootstrapped = false
    private val foregroundBootstrap by lazy { bootstrapColdStartCacheFirst() }

    internal val preferences = context.getSharedPreferences("remote-workspace-selection-v1", Context.MODE_PRIVATE)
    internal val workspaceCatalogCache = RemoteWorkspaceCatalogCache(preferences, ::profileId, ::endpointId)
    internal val acpCarrierFactory = AcpSessionCarrier.Factory()
    internal val workspaceControllerFactory = RemoteWorkspaceControllerFactory(
        context, localDocumentKeyProvider, { repository?.carrier?.capabilities.orEmpty() }, ::onWorkspaceThreadChanged,
    )
    internal val cachedWorkspacesByAgent = LinkedHashMap<AgentKey, List<RemoteWorkspace>>()

    internal val phone by lazy {
        confirmLocally?.let { RemotePhoneControlComposition(context, scope, pluginHost, grants, it, localDocumentKeyProvider) }
            ?: RemotePhoneControlComposition(context, scope, pluginHost, grants, metadataKeyProvider = localDocumentKeyProvider)
    }

    internal data class Registered(val access: ControlAccessBinding, val registration: AutoCloseable)
    internal val registrationLock = Any()
    internal val registered = mutableMapOf<RemoteRpcConnectionScope, Registered>()
    private val handler = object : RemoteRpcHostHandler {
        private val delegate = lazy { PhoneRemoteRpcHostHandler(scope, phone.router, ::access) }
        override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) =
            delegate.value.invoke(scope, method, params)
        override fun events(scope: RemoteRpcConnectionScope) = flow { emitAll(delegate.value.events(scope)) }
        override suspend fun failEventStreams(scope: RemoteRpcConnectionScope, emitFailure: suspend (RemoteRpcEvent) -> Unit) =
            delegate.value.failEventStreams(scope, emitFailure)
        override fun connectionClosed(scope: RemoteRpcConnectionScope) {
            val retired = synchronized(registrationLock) {
                registered.remove(scope)?.also { it.access.retirePresentation() }
            }
            // 取消与授权清理可能回调执行总线，不能占用登记锁。
            try { if (delegate.isInitialized()) delegate.value.disconnect(scope) }
            finally { retired?.registration?.close() }
        }
    }

    val accountRuntime = accountFactory(handler)
    internal val historyPrefetch by lazy { (accountRuntime as? ProductionRemoteAccountConnection)?.let { account ->
        RemoteHistoryPrefetch(context, account, ::prefetchCarriers, ::allowsHistoryPrefetch, ::openPrefetchMirror,
            RemoteHistoryPrefetchBatch(clock, delayFn))
    } }
    internal val historyPrefetchLease get() = (accountRuntime as? ProductionRemoteAccountConnection)?.hasHistoryPrefetchLease == true
    internal val mainSessionDiagnostics = diagnostics?.let { sink ->
        RemoteMainSessionDiagnostics(sink) { owner ->
            val account = accountRuntime.account.value ?: agentConnection.value.account
            account?.takeIf { it.accountId == owner.accountId && profileId(it.origin) == owner.profileId }
        }
    }
    val loginEntryBridge by lazy { RemoteLoginEntryBridge(context, this, scope) }

    // 第一层：Host / Agent 连接层句柄
    @Volatile internal var channel: RemoteRpcChannel? = null
    internal var channelTransportObserver: Job? = null
    internal var observedChannel: RemoteRpcChannel? = null
    @Volatile internal var activeCarriers: List<RemoteSessionCarrier> = emptyList()

    // 第二层：Workspace 上下文层句柄
    @Volatile internal var repository: RemoteConversationRepository? = null
    @Volatile internal var swappableWorkspace: SwappableWorkspaceHandles? = null
    internal val hotRepository get() = swappableWorkspace?.repository
    internal val hotAttachments get() = swappableWorkspace?.attachments
    internal val hotMediaSource get() = swappableWorkspace?.mediaSource
    internal val hotCatalog get() = swappableWorkspace?.catalog
    internal var activeThreadRef: AtomicReference<String?>? = null
    internal var workspaceOwnerJob: Job? = null
    internal var ownerAttachmentDraftState: RemoteAttachmentCoordinator.DraftState? = null
    internal var ownerMirror: EncryptedConversationMirror? = null
    internal var ownerMedia: EncryptedHistoryMediaCache? = null
    internal var ownerMediaSource: RemoteAuthenticatedMediaSource? = null
    internal var ownerConversationScope: ConversationScope? = null

    internal val quickControl = RemoteQuickControlRuntime(
        scope = scope,
        currentThread = { activeThreadRef?.get() },
        onlineRepository = {
            repository?.takeIf { hotRepository?.isOnline == true && it.carrier.channel === channel && !hasPendingNetworkLoss() }
        },
        ownsConversation = { repo, id -> repository === repo && activeThreadRef?.get() == id && !hasPendingNetworkLoss() },
        errorCodeOf = ::errorCodeOf,
    )
    val quickControlState: StateFlow<SessionQuickControlState> = quickControl.quickControlState

    internal val workspaceHydration = RemoteWorkspaceHydration(
        scope = scope,
        clock = clock,
        agentConnection = agentConnection,
        workspaceContext = workspaceContext,
        connectionSnapshot = { RemoteWorkspaceHydration.ConnectionSnapshot(channel, activeCarriers) },
        hasPendingNetworkLoss = ::hasPendingNetworkLoss,
        publishWorkspace = { updateLayerStates(workspaceTransform = it) },
        loadCachedWorkspaces = workspaceCatalogCache::loadCachedAgentWorkspaces,
        loadCachedSessions = ::loadCachedWorkspaceSessionsSnapshot,
        loadOrganizations = ::loadWorkspaceOrganizationsSnapshot,
        persistWorkspaces = ::persistAgentWorkspacesIfCurrent,
        errorCodeOf = ::errorCodeOf,
    )

    internal val assistantControllers = ConcurrentHashMap<String, WorkbenchController>()
    internal val assistantPresence = ConcurrentHashMap<String, Pair<String?, Boolean>>()
    internal data class HandoffReceiver(
        val controller: WorkbenchController,
        val threadId: String?,
        val editor: WorkbenchController.AssistantHandoffEditorSnapshot,
    )

    internal class PreparedAssistantHandoff(
        val key: AssistantHandoffKey,
        val target: AssistantHandoffTarget,
        val identity: AssistantWorkspaceIdentity,
        val workspace: AssistantConversationWorkspace,
        val sender: WorkbenchController,
        val senderEditor: WorkbenchController.AssistantHandoffEditorSnapshot,
        val receiver: HandoffReceiver,
        val draft: AssistantDraftSnapshot,
        val deadline: Long,
    ) {
        var expiryJob: Job? = null
        var detached = false
    }

    internal val assistantHandoffLock = Any()
    internal val preparedHandoffs = mutableMapOf<String, PreparedAssistantHandoff>()
    internal val handoffReceivers = mutableMapOf<String, HandoffReceiver>()
    internal val mutableAssistantHandoffCompletions = MutableSharedFlow<Pair<AssistantHandoffKey, AssistantHandoffResult>>(
        extraBufferCapacity = 16,
    )
    internal val assistantHandoffCompletions = mutableAssistantHandoffCompletions.asSharedFlow()
    internal val assistantWrappers = ConcurrentHashMap<String, AssistantAttachmentDraftCoordinator>()
    internal class AssistantSurface(
        val active: AtomicReference<String?>,
        val repo: HotSwappableConversationRepository,
        val catalog: HotSwappableCommandCatalogRepository,
        var online: RemoteConversationRepository.Surface?,
    )

    internal data class AssistantWorkspaceIdentity(
        val account: RemoteActiveAccount,
        val endpoint: EndpointKey,
        val clientFingerprint: String,
        val hostFingerprint: String,
    )

    internal data class AssistantAccess(val identity: AssistantWorkspaceIdentity?, val connected: Boolean)

    internal val assistantSurfaceLock = Any()
    internal val assistantSurfaces = LinkedHashMap<String, AssistantSurface>()
    @Volatile internal var assistantIdentity: AssistantWorkspaceIdentity? = null
    @Volatile internal var assistantWorkspace: AssistantConversationWorkspace? = null
    @Volatile internal var surfaceRepository: RemoteConversationRepository? = null

    internal val modelSequence = AtomicLong()
    internal val mutableAssistantVersion = MutableStateFlow(0L)
    val assistantWorkspaceVersion = mutableAssistantVersion.asStateFlow()

    val replyNotifications = ReplyNotificationSettings(context)
    internal val keepAlive = AgentSessionKeepAlive(context)
    internal val backgroundOwnership = Any()
    internal var ownerActive = false
    @Volatile internal var networkConnected = true
    internal val pushDirectoryNetwork = MutableStateFlow(PushDirectoryNetwork())
    internal val networkLossEpoch = AtomicLong(0L)
    internal val handledNetworkLossEpoch = AtomicLong(0L)
    internal var workObserver: Job? = null
    internal var reconcileObserver: Job? = null
    @Volatile internal var foreground = false
    internal val clientActivity by lazy { RemoteClientActivity(accountRuntime, ::hasForegroundConversationWork) {
        listOfNotNull(activeOperationJob, startupRecoveryJob)
    } }

    private val publisher = AndroidReplyNotificationPublisher(context, replyNotifications) { target ->
        assistantControllers.any { (token, controller) ->
            assistantPresence.values.any { it.first == token && it.second } &&
                controller.state.value.activeThreadId == target.conversationId &&
                target.agentId == workspaceContext.value.activeWorkspace?.let(::endpointId)
        }
    }

    internal val nativeConversationNotifications = NativeConversationNotifications(
        context,
        scope,
        publisher::update,
        titleFor = ::notificationTitle,
        cancel = publisher::cancel,
        forget = publisher::forget,
    )

    val localSettings by lazy {
        LocalSettingsRuntime(
            replyNotifications,
            nativeConversationNotifications::refreshActive,
            ::reloadDebounceSettings,
            { controller.value?.refreshThreads() },
        )
    }

    init {
        observeRuntimeState()
        if (coldStartOnInit) prepareForUi()
    }

    /** UI 在首帧读取缓存前显式进入普通恢复；后台待命只创建运行时，不调用此入口。 */
    internal fun prepareForUi() = foregroundBootstrap

    val connectedAccountId: String? get() = agentConnection.value.account?.accountId
    val connectedProfileId: String? get() = agentConnection.value.account?.let { profileId(it.origin) }
    val connectedAgentName: String?
        get() {
            val selected = workspaceContext.value.activeWorkspace
            return workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == selected }?.endpoint?.displayName
                ?: agentConnection.value.activeAgentName
        }

    internal val pushDirectory: RemotePushDirectory by lazy {
        RemotePushDirectory(
            workbench = agentConnection,
            network = pushDirectoryNetwork,
            connection = accountRuntime,
            identity = RemotePushIdentity(context),
            carriers = ::carriers,
            backendName = ::backendDisplayName,
        )
    }

    fun followBackgroundJob(jobId: String): Job = quickControl.followBackgroundJob(jobId)

    fun stopFollowingBackgroundJob() = quickControl.stopFollowingBackgroundJob()

    fun clearJobError(jobId: String? = null) = quickControl.clearJobError(jobId)

    fun killBackgroundJob(jobId: String): Job = quickControl.killBackgroundJob(jobId)

    fun setAgentTeamsEnabled(enabled: Boolean): Job = quickControl.setAgentTeamsEnabled(enabled)

    fun selectPermissionPreset(preset: String): Job = quickControl.selectPermissionPreset(preset)

    fun openSubagentPreview(childSessionId: String): Job = quickControl.openSubagentPreview(childSessionId)

    fun closeSubagentPreview() = quickControl.closeSubagentPreview()

    fun setAccountAvatar(owner: String, bytes: ByteArray) = runtimeSetAccountAvatar(owner, bytes)

    internal fun endpointId(key: EndpointKey) =
        digest(Json.canonical(Json.of(listOf(key.origin.value, key.accountId, key.hostId, key.backendId.value, key.workspaceId))))

    internal fun onAppStarting() = runtimeOnAppStarting()

    internal suspend fun runHistoryPrefetch(version: String, network: RemotePrefetchNetwork, conditions: () -> Boolean) = runtimeRunHistoryPrefetch(version, network, conditions)

    fun onAppForegrounded() = runtimeOnAppForegrounded()

    fun onAppBackgrounded() = runtimeOnAppBackgrounded()

    fun login(origin: String, email: String, password: String) = runtimeLogin(origin, email, password)

    suspend fun completeExternalLogin(token: String, loginAttemptId: String) = runtimeCompleteExternalLogin(token, loginAttemptId)

    suspend fun completePairing(value: com.openandroidintelligence.gateway.remote.auth.RemotePairingImport, hostId: String) = runtimeCompletePairing(value, hostId)

    fun refreshPairedHost(hostId: String) = runtimeRefreshPairedHost(hostId)

    fun dismissConnectionError() = runtimeDismissConnectionError()

    fun refreshHosts() = runtimeRefreshHosts()

    fun logout() = runtimeLogout()

    /** 仅供单元测试模拟进程终止重启（停止全部协程并关闭加密存储句柄，但保留本地缓存与选定配置）。 */
    @androidx.annotation.VisibleForTesting
    internal suspend fun closeRuntimeWithoutClearingCacheForTest() = runtimeCloseRuntimeWithoutClearingCacheForTest()

    fun restoreSessionIfAvailable(): Job = runtimeRestoreSessionIfAvailable()

    /** 发现目标 Host 上的所有可用 Agent 与工作区；跨 Host 时不影响既有控制器停留会话页。 */
    fun discover(host: RemoteHostDevice): Job = runtimeDiscover(host)

    /** 切换选定 Agent：跨 Host 与同 Host 跨 Backend 均可随时即时生效，绝不先清空 controller 踢回登录页。 */
    fun selectAgent(
        agent: DiscoveredAgent,
        preferredWorkspace: RemoteWorkspace? = null,
        initialThreadId: String? = null,
    ): Job = selectAgent(agent.key, preferredWorkspace, initialThreadId)

    fun selectAgent(
        agent: AgentKey,
        preferredWorkspace: RemoteWorkspace? = null,
        initialThreadId: String? = null,
    ): Job = launchWorkspaceSelection { ticket, _ ->
        selectAgentLocked(agent, preferredWorkspace, initialThreadId, ticket)
    }

    /** 先确认目标宿主的后端和工作区，再发布新的会话上下文。 */
    fun switchHost(hostId: String): Job = agentConnection.value.hosts.firstOrNull { it.deviceId == hostId }
        ?.let(::switchHost) ?: CompletableDeferred(Unit)

    fun switchHost(host: RemoteHostDevice): Job = launchWorkspaceSelection { ticket, _ ->
        switchHostLocked(host, ticket)
    }

    /** 兼容旧调用入口，委托至双层工作区切换。 */
    fun select(endpoint: RemoteWorkspace): Job = selectWorkspace(endpoint)

    /**
     * 切换工作区：
     * - 同一 Agent 下切换：严禁断开/重建底层连接或认证会话，复用现有通道与 Carrier，仅切换工作区上下文；
     * - 跨 Agent 切换：在锁内委托给 [selectAgentLocked]。
     */
    fun selectWorkspace(workspace: RemoteWorkspace, initialThreadId: String? = null): Job =
        launchWorkspaceSelection { ticket, lossEpochAtStart ->
            selectWorkspaceLocked(workspace, initialThreadId, ticket, lossEpochAtStart)
        }

    /** 自动拉取当前 Agent 下的工作区与会话列表。 */
    fun hydrateWorkspaces(force: Boolean = false): Job = workspaceHydration.hydrate(force)

    /** 在指定工作区下创建新会话（跨工作区时先轻量切换再新建）。 */
    fun createSessionInWorkspace(workspace: RemoteWorkspace): Job = runtimeCreateSessionInWorkspace(workspace)

    /** 离线态点击「离线模式 / 重试」：全程停留在会话页就地重连，严禁销毁控制器或跳回登录页。 */
    fun reconnectInPlace(): Job = reconnectInPlaceInternal(ReconnectReason.MANUAL_RETRY, forceClientControl = false)

    /** 会话列表手动刷新：先退役当前数据面，再完整重建 Client 控制面与当前会话通道。 */
    fun forceRefreshActiveConnection(): Job = reconnectInPlaceInternal(ReconnectReason.MANUAL_REFRESH, forceClientControl = true)

    fun refreshModels(id: String? = repository?.let(::modelThreadId)): Job = runtimeRefreshModels(id)

    fun selectModel(selection: RemoteModelSelection): Job = runtimeSelectModel(selection)

    internal fun assistantAccess(): AssistantAccess = runtimeAssistantAccess()

    internal fun createAssistantSessionController(token: String, expected: AssistantWorkspaceIdentity? = null): WorkbenchController? = runtimeCreateAssistantSessionController(token, expected)

    internal fun reattachAssistantSession(token: String) = assistantControllers[token]

    internal fun releaseAssistantSession(token: String) = runtimeReleaseAssistantSession(token)

    internal fun setAssistantPresence(clientToken: String, sessionToken: String?, visible: Boolean) = runtimeSetAssistantPresence(clientToken, sessionToken, visible)

    internal fun releaseAssistantClient(token: String) = runtimeReleaseAssistantClient(token)

    internal fun isBubbleTargetCurrent(target: ReplyNotificationTarget): Boolean =
        target.profileId == connectedProfileId &&
            target.accountId == connectedAccountId &&
            target.agentId == workspaceContext.value.activeWorkspace?.let(::endpointId)

    internal fun createBubbleConversation(target: ReplyNotificationTarget): WorkbenchController? = runtimeCreateBubbleConversation(target)

    internal fun releaseBubbleConversation(controller: WorkbenchController) = runtimeReleaseBubbleConversation(controller)

    internal suspend fun activateNotificationEndpoint(target: ReplyNotificationTarget): Boolean = runtimeActivateNotificationEndpoint(target)

    internal suspend fun openReplyNotification(target: ReplyNotificationTarget): Boolean = runtimeOpenReplyNotification(target)

    internal suspend fun prepareAssistantHandoff(
        key: AssistantHandoffKey,
        deadlineElapsedRealtimeMs: Long = SystemClock.elapsedRealtime() + ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS,
        isRequestCurrent: () -> Boolean = { true },
    ): AssistantHandoffResult = runtimePrepareAssistantHandoff(key, deadlineElapsedRealtimeMs, isRequestCurrent)

    internal fun cancelAssistantHandoff(key: AssistantHandoffKey) = runtimeCancelAssistantHandoff(key)

    /** 只有目标主工作台消费同一次有效请求时才写入草稿与划转附件。 */
    internal suspend fun consumeAssistantHandoff(key: AssistantHandoffKey): AssistantHandoffResult = runtimeConsumeAssistantHandoff(key)

    /** 仅枚举当前 Remote 账号已登记的完整端点，不读取旧 Core 档案。 */
    fun localOrganizationScopes(): List<ConversationScope> = runtimeLocalOrganizationScopes()

    fun readLocalOrganization(local: ConversationScope): ConversationOrganization =
        EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider).read(local.gatewayId)

    /** 按工作区保存会话顺序，允许当前工作区以外的排序直接落到本地。 */
    fun reorderWorkspaceThreads(workspaceKey: String, orderedIds: List<String>): Job =
        workspaceContext.value.workspaces.firstOrNull { endpointId(it.endpoint.key) == workspaceKey }
            ?.let { reorderWorkspaceThreads(it, orderedIds) } ?: CompletableDeferred(Unit)

    fun reorderWorkspaceThreads(workspace: RemoteWorkspace, orderedIds: List<String>): Job = scope.launch {
        val key = workspace.endpoint.key
        val order = orderedIds.toList()
        selection.withLock { reorderWorkspaceThreadsLocked(key, order) }
    }

    fun updateLocalOrganization(local: ConversationScope, value: ConversationOrganization): ConversationOrganization = runtimeUpdateLocalOrganization(local, value)

    fun loginOrigin(): String = preferences.getString("preferred-origin", null) ?: "https://dsh.r2049.cn"

    fun saveLoginOrigin(origin: String) = runtimeSaveLoginOrigin(origin)

    fun reloadDebounceSettings() = runtimeReloadDebounceSettings()

    internal fun monitorDefaultNetwork() = RemoteNetworkContinuity(
        scope, delayFn, { channel?.takeIf { agentConnection.value.phase == AgentConnectionPhase.CONNECTED && !hasPendingNetworkLoss() } },
        { controller.value }, ::onNetworkLost, ::onNetworkAvailable,
    ).monitor(context)

    fun onNetworkAvailable(routeChanged: Boolean = false) = runtimeOnNetworkAvailable(routeChanged)

    fun onNetworkLost() = runtimeOnNetworkLost()

    fun onBackgroundSessionRestarted() = runtimeOnBackgroundSessionRestarted()

    fun onBackgroundSessionStopped() = runtimeOnBackgroundSessionStopped()
}
