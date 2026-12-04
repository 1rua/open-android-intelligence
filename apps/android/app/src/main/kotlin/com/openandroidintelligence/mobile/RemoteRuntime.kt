package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.mobile.assistant.AssistantHandoffRejectKind
import com.openandroidintelligence.mobile.diagnostics.RuntimeDiagnostics
import com.openandroidintelligence.mobile.diagnostics.RuntimeLogEvent
import com.openandroidintelligence.mobile.diagnostics.recordHandoffPreparation
import android.os.SystemClock
import android.util.Log
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS
import com.openandroidintelligence.conversation.assistant.ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS
import com.openandroidintelligence.conversation.assistant.AssistantHandoffKey
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.AssistantDraftSnapshot
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.control.remote.*
import com.openandroidintelligence.encrypted.store.*
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.facade.PhoneRemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.remote.runtime.RemoteReconnectPolicy
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.kernel.PairingGrantStateHolder
import com.openandroidintelligence.mobile.assistant.*
import com.openandroidintelligence.mobile.conversations.*
import com.openandroidintelligence.mobile.plugins.DeviceCapabilitySyncState
import com.openandroidintelligence.mobile.plugins.ProductionPluginHost
import com.openandroidintelligence.mobile.plugins.RemotePhoneControlComposition
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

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

/** App 的 Remote 装配面：Host/Agent 连接层与 Workspace 上下文层双层解耦，各自独立演化。 */
class RemoteRuntime(
    private val context: Context,
    private val scope: CoroutineScope,
    private val pluginHost: ProductionPluginHost,
    private val grants: PairingGrantStateHolder,
    private val confirmLocally: (suspend (String, String, String) -> Boolean)? = null,
    accountFactory: (RemoteRpcHostHandler) -> RemoteAccountConnection = { ProductionRemoteAccountConnection(context, scope, it) },
    private val localDocumentKeyProvider: AesGcmKeyProvider? = null,
    private val recoveryPolicy: ConnectionRecoveryPolicy = ConnectionRecoveryPolicy(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val reconnectRandom: () -> Double = { Random.nextDouble() },
    private val coldStartOnInit: Boolean = true,
) {
    private val stateLock = Any()
    private val diagnostics = RuntimeDiagnostics.from(context)
    private val mutableAgentConnection = MutableStateFlow(AgentConnectionState())
    val agentConnection: StateFlow<AgentConnectionState> = mutableAgentConnection.asStateFlow()

    private val mutableWorkspaceContext = MutableStateFlow(WorkspaceContextState())
    val workspaceContext: StateFlow<WorkspaceContextState> = mutableWorkspaceContext.asStateFlow()

    private val mutableState = MutableStateFlow(RemoteWorkspaceState())
    val state: StateFlow<RemoteWorkspaceState> = mutableState.asStateFlow()

    private val mutableController = MutableStateFlow<WorkbenchController?>(null)
    val controller: StateFlow<WorkbenchController?> = mutableController.asStateFlow()

    val deviceCapabilityState = MutableStateFlow(DeviceCapabilitySyncState())

    private val selection = Mutex()
    private val selectionRequestLock = Any()
    private val switchGeneration = AtomicLong(0L)
    private val workspaceCachePersistenceLock = Any()
    @Volatile private var activeOperationJob: Job? = null
    private var userSelectionJob: Job? = null
    private var forcedReconnectJob: Job? = null
    @Volatile
    private var startupRecoveryJob: Job? = null
    private var reconnectLoopJob: Job? = null
    private val reconnectWorkerLock = Any()
    @Volatile private var reconnectSupervisor: CompletableJob? = null
    @Volatile private var reconnectWorker: CoroutineScope? = null
    private val backgroundReconnectPolicy by lazy {
        val initial = recoveryPolicy.backgroundReconnectInitialDelayMillis.coerceAtLeast(1L)
        RemoteReconnectPolicy(
            initialDelayMs = initial,
            maxDelayMs = recoveryPolicy.backgroundReconnectMaxDelayMillis.coerceAtLeast(initial),
            jitterRatio = recoveryPolicy.backgroundReconnectJitterRatio,
        )
    }
    @Volatile
    private var coldStartBootstrapped = false
    private val foregroundBootstrap by lazy { bootstrapColdStartCacheFirst() }

    private val preferences = context.getSharedPreferences("remote-workspace-selection-v1", Context.MODE_PRIVATE)
    private val workspaceCatalogCache = RemoteWorkspaceCatalogCache(preferences, ::profileId, ::endpointId)
    private val acpCarrierFactory = AcpSessionCarrier.Factory()
    private val workspaceControllerFactory = RemoteWorkspaceControllerFactory(
        context, localDocumentKeyProvider, { repository?.carrier?.capabilities.orEmpty() }, ::onWorkspaceThreadChanged,
    )
    private val cachedWorkspacesByAgent = LinkedHashMap<AgentKey, List<RemoteWorkspace>>()

    private val phone by lazy {
        confirmLocally?.let { RemotePhoneControlComposition(context, scope, pluginHost, grants, it, localDocumentKeyProvider) }
            ?: RemotePhoneControlComposition(context, scope, pluginHost, grants, metadataKeyProvider = localDocumentKeyProvider)
    }

    private data class Registered(val access: ControlAccessBinding, val registration: AutoCloseable)
    private val registrationLock = Any()
    private val registered = mutableMapOf<RemoteRpcConnectionScope, Registered>()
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
    private val mainSessionDiagnostics = diagnostics?.let { sink ->
        RemoteMainSessionDiagnostics(sink) { owner ->
            val account = accountRuntime.account.value ?: agentConnection.value.account
            account?.takeIf { it.accountId == owner.accountId && profileId(it.origin) == owner.profileId }
        }
    }
    val loginEntryBridge by lazy { RemoteLoginEntryBridge(context, this, scope) }

    // 第一层：Host / Agent 连接层句柄
    @Volatile private var channel: RemoteRpcChannel? = null
    private var channelTransportObserver: Job? = null
    private var observedChannel: RemoteRpcChannel? = null
    @Volatile private var activeCarriers: List<RemoteSessionCarrier> = emptyList()

    // 第二层：Workspace 上下文层句柄
    @Volatile private var repository: RemoteConversationRepository? = null
    @Volatile private var swappableWorkspace: SwappableWorkspaceHandles? = null
    private val hotRepository get() = swappableWorkspace?.repository
    private val hotAttachments get() = swappableWorkspace?.attachments
    private val hotMediaSource get() = swappableWorkspace?.mediaSource
    private val hotCatalog get() = swappableWorkspace?.catalog
    private var activeThreadRef: AtomicReference<String?>? = null
    private var workspaceOwnerJob: Job? = null
    private var ownerAttachmentDraftState: RemoteAttachmentCoordinator.DraftState? = null
    private var ownerMirror: EncryptedConversationMirror? = null
    private var ownerMedia: EncryptedHistoryMediaCache? = null
    private var ownerMediaSource: RemoteAuthenticatedMediaSource? = null
    private var ownerConversationScope: ConversationScope? = null

    private val quickControl = RemoteQuickControlRuntime(
        scope = scope,
        currentThread = { activeThreadRef?.get() },
        onlineRepository = {
            repository?.takeIf { hotRepository?.isOnline == true && it.carrier.channel === channel && !hasPendingNetworkLoss() }
        },
        ownsConversation = { repo, id -> repository === repo && activeThreadRef?.get() == id && !hasPendingNetworkLoss() },
        errorCodeOf = ::errorCodeOf,
    )
    val quickControlState: StateFlow<SessionQuickControlState> = quickControl.quickControlState

    private val workspaceHydration = RemoteWorkspaceHydration(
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

    private val assistantControllers = ConcurrentHashMap<String, WorkbenchController>()
    private val assistantPresence = ConcurrentHashMap<String, Pair<String?, Boolean>>()
    private data class HandoffReceiver(
        val controller: WorkbenchController,
        val threadId: String?,
        val editor: WorkbenchController.AssistantHandoffEditorSnapshot,
    )

    private class PreparedAssistantHandoff(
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

    private val assistantHandoffLock = Any()
    private val preparedHandoffs = mutableMapOf<String, PreparedAssistantHandoff>()
    private val handoffReceivers = mutableMapOf<String, HandoffReceiver>()
    private val mutableAssistantHandoffCompletions = MutableSharedFlow<Pair<AssistantHandoffKey, AssistantHandoffResult>>(
        extraBufferCapacity = 16,
    )
    internal val assistantHandoffCompletions = mutableAssistantHandoffCompletions.asSharedFlow()
    private val assistantWrappers = ConcurrentHashMap<String, AssistantAttachmentDraftCoordinator>()
    private class AssistantSurface(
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

    private val assistantSurfaceLock = Any()
    private val assistantSurfaces = LinkedHashMap<String, AssistantSurface>()
    @Volatile private var assistantIdentity: AssistantWorkspaceIdentity? = null
    @Volatile private var assistantWorkspace: AssistantConversationWorkspace? = null
    @Volatile private var surfaceRepository: RemoteConversationRepository? = null

    private val modelSequence = AtomicLong()
    private val mutableAssistantVersion = MutableStateFlow(0L)
    val assistantWorkspaceVersion = mutableAssistantVersion.asStateFlow()

    val replyNotifications = ReplyNotificationSettings(context)
    private val keepAlive = AgentSessionKeepAlive(context)
    private val backgroundOwnership = Any()
    private var ownerActive = false
    @Volatile private var networkConnected = true
    private val networkLossEpoch = AtomicLong(0L)
    private val handledNetworkLossEpoch = AtomicLong(0L)
    private var workObserver: Job? = null
    private var reconcileObserver: Job? = null
    @Volatile private var foreground = false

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
        scope.launch {
            accountRuntime.hosts.collect { devices ->
                if (agentConnection.value.account == accountRuntime.account.value) {
                    val previousHosts = agentConnection.value.hosts.associateBy { it.deviceId }
                    updateLayerStates(agentTransform = { it.withHostDirectory(devices) })
                    val activeHostId = agentConnection.value.activeAgent?.hostId
                    if (activeHostId != null && devices.firstOrNull { it.deviceId == activeHostId }?.online == true &&
                        previousHosts[activeHostId]?.online != true
                    ) {
                        requestImmediateDataReconnect()
                    }
                }
            }
        }
        scope.launch {
            accountRuntime.clientControlGeneration.collect { requestImmediateDataReconnect() }
        }
        scope.launch {
            accountRuntime.clientFailureSnapshot.collect { failure ->
                if (failure == null) return@collect
                selection.withLock {
                    if (currentWorkspaceClientFailure() == failure && workspaceContext.value.activeWorkspace != null) {
                        handleAuthRevoked(failure.code)
                    }
                }
            }
        }
        scope.launch {
            accountRuntime.dataConnectionClosures.collect(::handleDataConnectionClosure)
        }
        scope.launch {
            combine(
                nativeConversationNotifications.sessions,
                replyNotifications.enabled,
                replyNotifications.allowed,
            ) { _, _, _ -> Unit }.collect { refreshBackgroundWork() }
        }
        if (coldStartOnInit) prepareForUi()
    }

    private fun putCachedWorkspaces(agentKey: AgentKey, workspaces: List<RemoteWorkspace>) {
        synchronized(stateLock) {
            cachedWorkspacesByAgent[agentKey] = workspaces
        }
    }

    private fun clearCachedWorkspaces() {
        synchronized(stateLock) {
            cachedWorkspacesByAgent.clear()
        }
    }

    /** 在独立持久化锁下串行落盘工作区列表，并在 stateLock 内复检代际后更新内存缓存，避免磁盘 commit 阻塞状态锁。 */
    private fun persistAgentWorkspacesIfCurrent(
        agentKey: AgentKey,
        workspaces: List<RemoteWorkspace>,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = synchronized(workspaceCachePersistenceLock) {
        if (!stillCurrent()) return@synchronized false
        workspaceCatalogCache.saveAgentWorkspaces(agentKey, workspaces)
        synchronized(stateLock) {
            if (!stillCurrent()) return@synchronized false
            cachedWorkspacesByAgent[agentKey] = workspaces
        }
        true
    }

    /** 是否存在尚未在 selection 锁内完成拆线的断网代际。 */
    private fun hasPendingNetworkLoss(): Boolean = networkLossEpoch.get() > handledNetworkLossEpoch.get()

    /** 在 selection 锁内原子消费截至 targetEpoch 的断网清理，避免被取消时半拆线却提前吞掉断网代际。 */
    private suspend fun consumePendingNetworkLossLocked(targetEpoch: Long = networkLossEpoch.get()): Boolean {
        if (targetEpoch <= handledNetworkLossEpoch.get()) return false
        withContext(NonCancellable) {
            try {
                if (hotRepository?.isOnline == true) {
                    detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
                }
                closeChannelOnly()
            } finally {
                handledNetworkLossEpoch.updateAndGet { current -> maxOf(current, targetEpoch) }
            }
        }
        return true
    }

    private fun Throwable.isTrueCancellation(): Boolean =
        this is CancellationException && this !is TimeoutCancellationException

    private fun updateLayerStates(
        agentTransform: (AgentConnectionState) -> AgentConnectionState = { it },
        workspaceTransform: (WorkspaceContextState) -> WorkspaceContextState = { it },
    ) {
        synchronized(stateLock) {
            val prevWorkspace = mutableWorkspaceContext.value
            val nextAgent = agentTransform(mutableAgentConnection.value)
            val nextWorkspace = workspaceTransform(prevWorkspace)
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

    private fun synthesizeLegacyState(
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

    /** 冷启动缓存优先同步引导：命中本地账号与上次工作区缓存时首帧即进入会话页，后台静默建链与宽限期重试。 */
    private fun bootstrapColdStartCacheFirst() {
        val cachedAccount = accountRuntime.peekRestorableAccount() ?: return
        val avatarBase64 = avatar(cachedAccount)
        val cachedAgents = workspaceCatalogCache.loadDiscoveredAgents(cachedAccount)
        cachedAgents.forEach { agent ->
            val list = workspaceCatalogCache.loadCachedAgentWorkspaces(agent.key)
            if (list.isNotEmpty()) putCachedWorkspaces(agent.key, list)
        }
        val savedWorkspace = workspaceCatalogCache.loadSavedSelection(cachedAccount)
        if (savedWorkspace == null) {
            updateLayerStates(
                agentTransform = {
                    it.copy(
                        account = cachedAccount,
                        agents = cachedAgents,
                        accountAvatarBase64 = avatarBase64,
                    )
                },
            )
            // 无上次工作区时，复用账号恢复入口；先标记冷启动已完成引导再触发恢复，避免竞态重入。
            coldStartBootstrapped = true
            startupRecoveryJob = restoreSessionIfAvailable()
            return
        }
        val agentKey = AgentKey.fromEndpointKey(savedWorkspace.endpoint.key)
        val cachedAgentWorkspaces = workspaceCatalogCache.loadCachedAgentWorkspaces(agentKey).let { existing ->
            if (existing.any { it.endpoint.key == savedWorkspace.endpoint.key }) existing
            else existing + savedWorkspace
        }
        putCachedWorkspaces(agentKey, cachedAgentWorkspaces)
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
    private fun mountOfflineWorkspaceSynchronously(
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

    /** UI 在首帧读取缓存前显式进入普通恢复；后台待命只创建运行时，不调用此入口。 */
    internal fun prepareForUi() = foregroundBootstrap

    private fun buildOfflineWorkspaceHandle(workspace: RemoteWorkspace, initialHealth: StreamHealth): PreparedWorkspaceHandles {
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

    private fun publishOfflineWorkspaceHandle(handle: PreparedWorkspaceHandles, initialThreadId: String? = null) {
        installWorkspaceHandles(handle)
        observeBackgroundWork()
        mainSessionDiagnostics.applyPublishedWorkspaceSelection(scope, handle, initialThreadId)
    }

    private fun installWorkspaceHandles(handle: PreparedWorkspaceHandles, online: OnlineWorkspaceBinding? = null) {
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

    private suspend fun runColdStartGracefulRecovery(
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
            val lossEpochAtAttempt = networkLossEpoch.get()
            val result = selection.withLock {
                if (switchGeneration.get() != ticket) return@withLock AttemptResult.CANCELLED
                if (workspaceContext.value.activeWorkspace != targetWorkspace.endpoint.key) return@withLock AttemptResult.CANCELLED
                consumePendingNetworkLossLocked(lossEpochAtAttempt)
                try {
                    val restored = accountRuntime.restore() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
                    if (restored != expectedAccount && accountRuntime.account.value != restored) {
                        throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
                    }
                    runCatching { refreshHostsInternal() }.onFailure { if (it.isTrueCancellation()) throw it }
                    connectAndUpgradeCurrentWorkspaceLocked(restored, targetWorkspace)
                    AttemptResult.SUCCESS
                } catch (failure: Exception) {
                    if (failure.isTrueCancellation()) throw failure
                    if (switchGeneration.get() != ticket) return@withLock AttemptResult.CANCELLED
                    val code = errorCodeOf(failure)
                    lastErrorCode = code
                    val terminal = workspaceAuthorizationFailure(code)
                    if (terminal != null) {
                        handleAuthRevoked(terminal)
                        AttemptResult.AUTH_REVOKED
                    } else {
                        AttemptResult.FAILED
                    }
                }
            }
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

    private enum class AttemptResult { SUCCESS, FAILED, AUTH_REVOKED, CANCELLED }

    /** 标题来自同账号、同端点的会话目录，路由用的编码身份不作为展示标题。 */
    private fun notificationTitle(target: ReplyNotificationTarget): String? {
        val account = agentConnection.value.account ?: return null
        if (target.profileId != profileId(account.origin) || target.accountId != account.accountId) return null

        fun matchesId(candidateId: String): Boolean {
            if (candidateId == target.conversationId) return true
            val decodedTarget = runCatching { RemoteLocalIds.decode(target.conversationId) }.getOrNull()
            if (decodedTarget != null && candidateId == decodedTarget) return true
            val decodedCandidate = runCatching { RemoteLocalIds.decode(candidateId) }.getOrNull()
            if (decodedCandidate != null) {
                if (decodedCandidate == target.conversationId) return true
                if (decodedTarget != null && decodedCandidate == decodedTarget) return true
            }
            return false
        }

        fun findTitle(threads: List<ConversationSummary>?): String? =
            threads?.firstOrNull { matchesId(it.id.value) }?.title
                ?.let { ContextInjectionFilter.sanitizeSummaryText(it) }
                ?.takeIf { it.isNotBlank() }

        val mainController = controller.value
        val mainState = mainController?.state?.value
        if (mainState != null && mainState.activeThreadId?.let(::matchesId) == true) {
            ContextInjectionFilter.sanitizeSummaryText(mainState.activeThreadTitle)
                .takeIf { it.isNotBlank() }
                ?.let { return it }
        }
        val mainThreads = (mainState?.threads as? Loadable.Ready)?.value
        findTitle(mainThreads)?.let { return it }

        for (assistant in assistantControllers.values) {
            val aState = assistant.state.value
            if (aState.activeThreadId?.let(::matchesId) == true) {
                ContextInjectionFilter.sanitizeSummaryText(aState.activeThreadTitle)
                    .takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            val aThreads = (aState.threads as? Loadable.Ready)?.value
            findTitle(aThreads)?.let { return it }
        }

        val owner = ownerConversationScope
        if (owner == null || (target.profileId == owner.profileId && target.accountId == owner.accountId &&
                (target.agentId == null || target.agentId == owner.gatewayId))
        ) {
            runCatching { findTitle(ownerMirror?.threads()) }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun refreshBackgroundWork(foregrounded: Boolean = false) = synchronized(backgroundOwnership) {
        val work = ownerActive && networkConnected && repository != null && agentConnection.value.account != null &&
            replyNotifications.enabled.value && replyNotifications.allowed.value &&
            (controller.value?.hasActiveWork?.value == true || assistantWorkspace?.hasActiveWork?.value == true ||
                nativeConversationNotifications.sessions.value.any {
                    (it.status == NativeConversationStatus.QUEUED || it.status == NativeConversationStatus.RUNNING) &&
                        it.target.agentId == workspaceContext.value.activeWorkspace?.let(::endpointId)
                })
        if (foregrounded) keepAlive.onForegrounded(work) else keepAlive.update(work, foreground)
    }

    private fun observeBackgroundWork() {
        workObserver?.cancel()
        reconcileObserver?.cancel()
        synchronized(backgroundOwnership) { ownerActive = true }
        workObserver = scope.launch {
            val main = controller.value ?: return@launch
            val assistant = assistantWorkspace?.hasActiveWork ?: MutableStateFlow(false)
            combine(main.hasActiveWork, assistant) { _, _ -> Unit }.collect { refreshBackgroundWork() }
        }
        val activeRepo = repository
        val selectedKey = activeRepo?.workspace?.endpoint?.key ?: workspaceContext.value.activeWorkspace
        if (activeRepo != null && selectedKey != null && activeRepo.carrier.backend in setOf("harness", "codex")) {
            reconcileObserver = scope.launch {
                reconcileActiveNotifications(activeRepo, selectedKey)
                while (currentCoroutineContext().isActive) {
                    delay(15_000L)
                    reconcileActiveNotifications(activeRepo, selectedKey)
                }
            }
        }
    }
    private suspend fun reconcileActiveNotifications(repo: RemoteConversationRepository?, key: EndpointKey?) {
        if (!networkConnected || repo == null || key == null || repository !== repo || repo.workspace.endpoint.key != key) return
        if (repo.carrier.backend !in setOf("harness", "codex")) return
        val targetAgent = endpointId(key)
        val due = nativeConversationNotifications.reconciliationRequests(targetAgent)
        for (request in due) {
            if (!currentCoroutineContext().isActive || !networkConnected || repository !== repo || repo.workspace.endpoint.key != key) return
            try {
                val snapshot = repo.fetchReconciliationSnapshot(request.session.target.conversationId)
                nativeConversationNotifications.reconcile(
                    request,
                    snapshot.activeGenerationId?.let { it to "running" },
                    snapshot.messages,
                    activityKnown = snapshot.activityKnown,
                )
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                // 对账失败时保留待核对状态，等待后续恢复或周期重试。
            }
        }
    }

    val connectedAccountId: String? get() = agentConnection.value.account?.accountId
    val connectedProfileId: String? get() = agentConnection.value.account?.let { profileId(it.origin) }
    val connectedAgentName: String?
        get() {
            val selected = workspaceContext.value.activeWorkspace
            return workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == selected }?.endpoint?.displayName
                ?: agentConnection.value.activeAgentName
        }

    /** 只借当前已认证端点和明确会话，不创建连接、不选工作区，也不创建对话。 */
    fun borrowPushSession(): com.openandroidintelligence.mobile.push.RemotePushSession? {
        val borrowed = channel ?: return null
        val ownedRepository = repository ?: return null
        val selected = workspaceContext.value.activeWorkspace ?: return null
        val thread = controller.value?.state?.value?.activeThreadId ?: return null
        val sessionId = runCatching { RemoteLocalIds.decode(thread) }.getOrNull() ?: return null
        val identity = com.openandroidintelligence.mobile.push.RemotePushIdentity(context)
        val peer = runCatching { accountRuntime.authenticatedPeer(borrowed.scope.connectionId) }.getOrNull() ?: return null
        val target = runCatching {
            identity.target(peer, selected.backendId.value, selected.workspaceId, sessionId)
        }.getOrNull() ?: return null
        val label = connectedAgentName ?: return null
        fun current(): Boolean = channel === borrowed && repository === ownedRepository &&
            workspaceContext.value.activeWorkspace == selected &&
            controller.value?.state?.value?.activeThreadId == thread &&
            accountRuntime.account.value?.let {
                it.origin == target.origin && it.accountId == target.accountId && it.epoch == target.accountEpoch
            } == true &&
            runCatching { accountRuntime.authenticatedPeer(borrowed.scope.connectionId) == peer }.getOrDefault(false) &&
            identity.isCurrent(target)
        if (!current()) return null
        return object : com.openandroidintelligence.mobile.push.RemotePushSession {
            override val target = target
            override val label = "$label · $sessionId"
            override fun isCurrent() = current()
            override suspend fun notifyReference(
                requestId: String,
                reference: com.openandroidintelligence.mobile.push.RemotePushReference,
                beforeSend: () -> Unit,
            ) {
                fun checkCurrent() {
                    beforeSend()
                    check(current()) { "PUSH_SESSION_CHANGED" }
                }
                val guarded = object : RemoteRpcChannel by borrowed {
                    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
                        checkCurrent()
                        val result = borrowed.invoke(method, params, requestId, timeoutMs)
                        checkCurrent()
                        return result
                    }
                }
                val carrier = carriers(guarded).firstOrNull { it.backend == selected.backendId.value }
                    ?: error("PUSH_BACKEND_UNAVAILABLE")
                checkCurrent()
                carrier.prompt(sessionId, requestId, listOf(Json.of(mapOf("type" to "text", "text" to Json.canonical(reference.encode())))))
                checkCurrent()
            }
        }
    }

    private fun access(connection: RemoteRpcConnectionScope): ControlAccessBinding {
        var discarded: AutoCloseable? = null
        try {
            return synchronized(registrationLock) {
                val peer = accountRuntime.authenticatedPeer(connection.connectionId)
                check(peer.scope == connection && peer.role == RemoteRole.HOST) { "REMOTE_HOST_BINDING_MISMATCH" }
                val active = accountRuntime.account.value ?: error("ACCOUNT_AUTH_REQUIRED")
                check(active.origin == connection.origin && active.accountId == connection.accountId) { "REMOTE_ACCOUNT_BINDING_MISMATCH" }
                fun current() = accountRuntime.account.value == active &&
                    runCatching { accountRuntime.authenticatedPeer(connection.connectionId) == peer }.getOrDefault(false)
                registered[connection]?.let {
                    check(it.access.authorizationEpoch == active.epoch) { "REMOTE_AUTHORIZATION_CHANGED" }
                    return@synchronized it.access
                }
                val access = ControlAccessBinding(
                    RemoteControlPrincipal(
                        ControlOrigin.fromCanonical(connection.origin),
                        connection.accountId,
                        connection.clientDeviceId,
                        connection.hostDeviceId,
                        peer.peerFingerprint,
                        peer.localFingerprint,
                    ),
                    active.epoch,
                    connection.connectionId,
                    connection.generation,
                )
                val registration = phone.register(access, ::current)
                if (!current()) {
                    discarded = registration
                    error("REMOTE_AUTHORIZATION_CHANGED")
                }
                registered[connection] = Registered(access, registration)
                access
            }
        } finally {
            discarded?.close()
        }
    }

    private suspend fun beginAccountReset(
        authenticate: suspend () -> Boolean,
    ) = coroutineScope {
        // 账号重置与 Host 发现、会话恢复使用同一把锁，先取消旧请求再交接控制器。
        val accountResetJob = coroutineContext.job
        synchronized(selectionRequestLock) {
            switchGeneration.incrementAndGet()
            activeOperationJob?.cancel()
            reconnectLoopJob?.cancel()
            activeOperationJob = accountResetJob
            userSelectionJob = accountResetJob
        }
        selection.withLock {
            updateLayerStates(agentTransform = { it.copy(busy = true, errorCode = null) })
            try {
                retireAllAndClearController()
                val canRefreshHosts = try {
                    authenticate()
                } catch (failure: Exception) {
                    // 登录失败且原授权已撤销时，登录页不能继续展示先前缓存的账号。
                    if (!failure.isTrueCancellation() && accountRuntime.account.value == null) {
                        updateLayerStates(agentTransform = { AgentConnectionState(busy = true) },
                            workspaceTransform = { WorkspaceContextState() })
                    }
                    throw failure
                }
                val acc = accountRuntime.account.value
                updateLayerStates(
                    agentTransform = {
                        AgentConnectionState(
                            account = acc,
                            busy = true,
                            accountAvatarBase64 = acc?.let(::avatar),
                        )
                    },
                    workspaceTransform = { WorkspaceContextState() },
                )
                if (canRefreshHosts) {
                    refreshHostsInternal()
                }
            } finally {
                updateLayerStates(agentTransform = { it.copy(busy = false) })
            }
        }
    }

    fun login(origin: String, email: String, password: String) = scope.launch {
        loginEntryBridge.cancelLocal()
        try {
            beginAccountReset {
                canBrowseRegisteredHosts(accountRuntime.login(origin, email, password))
            }
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            fail(failure)
        }
    }

    suspend fun completeExternalLogin(token: String, loginAttemptId: String) {
        beginAccountReset {
            canBrowseRegisteredHosts(accountRuntime.loginAccountToken("https://dsh.r2049.cn", token, loginAttemptId))
        }
    }

    /** Client 与 Host 均未取得凭据时账号不会激活，必须把固定登录错误返回给登录页。 */
    private fun canBrowseRegisteredHosts(result: RemoteLoginResult): Boolean {
        if (result.client.state == RemoteRoleRegistrationState.FAILED &&
            result.host.state == RemoteRoleRegistrationState.FAILED
        ) {
            val reason = listOfNotNull(result.client.errorCode, result.host.errorCode)
                .firstOrNull { it != "REMOTE_ROLE_REGISTRATION_FAILED" }
            throw RemoteRpcException(reason ?: "REMOTE_ROLE_REGISTRATION_FAILED")
        }
        return result.client.state == RemoteRoleRegistrationState.REGISTERED
    }

    suspend fun completePairing(value: com.openandroidintelligence.gateway.remote.auth.RemotePairingImport, hostId: String) {
        beginAccountReset {
            accountRuntime.importPairing(value)
            false
        }
    }

    fun refreshPairedHost(hostId: String) = scope.launch {
        try {
            refreshHostsInternal()
            currentCoroutineContext().ensureActive()
            val host = agentConnection.value.hosts.firstOrNull { it.deviceId == hostId } ?: error("PAIRING_DEVICE_CONFLICT")
            discover(host).join()
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            fail(failure)
        }
    }

    fun restoreSessionIfAvailable(): Job {
        val (jobToRun, shouldStart) = synchronized(stateLock) {
            val activeStartup = startupRecoveryJob
            if (coldStartBootstrapped && activeStartup != null && activeStartup.isActive) {
                return@synchronized activeStartup to false
            }
            if (coldStartBootstrapped && agentConnection.value.phase != AgentConnectionPhase.DISCONNECTED) {
                return@synchronized CompletableDeferred(Unit) to false
            }
            if (accountRuntime.account.value != null && agentConnection.value.hosts.isNotEmpty()) {
                return@synchronized CompletableDeferred(Unit) to false
            }
            if (activeStartup != null && activeStartup.isActive) {
                return@synchronized activeStartup to false
            }
            val createdJob = scope.launch(start = CoroutineStart.LAZY) {
                if (agentConnection.value.busy) return@launch
                // 若本地已有未吊销账号与上次工作区缓存（例如测试关闭 coldStartOnInit 后显式调用恢复），
                // 先在宽限期前挂载缓存并把 accountRuntime.restore() 纳入 runColdStartGracefulRecovery 宽限重试，避免提前 fail()。
                val peekedAccount = accountRuntime.peekRestorableAccount()
                val peekedSaved = peekedAccount?.let { workspaceCatalogCache.loadSavedSelection(it) }
                if (peekedAccount != null && peekedSaved != null && mutableController.value == null) {
                    val agentKey = AgentKey.fromEndpointKey(peekedSaved.endpoint.key)
                    val cachedAgents = workspaceCatalogCache.loadDiscoveredAgents(peekedAccount)
                    val cachedAgentWorkspaces = workspaceCatalogCache.loadCachedAgentWorkspaces(agentKey).let { list ->
                        if (list.any { it.endpoint.key == peekedSaved.endpoint.key }) list else list + peekedSaved
                    }
                    putCachedWorkspaces(agentKey, cachedAgentWorkspaces)
                    val cachedSessions = withContext(Dispatchers.IO) {
                        loadCachedWorkspaceSessionsSnapshot(cachedAgentWorkspaces)
                    }
                    val mounted = selection.withLock {
                        if (mutableController.value != null) {
                            false
                        } else {
                            mountOfflineWorkspaceSynchronously(
                                workspace = peekedSaved,
                                cachedAgentWorkspaces = cachedAgentWorkspaces,
                                cachedSessions = cachedSessions,
                                activeHostName = cachedAgents.firstOrNull { it.key == agentKey }?.hostName,
                                activeAgentName = cachedAgents.firstOrNull { it.key == agentKey }?.displayName
                                    ?: peekedSaved.endpoint.key.backendId.value,
                                extraAgentTransform = { current ->
                                    current.copy(
                                        account = peekedAccount,
                                        agents = if (current.agents.isEmpty()) cachedAgents else current.agents,
                                        accountAvatarBase64 = avatar(peekedAccount),
                                    )
                                },
                            )
                        }
                    }
                    if (mounted) {
                        runColdStartGracefulRecovery(peekedAccount, peekedSaved)
                        return@launch
                    }
                }
                updateLayerStates(agentTransform = { it.copy(busy = true) })
                try {
                    // 后台已发布的账号可能只启动了 Host，前台恢复需要让账号层补齐 Client。
                    val account = accountRuntime.restore()
                    if (account == null) {
                        updateLayerStates(agentTransform = { it.copy(account = null) })
                        return@launch
                    }
                    val cachedAgents = workspaceCatalogCache.loadDiscoveredAgents(account)
                    updateLayerStates(
                        agentTransform = {
                            it.copy(
                                account = account,
                                agents = if (it.agents.isEmpty()) cachedAgents else it.agents,
                                accountAvatarBase64 = avatar(account),
                            )
                        },
                    )
                    val saved = workspaceCatalogCache.loadSavedSelection(account)
                    if (saved != null && mutableController.value == null) {
                        val agentKey = AgentKey.fromEndpointKey(saved.endpoint.key)
                        val cachedAgentWorkspaces = workspaceCatalogCache.loadCachedAgentWorkspaces(agentKey).let { list ->
                            if (list.any { it.endpoint.key == saved.endpoint.key }) list else list + saved
                        }
                        putCachedWorkspaces(agentKey, cachedAgentWorkspaces)
                        val cachedSessions = withContext(Dispatchers.IO) {
                            loadCachedWorkspaceSessionsSnapshot(cachedAgentWorkspaces)
                        }
                        val mounted = selection.withLock {
                            if (mutableController.value != null) {
                                false
                            } else {
                                mountOfflineWorkspaceSynchronously(
                                    workspace = saved,
                                    cachedAgentWorkspaces = cachedAgentWorkspaces,
                                    cachedSessions = cachedSessions,
                                    activeHostName = agentConnection.value.agents.firstOrNull { it.key == agentKey }?.hostName,
                                    activeAgentName = agentConnection.value.agents.firstOrNull { it.key == agentKey }?.displayName
                                        ?: saved.endpoint.key.backendId.value,
                                )
                            }
                        }
                        if (mounted) {
                            runColdStartGracefulRecovery(account, saved)
                        } else if (agentConnection.value.phase != AgentConnectionPhase.CONNECTED) {
                            refreshHostsInternal()
                        }
                    } else if (agentConnection.value.phase != AgentConnectionPhase.CONNECTED) {
                        refreshHostsInternal()
                    }
                } catch (failure: Exception) {
                    if (failure.isTrueCancellation()) throw failure
                    fail(failure)
                } finally {
                    updateLayerStates(agentTransform = { it.copy(busy = false) })
                }
            }
            startupRecoveryJob = createdJob
            createdJob to true
        }
        if (shouldStart) jobToRun.start()
        return jobToRun
    }

    fun dismissConnectionError() {
        updateLayerStates(agentTransform = { it.copy(errorCode = null) })
    }

    fun refreshHosts() = scope.launch {
        try {
            refreshHostsInternal()
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            fail(failure)
        }
    }

    private suspend fun refreshHostsInternal() {
        val active = accountRuntime.account.value ?: return
        val generation = accountRuntime.clientControlGeneration.value
        val devices = accountRuntime.listHosts()
        if (accountRuntime.account.value == active && agentConnection.value.account == active) {
            updateLayerStates(
                agentTransform = { current ->
                    if (accountRuntime.clientControlGeneration.value != generation || current.account != active) {
                        return@updateLayerStates current
                    }
                    current.withHostDirectory(devices).copy(errorCode = null)
                },
            )
        }
    }

    private fun AgentConnectionState.withHostDirectory(devices: List<RemoteHostDevice>): AgentConnectionState {
        val onlineById = devices.associate { it.deviceId to it.online }
        return copy(hosts = devices, agents = agents.map { agent ->
            agent.copy(hostOnline = onlineById[agent.key.hostId] ?: agent.hostOnline)
        })
    }

    /** 发现目标 Host 上的所有可用 Agent 与工作区；跨 Host 时不影响既有控制器停留会话页。 */
    fun discover(host: RemoteHostDevice): Job = synchronized(selectionRequestLock) {
        val request = HostDiscoveryRequest(host, switchGeneration.incrementAndGet(), agentConnection.value.account, networkLossEpoch.get())
        val previousLoop = reconnectLoopJob
        val previousJob = activeOperationJob
        scope.launch(start = CoroutineStart.LAZY) {
            runHostDiscovery(request, previousLoop, previousJob)
        }.also {
            activeOperationJob = it
            userSelectionJob = it
            // 同步发布浏览目标，页面无需等待发现结果或原会话恢复。
            updateLayerStates(agentTransform = { current ->
                if (current.account != request.account || current.browsedHostId == host.deviceId) current
                else current.copy(browsedHostId = host.deviceId, backendFailures = emptyMap())
            })
        }
    }.also { it.start() }

    private data class HostDiscoveryRequest(
        val host: RemoteHostDevice,
        val ticket: Long,
        val account: RemoteActiveAccount?,
        val lossEpoch: Long,
    )

    private fun ownsDiscovery(request: HostDiscoveryRequest): Boolean =
        switchGeneration.get() == request.ticket && agentConnection.value.account == request.account

    private fun canPublishDiscovery(request: HostDiscoveryRequest): Boolean =
        ownsDiscovery(request) && accountRuntime.account.value == request.account

    private suspend fun runHostDiscovery(request: HostDiscoveryRequest, previousLoop: Job?, previousJob: Job?) {
        try {
            previousLoop?.cancel()
            previousJob?.cancel()
            selection.withLock {
                if (!ownsDiscovery(request)) return@withLock
                updateLayerStates(agentTransform = {
                    it.copy(busy = true, switchingAgent = null, switchingHostId = null, reconnectingInPlace = false, errorCode = null)
                })
                val previousWorkspace = currentWorkspace(request.account)
                consumePendingNetworkLossLocked(request.lossEpoch)
                discoverHostLocked(request, previousWorkspace)
            }
        } finally {
            withContext(NonCancellable) {
                if (ownsDiscovery(request)) clearAgentSelectionProgress()
            }
        }
    }

    private suspend fun discoverHostLocked(request: HostDiscoveryRequest, previousWorkspace: RemoteWorkspace?) {
        var borrowed = channel?.takeIf { it.scope.hostDeviceId == request.host.deviceId }
        var discovery: RemoteRpcChannel? = null
        var ownError: String? = null
        try {
            runWorkspaceOperation(onFailure = { failure ->
                currentCoroutineContext().ensureActive()
                if (ownsDiscovery(request)) {
                    ownError = errorCodeOf(failure)
                    fail(failure)
                }
            }) {
                borrowed = probeDiscoveryChannel(borrowed)
                if (borrowed == null) prepareTemporaryDiscoveryChannel(previousWorkspace)
                val opened = borrowed?.also { diagnostics?.tunnel(RuntimeLogEvent.CONNECTION_REUSED, it) }
                    ?: openDiagnosticChannel(request.host.deviceId)
                discovery = opened
                if (!canPublishDiscovery(request)) return
                val catalog = loadHostDiscoveryCatalog(request, opened) ?: return
                publishDiscoveredHost(request, catalog)
            }
        } finally {
            try {
                withContext(NonCancellable) { if (discovery !== borrowed) discovery?.close() }
            } finally {
                // 关闭完成后恢复原会话。新选择或换账号可以取消恢复。
                if (borrowed == null) restoreAfterDiscovery(request, previousWorkspace, ownError)
            }
        }
    }

    private suspend fun probeDiscoveryChannel(borrowed: RemoteRpcChannel?): RemoteRpcChannel? {
        if (borrowed == null) return null
        return try {
            borrowed.invoke("harness.transport.describe", JsonValue.JObject(emptyList()))
            borrowed
        } catch (failure: RemoteRpcException) {
            if (!failure.canReplaceProbedChannel()) throw failure
            android.util.Log.w("RemoteRuntime", "DISCOVERY_CHANNEL_NOT_SENT", failure)
            null
        } catch (failure: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            android.util.Log.w("RemoteRuntime", "DISCOVERY_CHANNEL_PROBE_TIMEOUT", failure)
            null
        }
    }

    private suspend fun prepareTemporaryDiscoveryChannel(previousWorkspace: RemoteWorkspace?) {
        modelSequence.incrementAndGet()
        if (previousWorkspace != null && mutableController.value != null) {
            // 跨宿主发现期间保留原工作台，由本地镜像接管。
            detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
        }
        closeChannelOnly()
    }

    private class HostDiscoveryCatalog {
        val failures = linkedMapOf<String, String>()
        val agents = mutableListOf<DiscoveredAgent>()
        val workspacesByAgent = linkedMapOf<AgentKey, List<RemoteWorkspace>>()
    }

    private suspend fun loadHostDiscoveryCatalog(request: HostDiscoveryRequest, channel: RemoteRpcChannel): HostDiscoveryCatalog? {
        val result = HostDiscoveryCatalog()
        val origin = RemoteServiceOrigin.fromCanonicalOrigin(channel.scope.origin)
        val host = request.host
        for (carrier in carriers(channel)) {
            val agent = AgentKey(origin, channel.scope.accountId, host.deviceId, BackendId(carrier.backend))
            val workspaces = runWorkspaceOperation(onFailure = { failure ->
                currentCoroutineContext().ensureActive()
                result.failures[carrier.backend] = errorCodeOf(failure)
                null
            }) { carrier.workspaces().withHostNames(host.name, carrier.backend) }
            if (!canPublishDiscovery(request)) return null
            if (workspaces == null) continue
            val backendLabel = backendDisplayName(carrier.backend)
            result.agents += DiscoveredAgent(agent, host.name, backendLabel, "${host.name} · $backendLabel", host.online,
                availability = EndpointAvailability.AVAILABLE)
            result.workspacesByAgent[agent] = workspaces
            workspaceHydration.invalidate()?.cancel()
            persistAgentWorkspacesIfCurrent(agent, workspaces)
        }
        return result
    }

    private fun publishDiscoveredHost(request: HostDiscoveryRequest, catalog: HostDiscoveryCatalog) = synchronized(stateLock) {
        if (!canPublishDiscovery(request)) return@synchronized
        updateLayerStates(
            agentTransform = { current ->
                val merged = (current.agents.filterNot { it.key.hostId == request.host.deviceId } + catalog.agents).distinctBy { it.key }
                request.account?.let { workspaceCatalogCache.saveDiscoveredAgents(it, merged) }
                current.copy(agents = merged, backendFailures = catalog.failures)
            },
            workspaceTransform = { current ->
                cachedWorkspacesByAgent.putAll(catalog.workspacesByAgent)
                val active = current.agentKey
                if (active == null || active.hostId != request.host.deviceId || active.backendId.value in catalog.failures) current
                else current.copy(workspaces = cachedWorkspacesByAgent[active].orEmpty(), catalogPhase = WorkspaceCatalogPhase.READY)
            },
        )
    }

    private suspend fun restoreAfterDiscovery(request: HostDiscoveryRequest, previousWorkspace: RemoteWorkspace?, ownError: String?) {
        val account = request.account ?: return
        val workspace = previousWorkspace ?: return
        if (workspaceContext.value.activeWorkspace != workspace.endpoint.key || !currentCoroutineContext().isActive ||
            !canPublishDiscovery(request)
        ) return
        val restored = runWorkspaceOperation(onFailure = { failure ->
            currentCoroutineContext().ensureActive()
            android.util.Log.w("RemoteRuntime", "DISCOVERY_WORKSPACE_RESTORE_FAILED", failure)
            false
        }) {
            connectAndUpgradeCurrentWorkspaceLocked(account, workspace, forceFreshChannel = true)
            true
        }
        if (!canPublishDiscovery(request)) return
        if (restored) refreshModels() else {
            updateLayerStates(agentTransform = {
                it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true, reconnectingInPlace = false)
            })
            startBackgroundReconnectLoop(workspace, request.ticket)
        }
        if (ownError != null && agentConnection.value.errorCode == null) {
            updateLayerStates(agentTransform = { it.copy(errorCode = ownError) })
        }
    }

    private fun currentWorkspace(account: RemoteActiveAccount?): RemoteWorkspace? {
        val current = workspaceContext.value
        val key = current.activeWorkspace ?: return null
        return current.workspaces.firstOrNull { it.endpoint.key == key }
            ?: account?.let { workspaceCatalogCache.loadSavedSelectionIfMatches(it, key) }
    }

    private fun clearAgentSelectionProgress() = updateLayerStates(agentTransform = {
        it.copy(busy = false, switchingAgent = null, reconnectingInPlace = false)
    })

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

    private suspend fun switchHostLocked(host: RemoteHostDevice, ticket: Long) {
        updateLayerStates(agentTransform = { it.copy(switchingHostId = host.deviceId, busy = true, errorCode = null) })
        val previousChannel = channel
        var candidate: RemoteRpcChannel? = null
        try {
            runWorkspaceOperation(onFailure = { failure ->
                currentCoroutineContext().ensureActive()
                if (switchGeneration.get() == ticket) fail(failure)
            }) {
                val account = agentConnection.value.account ?: accountRuntime.account.value
                    ?: throw RemoteSessionException("ACCOUNT_AUTH_REQUIRED")
                if (!host.online) throw RemoteSessionException("HOST_OFFLINE")
                if (accountRuntime.account.value == null) accountRuntime.restore()
                val opened = obtainOrConnectChannelLocked(host.deviceId, publish = false).also { candidate = it }
                currentCoroutineContext().ensureActive()
                if (switchGeneration.get() != ticket) return
                val (prepared, target) = prepareHostSelection(host, account, opened, ticket)
                selectAgentLocked(target.key, preferredWorkspace = null, initialThreadId = null, ticket = ticket, preparedHost = prepared)
            }
        } finally {
            closeHostSwitchChannel(candidate, previousChannel)
        }
    }

    private fun prepareHostSelection(
        host: RemoteHostDevice,
        account: RemoteActiveAccount,
        opened: RemoteRpcChannel,
        ticket: Long,
    ): Pair<PreparedHostSelection, DiscoveredAgent> {
        check(accountRuntime.account.value == account && opened.scope.origin == account.origin &&
            opened.scope.accountId == account.accountId && opened.scope.hostDeviceId == host.deviceId) {
            "REMOTE_CONNECTION_REPLACED"
        }
        val available = if (channel === opened) activeCarriers else carriers(opened)
        val discovered = buildHostDiscoveredAgents(account, host.deviceId, host.name, available)
        updateLayerStates(agentTransform = {
            if (switchGeneration.get() == ticket && accountRuntime.account.value == account) {
                mergeHostAgents(it, account, host.deviceId, discovered)
            } else it
        })
        return PreparedHostSelection(opened, available) to preferredHostAgent(account, host.deviceId, discovered)
    }

    private fun preferredHostAgent(account: RemoteActiveAccount, hostId: String, discovered: List<DiscoveredAgent>): DiscoveredAgent {
        val currentBackend = agentConnection.value.activeAgent?.backendId
        val rememberedBackend = preferences.getString(lastHostBackendKey(account, hostId), null)
        return discovered.firstOrNull { it.key.backendId == currentBackend }
            ?: discovered.firstOrNull { it.key.backendId.value == rememberedBackend }
            ?: discovered.firstOrNull()
            ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
    }

    private suspend fun closeHostSwitchChannel(candidate: RemoteRpcChannel?, previous: RemoteRpcChannel?) {
        val abandoned = candidate?.takeUnless { it === channel || it === previous }
        val replaced = previous?.takeIf { candidate === channel && it !== channel }
        withContext(NonCancellable) {
            logWorkspaceCleanupFailure("HOST_SWITCH_CHANNEL_CLEANUP_FAILED") { (abandoned ?: replaced)?.close() }
        }
    }

    private data class PreparedHostSelection(val channel: RemoteRpcChannel, val carriers: List<RemoteSessionCarrier>)

    /** 先登记用户选择，再启动协程，避免控制面恢复抢占刚发起的切换。 */
    private fun launchWorkspaceSelection(operation: suspend (Long, Long) -> Unit): Job = synchronized(selectionRequestLock) {
        val ticket = switchGeneration.incrementAndGet()
        val lossEpochAtStart = networkLossEpoch.get()
        val previousLoop = reconnectLoopJob
        val previousOp = activeOperationJob
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                previousLoop?.cancel()
                previousOp?.cancel()
                selection.withLock {
                    if (switchGeneration.get() != ticket) return@withLock
                    consumePendingNetworkLossLocked(lossEpochAtStart)
                    operation(ticket, lossEpochAtStart)
                }
            } finally {
                withContext(NonCancellable) {
                    if (switchGeneration.get() == ticket) {
                        updateLayerStates(
                            agentTransform = {
                                it.copy(busy = false, switchingAgent = null, switchingHostId = null, reconnectingInPlace = false)
                            },
                        )
                    }
                }
            }
        }.also {
            activeOperationJob = it
            userSelectionJob = it
        }
    }.also { it.start() }

    private data class AgentSelection(
        val account: RemoteActiveAccount,
        val agent: AgentKey,
        val ticket: Long,
        val preparedHost: PreparedHostSelection?,
        val previousAgent: AgentKey?,
        val previousWorkspace: RemoteWorkspace?,
        val hostName: String?,
        val displayName: String,
    )

    private data class AgentWorkspaceCatalog(
        val carrier: RemoteSessionCarrier,
        val workspaces: List<RemoteWorkspace>,
        val target: RemoteWorkspace,
        val agents: List<DiscoveredAgent>,
        val sessions: Map<EndpointKey, Loadable<List<ConversationSummary>>>,
        val organizations: Map<EndpointKey, ConversationOrganization>,
    )

    private suspend fun selectAgentLocked(
        agent: AgentKey,
        preferredWorkspace: RemoteWorkspace?,
        initialThreadId: String?,
        ticket: Long,
        preparedHost: PreparedHostSelection? = null,
    ) {
        val account = agentConnection.value.account ?: accountRuntime.account.value
        if (account == null) {
            fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
            return
        }
        val request = beginAgentSelection(account, agent, ticket, preparedHost)
        try {
            runWorkspaceOperation(onFailure = { failure -> handleAgentSelectionFailure(request, failure) }) {
                val targetChannel = prepareAgentChannel(request)
                currentCoroutineContext().ensureActive()
                if (switchGeneration.get() != ticket) return
                val catalog = loadAgentWorkspaceCatalog(request, preferredWorkspace)
                if (switchGeneration.get() != ticket) return
                activateSelectedAgent(request, targetChannel, catalog, initialThreadId)
                publishAgentSelection(request, catalog)
            }
        } finally {
            withContext(NonCancellable) {
                if (switchGeneration.get() == ticket) clearAgentSelectionProgress()
            }
        }
    }

    private fun beginAgentSelection(account: RemoteActiveAccount, agent: AgentKey, ticket: Long, prepared: PreparedHostSelection?): AgentSelection {
        val current = agentConnection.value
        val discovered = current.agents.firstOrNull { it.key == agent }
        val hostName = current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name ?: discovered?.hostName
        val backendName = backendDisplayName(agent.backendId.value)
        val request = AgentSelection(account, agent, ticket, prepared, current.activeAgent, currentWorkspace(account),
            hostName, discovered?.displayName ?: hostName?.let { "$it · $backendName" } ?: backendName)
        updateLayerStates(
            agentTransform = { it.copy(busy = true, switchingAgent = agent, reconnectingInPlace = false, errorCode = null) },
            workspaceTransform = { if (prepared == null) it.copy(models = null, modelBusy = false) else it },
        )
        return request
    }

    private suspend fun prepareAgentChannel(request: AgentSelection): RemoteRpcChannel {
        if (accountRuntime.account.value == null) accountRuntime.restore()
        request.preparedHost?.let { return it.channel }
        val previousHost = channel?.scope?.hostDeviceId
        if (previousHost != null && previousHost != request.agent.hostId && hotRepository?.isOnline == true) {
            detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
        }
        return obtainOrConnectChannelLocked(request.agent.hostId)
    }

    private suspend fun loadAgentWorkspaceCatalog(request: AgentSelection, preferred: RemoteWorkspace?): AgentWorkspaceCatalog {
        val agent = request.agent
        val available = request.preparedHost?.carriers ?: activeCarriers
        val carrier = available.firstOrNull { it.backend == agent.backendId.value }
            ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
        val workspaces = carrier.workspaces().withHostNames(request.hostName, carrier.backend)
        workspaceHydration.invalidate()?.cancel()
        persistAgentWorkspacesIfCurrent(agent, workspaces)
        val target = workspaceCatalogCache.chooseTargetWorkspace(agent, workspaces, preferred)
            ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
        val agents = buildHostDiscoveredAgents(request.account, agent.hostId, request.hostName ?: agent.hostId, available)
        val sessions = withContext(Dispatchers.IO) { loadCachedWorkspaceSessionsSnapshot(workspaces) }
        val organizations = loadWorkspaceOrganizationsSnapshot(workspaces)
        return AgentWorkspaceCatalog(carrier, workspaces, target, agents, sessions, organizations)
    }

    private suspend fun activateSelectedAgent(
        request: AgentSelection,
        targetChannel: RemoteRpcChannel,
        catalog: AgentWorkspaceCatalog,
        initialThreadId: String?,
    ) {
        val current = mutableController.value
        val reuse = current != null && hotRepository?.isOnline == true && channel === targetChannel &&
            request.agent == request.previousAgent && workspaceContext.value.activeWorkspace == catalog.target.endpoint.key
        if (reuse) {
            initialThreadId?.let { current?.openThread(it) }
        } else {
            switchWorkspaceControllerLocked(request.account, targetChannel, catalog.carrier, catalog.target, initialThreadId,
                preparedHost = request.preparedHost, selectionTicket = request.ticket)
        }
    }

    private fun publishAgentSelection(request: AgentSelection, catalog: AgentWorkspaceCatalog) {
        val agent = request.agent
        val account = request.account
        updateLayerStates(
            agentTransform = { current ->
                mergeHostAgents(current, account, agent.hostId, catalog.agents).copy(
                    account = account,
                    activeAgent = agent,
                    activeHostName = request.hostName ?: current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name,
                    activeAgentName = request.displayName,
                    phase = AgentConnectionPhase.CONNECTED,
                    busy = request.preparedHost != null,
                    switchingAgent = null,
                    reconnectingInPlace = false,
                    offlineConfirmed = false,
                    errorCode = null,
                )
            },
            workspaceTransform = { current ->
                WorkspaceContextState(
                    agentKey = agent,
                    workspaces = catalog.workspaces,
                    catalogPhase = WorkspaceCatalogPhase.READY,
                    activeWorkspace = catalog.target.endpoint.key,
                    sessionsByWorkspace = catalog.sessions,
                    organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, catalog.organizations),
                )
            },
        )
        preferences.edit().putString(lastHostBackendKey(account, agent.hostId), agent.backendId.value).apply()
        quickControl.refreshQuickControlBinding(activeThreadRef?.get())
        mutableController.value?.state?.value?.activeThreadId?.let { refreshModels(it) }
        hydrateWorkspaces(force = true)
    }

    private suspend fun handleAgentSelectionFailure(request: AgentSelection, failure: Throwable) {
        currentCoroutineContext().ensureActive()
        if (request.preparedHost != null) throw failure
        if (switchGeneration.get() != request.ticket) return
        val code = errorCodeOf(failure)
        val terminal = workspaceAuthorizationFailure(code)
        if (terminal != null) {
            handleAuthRevoked(terminal)
            return
        }
        val sameHostOnline = hasOnlineWorkspaceOn(request.previousAgent)
        if (!sameHostOnline && mutableController.value != null) detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
        publishFailedAgentSelection(code, sameHostOnline)
        val previous = request.previousWorkspace
        if (!sameHostOnline && mutableController.value != null && previous != null && switchGeneration.get() == request.ticket) {
            startBackgroundReconnectLoop(previous, request.ticket)
        }
    }

    private fun hasOnlineWorkspaceOn(agent: AgentKey?): Boolean {
        val connected = channel ?: return false
        return connected.scope.hostDeviceId == agent?.hostId && hotRepository?.isOnline == true
    }

    private fun publishFailedAgentSelection(code: String, sameHostOnline: Boolean) = updateLayerStates(agentTransform = {
        val offline = !sameHostOnline && mutableController.value != null && it.activeAgent != null
        it.copy(
            busy = false,
            switchingAgent = null,
            reconnectingInPlace = false,
            errorCode = code,
            phase = if (offline) AgentConnectionPhase.OFFLINE else it.phase,
            offlineConfirmed = offline,
        )
    })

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

    private suspend fun selectWorkspaceLocked(
        workspace: RemoteWorkspace,
        initialThreadId: String?,
        ticket: Long,
        lossEpochAtStart: Long,
    ) {
        val targetAgent = AgentKey.fromEndpointKey(workspace.endpoint.key)
        if (agentConnection.value.activeAgent != targetAgent) {
            selectAgentLocked(targetAgent, preferredWorkspace = workspace, initialThreadId = initialThreadId, ticket = ticket)
            return
        }
        val account = agentConnection.value.account ?: accountRuntime.account.value
        if (account == null) {
            fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
            return
        }
        if (resumeCurrentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)) return
        switchSameAgentWorkspaceLocked(account, workspace, initialThreadId, ticket, lossEpochAtStart)
    }

    private suspend fun resumeCurrentWorkspaceLocked(
        account: RemoteActiveAccount,
        workspace: RemoteWorkspace,
        initialThreadId: String?,
        ticket: Long,
        lossEpochAtStart: Long,
    ): Boolean {
        if (workspaceContext.value.activeWorkspace != workspace.endpoint.key) return false
        val activeController = controller.value ?: return false
        if (hotRepository?.isOnline == true) {
            updateLayerStates(agentTransform = { it.withConnectedWorkspace() })
            initialThreadId?.let(activeController::openThread)
        } else {
            launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
        }
        return true
    }

    private suspend fun switchSameAgentWorkspaceLocked(
        account: RemoteActiveAccount,
        workspace: RemoteWorkspace,
        initialThreadId: String?,
        ticket: Long,
        lossEpochAtStart: Long,
    ) {
        updateLayerStates(
            agentTransform = { it.copy(busy = true, reconnectingInPlace = false, errorCode = null) },
            workspaceTransform = { it.copy(models = null, modelBusy = false) },
        )
        try {
            runWorkspaceOperation(onFailure = { failure ->
                if (switchGeneration.get() != ticket) return
                val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
                if (terminal != null) handleAuthRevoked(terminal) else fail(failure)
            }) {
                if (reuseOnlineWorkspaceLocked(account, workspace, initialThreadId)) return
                switchOfflineWorkspaceOnlyLocked(workspace, initialThreadId)
                launchInPlaceReconnectUnderLock(account, workspace, ticket, lossEpochAtStart, forceClientControl = false)
            }
        } finally {
            withContext(NonCancellable) {
                if (switchGeneration.get() == ticket) updateLayerStates(agentTransform = { it.copy(busy = false) })
            }
        }
    }

    private suspend fun reuseOnlineWorkspaceLocked(
        account: RemoteActiveAccount,
        workspace: RemoteWorkspace,
        initialThreadId: String?,
    ): Boolean {
        val key = workspace.endpoint.key
        val reusableChannel = channel?.takeIf {
            it.scope.hostDeviceId == key.hostId && it.scope.accountId == account.accountId &&
                (hotRepository?.isOnline == true || agentConnection.value.phase == AgentConnectionPhase.CONNECTED)
        } ?: return false
        val reusableCarrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
            ?: carriers(reusableChannel).firstOrNull { it.backend == key.backendId.value } ?: return false
        val resolved = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key } ?: workspace
        switchWorkspaceControllerLocked(account, reusableChannel, reusableCarrier, resolved, initialThreadId)
        updateLayerStates(
            agentTransform = { it.withConnectedWorkspace(busy = false) },
            workspaceTransform = { current ->
                val workspaces = if (current.containsWorkspace(key)) current.workspaces else current.workspaces + resolved
                current.copy(agentKey = AgentKey.fromEndpointKey(key), workspaces = workspaces, activeWorkspace = key)
            },
        )
        controller.value?.let { refreshModels(it.state.value.activeThreadId) }
        hydrateWorkspaces(force = false)
        return true
    }

    private fun AgentConnectionState.withConnectedWorkspace(busy: Boolean = this.busy): AgentConnectionState = copy(
        phase = AgentConnectionPhase.CONNECTED,
        offlineConfirmed = false,
        reconnectingInPlace = false,
        busy = busy,
        errorCode = null,
    )

    /** 自动拉取当前 Agent 下的工作区与会话列表。 */
    fun hydrateWorkspaces(force: Boolean = false): Job = workspaceHydration.hydrate(force)

    /** 在指定工作区下创建新会话（跨工作区时先轻量切换再新建）。 */
    fun createSessionInWorkspace(workspace: RemoteWorkspace): Job {
        val activeKey = workspaceContext.value.activeWorkspace
        if (activeKey == workspace.endpoint.key) {
            controller.value?.createThread()
            return CompletableDeferred(Unit)
        }
        return scope.launch {
            selectWorkspace(workspace).join()
            if (workspaceContext.value.activeWorkspace == workspace.endpoint.key) {
                controller.value?.createThread()
            }
        }
    }

    /** 离线态点击「离线模式 / 重试」：全程停留在会话页就地重连，严禁销毁控制器或跳回登录页。 */
    fun reconnectInPlace(): Job = reconnectInPlaceInternal(forceClientControl = false)

    /** 会话列表手动刷新：先退役当前数据面，再完整重建 Client 控制面与当前会话通道。 */
    fun forceRefreshActiveConnection(): Job = reconnectInPlaceInternal(forceClientControl = true)

    private fun reconnectInPlaceInternal(forceClientControl: Boolean, automaticGeneration: Long? = null): Job = synchronized(selectionRequestLock) {
        val currentAgentState = agentConnection.value
        if (automaticGeneration != null && (switchGeneration.get() != automaticGeneration ||
                currentAgentState.phase == AgentConnectionPhase.AUTH_REVOKED)
        ) {
            return CompletableDeferred(Unit)
        }
        val previousOp = activeOperationJob
        if (previousOp != null && !previousOp.isCompleted) {
            if (automaticGeneration != null && previousOp === userSelectionJob) return previousOp
            if (previousOp === forcedReconnectJob || !forceClientControl && currentAgentState.reconnectingInPlace) return previousOp
        }
        val activeKey = workspaceContext.value.activeWorkspace ?: return refreshHosts()
        val targetWorkspace = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == activeKey }
            ?: currentAgentState.account?.let { workspaceCatalogCache.loadSavedSelectionIfMatches(it, activeKey) }
            ?: return refreshHosts()
        val expectedAccount = currentAgentState.account ?: accountRuntime.account.value ?: accountRuntime.peekRestorableAccount()
        if (expectedAccount == null) {
            return scope.launch {
                selection.withLock { handleAuthRevoked("ACCOUNT_AUTH_REQUIRED") }
            }
        }

        val ticket = switchGeneration.incrementAndGet()
        val lossEpochAtStart = networkLossEpoch.get()
        val previousLoop = reconnectLoopJob

        reconnectCoroutineScope().launch(start = CoroutineStart.LAZY) {
            try {
                previousLoop?.cancel()
                previousOp?.cancel()
                selection.withLock {
                    if (switchGeneration.get() != ticket) return@withLock
                    launchInPlaceReconnectUnderLock(
                        expectedAccount,
                        targetWorkspace,
                        ticket,
                        lossEpochAtStart,
                        forceClientControl,
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    if (switchGeneration.get() == ticket) {
                        updateLayerStates(
                            agentTransform = {
                                it.copy(
                                    reconnectingInPlace = false,
                                    phase = if (it.reconnectingInPlace && it.phase == AgentConnectionPhase.RECONNECTING && it.activeAgent != null) {
                                        AgentConnectionPhase.OFFLINE
                                    } else {
                                        it.phase
                                    },
                                )
                            },
                        )
                    }
                }
            }
        }.also {
            activeOperationJob = it
            if (forceClientControl) forcedReconnectJob = it
            hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
            updateLayerStates(
                agentTransform = { state ->
                    state.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = true, errorCode = null)
                },
            )
        }
    }.also { it.start() }

    /** Presence、控制面代际或前台恢复只触发一次即时恢复；连接健康时保持幂等。 */
    private fun requestImmediateDataReconnect() {
        if (!networkConnected) return
        val generation = switchGeneration.get()
        val state = agentConnection.value
        if (state.phase == AgentConnectionPhase.AUTH_REVOKED || state.phase == AgentConnectionPhase.DISCONNECTED) return
        if (state.activeAgent == null || workspaceContext.value.activeWorkspace == null) return
        if (state.phase == AgentConnectionPhase.CONNECTING &&
            (state.busy || startupRecoveryJob?.isActive == true)
        ) return
        if (state.phase == AgentConnectionPhase.CONNECTED && hotRepository?.isOnline == true) return
        if (state.reconnectingInPlace && activeOperationJob?.isActive == true) return
        reconnectInPlaceInternal(forceClientControl = false, automaticGeneration = generation)
    }

    /** 只处理当前数据通道的终止；迟到旧连接或主动拆线不得覆盖新工作区。 */
    private fun handleDataConnectionClosure(closure: RemoteDataConnectionClosure) {
        val closing = channel?.takeIf { it.scope == closure.scope } ?: return
        clearChannelTransport(closing)
        reconnectCoroutineScope().launch { selection.withLock { recoverClosedDataConnection(closure) } }
    }

    private suspend fun recoverClosedDataConnection(closure: RemoteDataConnectionClosure) {
        // 用户选择期间等待新工作区就绪，再核对关闭的是否仍是当前通道。
        if (channel?.scope != closure.scope) return
        val target = currentWorkspace(agentConnection.value.account) ?: return
        val ticket = switchGeneration.get()
        updateLayerStates(agentTransform = {
            it.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = false, offlineConfirmed = false)
        })
        logWorkspaceCleanupFailure("DATA_CONNECTION_DETACH_FAILED") { detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING) }
        logWorkspaceCleanupFailure("DATA_CONNECTION_CLEANUP_FAILED") { closeChannelOnly(closure.code) }
        if (switchGeneration.get() != ticket) return
        // 关闭理由可能只是旧访问票被拒。控制面确认不可恢复时才清空工作台。
        updateLayerStates(agentTransform = {
            it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true,
                errorCode = if (closure.code == "CONNECTION_REPLACED") it.errorCode ?: closure.code else closure.code)
        })
        if (networkConnected) startBackgroundReconnectLoop(target, ticket)
    }

    private suspend fun launchInPlaceReconnectUnderLock(
        expectedAccount: RemoteActiveAccount,
        targetWorkspace: RemoteWorkspace,
        ticket: Long,
        lossEpochAtStart: Long,
        forceClientControl: Boolean,
    ) {
        consumePendingNetworkLossLocked(lossEpochAtStart)
        hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
        updateLayerStates(
            agentTransform = {
                it.copy(
                    phase = AgentConnectionPhase.RECONNECTING,
                    reconnectingInPlace = true,
                    errorCode = null,
                )
            },
        )
        try {
            if (forceClientControl) {
                // 先摘除数据面和旧句柄，再关闭 Client 控制 WS；随后所有 tunnel/Noise 都只能按新连接重建。
                runCatching { detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING) }.onFailure {
                    android.util.Log.w("RemoteRuntime", "MANUAL_RECONNECT_DATA_DETACH_FAILED")
                }
                runCatching { closeChannelOnly() }.onFailure {
                    android.util.Log.w("RemoteRuntime", "MANUAL_RECONNECT_CHANNEL_CLOSE_FAILED")
                }
                accountRuntime.forceClientControlReconnect()
            }
            val restored = accountRuntime.restore() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            if (restored != expectedAccount && accountRuntime.account.value != restored) {
                throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
            }
            runCatching { refreshHostsInternal() }.onFailure { if (it.isTrueCancellation()) throw it }
            connectAndUpgradeCurrentWorkspaceLocked(restored, targetWorkspace, forceFreshChannel = true)
            if (switchGeneration.get() == ticket) {
                hydrateWorkspaces(force = true)
                refreshModels()
            }
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            if (switchGeneration.get() != ticket) return
            val code = errorCodeOf(failure)
            val terminal = workspaceAuthorizationFailure(code)
            if (terminal != null) {
                handleAuthRevoked(terminal)
            } else {
                hotRepository?.setConnectionStreamHealth(StreamHealth.RECONNECTING)
                updateLayerStates(
                    agentTransform = {
                        it.copy(
                            phase = AgentConnectionPhase.OFFLINE,
                            offlineConfirmed = true,
                            reconnectingInPlace = false,
                            errorCode = code,
                        )
                    },
                )
                startBackgroundReconnectLoop(targetWorkspace, ticket)
            }
        }
    }

    private fun startBackgroundReconnectLoop(targetWorkspace: RemoteWorkspace, ticket: Long) {
        reconnectLoopJob?.cancel()
        reconnectLoopJob = reconnectCoroutineScope().launch {
            var attempt = 0
            while (isActive &&
                switchGeneration.get() == ticket &&
                !agentConnection.value.reconnectingInPlace &&
                agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                workspaceContext.value.activeWorkspace == targetWorkspace.endpoint.key
            ) {
                delayFn(nextBackgroundReconnectDelay(attempt++))
                if (!isActive ||
                    switchGeneration.get() != ticket ||
                    agentConnection.value.reconnectingInPlace ||
                    agentConnection.value.phase != AgentConnectionPhase.OFFLINE ||
                    workspaceContext.value.activeWorkspace != targetWorkspace.endpoint.key
                ) break

                val lossEpochAtAttempt = networkLossEpoch.get()
                val outcome = selection.withLock {
                    if (switchGeneration.get() != ticket || agentConnection.value.phase != AgentConnectionPhase.OFFLINE ||
                        workspaceContext.value.activeWorkspace != targetWorkspace.endpoint.key
                    ) return@withLock AttemptResult.CANCELLED
                    consumePendingNetworkLossLocked(lossEpochAtAttempt)
                    try {
                        val acc = accountRuntime.restore() ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
                        runCatching { refreshHostsInternal() }.onFailure { if (it.isTrueCancellation()) throw it }
                        connectAndUpgradeCurrentWorkspaceLocked(acc, targetWorkspace, forceFreshChannel = true)
                        AttemptResult.SUCCESS
                    } catch (failure: Exception) {
                        if (failure.isTrueCancellation()) throw failure
                        if (switchGeneration.get() != ticket) return@withLock AttemptResult.CANCELLED
                        val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
                        if (terminal != null) {
                            handleAuthRevoked(terminal)
                            AttemptResult.AUTH_REVOKED
                        } else {
                            AttemptResult.FAILED
                        }
                    }
                }
                when (outcome) {
                    AttemptResult.SUCCESS -> {
                        hydrateWorkspaces(force = true)
                        refreshModels()
                        break
                    }
                    AttemptResult.CANCELLED -> break
                    AttemptResult.AUTH_REVOKED -> break
                    AttemptResult.FAILED -> Unit
                }
            }
        }
    }

    /** 数据面使用独立 supervisor；单次尝试或会话刷新异常不会取消其它 Runtime 工作。 */
    private fun reconnectCoroutineScope(): CoroutineScope = synchronized(reconnectWorkerLock) {
        reconnectWorker?.takeIf { reconnectSupervisor?.isActive == true } ?: run {
            val supervisor = SupervisorJob(scope.coroutineContext[Job])
            reconnectSupervisor = supervisor
            CoroutineScope(scope.coroutineContext + supervisor).also { reconnectWorker = it }
        }
    }

    private fun stopReconnectWorker(): CompletableJob? {
        val (job, supervisor) = synchronized(reconnectWorkerLock) {
            val heldJob = reconnectLoopJob.also { reconnectLoopJob = null }
            reconnectWorker = null
            heldJob to reconnectSupervisor.also { reconnectSupervisor = null }
        }
        job?.cancel()
        supervisor?.cancel()
        return supervisor
    }

    /** 复用统一的 1、2、4…30 秒基准，并按 ±20% 抖动避免多设备同时重连。 */
    private fun nextBackgroundReconnectDelay(attempt: Int): Long = backgroundReconnectPolicy.delayMs(attempt, reconnectRandom)

    /** 复用或重建 Host 通道（仅跨 Host 或当前通道失效时连接，同 Host 复用当前通道）。 */
    private suspend fun obtainOrConnectChannelLocked(
        hostId: String,
        forceFresh: Boolean = false,
        publish: Boolean = true,
    ): RemoteRpcChannel {
        val existing = channel?.takeIf { !forceFresh && it.scope.hostDeviceId == hostId }
        if (existing != null && isReusableChannel(existing)) {
            if (activeCarriers.isEmpty()) activeCarriers = carriers(existing)
            if (publish) observeChannelTransport(existing)
            diagnostics?.tunnel(RuntimeLogEvent.CONNECTION_REUSED, existing)
            return existing
        }
        if (publish) closeChannelOnly()
        val opened = openDiagnosticChannel(hostId)
        if (publish) publishMainChannel(opened, carriers(opened))
        return opened
    }

    private suspend fun openDiagnosticChannel(hostId: String): RemoteRpcChannel =
        diagnostics?.connect { accountRuntime.connect(hostId) } ?: accountRuntime.connect(hostId)
    private fun publishMainChannel(opened: RemoteRpcChannel, available: List<RemoteSessionCarrier>) {
        synchronized(stateLock) {
            channel = opened
            activeCarriers = available
        }
        workspaceHydration.clearFreshness()
        observeChannelTransport(opened)
    }

    private fun observeChannelTransport(opened: RemoteRpcChannel) {
        val (previous, observer) = synchronized(stateLock) {
            if (channel !== opened || hasPendingNetworkLoss()) return
            if (observedChannel === opened && channelTransportObserver?.isCompleted == false) return
            val previous = channelTransportObserver
            val next = scope.launch(start = CoroutineStart.LAZY) {
                val observerJob = currentCoroutineContext().job
                opened.activeTransport.collect { transport ->
                    synchronized(stateLock) {
                        if (channel === opened && channelTransportObserver === observerJob && !hasPendingNetworkLoss()) {
                            updateLayerStates(agentTransform = { it.copy(activeTransport = transport?.toDomainRoute()) })
                        }
                    }
                }
            }
            channelTransportObserver = next
            observedChannel = opened
            updateLayerStates(agentTransform = { it.copy(activeTransport = opened.activeTransport.value?.toDomainRoute()) })
            previous to next
        }
        previous?.cancel()
        observer.start()
    }

    private fun clearChannelTransport(expected: RemoteRpcChannel? = null) {
        val previous = synchronized(stateLock) {
            if (expected != null && channel !== expected) return
            val previous = channelTransportObserver
            channelTransportObserver = null
            observedChannel = null
            updateLayerStates(agentTransform = { it.copy(activeTransport = null) })
            previous
        }
        previous?.cancel()
    }

    private fun RemoteTransportType.toDomainRoute(): RemoteTransportRoute = when (this) {
        RemoteTransportType.LAN -> RemoteTransportRoute.LAN
        RemoteTransportType.P2P -> RemoteTransportRoute.P2P
        RemoteTransportType.TURN -> RemoteTransportRoute.TURN
        RemoteTransportType.RELAY -> RemoteTransportRoute.RELAY
    }
    private fun buildOnlineWorkspaceBinding(
        target: WorkspaceConnection,
        local: LocalWorkspaceHandles,
        ownedScope: CoroutineScope,
        attachmentDraftState: RemoteAttachmentCoordinator.DraftState = RemoteAttachmentCoordinator.DraftState(),
        isPreparingMedia: () -> Boolean = { false },
    ): OnlineWorkspaceBinding {
        fun hasAuthenticatedPeer(): Boolean =
            local.owner.isActive && accountRuntime.account.value == target.account && matchesWorkspacePeer(target.channel, target.peer)
        val mediaSource = RemoteAuthenticatedMediaSource(target.carrier, target.workspace) {
            (channel === target.channel || isPreparingMedia()) && hasAuthenticatedPeer()
        }
        val stagingKey = endpointId(target.workspace.endpoint.key)
        val staging = EncryptedAttachmentStagingStore(
            File(context.noBackupFilesDir, "remote-attachment-staging/$stagingKey"),
            (localDocumentKeyProvider ?: AndroidKeystoreOutboxKeyProvider("remote_attachment_$stagingKey")).getOrCreate(),
            stagingKey,
            persistent = true,
        )
        val realAttachments = RemoteAttachmentCoordinator(
            target.carrier,
            ownedScope,
            staging,
            EncryptedAttachmentRecovery(context, local.scope, localDocumentKeyProvider),
            mediaSource,
            target.workspace.endpoint.key.workspaceId,
            Json.canonical(Json.of(listOf(target.account.epoch, target.peer.localFingerprint, target.peer.peerFingerprint, target.peer.role.name))),
            { channel === target.channel && hasAuthenticatedPeer() },
            draftState = attachmentDraftState,
        )
        val repo = RemoteConversationRepository(
            target.carrier,
            target.workspace,
            ownedScope,
            local.activeThread::get,
            realAttachments::promptContent,
            mediaSource = mediaSource,
            onEvent = { key, event ->
                local.mirror.commitNativeEvents(listOf(event))
                nativeNotificationInput(local.scope.profileId, local.scope.accountId, endpointId(key), event)?.let {
                    nativeConversationNotifications.accept(it)
                }
            },
            prepareTimelineSnapshot = { key, conversationId ->
                prepareTimelineSnapshotReconciliation(local.scope, key, conversationId)
            },
            allocateProjectionRevision = local.mirror.openRemoteProjectionSource(),
        ).apply { bindHistoryRetractions { local.mirror.loadTimeline(it)?.projectionRetractions.orEmpty() } }
        return OnlineWorkspaceBinding(mediaSource, realAttachments, repo, attachmentDraftState)
    }

    private fun matchesWorkspacePeer(target: RemoteRpcChannel, peer: AuthenticatedRemotePeer): Boolean = try {
        accountRuntime.authenticatedPeer(target.scope.connectionId) == peer
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        // 连接退役后，认证绑定查询会抛出 CONNECTION_BINDING_MISMATCH。
        android.util.Log.w("RemoteRuntime", "WORKSPACE_PEER_BINDING_LOST", failure)
        false
    }

    private fun buildAssistantWorkspace(
        local: ConversationScope,
        confirmed: RemoteWorkspace,
        ownedScope: CoroutineScope,
    ) = AssistantConversationWorkspace(
        local.profileId,
        local.accountId,
        endpointId(confirmed.endpoint.key),
        ownedScope,
        create = ::createAssistantOwned,
        onSessionReleased = { token ->
            assistantControllers.remove(token)
            synchronized(assistantHandoffLock) { handoffReceivers.remove(token) }
            assistantWrappers.remove(token)?.close(scope)
            val old = synchronized(assistantSurfaceLock) {
                assistantSurfaces.remove(token)?.also { it.repo.detachOnline(); it.catalog.detach() }?.online
            }
            old?.close()
        },
    )
    /** 原地热升级当前控制器为在线状态，保留滚动位置和草稿。 */
    private suspend fun connectAndUpgradeCurrentWorkspaceLocked(
        account: RemoteActiveAccount,
        targetWorkspace: RemoteWorkspace,
        forceFreshChannel: Boolean = false,
    ) {
        val key = targetWorkspace.endpoint.key
        val nextChannel = obtainOrConnectChannelLocked(key.hostId, forceFreshChannel)
        val carrier = activeCarriers.firstOrNull { it.backend == key.backendId.value }
            ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
        val confirmed = confirmWorkspace(carrier, targetWorkspace)
        val known = (workspaceContext.value.workspaces + confirmed).distinctBy { it.endpoint.key }
        val organizations = loadWorkspaceOrganizationsSnapshot(known)
        val peer = accountRuntime.authenticatedPeer(nextChannel.scope.connectionId)
        val target = WorkspaceConnection(account, nextChannel, carrier, confirmed, peer)
        val current = mutableController.value
        val local = currentLocalWorkspaceHandles()
        val swappable = swappableWorkspace
        val identity = assistantIdentity
        if (current == null || local == null || swappable == null || (identity != null && identity != target.assistantIdentity())) {
            switchWorkspaceControllerLocked(account, nextChannel, carrier, confirmed, null)
            publishConnectedWorkspace(target, organizations)
            refreshBackgroundWork()
            return
        }
        reattachWorkspaceOnline(target, current, local, swappable)
        publishConnectedWorkspace(target, organizations)
        observeBackgroundWork()
        // 热升级后重开当前会话订阅以继续接收实时流。
        current.retryTimeline()
    }

    private fun currentLocalWorkspaceHandles(): LocalWorkspaceHandles? {
        val owner = workspaceOwnerJob?.takeIf { it.isActive } ?: return null
        val local = ownerConversationScope ?: return null
        val mirror = ownerMirror ?: return null
        val media = ownerMedia ?: return null
        val active = activeThreadRef ?: return null
        return LocalWorkspaceHandles(owner, local, mirror, media, active)
    }

    private suspend fun reattachWorkspaceOnline(
        target: WorkspaceConnection,
        controller: WorkbenchController,
        local: LocalWorkspaceHandles,
        swappable: SwappableWorkspaceHandles,
    ) {
        // 先释放旧在线子句柄，并保留控制器、本地镜像和媒体缓存。
        retireOnlineHandlesOnly()
        val ownedScope = CoroutineScope(scope.coroutineContext + local.owner)
        val binding = buildOnlineWorkspaceBinding(
            target, local, ownedScope,
            attachmentDraftState = ownerAttachmentDraftState ?: RemoteAttachmentCoordinator.DraftState(),
        )
        swappable.mediaSource.attach(binding.mediaSource)
        ownerMediaSource = binding.mediaSource
        ownerAttachmentDraftState = binding.attachmentDraftState
        swappable.attachments.attach(binding.attachments)
        repository = binding.repo
        swappable.catalog.attach(binding.repo.commandCatalog)

        if (!hasPendingNetworkLoss()) networkConnected = true
        swappable.repository.attachOnline(MirroredConversationRepository(binding.repo, local.mirror, local.media))
        if (assistantWorkspace == null) assistantWorkspace = buildAssistantWorkspace(local.scope, target.workspace, ownedScope)
        assistantIdentity = target.assistantIdentity()
        attachAssistantSurfaces(binding.repo, local.mirror, local.media)
        workspaceCatalogCache.saveSelection(target.workspace)
        controller.applyOnlineCapabilities(target.carrier.capabilities)
    }

    private fun publishConnectedWorkspace(target: WorkspaceConnection, organizations: Map<EndpointKey, ConversationOrganization>) {
        val key = target.workspace.endpoint.key
        val agent = AgentKey.fromEndpointKey(key)
        updateLayerStates(
            agentTransform = { current -> connectedAgentState(current, target.account, agent) },
            workspaceTransform = { current ->
                val workspaces = if (current.containsWorkspace(key)) current.workspaces
                    else current.workspaces + target.workspace
                current.copy(
                    agentKey = agent,
                    workspaces = workspaces,
                    activeWorkspace = key,
                    organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
                )
            },
        )
        observeChannelTransport(target.channel)
        quickControl.refreshQuickControlBinding(activeThreadRef?.get())
    }

    private fun connectedAgentState(current: AgentConnectionState, account: RemoteActiveAccount, agent: AgentKey): AgentConnectionState {
        val hostName = current.activeHostName
            ?: current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name
            ?: current.agents.firstOrNull { it.key == agent }?.hostName
        val discovered = buildHostDiscoveredAgents(account, agent.hostId, hostName ?: agent.hostId, activeCarriers)
        val agentName = discovered.firstOrNull { it.key == agent }?.displayName ?: backendDisplayName(agent.backendId.value)
        return mergeHostAgents(current, account, agent.hostId, discovered).copy(
            account = account,
            activeAgent = agent,
            activeHostName = hostName,
            activeAgentName = agentName,
            phase = AgentConnectionPhase.CONNECTED,
            offlineConfirmed = false,
            reconnectingInPlace = false,
            busy = false,
            errorCode = null,
        )
    }

    /** 切换至新工作区上下文并原子发布新控制器（新上下文就绪前保留旧控制器存活，切换失败不波及旧工作台）。 */
    private suspend fun switchWorkspaceControllerLocked(
        account: RemoteActiveAccount,
        channel: RemoteRpcChannel,
        carrier: RemoteSessionCarrier,
        workspace: RemoteWorkspace,
        initialThreadId: String?,
        preparedHost: PreparedHostSelection? = null,
        selectionTicket: Long? = null,
    ) {
        val peer = accountRuntime.authenticatedPeer(channel.scope.connectionId)
        val confirmed = if (preparedHost != null) workspace else confirmWorkspace(carrier, workspace)
        val local = conversationScope(confirmed.endpoint.key)
        val sameLocalScope = ownerConversationScope == local
        // 复用存储路径时先释放旧句柄，避免并发持锁。
        if (sameLocalScope && preparedHost == null) retireWorkspaceContextKeepingChannel()
        val target = WorkspaceConnection(account, channel, carrier, confirmed, peer)
        val preparation = RemoteWorkspacePreparation(context, localDocumentKeyProvider, local, scope)
        val preparingMedia = AtomicBoolean(preparedHost?.channel === channel && selectionTicket != null)
        var installed = false
        try {
            val (handles, binding) = prepareOnlineWorkspace(preparation, target) {
                preparingMedia.get() && ownsPreparingWorkspaceMedia(selectionTicket)
            }
            currentCoroutineContext().ensureActive()
            validatePreparedWorkspace(target, selectionTicket, preparedHost)
            withContext(NonCancellable) {
                retireBeforeWorkspaceInstall(sameLocalScope, preparedHost)
                if (!hasPendingNetworkLoss()) networkConnected = true
                publishPreparedHost(preparedHost)
                publishOnlineWorkspace(target, preparation.ownedScope, handles, binding, initialThreadId)
            }
            installed = true
        } finally {
            preparingMedia.set(false)
            if (!installed) preparation.discardOnline()
        }
    }

    private data class WorkspaceConnection(
        val account: RemoteActiveAccount,
        val channel: RemoteRpcChannel,
        val carrier: RemoteSessionCarrier,
        val workspace: RemoteWorkspace,
        val peer: AuthenticatedRemotePeer,
    ) {
        fun assistantIdentity() = AssistantWorkspaceIdentity(account, workspace.endpoint.key, peer.localFingerprint, peer.peerFingerprint)
    }

    private suspend fun confirmWorkspace(carrier: RemoteSessionCarrier, expected: RemoteWorkspace): RemoteWorkspace {
        val confirmed = carrier.workspaces().firstOrNull { it.endpoint.key == expected.endpoint.key }
            ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
        return confirmed.copy(endpoint = expected.endpoint)
    }

    private suspend fun prepareOnlineWorkspace(
        preparation: RemoteWorkspacePreparation,
        target: WorkspaceConnection,
        isPreparingMedia: () -> Boolean,
    ): Pair<PreparedWorkspaceHandles, OnlineWorkspaceBinding> {
        val mirror = withContext(Dispatchers.IO) { preparation.openMirror() }
        val local = preparation.openLocalHandles(mirror)
        val binding = buildOnlineWorkspaceBinding(
            target, local, preparation.ownedScope, isPreparingMedia = isPreparingMedia,
        )
        val swappable = preparation.openSwappableHandles(local, StreamHealth.LIVE, binding)
        val controller = createPrimaryController(preparation, local, swappable, initialOnline = true, capabilities = target.carrier.capabilities)
        return preparation.ready(local, swappable, controller) to binding
    }

    // 候选媒体只接受本次选择且已通过认证的通道。
    private fun ownsPreparingWorkspaceMedia(ticket: Long?): Boolean =
        switchGeneration.get() == ticket && !hasPendingNetworkLoss()

    private fun publishPreparedHost(prepared: PreparedHostSelection?) {
        if (prepared != null && channel !== prepared.channel) publishMainChannel(prepared.channel, prepared.carriers)
    }

    private fun validatePreparedWorkspace(target: WorkspaceConnection, ticket: Long?, preparedHost: PreparedHostSelection?) {
        if (ticket != null && switchGeneration.get() != ticket) throw CancellationException()
        if (preparedHost != null) {
            check(accountRuntime.account.value == target.account && !hasPendingNetworkLoss() &&
                accountRuntime.authenticatedPeer(target.channel.scope.connectionId) == target.peer) { "REMOTE_CONNECTION_REPLACED" }
        }
    }

    private suspend fun retireBeforeWorkspaceInstall(sameLocalScope: Boolean, preparedHost: PreparedHostSelection?) {
        if (preparedHost != null) {
            logWorkspaceCleanupFailure("HOST_SWITCH_WORKSPACE_CLEANUP_FAILED") { retireWorkspaceContextKeepingChannel() }
        } else if (!sameLocalScope) {
            retireWorkspaceContextKeepingChannel()
        }
    }

    private fun publishOnlineWorkspace(
        target: WorkspaceConnection,
        ownedScope: CoroutineScope,
        handles: PreparedWorkspaceHandles,
        binding: OnlineWorkspaceBinding,
        initialThreadId: String?,
    ) {
        installWorkspaceHandles(handles, binding)
        assistantWorkspace = buildAssistantWorkspace(handles.local.scope, target.workspace, ownedScope)
        assistantIdentity = target.assistantIdentity()
        mutableAssistantVersion.update { it + 1 }
        mainSessionDiagnostics.applyPublishedWorkspaceSelection(scope, handles, initialThreadId)
        handles.controller.state.value.activeThreadId?.let { binding.repo.activeConversationChanged() }
        logWorkspaceCleanupFailure("WORKSPACE_SELECTION_SAVE_FAILED") { workspaceCatalogCache.saveSelection(target.workspace) }
        quickControl.refreshQuickControlBinding(handles.local.activeThread.get())
        observeBackgroundWork()
    }

    private fun createPrimaryController(
        preparation: RemoteWorkspacePreparation,
        local: LocalWorkspaceHandles,
        swappable: SwappableWorkspaceHandles,
        initialOnline: Boolean,
        capabilities: Set<SessionCapability>? = null,
    ) = workspaceControllerFactory.create(
        ownedScope = preparation.ownedScope,
        repo = swappable.repository,
        catalogRepo = swappable.catalog,
        mirror = local.mirror,
        media = local.media,
        attachments = swappable.attachments,
        local = local.scope,
        active = local.activeThread,
        primarySurface = true,
        initialOnline = initialOnline,
        canReadConversations = { swappable.repository.isOnline },
        capabilitiesOverride = capabilities,
    )

    private suspend fun switchOfflineWorkspaceOnlyLocked(
        workspace: RemoteWorkspace,
        initialThreadId: String?,
    ) {
        val targetScope = conversationScope(workspace.endpoint.key)
        val sameLocalScope = ownerConversationScope == targetScope
        val handle = if (sameLocalScope) {
            retireWorkspaceContextKeepingChannel()
            buildOfflineWorkspaceHandle(workspace, StreamHealth.RECONNECTING)
        } else {
            val prepared = buildOfflineWorkspaceHandle(workspace, StreamHealth.RECONNECTING)
            retireWorkspaceContextKeepingChannel()
            prepared
        }
        publishOfflineWorkspaceHandle(handle, initialThreadId)
        workspaceCatalogCache.saveSelection(workspace)
        val agentKey = AgentKey.fromEndpointKey(workspace.endpoint.key)
        updateLayerStates(
            workspaceTransform = { current ->
                current.copy(
                    agentKey = agentKey,
                    activeWorkspace = workspace.endpoint.key,
                )
            },
        )
    }

    private fun onWorkspaceThreadChanged(active: AtomicReference<String?>, previous: String?, id: String?, primarySurface: Boolean) {
        if (activeThreadRef !== active) return
        clearWorkspaceErrorOnThreadChange()
        repository?.activeConversationChanged()
        if (!primarySurface) return
        quickControl.refreshQuickControlBinding(id)
        if (previous != id && workspaceContext.value.activeWorkspace?.backendId?.value == "harness") {
            updateLayerStates(workspaceTransform = { it.copy(models = null, modelBusy = false) })
        }
        refreshModels(id)
    }

    private fun clearWorkspaceErrorOnThreadChange() {
        val connection = agentConnection.value
        if (connection.errorCode == null) return
        if (connection.phase == AgentConnectionPhase.CONNECTED || connection.phase == AgentConnectionPhase.CONNECTING ||
            hotRepository?.isOnline == true
        ) updateLayerStates(agentTransform = { it.copy(errorCode = null) })
    }

    private val RemoteConversationRepository.isNativeHarness: Boolean
        get() = workspace.endpoint.key.backendId.value == "harness"

    private fun modelThreadId(repo: RemoteConversationRepository): String? =
        if (repo.isNativeHarness) activeThreadRef?.get() else controller.value?.state?.value?.activeThreadId

    private fun beginModelRequest(harness: RemoteConversationRepository?, id: String?): Long? = synchronized(stateLock) {
        if (harness != null && (repository !== harness || modelThreadId(harness) != id)) null
        else modelSequence.incrementAndGet()
    }

    private fun ownsModelRequest(repo: RemoteConversationRepository, id: String?, sequence: Long): Boolean =
        repository === repo && modelSequence.get() == sequence && modelThreadId(repo) == id

    private fun updateModelWorkspace(
        repo: RemoteConversationRepository, id: String?, sequence: Long,
        transform: (WorkspaceContextState) -> WorkspaceContextState,
    ) = updateLayerStates(workspaceTransform = { if (ownsModelRequest(repo, id, sequence)) transform(it) else it })

    fun refreshModels(id: String? = repository?.let(::modelThreadId)): Job {
        val harness = repository?.takeIf { it.isNativeHarness }
        val sequence = beginModelRequest(harness, id) ?: return CompletableDeferred(Unit)
        return scope.launch {
            val repo = repository ?: return@launch
            if (repo.isNativeHarness || harness != null) {
                if (repo !== harness || !ownsModelRequest(repo, id, sequence)) return@launch
            }
            if (id == null) {
                if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(models = null, modelBusy = false) }
                else updateLayerStates(workspaceTransform = { it.copy(models = null) })
                return@launch
            }
            if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
            else updateLayerStates(workspaceTransform = { it.copy(modelBusy = true) })
            try {
                val models = repo.modelCatalog(id)
                updateModelWorkspace(repo, id, sequence) { it.copy(models = models) }
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                // 元信息失败单独处理。原生 DSH 未确认当前选择时清除旧值。
                if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(models = null) }
            } finally {
                finishModelRequest(repo, id, sequence)
            }
        }
    }

    fun selectModel(selection: RemoteModelSelection): Job {
        val harness = repository?.takeIf { it.isNativeHarness }
        val harnessId = harness?.let(::modelThreadId)
        val sequence = beginModelRequest(harness, harnessId) ?: return CompletableDeferred(Unit)
        val start = if (harness != null) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
        return scope.launch(start = start) {
            val repo = repository ?: return@launch
            val id = modelThreadId(repo) ?: return@launch
            if (harness != null || repo.isNativeHarness) {
                if (repo !== harness || id != harnessId || !ownsModelRequest(repo, id, sequence)) return@launch
            }
            if (repo.isNativeHarness) updateModelWorkspace(repo, id, sequence) { it.copy(modelBusy = true) }
            else updateLayerStates(workspaceTransform = { it.copy(modelBusy = true) })
            try {
                val confirmed = repo.selectModel(id, selection)
                updateModelWorkspace(repo, id, sequence) { it.copy(models = it.models?.copy(selected = confirmed)) }
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                if (repo.isNativeHarness) {
                    updateLayerStates(agentTransform = {
                        if (ownsModelRequest(repo, id, sequence)) it.copy(errorCode = errorCodeOf(failure)) else it
                    })
                } else fail(failure)
            } finally {
                finishModelRequest(repo, id, sequence)
            }
        }
    }

    private fun finishModelRequest(repo: RemoteConversationRepository, id: String, sequence: Long) {
        updateLayerStates(workspaceTransform = {
            val current = repository === repo && modelSequence.get() == sequence
            if (current && (!repo.isNativeHarness || modelThreadId(repo) == id)) it.copy(modelBusy = false) else it
        })
    }

    fun followBackgroundJob(jobId: String): Job = quickControl.followBackgroundJob(jobId)

    fun stopFollowingBackgroundJob() = quickControl.stopFollowingBackgroundJob()

    fun clearJobError(jobId: String? = null) = quickControl.clearJobError(jobId)

    fun killBackgroundJob(jobId: String): Job = quickControl.killBackgroundJob(jobId)

    fun setAgentTeamsEnabled(enabled: Boolean): Job = quickControl.setAgentTeamsEnabled(enabled)

    fun selectPermissionPreset(preset: String): Job = quickControl.selectPermissionPreset(preset)

    fun openSubagentPreview(childSessionId: String): Job = quickControl.openSubagentPreview(childSessionId)

    fun closeSubagentPreview() = quickControl.closeSubagentPreview()

    fun logout() = scope.launch {
        mainSessionDiagnostics?.retire(clearSelection = true)
        quickControl.clearQuickControlBinding()
        switchGeneration.incrementAndGet()
        handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
        startupRecoveryJob?.cancel()
        stopReconnectWorker()
        activeOperationJob?.cancel()
        workspaceHydration.invalidate()?.cancel()
        loginEntryBridge.cancelLocal()
        var failure: Exception? = null
        try {
            accountRuntime.logout()
        } catch (error: Exception) {
            if (error.isTrueCancellation()) throw error
            failure = error
        }
        selection.withLock {
            try {
                retireAllAndClearController()
            } catch (error: Exception) {
                if (error.isTrueCancellation()) throw error
                if (failure == null) failure = error
            }
            val retired = synchronized(registrationLock) { registered.values.toList().also { registered.clear() } }
            try {
                closeRemoteConnectionResources(
                    *retired.map { old -> { old.registration.close() } }.toTypedArray(),
                    { nativeConversationNotifications.leave() },
                )
            } catch (error: Exception) {
                if (failure == null) failure = error
            }
            clearCachedWorkspaces()
            acpCarrierFactory.clear()
            coldStartBootstrapped = false
            if (failure == null && accountRuntime.account.value == null) {
                updateLayerStates(
                    agentTransform = { AgentConnectionState() },
                    workspaceTransform = { WorkspaceContextState() },
                )
            } else {
                updateLayerStates(agentTransform = { it.copy(busy = false, errorCode = "REMOTE_LOGOUT_INCOMPLETE") })
            }
        }
    }

    /** 仅供单元测试模拟进程终止重启（停止全部协程并关闭加密存储句柄，但保留本地缓存与选定配置）。 */
    @androidx.annotation.VisibleForTesting
    internal suspend fun closeRuntimeWithoutClearingCacheForTest() {
        switchGeneration.incrementAndGet()
        handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
        startupRecoveryJob?.cancelAndJoin()
        stopReconnectWorker()?.cancelAndJoin()
        workspaceHydration.invalidate()?.cancelAndJoin()
        activeOperationJob?.cancelAndJoin()
        selection.withLock {
            retireAllAndClearController()
            val retired = synchronized(registrationLock) { registered.values.toList().also { registered.clear() } }
            closeRemoteConnectionResources(
                *retired.map { old -> { old.registration.close() } }.toTypedArray(),
                { nativeConversationNotifications.leave() },
            )
            coldStartBootstrapped = false
        }
    }

    private fun currentWorkspaceClientFailure(): RemoteClientFailure? {
        val active = accountRuntime.account.value
        return accountRuntime.clientFailureSnapshot.value?.takeIf { failure ->
            failure.account == agentConnection.value.account && (active == null || active == failure.account)
        }
    }

    private fun workspaceAuthorizationFailure(code: String): String? {
        currentWorkspaceClientFailure()?.let { return it.code }
        // 控制面可以用新访问票恢复，这两类失败要等角色的最终结论。
        return code.takeIf { it != "AUTH_INVALID" && it != "TOKEN_EXPIRED" && isAuthRevokedError(it) }
    }

    private suspend fun handleAuthRevoked(code: String) = withContext(NonCancellable) {
        switchGeneration.incrementAndGet()
        handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
        stopReconnectWorker()
        workspaceHydration.invalidate()?.cancel()
        workspaceHydration.clearFreshness()
        runCatching { retireAllAndClearController() }
        updateLayerStates(
            agentTransform = {
                it.copy(
                    activeAgent = null,
                    activeHostName = null,
                    activeAgentName = null,
                    browsedHostId = null,
                    backendFailures = emptyMap(),
                    phase = AgentConnectionPhase.AUTH_REVOKED,
                    busy = false,
                    reconnectingInPlace = false,
                    offlineConfirmed = false,
                    switchingAgent = null,
                    switchingHostId = null,
                    errorCode = code,
                )
            },
            workspaceTransform = { WorkspaceContextState() },
        )
    }

    private suspend fun detachOnlineWorkspaceInPlace(nextHealth: StreamHealth) {
        clearChannelTransport()
        quickControl.clearQuickControlBinding()
        hotRepository?.detachOnline(nextHealth)
        hotAttachments?.detach()
        hotMediaSource?.detach()
        hotCatalog?.detach()
        mutableController.value?.setRemoteConversationOnline(false)
        ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
        retireOnlineHandlesOnly()
        refreshBackgroundWork()
    }

    private suspend fun retireOnlineHandlesOnly() {
        quickControl.clearQuickControlBinding()
        modelSequence.incrementAndGet()
        reconcileObserver?.cancelAndJoin(); reconcileObserver = null
        hotCatalog?.detach()
        ownerMediaSource?.close(); ownerMediaSource = null
        val oldSurfaces = synchronized(assistantSurfaceLock) {
            surfaceRepository = null
            assistantControllers.values.forEach { it.setRemoteConversationOnline(false) }
            assistantSurfaces.values.mapNotNull { surface ->
                surface.repo.detachOnline()
                surface.catalog.detach()
                surface.online.also { surface.online = null }
            }
        }
        val oldRepository = repository
        repository = null
        mutableAssistantVersion.update { it + 1 }
        oldSurfaces.forEach { it.close() }
        oldRepository?.close()
    }

    private fun attachAssistantSurfaces(
        repository: RemoteConversationRepository,
        mirror: EncryptedConversationMirror,
        media: EncryptedHistoryMediaCache,
    ) {
        val attached = synchronized(assistantSurfaceLock) {
            surfaceRepository = repository
            assistantSurfaces.mapNotNull { (token, surface) ->
                val controller = assistantControllers[token] ?: return@mapNotNull null
                val repo = repository.openSurface(surface.active::get)
                surface.online = repo
                surface.catalog.attach(repo.commandCatalog)
                surface.repo.attachOnline(MirroredConversationRepository(repo, mirror, media))
                controller.applyOnlineCapabilities(repo.capabilities)
                controller
            }
        }
        // 先换掉底层通道再按原对话重开 follow，原稿与已显示的消息仍由同一个控制器持有。
        attached.forEach(WorkbenchController::retryTimeline)
        mutableAssistantVersion.update { it + 1 }
    }

    /** 关闭当前工作区控制器与镜像上下文，但保留底层 Host 通道以供同 Agent/同 Host 复用。 */
    private suspend fun retireWorkspaceContextKeepingChannel() {
        mainSessionDiagnostics?.retire()
        withContext(NonCancellable) {
            quickControl.clearQuickControlBinding()
            val cleanup = RemoteWorkspaceCleanup()
            modelSequence.incrementAndGet()
            val main = controller.value
            val retiringAssistantWorkspace = detachWorkspaceForRetirement(main)
            stopRetiringWorkspaceObservers(cleanup)
            retireWorkspaceAssistants(retiringAssistantWorkspace, cleanup)
            releaseWorkspaceHandles(main, cleanup)
            cleanup.throwIfFailed()
        }
        currentCoroutineContext().ensureActive()
    }

    private fun detachWorkspaceForRetirement(main: WorkbenchController?): AssistantConversationWorkspace? {
        val retiring = synchronized(assistantSurfaceLock) {
            assistantWorkspace.also {
                assistantWorkspace = null
                assistantIdentity = null
                surfaceRepository = null
            }
        }
        mutableAssistantVersion.update { it + 1 }
        main?.setRemoteConversationOnline(false)
        assistantControllers.values.forEach { it.setRemoteConversationOnline(false) }
        hotRepository?.detachOnline(StreamHealth.IDLE)
        hotAttachments?.detach()
        hotMediaSource?.detach()
        hotCatalog?.detach()
        workspaceHydration.clearFreshness()
        return retiring
    }

    private suspend fun stopRetiringWorkspaceObservers(cleanup: RemoteWorkspaceCleanup) {
        cleanup.close { ownerMediaSource?.close() }
        ownerMediaSource = null
        cleanup.close { ownerMedia?.retireConnection() }
        ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
        synchronized(backgroundOwnership) {
            ownerActive = false
            keepAlive.stop()
        }
        workObserver?.cancelAndJoin()
        workObserver = null
        reconcileObserver?.cancelAndJoin()
        reconcileObserver = null
    }

    private suspend fun retireWorkspaceAssistants(workspace: AssistantConversationWorkspace?, cleanup: RemoteWorkspaceCleanup) {
        // 助手借用主工作台的镜像，先等待助手完成在途发送的收尾。
        cleanup.close { workspace?.closeAndAwait() }
        assistantControllers.values.forEach { assistant -> cleanup.close { assistant.closeAndAwait() } }
        assistantControllers.clear()
        val surfaces = synchronized(assistantSurfaceLock) {
            assistantSurfaces.values.toList().also { assistantSurfaces.clear() }
        }
        surfaces.forEach { surface ->
            surface.repo.detachOnline(StreamHealth.IDLE)
            surface.catalog.detach()
            cleanup.close { surface.online?.close() }
        }
        assistantWrappers.values.forEach { wrapper -> cleanup.close { wrapper.close(scope).join() } }
        assistantWrappers.clear()
    }

    private suspend fun releaseWorkspaceHandles(main: WorkbenchController?, cleanup: RemoteWorkspaceCleanup) {
        cleanup.close { main?.closeAndAwait() }
        cleanup.close { repository?.close() }
        repository = null
        workspaceOwnerJob?.cancelAndJoin()
        workspaceOwnerJob = null
        swappableWorkspace = null
        activeThreadRef = null
        cleanup.close { ownerAttachmentDraftState?.close() }
        ownerAttachmentDraftState = null
        synchronized(assistantHandoffLock) {
            preparedHandoffs.values.forEach { it.expiryJob?.cancel() }
            preparedHandoffs.clear()
            handoffReceivers.clear()
        }
        ownerMirror = null
        ownerMedia = null
        ownerConversationScope = null
        mutableAssistantVersion.update { it + 1 }
    }

    private suspend fun closeChannelOnly(reason: String? = null) {
        quickControl.clearQuickControlBinding()
        modelSequence.incrementAndGet()
        activeCarriers = emptyList()
        workspaceHydration.clearFreshness()
        val oldChannel = synchronized(stateLock) { channel.also { channel = null } }
        clearChannelTransport()
        oldChannel?.close()
        if (oldChannel != null) diagnostics?.disconnected(reason)
    }

    /** 仅在退出登录、认证失败或重登替换时清空工作台控制器与全部通道。 */
    private suspend fun retireAllAndClearController() {
        mainSessionDiagnostics?.retire(clearSelection = true)
        var failure: Throwable? = null
        try {
            retireWorkspaceContextKeepingChannel()
        } catch (error: Throwable) {
            failure = error
        } finally {
            // 认证终态必须最先从根路由移除控制器；后续资源清理失败不能把登录页重新卡回会话页。
            mutableController.value = null
            try {
                closeChannelOnly()
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
            handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
        }
        failure?.let { throw it }
    }

    private fun loadCachedWorkspaceSessionsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, Loadable<List<ConversationSummary>>> {
        val result = linkedMapOf<EndpointKey, Loadable<List<ConversationSummary>>>()
        val currentScope = ownerConversationScope
        val currentMirror = ownerMirror
        workspaces.forEach { ws ->
            val cached = runCatching {
                val local = conversationScope(ws.endpoint.key)
                if (currentMirror != null && currentScope == local) {
                    currentMirror.threads()
                } else {
                    val mirror = EncryptedConversationMirror(context, local, localDocumentKeyProvider)
                    try {
                        mirror.threads()
                    } finally {
                        runCatching { mirror.closeNativeStore() }
                    }
                }
            }.getOrNull()
            result[ws.endpoint.key] = if (cached != null) {
                Loadable.Ready(cached.map { it.copy(title = ContextInjectionFilter.sanitizeSummaryText(it.title)) })
            } else {
                Loadable.Empty
            }
        }
        return result
    }

    private fun endpointForNotification(target: ReplyNotificationTarget): RemoteWorkspace? {
        val account = agentConnection.value.account ?: return null
        if (target.profileId != profileId(account.origin) || target.accountId != account.accountId || target.agentId == null) return null
        val knownWorkspaces = workspaceContext.value.workspaces + synchronized(stateLock) {
            cachedWorkspacesByAgent.values.flatten()
        }
        knownWorkspaces.firstOrNull { endpointId(it.endpoint.key) == target.agentId }?.let { return it }
        return workspaceCatalogCache.endpointById(account, target.agentId)?.takeIf { endpointId(it.endpoint.key) == target.agentId }
    }
    private fun errorCodeOf(failure: Throwable): String = when (failure) {
        is TimeoutCancellationException -> "CONNECT_TIMEOUT"
        is RemoteRpcException -> failure.code
        is RemoteSessionException -> failure.code
        else -> failure.message?.takeIf { Regex("[A-Z0-9_]{3,128}").matches(it) } ?: "REMOTE_CONNECTION_FAILED"
    }

    private fun fail(failure: Throwable) {
        val code = errorCodeOf(failure)
        updateLayerStates(agentTransform = { it.copy(errorCode = code) })
    }

    private fun backendDisplayName(backend: String): String = when (backend) {
        "harness" -> "DSH"
        "codex" -> "Codex"
        else -> backend.replaceFirstChar { it.uppercaseChar() }
    }

    private fun lastHostBackendKey(account: RemoteActiveAccount, hostId: String): String =
        "last-host-backend:${profileId(account.origin)}:${account.accountId}:$hostId"

    private fun buildHostDiscoveredAgents(
        account: RemoteActiveAccount,
        hostId: String,
        hostName: String,
        carriers: List<RemoteSessionCarrier>,
    ): List<DiscoveredAgent> {
        val origin = RemoteServiceOrigin.fromCanonicalOrigin(account.origin)
        return carriers.map { carrier ->
            val name = backendDisplayName(carrier.backend)
            DiscoveredAgent(AgentKey(origin, account.accountId, hostId, BackendId(carrier.backend)),
                hostName, name, "$hostName · $name", availability = EndpointAvailability.AVAILABLE)
        }
    }

    private fun mergeHostAgents(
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
    private fun carriers(channel: RemoteRpcChannel): List<RemoteSessionCarrier> = buildList {
        fun ready(backend: String, capability: String): Boolean {
            if (capability !in channel.capabilities) return false
            if (channel.workspaceTypes.isEmpty()) return true
            return channel.workspaceTypes.firstOrNull { JsonFields.string(it, "id") == backend }?.let {
                JsonFields.bool(it, "available") == true && JsonFields.string(it, "capability") in channel.capabilities
            } == true
        }
        // 官方类型清单只细化 Codex/ACP，Harness 由独立的 Session V3 能力声明。
        if ("harness.remote.v3" in channel.capabilities) add(HarnessSessionCarrier(channel))
        if (ready("codex", "codex.appserver.v1")) add(CodexSessionCarrier(channel))
        if ("agent.acp.v1" in channel.capabilities) {
            setOf("cursor", "antigravity", "pi", "opencode", "claude", "hermes")
                .filter { ready(it, "agent.acp.$it.v1") }
                .forEach { add(acpCarrierFactory.create(channel, it)) }
        }
    }

    private fun conversationScope(key: EndpointKey) =
        ConversationScope(profileId(key.origin.value), endpointId(key), key.accountId, installationId())

    private fun installationId(): String = preferences.getString("installation-id", null)
        ?: java.util.UUID.randomUUID().toString().also {
            check(preferences.edit().putString("installation-id", it).commit()) { "LOCAL_SAVE_FAILED" }
        }

    private fun profileId(origin: String) = "remote_" + digest(origin)

    private fun avatar(account: RemoteActiveAccount): String? =
        preferences.getString("avatar:${profileId(account.origin)}:${account.accountId}", null)

    fun setAccountAvatar(owner: String, bytes: ByteArray) {
        val account = agentConnection.value.account ?: return
        val expected = "${profileId(account.origin)}:${account.accountId}"
        check(owner == expected && bytes.isNotEmpty() && bytes.size <= ACCOUNT_AVATAR_MAX_BYTES) { "REMOTE_AVATAR_OWNER_CHANGED" }
        val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
        check(preferences.edit().putString("avatar:$expected", encoded).commit()) { "LOCAL_SAVE_FAILED" }
        if (agentConnection.value.account == account) {
            updateLayerStates(agentTransform = { it.copy(accountAvatarBase64 = encoded) })
        }
    }

    internal fun endpointId(key: EndpointKey) =
        digest(Json.canonical(Json.of(listOf(key.origin.value, key.accountId, key.hostId, key.backendId.value, key.workspaceId))))

    private fun digest(value: String) =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    internal fun assistantAccess(): AssistantAccess {
        val identity = assistantIdentity ?: return AssistantAccess(null, false)
        val agent = agentConnection.value
        if (accountRuntime.account.value != identity.account || agent.account != identity.account ||
            agent.phase == AgentConnectionPhase.AUTH_REVOKED || currentWorkspaceClientFailure() != null ||
            workspaceContext.value.activeWorkspace != identity.endpoint
        ) return AssistantAccess(null, false)
        val activeChannel = channel
        val peer = if (activeChannel == null || repository?.carrier?.channel !== activeChannel) null
        else runCatching { accountRuntime.authenticatedPeer(activeChannel.scope.connectionId) }.getOrNull()
        val connected = agent.phase == AgentConnectionPhase.CONNECTED && networkConnected && surfaceRepository != null &&
            peer != null && peer.localFingerprint == identity.clientFingerprint && peer.peerFingerprint == identity.hostFingerprint
        return AssistantAccess(identity, connected)
    }

    internal fun createAssistantSessionController(token: String, expected: AssistantWorkspaceIdentity? = null): WorkbenchController? {
        val workspace = synchronized(assistantSurfaceLock) {
            assistantWorkspace?.takeIf { expected == null || assistantIdentity == expected }
        }
        return workspace?.let { runCatching { it.open(token) }.getOrNull() }
    }

    private fun createAssistantOwned(token: String): WorkbenchController? = synchronized(assistantSurfaceLock) {
        assistantControllers[token]?.let { return@synchronized it }
        val owner = workspaceOwnerJob ?: return@synchronized null
        val mirror = ownerMirror ?: return@synchronized null
        val media = ownerMedia ?: return@synchronized null
        val local = ownerConversationScope ?: return@synchronized null
        val attachments = hotAttachments ?: return@synchronized null
        val active = AtomicReference<String?>(null)
        val online = surfaceRepository?.openSurface(active::get) ?: return@synchronized null
        val ownedScope = CoroutineScope(scope.coroutineContext + owner)
        val repo = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), ownedScope, StreamHealth.LIVE)
            .apply { attachOnline(MirroredConversationRepository(online, mirror, media)) }
        val catalog = HotSwappableCommandCatalogRepository { RemoteSessionException("COMMANDS_UNAVAILABLE_OFFLINE") }
            .apply { attach(online.commandCatalog) }
        val surface = AssistantSurface(active, repo, catalog, online)
        val wrapper = assistantAttachmentWrapperFor(assistantWrappers, attachments, token)
        workspaceControllerFactory.create(
            ownedScope,
            repo,
            catalog,
            mirror,
            media,
            wrapper,
            local,
            active,
            primarySurface = false,
            initialOnline = true,
            canReadConversations = { repo.isOnline },
            capabilitiesOverride = online.capabilities,
            onSurfaceThreadChanged = { synchronized(assistantSurfaceLock) { surface.online?.activeConversationChanged() } },
        ).also { controller ->
            assistantSurfaces[token] = surface
            assistantControllers[token] = controller
        }
    }

    internal fun reattachAssistantSession(token: String) = assistantControllers[token]

    internal fun releaseAssistantSession(token: String) {
        val retained = synchronized(assistantHandoffLock) {
            preparedHandoffs[token]?.let { it.detached = true } != null
        }
        // 系统启动主页面时可能先收起浮窗。已准备的请求在确认或到期之前继续持有助手草稿。
        if (!retained) assistantWorkspace?.release(token)
    }

    internal fun setAssistantPresence(clientToken: String, sessionToken: String?, visible: Boolean) {
        assistantPresence[clientToken] = sessionToken to visible
    }

    internal fun releaseAssistantClient(token: String) {
        assistantPresence.remove(token)
    }

    internal suspend fun prepareAssistantHandoff(
        key: AssistantHandoffKey,
        deadlineElapsedRealtimeMs: Long = SystemClock.elapsedRealtime() + ASSISTANT_HANDOFF_RESULT_TIMEOUT_MILLIS,
        isRequestCurrent: () -> Boolean = { true },
    ): AssistantHandoffResult = diagnostics.recordHandoffPreparation(isRequestCurrent) preparation@{
        val token = key.sessionToken
        if (!key.isValid() || !isRequestCurrent()) return@preparation handoffNotReady()
        val previous = synchronized(assistantHandoffLock) { preparedHandoffs[token] }
        if (previous?.key == key) {
            return@preparation if (SystemClock.elapsedRealtime() < previous.deadline) AssistantHandoffResult.Prepared(previous.target)
            else handoffTimedOut()
        }
        previous?.let { cancelAssistantHandoff(it.key) }
        fun remaining() = deadlineElapsedRealtimeMs - SystemClock.elapsedRealtime()
        val sender = assistantControllers[token] ?: return@preparation handoffNotReady()
        val receiver = controller.value ?: return@preparation handoffNotReady()
        val workspace = assistantWorkspace ?: return@preparation handoffNotReady()
        val access = assistantAccess()
        if (!access.connected) return@preparation AssistantHandoffResult.Rejected(AssistantHandoffReasons.notConnected(context))
        val identity = access.identity ?: return@preparation handoffNotReady()
        val profile = connectedProfileId ?: return@preparation handoffNotReady()
        fun stillCurrent() = isRequestCurrent() && assistantControllers[token] === sender &&
            controller.value === receiver && assistantWorkspace === workspace && assistantAccess() == access
        if (!stillCurrent()) return@preparation handoffNotReady()
        if (remaining() <= 0L) return@preparation handoffTimedOut()
        val initial = sender.state.value
        val initialReceiverThread = initial.activeThreadId ?: receiver.state.value.activeThreadId
        // 附件或首发可能在准备阶段超时。记录第一次请求时的草稿，重试才能识别期间的独立编辑。
        val initialReceiverEditor = receiver.assistantHandoffEditorSnapshot(initialReceiverThread) ?: return@preparation handoffNotReady()
        synchronized(assistantHandoffLock) {
            if (!stillCurrent()) return@preparation handoffNotReady()
            pinHandoffReceiver(token, receiver, initialReceiverThread, initialReceiverEditor)
        }

        // 首发已经排队时等待实际远端会话，避免导航到主工作台原来的对话。
        val conversation = if (initial.activeThreadId == null &&
            (initial.pendingBatch.isNotEmpty() || initial.creatingThread)
        ) {
            withTimeoutOrNull(remaining()) { sender.state.first { state ->
                state.activeThreadId != null || !stillCurrent() ||
                    (state.pendingBatch.isEmpty() && !state.creatingThread)
            }.activeThreadId } ?: return@preparation if (remaining() <= 0L) handoffTimedOut() else handoffNotReady()
        } else initial.activeThreadId
        val attachmentWait = minOf(remaining(), ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS)
        if (attachmentWait <= 0L) return@preparation handoffTimedOut()
        if (!sender.awaitHandoffAttachments(attachmentWait)) return@preparation handoffAttachmentsNotReady()

        selection.withLock {
            if (remaining() <= 0L) return@withLock handoffTimedOut()
            val current = sender.state.value
            if (!stillCurrent() || current.activeThreadId != conversation ||
                (conversation == null && (current.creatingThread || current.pendingBatch.isNotEmpty()))
            ) return@withLock handoffNotReady()
            val draft = sender.assistantDraftForHandoff()
            if (!sender.isAssistantHandoffReady() || draft.attachments.size > MAX_COMPOSER_ATTACHMENTS ||
                draft.attachments.any { it.state != AttachmentState.VERIFIED }
            ) return@withLock handoffAttachmentsNotReady()
            val senderEditor = sender.assistantHandoffEditorSnapshot(conversation) ?: return@withLock handoffNotReady()
            val receiverThread = conversation ?: receiver.state.value.activeThreadId
            val receiverEditor = receiver.assistantHandoffEditorSnapshot(receiverThread) ?: return@withLock handoffNotReady()
            val target = AssistantHandoffTarget(profile, identity.account.accountId, endpointId(identity.endpoint), conversation)
            synchronized(assistantHandoffLock) {
                if (!stillCurrent()) return@synchronized handoffNotReady()
                if (remaining() <= 0L) return@synchronized handoffTimedOut()
                val pin = pinHandoffReceiver(token, receiver, receiverThread, receiverEditor)
                if (handoffConflicts(pin.editor, receiverEditor, draft)) return@synchronized handoffConflict()
                val prepared = PreparedAssistantHandoff(key, target, identity, workspace, sender, senderEditor, pin,
                    draft, deadlineElapsedRealtimeMs)
                preparedHandoffs[token] = prepared
                prepared.expiryJob = scope.launch {
                    delay(remaining().coerceAtLeast(1L))
                    finishPreparedHandoff(key, handoffTimedOut())
                }
                AssistantHandoffResult.Prepared(target)
            }
        }
    }

    private fun pinHandoffReceiver(
        token: String,
        controller: WorkbenchController,
        threadId: String?,
        editor: WorkbenchController.AssistantHandoffEditorSnapshot,
    ): HandoffReceiver = handoffReceivers[token]?.takeIf { it.controller === controller && it.threadId == threadId }
        ?: HandoffReceiver(controller, threadId, editor).also { handoffReceivers[token] = it }

    internal fun cancelAssistantHandoff(key: AssistantHandoffKey) {
        finishPreparedHandoff(key, handoffConflict())
    }

    private fun finishPreparedHandoff(key: AssistantHandoffKey, result: AssistantHandoffResult) {
        val prepared = synchronized(assistantHandoffLock) {
            preparedHandoffs[key.sessionToken]?.takeIf { it.key == key }
                ?.also { preparedHandoffs.remove(key.sessionToken) }
        } ?: return
        publishHandoffCompletion(prepared, result)
    }

    private fun publishHandoffCompletion(prepared: PreparedAssistantHandoff, result: AssistantHandoffResult) {
        prepared.expiryJob?.cancel()
        diagnostics?.handoff(result)
        mutableAssistantHandoffCompletions.tryEmit(prepared.key to result)
        if (prepared.detached) prepared.workspace.release(prepared.key.sessionToken)
    }

    /** 只有目标主工作台消费同一次有效请求时才写入草稿与划转附件。 */
    internal suspend fun consumeAssistantHandoff(key: AssistantHandoffKey): AssistantHandoffResult = selection.withLock {
        val (prepared, result) = synchronized(assistantHandoffLock) {
            val stage = preparedHandoffs[key.sessionToken]?.takeIf { it.key == key }
                ?: return@withLock handoffNotReady()
            preparedHandoffs.remove(key.sessionToken)
            stage to commitAssistantHandoff(stage)
        }
        publishHandoffCompletion(prepared, result)
        result
    }

    private fun commitAssistantHandoff(prepared: PreparedAssistantHandoff): AssistantHandoffResult {
        val (receiver, receiverThread, receiverEditor) = prepared.receiver
        val token = prepared.key.sessionToken
        val conversation = prepared.target.conversationId
        if (SystemClock.elapsedRealtime() >= prepared.deadline) return handoffTimedOut()
        if (assistantAccess() != AssistantAccess(prepared.identity, true) || controller.value !== receiver ||
            assistantWorkspace !== prepared.workspace || assistantControllers[token] !== prepared.sender ||
            prepared.sender.state.value.activeThreadId != conversation ||
            (conversation == null && receiver.state.value.activeThreadId != receiverThread)
        ) return handoffNotReady()
        if (!prepared.sender.isAssistantHandoffReady() ||
            prepared.sender.assistantHandoffEditorSnapshot(conversation) != prepared.senderEditor ||
            prepared.sender.assistantDraftForHandoff() != prepared.draft
        ) return handoffConflict()
        val current = receiver.assistantHandoffEditorSnapshot(receiverThread) ?: return handoffNotReady()
        if (!receiver.isAssistantHandoffReady() || handoffConflicts(receiverEditor, current, prepared.draft)) return handoffConflict()
        if (conversation != null && !receiver.openThreadFromAssistant(prepared.sender, conversation)) return handoffNotReady()
        receiver.adoptAssistantDraft(prepared.draft.text, prepared.draft.attachments)
        assistantWrappers[token]?.let { wrapper -> prepared.draft.attachments.forEach { wrapper.disown(it.id.value) } }
        handoffReceivers.remove(token)
        return AssistantHandoffResult.Accepted(prepared.target)
    }

    private fun handoffConflicts(
        previous: WorkbenchController.AssistantHandoffEditorSnapshot,
        current: WorkbenchController.AssistantHandoffEditorSnapshot,
        draft: AssistantDraftSnapshot,
    ): Boolean {
        val hasTextConflict = draft.text.isNotBlank() && current.text.isNotBlank() &&
            (previous.revision != current.revision || previous.text != current.text)
        val hasAttachmentConflict = draft.attachments.isNotEmpty() && current.attachmentIds.isNotEmpty() &&
            previous.attachmentIds != current.attachmentIds
        return hasTextConflict || hasAttachmentConflict
    }

    private fun handoffNotReady() = AssistantHandoffResult.Rejected(AssistantHandoffReasons.workbenchNotReady(context))
    private fun handoffTimedOut() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_timeout), AssistantHandoffRejectKind.TIMEOUT)
    private fun handoffAttachmentsNotReady() = AssistantHandoffResult.Rejected(AssistantHandoffReasons.attachmentsNotReady(context))
    private fun handoffConflict() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_rejected), AssistantHandoffRejectKind.CONFLICT)

    internal fun isBubbleTargetCurrent(target: ReplyNotificationTarget): Boolean =
        target.profileId == connectedProfileId &&
            target.accountId == connectedAccountId &&
            target.agentId == workspaceContext.value.activeWorkspace?.let(::endpointId)

    internal fun createBubbleConversation(target: ReplyNotificationTarget): WorkbenchController? {
        if (!isBubbleTargetCurrent(target)) return null
        return createAssistantSessionController("bubble:${target.identityKey()}")?.also { it.openThread(target.conversationId) }
    }

    internal fun releaseBubbleConversation(controller: WorkbenchController) {
        assistantControllers.entries.firstOrNull { it.value === controller }?.let { releaseAssistantSession(it.key) }
    }

    internal suspend fun createBubbleThread(target: ReplyNotificationTarget): ReplyNotificationTarget {
        check(isBubbleTargetCurrent(target)) { "REMOTE_ENDPOINT_CHANGED" }
        val repo = repository ?: error("REMOTE_NOT_CONNECTED")
        val local = ownerConversationScope ?: error("REMOTE_NOT_CONNECTED")
        val created = repo.createConversation(local, "conversation_${java.util.UUID.randomUUID()}")
        return target.copy(conversationId = created.id.value)
    }

    internal suspend fun activateNotificationEndpoint(target: ReplyNotificationTarget): Boolean {
        if (isBubbleTargetCurrent(target) && repository != null) return true
        val endpoint = endpointForNotification(target) ?: return false
        selectWorkspace(endpoint).join()
        return isBubbleTargetCurrent(target) && repository != null
    }

    internal suspend fun openReplyNotification(target: ReplyNotificationTarget): Boolean {
        if (!activateNotificationEndpoint(target)) return false
        controller.value?.openThread(target.conversationId) ?: return false
        return true
    }

    fun onAppForegrounded() {
        // 系统待命可在后台创建本运行时；只有真正进入前台后才允许执行通用冷启动恢复。
        prepareForUi()
        accountRuntime.refreshControlConnection()
        synchronized(backgroundOwnership) { foreground = true }
        requestImmediateDataReconnect()
        replyNotifications.refreshPermission()
        nativeConversationNotifications.refreshActive()
        refreshBackgroundWork(foregrounded = true)
        val currentRepo = repository
        val currentSelected = workspaceContext.value.activeWorkspace ?: currentRepo?.workspace?.endpoint?.key
        if (networkConnected && currentRepo != null && currentSelected != null && nativeConversationNotifications.hasPendingReconciliation()) {
            scope.launch { reconcileActiveNotifications(currentRepo, currentSelected) }
        }
    }

    fun onAppBackgrounded() {
        refreshBackgroundWork()
        synchronized(backgroundOwnership) { foreground = false }
        replyNotifications.refreshPermission()
        nativeConversationNotifications.refreshActive()
    }

    /** 仅枚举当前 Remote 账号已登记的完整端点，不读取旧 Core 档案。 */
    fun localOrganizationScopes(): List<ConversationScope> {
        val account = agentConnection.value.account ?: return emptyList()
        val prefix = "endpoint:${profileId(account.origin)}:${account.accountId}:"
        return preferences.all.keys.filter { it.startsWith(prefix) }.mapNotNull { key ->
            val id = key.removePrefix(prefix)
            endpointForNotification(ReplyNotificationTarget(profileId(account.origin), account.accountId, "", id))
                ?.endpoint?.key?.let(::conversationScope)
        }.distinct()
    }

    fun readLocalOrganization(local: ConversationScope): ConversationOrganization =
        EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider).read(local.gatewayId)

    private suspend fun loadWorkspaceOrganizationsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, ConversationOrganization> =
        withContext(Dispatchers.IO) { readWorkspaceOrganizationsSnapshot(workspaces) }

    private fun readWorkspaceOrganizationsSnapshot(workspaces: List<RemoteWorkspace>): Map<EndpointKey, ConversationOrganization> =
        workspaces.associate { workspace ->
            val key = workspace.endpoint.key
            key to readWorkspaceOrganizationOrDefault(key)
        }

    private fun readWorkspaceOrganizationOrDefault(key: EndpointKey): ConversationOrganization = try {
        readLocalOrganization(conversationScope(key))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IOException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: GeneralSecurityException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: ProviderException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: SecurityException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: ClassCastException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: IllegalArgumentException) {
        defaultWorkspaceOrganization(failure)
    } catch (failure: IllegalStateException) {
        defaultWorkspaceOrganization(failure)
    }

    private fun defaultWorkspaceOrganization(failure: Throwable): ConversationOrganization {
        Log.w("RemoteRuntime", "WORKSPACE_ORGANIZATION_READ_FAILED", failure)
        return ConversationOrganization()
    }

    /** 按工作区保存会话顺序，允许当前工作区以外的排序直接落到本地。 */
    fun reorderWorkspaceThreads(workspaceKey: String, orderedIds: List<String>): Job =
        workspaceContext.value.workspaces.firstOrNull { endpointId(it.endpoint.key) == workspaceKey }
            ?.let { reorderWorkspaceThreads(it, orderedIds) } ?: CompletableDeferred(Unit)

    fun reorderWorkspaceThreads(workspace: RemoteWorkspace, orderedIds: List<String>): Job = scope.launch {
        val key = workspace.endpoint.key
        val order = orderedIds.toList()
        selection.withLock { reorderWorkspaceThreadsLocked(key, order) }
    }

    private suspend fun reorderWorkspaceThreadsLocked(key: EndpointKey, order: List<String>) {
        val account = agentConnection.value.account ?: return
        if (key.origin.value != account.origin || key.accountId != account.accountId || !workspaceContext.value.containsWorkspace(key)) return
        val local = conversationScope(key)
        val selected = controller.value?.takeIf { key == workspaceContext.value.activeWorkspace }
        val committed = runWorkspaceOperation(onFailure = { failure ->
            currentCoroutineContext().ensureActive()
            if (agentConnection.value.account == account) fail(failure)
            return
        }) {
            if (selected != null) reorderActiveWorkspaceThreads(selected, local, order)
            else reorderInactiveWorkspaceThreads(local, order)
        }
        publishWorkspaceThreadOrder(key, account, committed)
    }

    private fun WorkspaceContextState.containsWorkspace(key: EndpointKey): Boolean = workspaces.any { it.endpoint.key == key }

    private suspend fun reorderActiveWorkspaceThreads(
        controller: WorkbenchController,
        local: ConversationScope,
        order: List<String>,
    ): ConversationOrganization {
        controller.state.first { !it.managingThreads }
        controller.reorderThreads(order)
        controller.state.first { !it.managingThreads }
        return withContext(Dispatchers.IO) { readLocalOrganization(local) }
    }

    private suspend fun reorderInactiveWorkspaceThreads(local: ConversationScope, order: List<String>): ConversationOrganization =
        withContext(Dispatchers.IO) {
            val committed = reorderStoredWorkspaceThreads(local, order)
            val mirror = EncryptedConversationMirror(context, local, localDocumentKeyProvider)
            try {
                mirror.updateCheckpointOrganization(committed)
            } finally {
                mirror.closeNativeStore()
            }
            committed
        }

    private fun publishWorkspaceThreadOrder(key: EndpointKey, account: RemoteActiveAccount, committed: ConversationOrganization) {
        updateLayerStates(workspaceTransform = { current ->
            if (agentConnection.value.account != account || !current.containsWorkspace(key)) return@updateLayerStates current
            if ((current.organizationsByWorkspace[key]?.revision ?: -1L) > committed.revision) return@updateLayerStates current
            current.copy(organizationsByWorkspace = current.organizationsByWorkspace + (key to committed))
        })
    }

    private suspend fun reorderStoredWorkspaceThreads(local: ConversationScope, orderedIds: List<String>): ConversationOrganization {
        val store = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
        repeat(4) { attempt ->
            currentCoroutineContext().ensureActive()
            val current = store.read(local.gatewayId)
            val updated = current.copy(sortMode = ConversationSortMode.CUSTOM, customOrder = (orderedIds + current.customOrder).distinct())
            if (updated == current) return current
            try { return store.update(local.gatewayId, current.revision, updated) }
            catch (failure: IllegalStateException) {
                if (failure.message != "ORGANIZATION_CONFLICT" || attempt == 3) throw failure
            }
        }
        error("ORGANIZATION_CONFLICT")
    }

    fun updateLocalOrganization(local: ConversationScope, value: ConversationOrganization): ConversationOrganization {
        check(local in localOrganizationScopes()) { "REMOTE_ORGANIZATION_SCOPE_UNAVAILABLE" }
        val store = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
        return store.update(local.gatewayId, store.read(local.gatewayId).revision, value)
    }

    fun loginOrigin(): String = preferences.getString("preferred-origin", null) ?: "https://dsh.r2049.cn"

    fun saveLoginOrigin(origin: String) {
        val canonical = RemoteServiceOrigin.fromCanonicalOrigin(origin).value
        check(preferences.edit().putString("preferred-origin", canonical).commit()) { "LOCAL_SAVE_FAILED" }
    }

    fun reloadDebounceSettings() {
        val policy = DebouncePreferences(context).read()
        controller.value?.updateDebouncePolicy(policy)
        assistantControllers.values.forEach { it.updateDebouncePolicy(policy) }
    }
    /** 发起时间线远端快照读取前捕获通知围栏，防止旧在途快照晚于新事件或主动对账请求返回时误消费配额。 */
    private fun prepareTimelineSnapshotReconciliation(
        local: ConversationScope,
        key: EndpointKey,
        conversationId: String,
    ): ((RemoteReconciliationSnapshot) -> Unit)? {
        val target = ReplyNotificationTarget(local.profileId, local.accountId, conversationId, endpointId(key))
        val fence = nativeConversationNotifications.captureTimelineReconciliationFence(target) ?: return null
        return { snapshot ->
            nativeConversationNotifications.reconcileWithFence(
                fence,
                snapshot.activeGenerationId?.let { it to "running" },
                snapshot.messages,
                activityKnown = snapshot.activityKnown,
            )
        }
    }

    fun onNetworkAvailable(@Suppress("UNUSED_PARAMETER") routeChanged: Boolean = false) {
        networkConnected = true
        accountRuntime.refreshControlConnection()
        val generation = switchGeneration.get()
        val activeKey = workspaceContext.value.activeWorkspace ?: return
        val phase = agentConnection.value.phase
        if (phase == AgentConnectionPhase.AUTH_REVOKED || phase == AgentConnectionPhase.DISCONNECTED) return
        val startupInFlight = startupRecoveryJob?.isActive == true
        val needReconnect = when (phase) {
            // 冷启动初始建链与宽限期重试仍在进行中时，不得被并发网络可用回调取消并切入失败态。
            AgentConnectionPhase.CONNECTING ->
                !startupInFlight && activeOperationJob?.isActive != true && (hasPendingNetworkLoss() || hotRepository?.isOnline != true)
            AgentConnectionPhase.CONNECTED -> hasPendingNetworkLoss() || hotRepository?.isOnline != true
            AgentConnectionPhase.OFFLINE -> true
            AgentConnectionPhase.RECONNECTING -> hasPendingNetworkLoss() || !agentConnection.value.reconnectingInPlace
            AgentConnectionPhase.AUTH_REVOKED, AgentConnectionPhase.DISCONNECTED -> false
        }
        if (needReconnect) {
            reconnectInPlaceInternal(forceClientControl = false, automaticGeneration = generation)
        } else {
            refreshBackgroundWork()
            if (nativeConversationNotifications.hasPendingReconciliation()) {
                scope.launch { reconcileActiveNotifications(repository, activeKey) }
            }
        }
    }

    fun onNetworkLost() {
        networkConnected = false
        val lossEpoch = networkLossEpoch.incrementAndGet()
        clearChannelTransport()
        quickControl.clearQuickControlBinding()
        reconcileObserver?.cancel()
        ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
        refreshBackgroundWork()
        // 首次建链仍可能处于 DISCONNECTED，也需要消费断网代际。
        if (agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED) return
        // 先推进断网代际再读取选择代际，保证后续选择能在锁内看到本次断网。
        val ticket = switchGeneration.get()
        scope.launch { handleNetworkLoss(lossEpoch, ticket) }
    }

    private sealed interface NetworkLossResult {
        data object Superseded : NetworkLossResult
        data class Handled(val graceTarget: RemoteWorkspace? = null) : NetworkLossResult
    }

    private suspend fun handleNetworkLoss(lossEpoch: Long, ticket: Long) {
        val result = selection.withLock { consumeNetworkLossForRecoveryLocked(lossEpoch, ticket) }
        if (result !is NetworkLossResult.Handled) return
        val target = result.graceTarget
        // 排队或关闭句柄期间若网络已恢复，立即补发就地重连。
        if (networkConnected) {
            if (switchGeneration.get() == ticket && (target != null || agentConnection.value.phase == AgentConnectionPhase.OFFLINE)) {
                reconnectInPlaceInternal(forceClientControl = false, automaticGeneration = ticket)
            }
            return
        }
        if (target != null) awaitNetworkLossGracePeriod(target, ticket)
    }

    private suspend fun consumeNetworkLossForRecoveryLocked(lossEpoch: Long, ticket: Long): NetworkLossResult {
        if (lossEpoch <= handledNetworkLossEpoch.get() || lossEpoch < networkLossEpoch.get()) return NetworkLossResult.Superseded
        val wasOnline = hotRepository?.isOnline == true
        consumePendingNetworkLossLocked(lossEpoch)
        if (!wasOnline) {
            controller.value?.setRemoteConversationOnline(false)
            return NetworkLossResult.Handled()
        }
        if (switchGeneration.get() != ticket) return NetworkLossResult.Handled()
        updateLayerStates(agentTransform = {
            it.copy(phase = AgentConnectionPhase.RECONNECTING, offlineConfirmed = false, reconnectingInPlace = false, errorCode = null)
        })
        return NetworkLossResult.Handled(currentWorkspace(agentConnection.value.account ?: accountRuntime.account.value))
    }

    private suspend fun awaitNetworkLossGracePeriod(workspace: RemoteWorkspace, ticket: Long) {
        // 倒计时在选择锁外，避免阻塞就地重试或切换工作区。
        delayFn(recoveryPolicy.offlineGracePeriodMillis)
        if (switchGeneration.get() != ticket || agentConnection.value.phase != AgentConnectionPhase.RECONNECTING ||
            hotRepository?.isOnline == true
        ) return
        updateLayerStates(agentTransform = {
            it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true, reconnectingInPlace = false)
        })
        startBackgroundReconnectLoop(workspace, ticket)
    }

    fun onBackgroundSessionRestarted() {
        restoreSessionIfAvailable()
    }

    fun onBackgroundSessionStopped() {
        onNetworkLost()
    }

    private companion object {
    }
}
