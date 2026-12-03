package com.openandroidintelligence.mobile

import android.content.Context
import android.os.SystemClock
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
import java.security.MessageDigest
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
    private val mutableAgentConnection = MutableStateFlow(AgentConnectionState())
    val agentConnection: StateFlow<AgentConnectionState> = mutableAgentConnection.asStateFlow()

    private val mutableWorkspaceContext = MutableStateFlow(WorkspaceContextState())
    val workspaceContext: StateFlow<WorkspaceContextState> = mutableWorkspaceContext.asStateFlow()

    private val mutableState = MutableStateFlow(RemoteWorkspaceState())
    val state: StateFlow<RemoteWorkspaceState> = mutableState.asStateFlow()

    private val mutableController = MutableStateFlow<WorkbenchController?>(null)
    val controller: StateFlow<WorkbenchController?> = mutableController.asStateFlow()

    private val mutableQuickControlState = MutableStateFlow(SessionQuickControlState())
    val quickControlState: StateFlow<SessionQuickControlState> = mutableQuickControlState.asStateFlow()
    private val quickControlLock = Any()
    private var quickControlSequence = 0L
    private var quickControlBinding: QuickControlBinding? = null
    private var quickControlObserverJob: Job? = null
    private var jobLogObserverJob: Job? = null
    private var subagentPreviewJob: Job? = null

    val deviceCapabilityState = MutableStateFlow(DeviceCapabilitySyncState())

    private val selection = Mutex()
    private val selectionRequestLock = Any()
    private val switchGeneration = AtomicLong(0L)
    private val hydrationGeneration = AtomicLong(0L)
    private val hydrationControlLock = Any()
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
    private val hydrationJob = AtomicReference<Job?>(null)
    @Volatile
    private var coldStartBootstrapped = false
    private val foregroundBootstrap by lazy { bootstrapColdStartCacheFirst() }

    private val preferences = context.getSharedPreferences("remote-workspace-selection-v1", Context.MODE_PRIVATE)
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
    val loginEntryBridge by lazy { RemoteLoginEntryBridge(context, this, scope) }

    // 第一层：Host / Agent 连接层句柄
    @Volatile private var channel: RemoteRpcChannel? = null
    private var channelTransportObserver: Job? = null
    private var observedChannel: RemoteRpcChannel? = null
    @Volatile private var activeCarriers: List<RemoteSessionCarrier> = emptyList()
    @Volatile private var hydratedAgentForChannel: Pair<RemoteRpcConnectionScope, AgentKey>? = null
    @Volatile private var lastHydratedAtMs: Long = 0L

    // 第二层：Workspace 上下文层句柄
    @Volatile private var repository: RemoteConversationRepository? = null
    private var hotRepository: HotSwappableConversationRepository? = null
    private var hotAttachments: HotSwappableAttachmentCoordinator? = null
    private var hotMediaSource: HotSwappableHistoricalMediaSource? = null
    private var hotCatalog: HotSwappableCommandCatalogRepository? = null
    private var activeThreadRef: AtomicReference<String?>? = null
    private var workspaceOwnerJob: Job? = null
    private var ownerAttachmentDraftState: RemoteAttachmentCoordinator.DraftState? = null
    private var ownerMirror: EncryptedConversationMirror? = null
    private var ownerMedia: EncryptedHistoryMediaCache? = null
    private var ownerMediaSource: RemoteAuthenticatedMediaSource? = null
    private var ownerConversationScope: ConversationScope? = null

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

    /** 原子推进水合代际并摘除旧水合引用，阻止旧水合继续覆写磁盘或内存工作区缓存。 */
    private fun invalidateHydration(): Job? = synchronized(hydrationControlLock) {
        hydrationGeneration.incrementAndGet()
        hydrationJob.getAndSet(null)
    }

    /** 在独立持久化锁下串行落盘工作区列表，并在 stateLock 内复检代际后更新内存缓存，避免磁盘 commit 阻塞状态锁。 */
    private fun persistAgentWorkspacesIfCurrent(
        agentKey: AgentKey,
        workspaces: List<RemoteWorkspace>,
        expectedGeneration: Long? = null,
    ): Boolean = synchronized(workspaceCachePersistenceLock) {
        if (expectedGeneration != null &&
            (hydrationGeneration.get() != expectedGeneration || agentConnection.value.activeAgent != agentKey)
        ) {
            return@synchronized false
        }
        saveAgentWorkspaces(agentKey, workspaces)
        synchronized(stateLock) {
            if (expectedGeneration != null &&
                (hydrationGeneration.get() != expectedGeneration || agentConnection.value.activeAgent != agentKey)
            ) {
                return@synchronized false
            }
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
        val cachedAgents = loadDiscoveredAgents(cachedAccount)
        cachedAgents.forEach { agent ->
            val list = loadCachedAgentWorkspaces(agent.key)
            if (list.isNotEmpty()) putCachedWorkspaces(agent.key, list)
        }
        val savedWorkspace = loadSavedSelection(cachedAccount)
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
        val cachedAgentWorkspaces = loadCachedAgentWorkspaces(agentKey).let { existing ->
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

    private class OfflineWorkspaceHandle(
        val owner: CompletableJob,
        val mirror: EncryptedConversationMirror,
        val media: EncryptedHistoryMediaCache,
        val local: ConversationScope,
        val hotRepo: HotSwappableConversationRepository,
        val hotAttach: HotSwappableAttachmentCoordinator,
        val mediaSource: HotSwappableHistoricalMediaSource,
        val hotCat: HotSwappableCommandCatalogRepository,
        val activeRef: AtomicReference<String?>,
        val controller: WorkbenchController,
    )

    private fun buildOfflineWorkspaceHandle(
        workspace: RemoteWorkspace,
        initialHealth: StreamHealth,
    ): OfflineWorkspaceHandle {
        val local = conversationScope(workspace.endpoint.key)
        val owner = SupervisorJob(scope.coroutineContext[Job])
        var mirror: EncryptedConversationMirror? = null
        var media: EncryptedHistoryMediaCache? = null
        var controller: WorkbenchController? = null
        try {
            mirror = EncryptedConversationMirror(context, local, localDocumentKeyProvider)
            mirror.updateCheckpointOrganization(readLocalOrganization(local))
            val mediaSource = HotSwappableHistoricalMediaSource()
            media = EncryptedHistoryMediaCache(context, local, source = mediaSource, keyProvider = localDocumentKeyProvider)
            val ownedScope = CoroutineScope(scope.coroutineContext + owner)
            val hotRepo = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), ownedScope, initialHealth)
            val hotAttach = HotSwappableAttachmentCoordinator()
            val activeRef = AtomicReference<String?>(null)
            val hotCat = HotSwappableCommandCatalogRepository {
                RemoteSessionException("COMMANDS_UNAVAILABLE_OFFLINE")
            }
            controller = createController(
                ownedScope = ownedScope,
                repo = hotRepo,
                catalogRepo = hotCat,
                mirror = mirror,
                media = media,
                attachments = hotAttach,
                local = local,
                active = activeRef,
                primarySurface = true,
                initialOnline = false,
                canReadConversations = { hotRepo.isOnline },
            )
            return OfflineWorkspaceHandle(
                owner = owner,
                mirror = mirror,
                media = media,
                local = local,
                hotRepo = hotRepo,
                hotAttach = hotAttach,
                mediaSource = mediaSource,
                hotCat = hotCat,
                activeRef = activeRef,
                controller = controller,
            )
        } catch (failure: Throwable) {
            runCatching { controller?.close() }
            runCatching { media?.retireConnection() }
            runCatching { mirror?.closeNativeStore() }
            owner.cancel()
            throw failure
        }
    }

    private fun publishOfflineWorkspaceHandle(handle: OfflineWorkspaceHandle) {
        workspaceOwnerJob = handle.owner
        ownerMirror = handle.mirror
        ownerMedia = handle.media
        ownerConversationScope = handle.local
        hotRepository = handle.hotRepo
        hotAttachments = handle.hotAttach
        hotMediaSource = handle.mediaSource
        hotCatalog = handle.hotCat
        activeThreadRef = handle.activeRef
        nativeConversationNotifications.bind(handle.local.profileId, handle.local.accountId)
        mutableController.value = handle.controller
        observeBackgroundWork()
    }

    private fun installOfflineWorkspaceSynchronously(
        workspace: RemoteWorkspace,
        initialHealth: StreamHealth,
    ) {
        publishOfflineWorkspaceHandle(buildOfflineWorkspaceHandle(workspace, initialHealth))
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
                val peekedSaved = peekedAccount?.let { loadSavedSelection(it) }
                if (peekedAccount != null && peekedSaved != null && mutableController.value == null) {
                    val agentKey = AgentKey.fromEndpointKey(peekedSaved.endpoint.key)
                    val cachedAgents = loadDiscoveredAgents(peekedAccount)
                    val cachedAgentWorkspaces = loadCachedAgentWorkspaces(agentKey).let { list ->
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
                    val cachedAgents = loadDiscoveredAgents(account)
                    updateLayerStates(
                        agentTransform = {
                            it.copy(
                                account = account,
                                agents = if (it.agents.isEmpty()) cachedAgents else it.agents,
                                accountAvatarBase64 = avatar(account),
                            )
                        },
                    )
                    val saved = loadSavedSelection(account)
                    if (saved != null && mutableController.value == null) {
                        val agentKey = AgentKey.fromEndpointKey(saved.endpoint.key)
                        val cachedAgentWorkspaces = loadCachedAgentWorkspaces(agentKey).let { list ->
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
        val ticket = switchGeneration.incrementAndGet()
        val activeAccount = agentConnection.value.account
        fun ownsDiscovery() = switchGeneration.get() == ticket && agentConnection.value.account == activeAccount
        fun canPublishDiscovery() = ownsDiscovery() && accountRuntime.account.value == activeAccount

        val lossEpochAtStart = networkLossEpoch.get()
        val previousLoop = reconnectLoopJob
        val previousJob = activeOperationJob
        scope.launch(start = CoroutineStart.LAZY) {
            try {
                previousLoop?.cancel()
                previousJob?.cancel()
                selection.withLock {
                    if (!ownsDiscovery()) return@withLock
                    updateLayerStates(
                        agentTransform = {
                            it.copy(
                                busy = true,
                                switchingAgent = null,
                                switchingHostId = null,
                                reconnectingInPlace = false,
                                errorCode = null,
                            )
                        },
                    )
                    val previousWorkspace = workspaceContext.value.activeWorkspace?.let { activeKey ->
                        workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == activeKey }
                            ?: activeAccount?.let { loadSavedSelectionIfMatches(it, activeKey) }
                    }
                    consumePendingNetworkLossLocked(lossEpochAtStart)
                    var borrowed = channel?.takeIf { it.scope.hostDeviceId == host.deviceId }
                    var discovery: RemoteRpcChannel? = null
                    var ownDiscoveryError: String? = null
                    try {
                        try {
                            borrowed?.invoke("harness.transport.describe", JsonValue.JObject(emptyList()))
                        } catch (failure: RemoteRpcException) {
                            if (failure.deliveryOutcome != RemoteDeliveryOutcome.NOT_SENT || failure.code == "RATE_LIMITED") {
                                throw failure
                            }
                            borrowed = null
                        } catch (_: TimeoutCancellationException) {
                            borrowed = null
                        }
                        if (borrowed == null) {
                            modelSequence.incrementAndGet()
                        }
                        if (borrowed == null && previousWorkspace != null && mutableController.value != null) {
                            // 跨宿主发现将替换底层隧道：先让原工作台原地退回本地镜像与重连中指示，绝不清空控制器踢回登录页。
                            detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
                        }
                        if (borrowed == null) {
                            closeChannelOnly()
                        }
                        discovery = borrowed ?: accountRuntime.connect(host.deviceId)
                        if (!canPublishDiscovery()) return@withLock
                        val discoveredCarriers = carriers(discovery)
                        val failures = linkedMapOf<String, String>()
                        val origin = RemoteServiceOrigin.fromCanonicalOrigin(discovery.scope.origin)
                        val accountId = discovery.scope.accountId
                        val discoveredAgents = mutableListOf<DiscoveredAgent>()
                        val discoveredWorkspacesByAgent = linkedMapOf<AgentKey, List<RemoteWorkspace>>()

                        discoveredCarriers.forEach { carrier ->
                            val agentKey = AgentKey(origin, accountId, host.deviceId, BackendId(carrier.backend))
                            val workspaces = try {
                                carrier.workspaces().map { ws ->
                                    ws.copy(
                                        endpoint = ws.endpoint.copy(
                                            displayName = "${host.name} · ${carrier.backend} · ${ws.endpoint.displayName}",
                                        ),
                                    )
                                }
                            } catch (failure: Exception) {
                                if (failure.isTrueCancellation()) throw failure
                                failures[carrier.backend] = errorCodeOf(failure)
                                emptyList()
                            }
                            if (!canPublishDiscovery()) return@withLock
                            if (workspaces.isNotEmpty() || failures[carrier.backend] == null) {
                                val backendLabel = backendDisplayName(carrier.backend)
                                discoveredAgents += DiscoveredAgent(
                                    key = agentKey,
                                    hostName = host.name,
                                    backendName = backendLabel,
                                    displayName = "${host.name} · $backendLabel",
                                    hostOnline = host.online,
                                    availability = EndpointAvailability.AVAILABLE,
                                )
                            }
                            if (failures[carrier.backend] == null) {
                                discoveredWorkspacesByAgent[agentKey] = workspaces
                                invalidateHydration()?.cancel()
                                persistAgentWorkspacesIfCurrent(agentKey, workspaces)
                            }
                        }

                        synchronized(stateLock) {
                            if (!canPublishDiscovery()) return@withLock
                            updateLayerStates(
                                agentTransform = { current ->
                                    val mergedAgents = (current.agents.filterNot { it.key.hostId == host.deviceId } + discoveredAgents)
                                        .distinctBy { it.key }
                                    activeAccount?.let { saveDiscoveredAgents(it, mergedAgents) }
                                    current.copy(
                                        agents = mergedAgents,
                                        backendFailures = failures,
                                    )
                                },
                                workspaceTransform = { current ->
                                    discoveredWorkspacesByAgent.forEach { (agentKey, list) ->
                                        cachedWorkspacesByAgent[agentKey] = list
                                    }
                                    val activeAgent = current.agentKey
                                    if (activeAgent != null &&
                                        activeAgent.hostId == host.deviceId &&
                                        failures[activeAgent.backendId.value] == null
                                    ) {
                                        val updated = discoveredWorkspacesByAgent[activeAgent]
                                            ?: cachedWorkspacesByAgent[activeAgent].orEmpty()
                                        current.copy(
                                            workspaces = updated,
                                            catalogPhase = WorkspaceCatalogPhase.READY,
                                        )
                                    } else {
                                        current
                                    }
                                },
                            )
                        }
                    } catch (failure: Exception) {
                        if (failure.isTrueCancellation()) throw failure
                        if (ownsDiscovery()) {
                            ownDiscoveryError = errorCodeOf(failure)
                            fail(failure)
                        }
                    } finally {
                        try {
                            withContext(NonCancellable) {
                                if (discovery !== borrowed) discovery?.close()
                            }
                        } finally {
                            // 关闭临时通道必须完成。后续恢复原会话可被换账号或新的 Host 选择取消。
                            if (borrowed == null && previousWorkspace != null && activeAccount != null &&
                                workspaceContext.value.activeWorkspace == previousWorkspace.endpoint.key &&
                                currentCoroutineContext().isActive && canPublishDiscovery()
                            ) {
                                val restoredOnline = runCatching {
                                    connectAndUpgradeCurrentWorkspaceLocked(activeAccount, previousWorkspace, forceFreshChannel = true)
                                }.onFailure {
                                    if (it.isTrueCancellation()) throw it
                                }.isSuccess
                                if (canPublishDiscovery()) {
                                    if (restoredOnline) {
                                        refreshModels()
                                    } else {
                                        updateLayerStates(agentTransform = {
                                            it.copy(
                                                phase = AgentConnectionPhase.OFFLINE,
                                                offlineConfirmed = true,
                                                reconnectingInPlace = false,
                                            )
                                        })
                                        startBackgroundReconnectLoop(previousWorkspace, ticket)
                                    }
                                    if (ownDiscoveryError != null && agentConnection.value.errorCode == null) {
                                        updateLayerStates(agentTransform = { it.copy(errorCode = ownDiscoveryError) })
                                    }
                                }
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (ownsDiscovery()) {
                        updateLayerStates(
                            agentTransform = {
                                it.copy(busy = false, switchingAgent = null, reconnectingInPlace = false)
                            },
                        )
                    }
                }
            }
        }.also {
            activeOperationJob = it
            userSelectionJob = it
            // 同步发布浏览目标，页面无需等待发现结果或原会话恢复。
            updateLayerStates(agentTransform = { current ->
                if (current.account != activeAccount || current.browsedHostId == host.deviceId) current
                else current.copy(browsedHostId = host.deviceId, backendFailures = emptyMap())
            })
        }
    }.also { it.start() }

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
        updateLayerStates(agentTransform = { it.copy(switchingHostId = host.deviceId, busy = true, errorCode = null) })
        val previousChannel = channel
        var candidate: RemoteRpcChannel? = null
        try {
            val account = agentConnection.value.account ?: accountRuntime.account.value
                ?: throw RemoteSessionException("ACCOUNT_AUTH_REQUIRED")
            if (!host.online) throw RemoteSessionException("HOST_OFFLINE")
            if (accountRuntime.account.value == null) accountRuntime.restore()
            val opened = obtainOrConnectChannelLocked(host.deviceId, publish = false).also { candidate = it }
            currentCoroutineContext().ensureActive()
            if (switchGeneration.get() != ticket) return@launchWorkspaceSelection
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
            val currentBackend = agentConnection.value.activeAgent?.backendId
            val rememberedBackend = preferences.getString(lastHostBackendKey(account, host.deviceId), null)
            val target = discovered.firstOrNull { it.key.backendId == currentBackend }
                ?: discovered.firstOrNull { it.key.backendId.value == rememberedBackend }
                ?: discovered.firstOrNull()
                ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
            selectAgentLocked(target.key, preferredWorkspace = null, initialThreadId = null, ticket = ticket,
                preparedHost = PreparedHostSelection(opened, available))
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            if (switchGeneration.get() == ticket) fail(failure)
        } finally {
            val abandoned = candidate?.takeUnless { it === channel || it === previousChannel }
            val replaced = previousChannel?.takeIf { candidate === channel && it !== channel }
            withContext(NonCancellable) {
                runCatching { (abandoned ?: replaced)?.close() }.onFailure {
                    android.util.Log.w("RemoteRuntime", "HOST_SWITCH_CHANNEL_CLEANUP_FAILED")
                }
            }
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

    private suspend fun selectAgentLocked(
        agent: AgentKey,
        preferredWorkspace: RemoteWorkspace?,
        initialThreadId: String?,
        ticket: Long,
        preparedHost: PreparedHostSelection? = null,
    ) {
        val activeAccount = agentConnection.value.account ?: accountRuntime.account.value ?: run {
            fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
            return
        }
        val prevActiveAgent = agentConnection.value.activeAgent
        val prevActiveWorkspace = workspaceContext.value.activeWorkspace?.let { key ->
            workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key }
                ?: loadSavedSelectionIfMatches(activeAccount, key)
        }
        val hostName = agentConnection.value.hosts.firstOrNull { it.deviceId == agent.hostId }?.name
            ?: agentConnection.value.agents.firstOrNull { it.key == agent }?.hostName
        val agentDisplayName = agentConnection.value.agents.firstOrNull { it.key == agent }?.displayName
            ?: hostName?.let { "$it · ${backendDisplayName(agent.backendId.value)}" }
            ?: backendDisplayName(agent.backendId.value)

        updateLayerStates(
            agentTransform = {
                it.copy(
                    busy = true,
                    switchingAgent = agent,
                    reconnectingInPlace = false,
                    errorCode = null,
                )
            },
            workspaceTransform = { if (preparedHost == null) it.copy(models = null, modelBusy = false) else it },
        )

        try {
            if (accountRuntime.account.value == null) {
                accountRuntime.restore()
            }
            if (preparedHost == null && channel != null && channel?.scope?.hostDeviceId != agent.hostId && hotRepository?.isOnline == true) {
                detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
            }
            val targetChannel = preparedHost?.channel ?: obtainOrConnectChannelLocked(agent.hostId)
            currentCoroutineContext().ensureActive()
            if (switchGeneration.get() != ticket) return

            val available = preparedHost?.carriers ?: activeCarriers
            val carrier = available.firstOrNull { it.backend == agent.backendId.value }
                ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")

            val rawWorkspaces = carrier.workspaces()
            val formattedWorkspaces = rawWorkspaces.map { ws ->
                ws.copy(
                    endpoint = ws.endpoint.copy(
                        displayName = if (hostName != null) {
                            "$hostName · ${carrier.backend} · ${ws.endpoint.displayName}"
                        } else {
                            ws.endpoint.displayName
                        },
                    ),
                )
            }
            invalidateHydration()?.cancel()
            persistAgentWorkspacesIfCurrent(agent, formattedWorkspaces)

            val targetWorkspace = chooseTargetWorkspace(agent, formattedWorkspaces, preferredWorkspace)
                ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")

            val discoveredAgents = buildHostDiscoveredAgents(activeAccount, agent.hostId, hostName ?: agent.hostId, available)
            val cachedSessions = withContext(Dispatchers.IO) { loadCachedWorkspaceSessionsSnapshot(formattedWorkspaces) }
            val organizations = loadWorkspaceOrganizationsSnapshot(formattedWorkspaces)
            if (switchGeneration.get() != ticket) return
            val reuseExistingController = mutableController.value != null &&
                hotRepository?.isOnline == true &&
                channel === targetChannel &&
                agent == prevActiveAgent &&
                workspaceContext.value.activeWorkspace == targetWorkspace.endpoint.key
            if (reuseExistingController) {
                initialThreadId?.let { mutableController.value?.openThread(it) }
            } else {
                switchWorkspaceControllerLocked(
                    account = activeAccount,
                    channel = targetChannel,
                    carrier = carrier,
                    workspace = targetWorkspace,
                    initialThreadId = initialThreadId,
                    preparedHost = preparedHost,
                    selectionTicket = ticket,
                )
            }

            updateLayerStates(
                agentTransform = { current ->
                    mergeHostAgents(current, activeAccount, agent.hostId, discoveredAgents).copy(
                        account = activeAccount,
                        activeAgent = agent,
                        activeHostName = hostName ?: current.hosts.firstOrNull { it.deviceId == agent.hostId }?.name,
                        activeAgentName = agentDisplayName,
                        phase = AgentConnectionPhase.CONNECTED,
                        busy = preparedHost != null,
                        switchingAgent = null,
                        reconnectingInPlace = false,
                        offlineConfirmed = false,
                        errorCode = null,
                    )
                },
                workspaceTransform = { current ->
                    WorkspaceContextState(
                        agentKey = agent,
                        workspaces = formattedWorkspaces,
                        catalogPhase = WorkspaceCatalogPhase.READY,
                        activeWorkspace = targetWorkspace.endpoint.key,
                        sessionsByWorkspace = cachedSessions,
                        organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
                    )
                },
            )
            preferences.edit().putString(lastHostBackendKey(activeAccount, agent.hostId), agent.backendId.value).apply()
            refreshQuickControlBinding(activeThreadRef?.get())
            mutableController.value?.state?.value?.activeThreadId?.let { activeId ->
                refreshModels(activeId)
            }
            hydrateWorkspaces(force = true)
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            if (preparedHost != null) throw failure
            if (switchGeneration.get() != ticket) return
            val code = errorCodeOf(failure)
            val terminal = workspaceAuthorizationFailure(code)
            if (terminal != null) {
                handleAuthRevoked(terminal)
            } else {
                val sameHostChannelStillOnline = channel != null &&
                    channel?.scope?.hostDeviceId == prevActiveAgent?.hostId &&
                    hotRepository?.isOnline == true
                if (!sameHostChannelStillOnline && mutableController.value != null) {
                    detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING)
                }
                updateLayerStates(
                    agentTransform = {
                        it.copy(
                            busy = false,
                            switchingAgent = null,
                            reconnectingInPlace = false,
                            errorCode = code,
                            phase = if (!sameHostChannelStillOnline && mutableController.value != null && it.activeAgent != null) {
                                AgentConnectionPhase.OFFLINE
                            } else {
                                it.phase
                            },
                            offlineConfirmed = !sameHostChannelStillOnline && mutableController.value != null && it.activeAgent != null,
                        )
                    },
                )
                if (!sameHostChannelStillOnline &&
                    mutableController.value != null &&
                    prevActiveWorkspace != null &&
                    switchGeneration.get() == ticket
                ) {
                    startBackgroundReconnectLoop(prevActiveWorkspace, ticket)
                }
            }
        } finally {
            withContext(NonCancellable) {
                if (switchGeneration.get() == ticket) {
                    updateLayerStates(
                        agentTransform = {
                            it.copy(busy = false, switchingAgent = null, reconnectingInPlace = false)
                        },
                    )
                }
            }
        }
    }

    /** 兼容旧调用入口，委托至双层工作区切换。 */
    fun select(endpoint: RemoteWorkspace): Job = selectWorkspace(endpoint)

    /**
     * 切换工作区：
     * - 同一 Agent 下切换：严禁断开/重建底层连接或认证会话，复用现有通道与 Carrier，仅切换工作区上下文；
     * - 跨 Agent 切换：在锁内委托给 [selectAgentLocked]。
     */
    fun selectWorkspace(workspace: RemoteWorkspace, initialThreadId: String? = null): Job {
        val targetAgent = AgentKey.fromEndpointKey(workspace.endpoint.key)
        return launchWorkspaceSelection { ticket, lossEpochAtStart ->
            val currentAgent = agentConnection.value.activeAgent
            if (currentAgent != targetAgent) {
                selectAgentLocked(targetAgent, preferredWorkspace = workspace, initialThreadId = initialThreadId, ticket = ticket)
                return@launchWorkspaceSelection
            }

            val activeAccount = agentConnection.value.account ?: accountRuntime.account.value ?: run {
                fail(RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
                return@launchWorkspaceSelection
            }
            val currentChannel = channel
            val currentOnlineCarrier = activeCarriers.firstOrNull { it.backend == targetAgent.backendId.value }

            // 若就是当前工作区：在线时先清空滞留错误态并打开目标会话，离线时就地重连
            if (workspaceContext.value.activeWorkspace == workspace.endpoint.key) {
                val activeCtrl = controller.value
                if (activeCtrl != null && hotRepository?.isOnline == true) {
                    updateLayerStates(
                        agentTransform = {
                            it.copy(
                                phase = AgentConnectionPhase.CONNECTED,
                                offlineConfirmed = false,
                                reconnectingInPlace = false,
                                errorCode = null,
                            )
                        },
                    )
                    initialThreadId?.let(activeCtrl::openThread)
                    return@launchWorkspaceSelection
                }
                if (activeCtrl != null) {
                    launchInPlaceReconnectUnderLock(activeAccount, workspace, ticket, lossEpochAtStart, forceClientControl = false)
                    return@launchWorkspaceSelection
                }
            }

            updateLayerStates(
                agentTransform = { it.copy(busy = true, reconnectingInPlace = false, errorCode = null) },
                workspaceTransform = { it.copy(models = null, modelBusy = false) },
            )

            try {
                val reusableChannel = currentChannel?.takeIf {
                    it.scope.hostDeviceId == targetAgent.hostId &&
                        it.scope.accountId == activeAccount.accountId &&
                        (hotRepository?.isOnline == true || agentConnection.value.phase == AgentConnectionPhase.CONNECTED)
                }
                val reusableCarrier = if (reusableChannel != null) {
                    currentOnlineCarrier ?: carriers(reusableChannel).firstOrNull { it.backend == targetAgent.backendId.value }
                } else null

                if (reusableChannel != null && reusableCarrier != null) {
                    // 在线复用底层通道与 Carrier！只更换工作区上下文与控制器
                    val resolvedWorkspace = workspaceContext.value.workspaces
                        .firstOrNull { it.endpoint.key == workspace.endpoint.key } ?: workspace
                    switchWorkspaceControllerLocked(
                        account = activeAccount,
                        channel = reusableChannel,
                        carrier = reusableCarrier,
                        workspace = resolvedWorkspace,
                        initialThreadId = initialThreadId,
                    )
                    updateLayerStates(
                        agentTransform = {
                            it.copy(
                                phase = AgentConnectionPhase.CONNECTED,
                                offlineConfirmed = false,
                                reconnectingInPlace = false,
                                busy = false,
                                errorCode = null,
                            )
                        },
                        workspaceTransform = { current ->
                            val list = if (current.workspaces.any { it.endpoint.key == resolvedWorkspace.endpoint.key }) {
                                current.workspaces
                            } else {
                                current.workspaces + resolvedWorkspace
                            }
                            current.copy(
                                agentKey = targetAgent,
                                workspaces = list,
                                activeWorkspace = resolvedWorkspace.endpoint.key,
                            )
                        },
                    )
                    controller.value?.let { ctrl ->
                        refreshModels(ctrl.state.value.activeThreadId)
                    }
                    hydrateWorkspaces(force = false)
                } else {
                    // 同 Agent 处于离线状态时切换工作区：先就地切换本地镜像视图，再后台静默建链
                    switchOfflineWorkspaceOnlyLocked(workspace, initialThreadId)
                    launchInPlaceReconnectUnderLock(activeAccount, workspace, ticket, lossEpochAtStart, forceClientControl = false)
                }
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                if (switchGeneration.get() != ticket) return@launchWorkspaceSelection
                val terminal = workspaceAuthorizationFailure(errorCodeOf(failure))
                if (terminal != null) handleAuthRevoked(terminal) else fail(failure)
            } finally {
                withContext(NonCancellable) {
                    if (switchGeneration.get() == ticket) {
                        updateLayerStates(agentTransform = { it.copy(busy = false) })
                    }
                }
            }
        }
    }

    /** 自动拉取当前 Agent 下的全部可用工作区与各工作区下的会话列表（打开会话菜单或建链后调用）。 */
    fun hydrateWorkspaces(force: Boolean = false): Job {
        val currentAgent = agentConnection.value.activeAgent ?: return CompletableDeferred(Unit)
        val currentChannel = channel
        val currentCarrier = activeCarriers.firstOrNull { it.backend == currentAgent.backendId.value }
        val alreadyHydrated = hydratedAgentForChannel == (currentChannel?.scope to currentAgent)
        val freshWindow = lastHydratedAtMs > 0L && (clock() - lastHydratedAtMs) in 0L until WORKSPACE_HYDRATION_STALE_WINDOW_MS
        if (!force && alreadyHydrated && freshWindow && workspaceContext.value.catalogPhase == WorkspaceCatalogPhase.READY) {
            return CompletableDeferred(Unit)
        }
        val (previousHydrationToCancel, nextJob) = synchronized(hydrationControlLock) {
            val activeHydration = hydrationJob.get()
            if (activeHydration?.isActive == true && !force) {
                return activeHydration
            }
            val generation = hydrationGeneration.incrementAndGet()
            val previousHydration = activeHydration
            val created = scope.launch(start = CoroutineStart.LAZY) {
                previousHydration?.cancelAndJoin()
                currentCoroutineContext().ensureActive()
                if (hydrationGeneration.get() != generation || agentConnection.value.activeAgent != currentAgent) return@launch
                val cached = loadCachedAgentWorkspaces(currentAgent)
                val effective = if (workspaceContext.value.workspaces.isNotEmpty()) workspaceContext.value.workspaces else cached
                val cachedOrganizations = loadWorkspaceOrganizationsSnapshot(effective)
                val missing = effective.filterNot { it.endpoint.key in workspaceContext.value.sessionsByWorkspace }
                if (missing.isNotEmpty() || (cached.isNotEmpty() && workspaceContext.value.workspaces.isEmpty())) {
                    val cachedSessions = if (missing.isNotEmpty()) {
                        withContext(Dispatchers.IO) { loadCachedWorkspaceSessionsSnapshot(missing) }
                    } else emptyMap()
                    currentCoroutineContext().ensureActive()
                    if (hydrationGeneration.get() != generation || agentConnection.value.activeAgent != currentAgent) return@launch
                    updateLayerStates(
                        workspaceTransform = { current ->
                            if (hydrationGeneration.get() == generation && current.agentKey == currentAgent) {
                                val mergedWorkspaces = if (current.workspaces.isEmpty()) cached else current.workspaces
                                current.copy(
                                    workspaces = mergedWorkspaces,
                                    catalogPhase = if (mergedWorkspaces.isNotEmpty() && current.catalogPhase == WorkspaceCatalogPhase.IDLE) {
                                        WorkspaceCatalogPhase.READY
                                    } else current.catalogPhase,
                                    sessionsByWorkspace = cachedSessions + current.sessionsByWorkspace,
                                    organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, cachedOrganizations),
                                )
                            } else current
                        },
                    )
                }
                if (currentChannel == null || currentCarrier == null || currentChannel.scope.hostDeviceId != currentAgent.hostId) {
                    if (effective.isNotEmpty()) {
                        updateLayerStates(
                            workspaceTransform = { current ->
                                if (hydrationGeneration.get() == generation && current.agentKey == currentAgent) {
                                    current.copy(catalogPhase = WorkspaceCatalogPhase.READY,
                                        organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, cachedOrganizations))
                                } else current
                            },
                        )
                    }
                    return@launch
                }
                if (workspaceContext.value.workspaces.isEmpty() || workspaceContext.value.catalogPhase != WorkspaceCatalogPhase.READY) {
                    updateLayerStates(
                        workspaceTransform = { current ->
                            if (hydrationGeneration.get() == generation && current.agentKey == currentAgent) {
                                current.copy(catalogPhase = WorkspaceCatalogPhase.LOADING, catalogErrorCode = null)
                            } else current
                        },
                    )
                }
                try {
                    val hostName = agentConnection.value.activeHostName
                        ?: agentConnection.value.hosts.firstOrNull { it.deviceId == currentAgent.hostId }?.name
                    val workspaces = currentCarrier.workspaces().map { ws ->
                        ws.copy(
                            endpoint = ws.endpoint.copy(
                                displayName = if (hostName != null) {
                                    "$hostName · ${currentCarrier.backend} · ${ws.endpoint.displayName}"
                                } else {
                                    ws.endpoint.displayName
                                },
                            ),
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    if (!persistAgentWorkspacesIfCurrent(currentAgent, workspaces, expectedGeneration = generation)) return@launch
                    val sessionsMap = linkedMapOf<EndpointKey, Loadable<List<ConversationSummary>>>()
                    workspaces.forEach { ws ->
                        sessionsMap[ws.endpoint.key] = try {
                            Loadable.Ready(fetchAllWorkspaceSessions(currentCarrier, ws))
                        } catch (failure: Exception) {
                            if (failure.isTrueCancellation()) throw failure
                            val fallback = workspaceContext.value.sessionsByWorkspace[ws.endpoint.key]
                            (fallback as? Loadable.Ready) ?: Loadable.Failed(errorCodeOf(failure))
                        }
                    }
                    val organizations = loadWorkspaceOrganizationsSnapshot(workspaces)
                    if (hydrationGeneration.get() == generation && agentConnection.value.activeAgent == currentAgent) {
                        updateLayerStates(
                            workspaceTransform = { current ->
                                if (hydrationGeneration.get() == generation && current.agentKey == currentAgent) {
                                    hydratedAgentForChannel = currentChannel.scope to currentAgent
                                    lastHydratedAtMs = clock()
                                    current.copy(
                                        workspaces = workspaces,
                                        catalogPhase = WorkspaceCatalogPhase.READY,
                                        catalogErrorCode = null,
                                        sessionsByWorkspace = sessionsMap,
                                        organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
                                    )
                                } else current
                            },
                        )
                    }
                } catch (failure: Exception) {
                    if (failure.isTrueCancellation()) throw failure
                    if (hydrationGeneration.get() == generation && agentConnection.value.activeAgent == currentAgent) {
                        updateLayerStates(
                            workspaceTransform = { current ->
                                if (hydrationGeneration.get() == generation && current.agentKey == currentAgent) {
                                    current.copy(
                                        catalogPhase = WorkspaceCatalogPhase.FAILED,
                                        catalogErrorCode = errorCodeOf(failure),
                                    )
                                } else current
                            },
                        )
                    }
                }
            }
            hydrationJob.set(created)
            previousHydration to created
        }
        previousHydrationToCancel?.cancel()
        nextJob.start()
        return nextJob
    }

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
            ?: currentAgentState.account?.let { loadSavedSelectionIfMatches(it, activeKey) }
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
        reconnectCoroutineScope().launch {
            selection.withLock {
                // 用户选择期间等待新工作区就绪，再核对关闭的是否仍是当前通道。
                if (channel?.scope != closure.scope) return@withLock
                val activeKey = workspaceContext.value.activeWorkspace ?: return@withLock
                val targetWorkspace = workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == activeKey }
                    ?: agentConnection.value.account?.let { loadSavedSelectionIfMatches(it, activeKey) }
                    ?: return@withLock
                val ticket = switchGeneration.get()
                updateLayerStates(agentTransform = {
                    it.copy(phase = AgentConnectionPhase.RECONNECTING, reconnectingInPlace = false, offlineConfirmed = false)
                })
                runCatching { detachOnlineWorkspaceInPlace(StreamHealth.RECONNECTING) }.onFailure {
                    android.util.Log.w("RemoteRuntime", "DATA_CONNECTION_DETACH_FAILED")
                }
                runCatching { closeChannelOnly() }.onFailure {
                    android.util.Log.w("RemoteRuntime", "DATA_CONNECTION_CLEANUP_FAILED")
                }
                if (switchGeneration.get() != ticket) return@withLock
                // 关闭理由可能只是旧访问票被拒。控制面确认不可恢复时才清空工作台。
                updateLayerStates(agentTransform = {
                    it.copy(phase = AgentConnectionPhase.OFFLINE, offlineConfirmed = true,
                        errorCode = if (closure.code == "CONNECTION_REPLACED") it.errorCode ?: closure.code else closure.code)
                })
                if (networkConnected) startBackgroundReconnectLoop(targetWorkspace, ticket)
            }
        }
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
        val existing = channel
        if (!forceFresh && existing != null && existing.scope.hostDeviceId == hostId) {
            val alive = try {
                existing.invoke("harness.transport.describe", JsonValue.JObject(emptyList()))
                true
            } catch (failure: RemoteRpcException) {
                failure.deliveryOutcome != RemoteDeliveryOutcome.NOT_SENT || failure.code == "RATE_LIMITED"
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                false
            }
            if (alive) {
                if (activeCarriers.isEmpty()) activeCarriers = carriers(existing)
                if (publish) observeChannelTransport(existing)
                return existing
            }
        }
        if (publish) closeChannelOnly()
        val opened = accountRuntime.connect(hostId)
        if (publish) publishMainChannel(opened, carriers(opened))
        return opened
    }

    private fun publishMainChannel(opened: RemoteRpcChannel, available: List<RemoteSessionCarrier>) {
        synchronized(stateLock) {
            channel = opened
            activeCarriers = available
        }
        hydratedAgentForChannel = null
        lastHydratedAtMs = 0L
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
    private class OnlineWorkspaceBinding(
        val mediaSource: RemoteAuthenticatedMediaSource,
        val attachments: RemoteAttachmentCoordinator,
        val repo: RemoteConversationRepository,
        val attachmentDraftState: RemoteAttachmentCoordinator.DraftState,
    )

    private fun buildOnlineWorkspaceBinding(
        account: RemoteActiveAccount,
        targetChannel: RemoteRpcChannel,
        peer: AuthenticatedRemotePeer,
        carrier: RemoteSessionCarrier,
        confirmed: RemoteWorkspace,
        ownerJob: Job,
        ownedScope: CoroutineScope,
        local: ConversationScope,
        mirror: EncryptedConversationMirror,
        activeRef: AtomicReference<String?>,
        attachmentDraftState: RemoteAttachmentCoordinator.DraftState = RemoteAttachmentCoordinator.DraftState(),
        isPreparingMedia: () -> Boolean = { false },
    ): OnlineWorkspaceBinding {
        fun hasAuthenticatedPeer(): Boolean =
            ownerJob.isActive && accountRuntime.account.value == account &&
                runCatching { accountRuntime.authenticatedPeer(targetChannel.scope.connectionId) == peer }.getOrDefault(false)
        val mediaSource = RemoteAuthenticatedMediaSource(carrier, confirmed) {
            (channel === targetChannel || isPreparingMedia()) && hasAuthenticatedPeer()
        }
        val stagingKey = endpointId(confirmed.endpoint.key)
        val staging = EncryptedAttachmentStagingStore(
            File(context.noBackupFilesDir, "remote-attachment-staging/$stagingKey"),
            (localDocumentKeyProvider ?: AndroidKeystoreOutboxKeyProvider("remote_attachment_$stagingKey")).getOrCreate(),
            stagingKey,
            persistent = true,
        )
        val realAttachments = RemoteAttachmentCoordinator(
            carrier,
            ownedScope,
            staging,
            EncryptedAttachmentRecovery(context, local, localDocumentKeyProvider),
            mediaSource,
            confirmed.endpoint.key.workspaceId,
            Json.canonical(Json.of(listOf(account.epoch, peer.localFingerprint, peer.peerFingerprint, peer.role.name))),
            { channel === targetChannel && hasAuthenticatedPeer() },
            draftState = attachmentDraftState,
        )
        val allocateProjectionRevision = mirror.openRemoteProjectionSource()
        val repo = RemoteConversationRepository(
            carrier,
            confirmed,
            ownedScope,
            activeRef::get,
            realAttachments::promptContent,
            mediaSource = mediaSource,
            onEvent = { key, event ->
                mirror.commitNativeEvents(listOf(event))
                nativeNotificationInput(local.profileId, local.accountId, endpointId(key), event)?.let {
                    nativeConversationNotifications.accept(it)
                }
            },
            prepareTimelineSnapshot = { key, conversationId ->
                prepareTimelineSnapshotReconciliation(local, key, conversationId)
            },
            allocateProjectionRevision = allocateProjectionRevision,
        )
        return OnlineWorkspaceBinding(
            mediaSource = mediaSource,
            attachments = realAttachments,
            repo = repo,
            attachmentDraftState = attachmentDraftState,
        )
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
    /** 原地热升级当前控制器为在线状态，不销毁不重建 WorkbenchController，保持滚动位置和草稿。 */
    private suspend fun connectAndUpgradeCurrentWorkspaceLocked(
        account: RemoteActiveAccount,
        targetWorkspace: RemoteWorkspace,
        forceFreshChannel: Boolean = false,
    ) {
        val nextChannel = obtainOrConnectChannelLocked(targetWorkspace.endpoint.key.hostId, forceFreshChannel)
        val carrier = activeCarriers.firstOrNull { it.backend == targetWorkspace.endpoint.key.backendId.value }
            ?: throw RemoteSessionException("REMOTE_BACKEND_UNAVAILABLE")
        val confirmed = carrier.workspaces().firstOrNull { it.endpoint.key == targetWorkspace.endpoint.key }
            ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
        val formattedConfirmed = confirmed.copy(endpoint = targetWorkspace.endpoint)
        val knownWorkspaces = (workspaceContext.value.workspaces + formattedConfirmed).distinctBy { it.endpoint.key }
        val organizations = loadWorkspaceOrganizationsSnapshot(knownWorkspaces)
        val peer = accountRuntime.authenticatedPeer(nextChannel.scope.connectionId)
        val identity = AssistantWorkspaceIdentity(account, formattedConfirmed.endpoint.key, peer.localFingerprint, peer.peerFingerprint)

        val currentController = mutableController.value
        val currentHotRepo = hotRepository
        val currentHotMedia = hotMediaSource
        val currentHotAttach = hotAttachments
        val currentHotCat = hotCatalog
        val currentOwnerJob = workspaceOwnerJob
        val currentMirror = ownerMirror
        val currentMedia = ownerMedia
        val currentScope = ownerConversationScope
        val currentActiveRef = activeThreadRef

        fun publishConnectedLayerState() {
            val agentKey = AgentKey.fromEndpointKey(formattedConfirmed.endpoint.key)
            updateLayerStates(
                agentTransform = { current ->
                    val resolvedHostName = current.activeHostName
                        ?: current.hosts.firstOrNull { h -> h.deviceId == agentKey.hostId }?.name
                        ?: current.agents.firstOrNull { a -> a.key == agentKey }?.hostName
                    val discovered = buildHostDiscoveredAgents(account, agentKey.hostId, resolvedHostName ?: agentKey.hostId, activeCarriers)
                    val resolvedAgentName = discovered.firstOrNull { it.key == agentKey }?.displayName
                        ?: backendDisplayName(agentKey.backendId.value)
                    mergeHostAgents(current, account, agentKey.hostId, discovered).copy(
                        account = account,
                        activeAgent = agentKey,
                        activeHostName = resolvedHostName,
                        activeAgentName = resolvedAgentName,
                        phase = AgentConnectionPhase.CONNECTED,
                        offlineConfirmed = false,
                        reconnectingInPlace = false,
                        busy = false,
                        errorCode = null,
                    )
                },
                workspaceTransform = { current ->
                    val list = if (current.workspaces.any { it.endpoint.key == formattedConfirmed.endpoint.key }) {
                        current.workspaces
                    } else {
                        current.workspaces + formattedConfirmed
                    }
                    current.copy(
                        agentKey = agentKey,
                        workspaces = list,
                        activeWorkspace = formattedConfirmed.endpoint.key,
                        organizationsByWorkspace = mergeWorkspaceOrganizations(current.organizationsByWorkspace, organizations),
                    )
                },
            )
            observeChannelTransport(nextChannel)
            refreshQuickControlBinding(activeThreadRef?.get())
        }

        if (currentController == null ||
            currentHotRepo == null ||
            currentHotMedia == null ||
            currentHotAttach == null ||
            currentHotCat == null ||
            currentOwnerJob == null ||
            !currentOwnerJob.isActive ||
            currentMirror == null ||
            currentMedia == null ||
            currentScope == null ||
            currentActiveRef == null ||
            assistantIdentity?.let { it != identity } == true
        ) {
            switchWorkspaceControllerLocked(account, nextChannel, carrier, formattedConfirmed, null)
            publishConnectedLayerState()
            refreshBackgroundWork()
        } else {
            // 先释放旧在线子句柄，保留控制器与本地镜像及媒体缓存
            retireOnlineHandlesOnly()
            val ownedScope = CoroutineScope(scope.coroutineContext + currentOwnerJob)
            val binding = buildOnlineWorkspaceBinding(
                account = account,
                targetChannel = nextChannel,
                peer = peer,
                carrier = carrier,
                confirmed = formattedConfirmed,
                ownerJob = currentOwnerJob,
                ownedScope = ownedScope,
                local = currentScope,
                mirror = currentMirror,
                activeRef = currentActiveRef,
                attachmentDraftState = ownerAttachmentDraftState ?: RemoteAttachmentCoordinator.DraftState(),
            )
            currentHotMedia.attach(binding.mediaSource)
            ownerMediaSource = binding.mediaSource
            ownerAttachmentDraftState = binding.attachmentDraftState
            currentHotAttach.attach(binding.attachments)
            repository = binding.repo
            currentHotCat.attach(binding.repo.commandCatalog)

            if (!hasPendingNetworkLoss()) networkConnected = true
            val mirroredOnline = MirroredConversationRepository(binding.repo, currentMirror, currentMedia)
            currentHotRepo.attachOnline(mirroredOnline)

            if (assistantWorkspace == null) {
                assistantWorkspace = buildAssistantWorkspace(currentScope, formattedConfirmed, ownedScope)
            }
            assistantIdentity = identity
            attachAssistantSurfaces(binding.repo, currentMirror, currentMedia)

            saveSelection(formattedConfirmed)
            val supported = carrier.capabilities
            currentController.updateRemoteCapabilities(
                online = true,
                send = SessionCapability.SEND in supported,
                delete = false,
                archive = SessionCapability.ARCHIVE in supported,
                rename = SessionCapability.RENAME in supported,
                approvals = SessionCapability.APPROVAL in supported,
                unarchive = SessionCapability.UNARCHIVE in supported,
            )
            publishConnectedLayerState()
            observeBackgroundWork()
            // 热升级只换在线句柄；必须显式重开当前会话 follow，才能继续接收实时流。
            currentController.retryTimeline()
        }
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
        val confirmed = if (preparedHost != null) workspace else {
            val current = carrier.workspaces().firstOrNull { it.endpoint.key == workspace.endpoint.key }
                ?: throw RemoteSessionException("REMOTE_WORKSPACE_NOT_FOUND")
            current.copy(endpoint = workspace.endpoint)
        }

        val local = conversationScope(confirmed.endpoint.key)
        val sameLocalScope = ownerConversationScope == local
        if (sameLocalScope && preparedHost == null) {
            // 复用同一本地存储路径时先释放旧数据库句柄，避免并发持锁冲突
            retireWorkspaceContextKeepingChannel()
        }

        val owner = SupervisorJob(scope.coroutineContext[Job])
        val ownedScope = CoroutineScope(scope.coroutineContext + owner)
        val preparingMedia = AtomicBoolean(preparedHost?.channel === channel && selectionTicket != null)
        var mirror: EncryptedConversationMirror? = null
        var media: EncryptedHistoryMediaCache? = null
        var binding: OnlineWorkspaceBinding? = null
        var newController: WorkbenchController? = null
        try {
            mirror = withContext(Dispatchers.IO) { EncryptedConversationMirror(context, local, localDocumentKeyProvider) }
            val hotMedia = HotSwappableHistoricalMediaSource()
            media = EncryptedHistoryMediaCache(context, local, source = hotMedia, keyProvider = localDocumentKeyProvider)
            val active = AtomicReference<String?>(null)
            binding = buildOnlineWorkspaceBinding(
                account = account,
                targetChannel = channel,
                peer = peer,
                carrier = carrier,
                confirmed = confirmed,
                ownerJob = owner,
                ownedScope = ownedScope,
                local = local,
                mirror = mirror,
                activeRef = active,
                isPreparingMedia = {
                    // 候选工作区先注册媒体监听，仅当前切换可以使用自身已认证的媒体源。
                    preparingMedia.get() && switchGeneration.get() == selectionTicket && !hasPendingNetworkLoss()
                },
            )
            hotMedia.attach(binding.mediaSource)
            val hotAttach = HotSwappableAttachmentCoordinator().apply { attach(binding.attachments) }
            val mirroredOnline = MirroredConversationRepository(binding.repo, mirror, media)
            val hotRepo = HotSwappableConversationRepository(OfflineMirrorRepository(mirror), ownedScope, StreamHealth.LIVE)
                .apply { attachOnline(mirroredOnline) }
            val hotCat = HotSwappableCommandCatalogRepository {
                RemoteSessionException("COMMANDS_UNAVAILABLE_OFFLINE")
            }.apply {
                attach(binding.repo.commandCatalog)
            }

            newController = createController(
                ownedScope = ownedScope,
                repo = hotRepo,
                catalogRepo = hotCat,
                mirror = mirror,
                media = media,
                attachments = hotAttach,
                local = local,
                active = active,
                primarySurface = true,
                initialOnline = true,
                canReadConversations = { hotRepo.isOnline },
                capabilitiesOverride = carrier.capabilities,
            )
            currentCoroutineContext().ensureActive()
            if (selectionTicket != null && switchGeneration.get() != selectionTicket) throw CancellationException()
            if (preparedHost != null) {
                check(accountRuntime.account.value == account && !hasPendingNetworkLoss() &&
                    accountRuntime.authenticatedPeer(channel.scope.connectionId) == peer) { "REMOTE_CONNECTION_REPLACED" }
            }
            val nextBinding = binding
            val nextController = newController
            // 新上下文准备完成后才交接，避免取消发生在两套句柄交接之间。
            withContext(NonCancellable) {
                if (!sameLocalScope || preparedHost != null) {
                    if (preparedHost == null) retireWorkspaceContextKeepingChannel()
                    else runCatching { retireWorkspaceContextKeepingChannel() }.onFailure {
                        android.util.Log.w("RemoteRuntime", "HOST_SWITCH_WORKSPACE_CLEANUP_FAILED")
                    }
                }
                if (!hasPendingNetworkLoss()) networkConnected = true
                if (preparedHost != null && this@RemoteRuntime.channel !== channel) {
                    publishMainChannel(channel, preparedHost.carriers)
                }
                workspaceOwnerJob = owner
                ownerMediaSource = nextBinding.mediaSource
                ownerAttachmentDraftState = nextBinding.attachmentDraftState
                ownerMirror = mirror
                ownerMedia = media
                ownerConversationScope = local
                repository = nextBinding.repo
                surfaceRepository = nextBinding.repo
                hotRepository = hotRepo
                hotAttachments = hotAttach
                hotMediaSource = hotMedia
                hotCatalog = hotCat
                activeThreadRef = active
                nativeConversationNotifications.bind(local.profileId, local.accountId)
                mutableController.value = nextController
                assistantWorkspace = buildAssistantWorkspace(local, confirmed, ownedScope)
                assistantIdentity = AssistantWorkspaceIdentity(account, confirmed.endpoint.key, peer.localFingerprint, peer.peerFingerprint)
                mutableAssistantVersion.update { it + 1 }
                initialThreadId?.let(nextController::openThread)
                nextController.state.value.activeThreadId?.let { nextBinding.repo.activeConversationChanged() }
                runCatching { saveSelection(confirmed) }
                refreshQuickControlBinding(active.get())
                observeBackgroundWork()
            }
        } catch (failure: Throwable) {
            preparingMedia.set(false)
            runCatching { newController?.close() }
            runCatching { binding?.repo?.close() }
            runCatching { binding?.mediaSource?.close() }
            runCatching { media?.retireConnection() }
            runCatching { mirror?.closeNativeStore() }
            owner.cancel()
            throw failure
        } finally {
            preparingMedia.set(false)
        }
    }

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
        publishOfflineWorkspaceHandle(handle)
        initialThreadId?.let { handle.controller.openThread(it) }
        saveSelection(workspace)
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

    private suspend fun fetchAllWorkspaceSessions(
        carrier: RemoteSessionCarrier,
        workspace: RemoteWorkspace,
    ): List<ConversationSummary> {
        val merged = linkedMapOf<String, ConversationSummary>()
        val seenCursors = hashSetOf<String>()
        var cursor: String? = null
        while (true) {
            val page = carrier.sessions(workspace, PageRequest(cursor = cursor))
            page.items.forEach { item ->
                val encodedId = RemoteLocalIds.encode(item.id)
                merged[encodedId] = ConversationSummary(
                    id = ConversationId(encodedId),
                    title = ContextInjectionFilter.sanitizeSummaryText(item.title),
                    updatedAt = item.updatedAt,
                    archived = item.archived,
                )
            }
            val next = page.nextCursor?.takeIf { it.isNotBlank() } ?: break
            if (!seenCursors.add(next)) break
            cursor = next
        }
        return merged.values.toList()
    }

    private fun createController(
        ownedScope: CoroutineScope,
        repo: ConversationRepository,
        catalogRepo: AgentCommandCatalogRepository,
        mirror: EncryptedConversationMirror,
        media: EncryptedHistoryMediaCache,
        attachments: AttachmentDraftCoordinator?,
        local: ConversationScope,
        active: AtomicReference<String?>,
        primarySurface: Boolean,
        initialOnline: Boolean = true,
        canReadConversations: () -> Boolean = { true },
        capabilitiesOverride: Set<SessionCapability>? = null,
        onSurfaceThreadChanged: (String?) -> Unit = {},
    ): WorkbenchController {
        val supported = capabilitiesOverride ?: repository?.carrier?.capabilities.orEmpty()
        val organization = EncryptedNativeConversationOrganizationStore(context, local, localDocumentKeyProvider)
        val tracker = repo as? GenerationTracker ?: object : GenerationTracker {
            override val generationId = MutableStateFlow<String?>(null)
            override val generationState = MutableStateFlow(GenerationState.IDLE)
        }
        val history = object : ConversationRepository by repo, GenerationTracker by tracker, EventCommitBarrier, MessageOutcomeQuery {
            override suspend fun timeline(conversationId: String, page: PageRequest): TimelinePage =
                if (primarySurface || repo is HotSwappableConversationRepository) repo.timeline(conversationId, page)
                else mirror.readRemoteTimeline(repo, conversationId, page, media)

            override suspend fun awaitPendingEventCommits() {
                (repo as? EventCommitBarrier)?.awaitPendingEventCommits()
            }
            override suspend fun queryMessage(conversationId: String, clientMessageId: ClientMessageId): TimelineMessage? =
                (repo as? MessageOutcomeQuery)?.queryMessage(conversationId, clientMessageId)
            override suspend fun readOrganization() = withContext(Dispatchers.IO) { organization.read(local.gatewayId) }
            override suspend fun updateOrganization(expectedRevision: Long, value: ConversationOrganization) =
                withContext(Dispatchers.IO) { organization.update(local.gatewayId, expectedRevision, value) }
        }
        return WorkbenchController(
            scope = ownedScope,
            repository = history,
            catalogRepository = catalogRepo,
            scopeFactory = { local },
            attachmentCoordinator = attachments,
            restoreLastThread = primarySurface,
            supportsApprovalCards = SessionCapability.APPROVAL in supported,
            onActiveThreadChanged = { id ->
                val previousId = active.getAndSet(id)
                onSurfaceThreadChanged(id)
                if (activeThreadRef === active) {
                    if (agentConnection.value.errorCode != null &&
                        (agentConnection.value.phase == AgentConnectionPhase.CONNECTED ||
                            agentConnection.value.phase == AgentConnectionPhase.CONNECTING ||
                            hotRepository?.isOnline == true)
                    ) {
                        updateLayerStates(agentTransform = { it.copy(errorCode = null) })
                    }
                    repository?.activeConversationChanged()
                    if (primarySurface) {
                        refreshQuickControlBinding(id)
                        val backend = workspaceContext.value.activeWorkspace?.backendId?.value
                        if (previousId != id && backend == "harness") {
                            updateLayerStates(workspaceTransform = { it.copy(models = null, modelBusy = false) })
                        }
                        refreshModels(id)
                    }
                }
            },
            streamHealthSource = repo as? StreamHealthSource,
            persistence = mirror.takeIf { primarySurface },
            sendAtomPersistence = mirror,
            media = media,
            downloads = AndroidAttachmentDownloads(context, media, local, localDocumentKeyProvider),
            allowSending = true,
            initialOnline = initialOnline,
            canReadConversations = canReadConversations,
            supportsConversationManagement = true,
            organizationStoredLocally = true,
            supportsConversationDelete = false,
            supportsConversationRename = SessionCapability.RENAME in supported,
            supportsConversationArchive = SessionCapability.ARCHIVE in supported,
            supportsConversationUnarchive = SessionCapability.UNARCHIVE in supported,
            authoritativeMessageIds = true,
        )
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

    private enum class QuickControlField { TASKS, TEAM, PERMISSION }

    private class QuickControlBinding(
        val sequence: Long,
        val repo: RemoteConversationRepository,
        val conversationId: String,
        val nativeSessionId: String,
        val owner: Job,
        val worker: CoroutineScope,
    ) {
        val carrier get() = repo.carrier
        val observedFields = mutableSetOf<QuickControlField>()
        val carrierFields = mutableSetOf<QuickControlField>()
        var teamRevision = 0L
    }

    private fun currentQuickControl(binding: QuickControlBinding): Boolean =
        binding.sequence == quickControlSequence && quickControlBinding === binding && binding.repo === repository &&
            activeThreadRef?.get() == binding.conversationId && !hasPendingNetworkLoss()

    private fun updateQuickControl(binding: QuickControlBinding, transform: (SessionQuickControlState) -> SessionQuickControlState) {
        synchronized(quickControlLock) {
            if (currentQuickControl(binding)) mutableQuickControlState.value = transform(mutableQuickControlState.value)
        }
    }

    private fun resetQuickControlLocked(): List<Job> {
        val previous = listOfNotNull(quickControlBinding?.owner, quickControlObserverJob, jobLogObserverJob, subagentPreviewJob)
        quickControlSequence++
        quickControlBinding = null
        quickControlObserverJob = null
        jobLogObserverJob = null
        subagentPreviewJob = null
        return previous
    }

    private fun clearQuickControlBinding() {
        val previous = synchronized(quickControlLock) {
            resetQuickControlLocked().also { mutableQuickControlState.value = SessionQuickControlState() }
        }
        previous.forEach { it.cancel() }
    }

    private fun refreshQuickControlBinding(threadId: String?) {
        val (previous, observer) = synchronized(quickControlLock) {
            // 控制器的迟到通知不能解除当前会话的绑定。
            if (activeThreadRef?.get() != threadId) return
            val repo = repository?.takeIf { hotRepository?.isOnline == true && it.carrier.channel === channel && !hasPendingNetworkLoss() }
            val nativeId = threadId?.let { runCatching { RemoteLocalIds.decode(it) }.getOrNull() }
            val existing = quickControlBinding
            if (existing != null && existing.repo === repo && existing.conversationId == threadId) return
            val previous = resetQuickControlLocked()
            if (repo == null || threadId == null || nativeId == null) {
                mutableQuickControlState.value = SessionQuickControlState()
                previous to null
            } else {
                val owner = SupervisorJob(scope.coroutineContext[Job])
                val worker = CoroutineScope(scope.coroutineContext + owner)
                val binding = QuickControlBinding(quickControlSequence, repo, threadId, nativeId, owner, worker)
                quickControlBinding = binding
                val observer = worker.launch(start = CoroutineStart.LAZY) { observeQuickControl(binding) }
                quickControlObserverJob = observer
                mutableQuickControlState.value = SessionQuickControlState(conversationId = threadId)
                previous to observer
            }
        }
        previous.forEach { it.cancel() }
        observer?.start()
    }

    private suspend fun observeQuickControl(binding: QuickControlBinding): Unit = supervisorScope {
        val carrier = binding.carrier
        val id = binding.nativeSessionId
        launch {
            readQuickControlSafely {
                val initial = carrier.readQuickControlSnapshot(id)
                updateQuickControl(binding) { state ->
                    val seen = binding.observedFields
                    val snapshot = state.snapshot
                    state.copy(snapshot = snapshot.copy(
                        tasks = if (QuickControlField.TASKS in seen) snapshot.tasks else initial.tasks,
                        agentTeam = if (QuickControlField.TEAM in seen) snapshot.agentTeam else initial.agentTeam,
                        permission = if (QuickControlField.PERMISSION in seen) snapshot.permission else initial.permission,
                    ))
                }
            }
        }
        launch {
            var previous = SessionQuickControlSnapshot()
            binding.repo.projectedQuickControl(binding.conversationId).collect { projected ->
                updateQuickControl(binding) { state ->
                    val updates = buildList {
                        if (projected.tasks != previous.tasks) add(RemoteQuickControlUpdate.TasksUpdated(projected.tasks))
                        if (projected.agentTeam != previous.agentTeam) add(RemoteQuickControlUpdate.AgentTeamUpdated(projected.agentTeam))
                        if (projected.permission != previous.permission) add(RemoteQuickControlUpdate.PermissionUpdated(projected.permission))
                    }
                    updates.fold(state) { current, update -> mergeQuickControlUpdate(binding, current, update, fromCarrier = false) }
                }
                previous = projected
            }
        }
        launch {
            readQuickControlSafely {
                carrier.observeQuickControl(id).collect { update ->
                    updateQuickControl(binding) { mergeQuickControlUpdate(binding, it, update, fromCarrier = true) }
                }
            }
        }
        if (SessionCapability.BACKGROUND_JOBS in carrier.capabilities) launch {
            readQuickControlSafely {
                carrier.observeBackgroundJobs(id).collect { jobs ->
                    updateQuickControl(binding) { state ->
                        val running = jobs.filter { it.status == BackgroundJobStatus.RUNNING }.mapTo(hashSetOf()) { it.id }
                        val errors = state.jobErrorsById.filterKeys { it in running }
                        state.copy(
                            snapshot = state.snapshot.copy(jobs = jobs),
                            jobErrorsById = errors,
                            jobError = if (errors == state.jobErrorsById) state.jobError else errors.values.lastOrNull(),
                        )
                    }
                }
            }
        }
    }

    private fun mergeQuickControlUpdate(
        binding: QuickControlBinding,
        state: SessionQuickControlState,
        update: RemoteQuickControlUpdate,
        fromCarrier: Boolean,
    ): SessionQuickControlState {
        fun accepts(field: QuickControlField): Boolean {
            if (!fromCarrier && field in binding.carrierFields) return false
            if (fromCarrier) binding.carrierFields += field
            binding.observedFields += field
            return true
        }
        fun team(incoming: AgentTeamSnapshot?): AgentTeamSnapshot? {
            if (!accepts(QuickControlField.TEAM)) return state.snapshot.agentTeam
            binding.teamRevision++
            return incoming
        }
        fun permission(incoming: SessionPermissionState?): SessionPermissionState? {
            val current = state.snapshot.permission
            if (current?.busy == true ||
                (current?.supported == false && (!fromCarrier || incoming?.supported != true)) ||
                !accepts(QuickControlField.PERMISSION)
            ) return current
            return incoming?.let { if (it.options.isEmpty() && current != null) it.copy(options = current.options) else it }
        }
        val current = state.snapshot
        val snapshot = when (update) {
            is RemoteQuickControlUpdate.TasksUpdated -> current.copy(tasks =
                if (accepts(QuickControlField.TASKS)) update.tasks else current.tasks)
            is RemoteQuickControlUpdate.AgentTeamUpdated -> current.copy(agentTeam = team(update.team))
            is RemoteQuickControlUpdate.PermissionUpdated -> current.copy(permission = permission(update.permission))
            is RemoteQuickControlUpdate.SnapshotUpdated -> current.copy(
                tasks = if (accepts(QuickControlField.TASKS)) update.snapshot.tasks else current.tasks,
                // 基线可省略团队与权限，主动读取仍可补齐目录。
                agentTeam = update.snapshot.agentTeam?.let(::team) ?: current.agentTeam,
                permission = update.snapshot.permission?.let(::permission) ?: current.permission,
            )
        }
        return state.copy(snapshot = snapshot)
    }

    private suspend fun readQuickControlSafely(action: suspend () -> Unit) {
        try { action() } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            android.util.Log.w("RemoteRuntime", "QUICK_CONTROL_REQUEST_FAILED")
        }
    }

    private fun launchQuickControl(action: suspend (QuickControlBinding) -> Unit): Job {
        val job = synchronized(quickControlLock) {
            val binding = quickControlBinding?.takeIf(::currentQuickControl) ?: return CompletableDeferred(Unit)
            binding.worker.launch(start = CoroutineStart.LAZY) { action(binding) }
        }
        job.start()
        return job
    }

    fun followBackgroundJob(jobId: String): Job {
        val (previous, job) = synchronized(quickControlLock) {
            val binding = quickControlBinding?.takeIf(::currentQuickControl) ?: return CompletableDeferred(Unit)
            val previous = jobLogObserverJob
            val next = binding.worker.launch(start = CoroutineStart.LAZY) {
                val me = currentCoroutineContext().job
                fun updateLog(transform: (BackgroundJobLogState) -> BackgroundJobLogState) {
                    updateQuickControl(binding) { state ->
                        val log = state.activeJobLog?.takeIf { it.jobId == jobId }
                        if (jobLogObserverJob !== me || log == null) state else state.copy(activeJobLog = transform(log))
                    }
                }
                try {
                    binding.carrier.followBackgroundJob(binding.nativeSessionId, jobId).collect { event ->
                        updateLog { log ->
                            log.copy(
                                content = log.content + event.contentDelta,
                                truncatedBefore = log.truncatedBefore || event.truncatedBefore,
                                lossy = log.lossy || event.lossy,
                                nextOffset = event.nextOffset ?: event.openedFromOffset ?: log.nextOffset,
                                loading = false,
                            )
                        }
                    }
                    updateLog { it.copy(loading = false) }
                } catch (failure: Exception) {
                    if (failure.isTrueCancellation()) throw failure
                    updateLog { it.copy(loading = false, error = errorCodeOf(failure)) }
                }
            }
            jobLogObserverJob = next
            mutableQuickControlState.value = mutableQuickControlState.value.copy(activeJobLog = BackgroundJobLogState(jobId, loading = true))
            previous to next
        }
        previous?.cancel()
        job.start()
        return job
    }

    fun stopFollowingBackgroundJob() {
        val previous = synchronized(quickControlLock) {
            val previous = jobLogObserverJob
            jobLogObserverJob = null
            mutableQuickControlState.value = mutableQuickControlState.value.copy(activeJobLog = null)
            previous
        }
        previous?.cancel()
    }

    /** 清除单个或全部后台任务停止错误。 */
    fun clearJobError(jobId: String? = null) {
        synchronized(quickControlLock) {
            val state = mutableQuickControlState.value
            val errors = if (jobId == null) emptyMap() else state.jobErrorsById - jobId
            mutableQuickControlState.value = state.copy(jobError = errors.values.lastOrNull(), jobErrorsById = errors)
        }
    }

    fun killBackgroundJob(jobId: String): Job = launchQuickControl { binding ->
        synchronized(quickControlLock) {
            val state = mutableQuickControlState.value
            if (!currentQuickControl(binding) || jobId in state.killingJobIds) return@launchQuickControl
            mutableQuickControlState.value = state.copy(
                killingJobIds = state.killingJobIds + jobId,
                jobErrorsById = state.jobErrorsById - jobId,
                jobError = null,
            )
        }
        var error: String? = null
        try {
            binding.carrier.killBackgroundJob(binding.nativeSessionId, jobId)
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            error = errorCodeOf(failure)
        } finally {
            val failureCode = error
            updateQuickControl(binding) { state ->
                val errors = if (failureCode == null) state.jobErrorsById - jobId
                    else state.jobErrorsById + (jobId to failureCode)
                val log = state.activeJobLog
                state.copy(
                    activeJobLog = if (failureCode != null && log?.jobId == jobId) log.copy(error = failureCode) else log,
                    killingJobIds = state.killingJobIds - jobId,
                    jobErrorsById = errors,
                    jobError = failureCode ?: errors.values.lastOrNull(),
                )
            }
        }
    }

    fun setAgentTeamsEnabled(enabled: Boolean): Job = launchQuickControl { binding ->
        readQuickControlSafely {
            binding.carrier.setAgentTeamsEnabled(binding.nativeSessionId, enabled)
            val revision = synchronized(quickControlLock) { binding.teamRevision }
            val team = binding.carrier.readQuickControlSnapshot(binding.nativeSessionId).agentTeam
            updateQuickControl(binding) { state ->
                if (revision != binding.teamRevision) state else {
                    binding.observedFields += QuickControlField.TEAM
                    state.copy(snapshot = state.snapshot.copy(agentTeam = team))
                }
            }
        }
    }

    fun selectPermissionPreset(preset: String): Job = launchQuickControl { binding ->
        val previous = synchronized(quickControlLock) {
            if (!currentQuickControl(binding)) return@launchQuickControl
            val state = mutableQuickControlState.value
            val current = state.snapshot.permission ?: SessionPermissionState(supported = true)
            if (current.busy || !current.supported) return@launchQuickControl
            binding.observedFields += QuickControlField.PERMISSION
            mutableQuickControlState.value = state.copy(
                snapshot = state.snapshot.copy(permission = current.copy(busy = true, error = null)), permissionError = null,
            )
            current
        }
        try {
            val permission = binding.carrier.selectPermissionPreset(binding.nativeSessionId, preset)
            updateQuickControl(binding) { it.copy(snapshot = it.snapshot.copy(permission = permission.copy(busy = false))) }
        } catch (failure: Exception) {
            if (failure.isTrueCancellation()) throw failure
            val code = errorCodeOf(failure)
            updateQuickControl(binding) { it.copy(
                snapshot = it.snapshot.copy(permission = previous.copy(busy = false, error = code)), permissionError = code,
            ) }
        } finally {
            updateQuickControl(binding) { state ->
                val current = state.snapshot.permission
                if (current?.busy != true) state else state.copy(snapshot = state.snapshot.copy(permission = current.copy(busy = false)))
            }
        }
    }

    fun openSubagentPreview(childSessionId: String): Job {
        val (previous, job) = synchronized(quickControlLock) {
            val binding = quickControlBinding?.takeIf(::currentQuickControl) ?: return CompletableDeferred(Unit)
            val state = mutableQuickControlState.value
            val title = state.snapshot.agentTeam?.subagents?.firstOrNull { it.sessionId == childSessionId }?.title ?: childSessionId
            val previous = subagentPreviewJob
            val next = binding.worker.launch(start = CoroutineStart.LAZY) {
                val me = currentCoroutineContext().job
                val transcript = SubagentPreviewTranscript(childSessionId)
                fun publish() {
                    updateQuickControl(binding) { current ->
                        if (subagentPreviewJob !== me || current.subagentPreviewId != childSessionId) current
                        else current.copy(subagentPreviewLines = transcript.lines(), subagentPreviewLoading = false)
                    }
                }
                try {
                    val page = binding.carrier.subagentHistory(binding.nativeSessionId, childSessionId)
                    page.records.forEach(transcript::accept)
                    publish()
                    binding.carrier.followSubagent(binding.nativeSessionId, childSessionId).collect { record ->
                        if (transcript.accept(record)) publish()
                    }
                } catch (failure: Exception) {
                    if (failure.isTrueCancellation()) throw failure
                    android.util.Log.w("RemoteRuntime", "SUBAGENT_PREVIEW_UNAVAILABLE")
                } finally {
                    publish()
                }
            }
            subagentPreviewJob = next
            mutableQuickControlState.value = state.copy(subagentPreviewId = childSessionId, subagentPreviewTitle = title,
                subagentPreviewLines = emptyList(), subagentPreviewLoading = true)
            previous to next
        }
        previous?.cancel()
        job.start()
        return job
    }

    fun closeSubagentPreview() {
        val previous = synchronized(quickControlLock) {
            val previous = subagentPreviewJob
            subagentPreviewJob = null
            mutableQuickControlState.value = mutableQuickControlState.value.copy(
                subagentPreviewId = null, subagentPreviewTitle = null, subagentPreviewLines = emptyList(), subagentPreviewLoading = false,
            )
            previous
        }
        previous?.cancel()
    }

    /** 从子会话专用流提取允许展示的对话正文，按消息标识或日志序号合并重放。 */
    private class SubagentPreviewTranscript(private val sessionId: String) {
        private val messages = linkedMapOf<String, String>()
        private var attemptId: String? = null
        private var chunkIndex: Long? = null
        private val streamed = StringBuilder()

        fun lines(): List<String> = (messages.values + ContextInjectionFilter.sanitizeText(streamed.toString(), streaming = true))
            .flatMap { text -> text.lines().filter(String::isNotBlank) }

        fun accept(value: JsonValue): Boolean {
            val record = JsonFields.obj(value) ?: return false
            if (hidden(record) || JsonFields.string(record, "sessionId")?.let { it != sessionId } == true) return false
            return when (JsonFields.string(record, "type")) {
                "snapshot" -> JsonFields.objects(record, "records").map(::accept).any { it }
                "assistant-stream" -> acceptDelta(child(record, "frame") ?: return false)
                else -> acceptMessage(child(record, "event") ?: record)
            }
        }

        private fun acceptMessage(event: JsonValue.JObject): Boolean {
            val data = child(event, "data") ?: return false
            val message = child(data, "message") ?: data
            val role = when (JsonFields.string(event, "type")) {
                "user/message" -> ContextInjectionFilter.SenderRole.USER
                "assistant/message" -> ContextInjectionFilter.SenderRole.ASSISTANT
                else -> return false
            }
            val id = JsonFields.string(message, "id")?.let { "message:$it" }
                ?: JsonFields.long(event, "seq")?.let { "record:$it" } ?: return false
            if (hidden(event) || hidden(data) || hidden(message)) return messages.remove(id) != null
            val source = child(message, "source") ?: child(data, "source")
            if (role == ContextInjectionFilter.SenderRole.USER && JsonFields.string(source, "kind") != "user") return false
            val body = JsonFields.objects(message, "content").filterNot(::hidden).mapNotNull {
                JsonFields.string(it, "text")?.takeIf { _ -> JsonFields.string(it, "type") == "text" }
            }.joinToString("").ifEmpty { JsonFields.string(message, "text").orEmpty() }
            val text = ContextInjectionFilter.sanitizeText(body, role)
            if (text.isBlank()) return false
            val clearedDelta = role == ContextInjectionFilter.SenderRole.ASSISTANT && streamed.isNotEmpty() &&
                text.startsWith(ContextInjectionFilter.sanitizeText(streamed.toString(), streaming = true))
            if (clearedDelta) streamed.clear()
            return messages.put(id, text) != text || clearedDelta
        }

        private fun acceptDelta(frame: JsonValue.JObject): Boolean {
            val attempt = JsonFields.string(frame, "attemptId") ?: return false
            if (hidden(frame)) return false
            when (JsonFields.string(frame, "type")) {
                "start" -> {
                    if (attempt == attemptId) return false
                    attemptId = attempt
                    chunkIndex = null
                    streamed.clear()
                }
                "chunk" -> {
                    if (attempt != attemptId) return false
                    val index = JsonFields.long(frame, "index")
                    if (index != null && chunkIndex?.let { index <= it } == true) return false
                    val chunk = child(frame, "chunk") ?: return false
                    if (hidden(chunk) || JsonFields.string(chunk, "type") != "text-delta") return false
                    val text = JsonFields.string(chunk, "text") ?: JsonFields.string(chunk, "delta") ?: return false
                    chunkIndex = index ?: chunkIndex
                    streamed.append(text)
                }
                else -> return false
            }
            return true
        }

        private fun child(value: JsonValue.JObject, key: String): JsonValue.JObject? = JsonFields.obj(JsonFields.field(value, key))

        private fun hidden(value: JsonValue.JObject): Boolean = listOfNotNull(value, child(value, "metadata"), child(value, "_meta")).any {
            listOf("hidden", "isHidden", "internal", "isInternal", "isMeta", "ephemeral", "injected", "modelOnly", "contextOnly")
                .any { key -> JsonFields.bool(it, key) == true } ||
                ContextInjectionFilter.isHiddenVisibility(JsonFields.string(it, "visibility")) ||
                ContextInjectionFilter.isInjectedSourceKind(JsonFields.string(child(it, "source"), "kind")) ||
                ContextInjectionFilter.isHiddenContentBlockType(JsonFields.string(it, "type"))
        }
    }

    fun logout() = scope.launch {
        clearQuickControlBinding()
        switchGeneration.incrementAndGet()
        handledNetworkLossEpoch.updateAndGet { maxOf(it, networkLossEpoch.get()) }
        startupRecoveryJob?.cancel()
        stopReconnectWorker()
        activeOperationJob?.cancel()
        invalidateHydration()?.cancel()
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
        invalidateHydration()?.cancelAndJoin()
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
        invalidateHydration()?.cancel()
        lastHydratedAtMs = 0L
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
        clearQuickControlBinding()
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
        clearQuickControlBinding()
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
                val supported = repo.capabilities
                controller.updateRemoteCapabilities(
                    online = true,
                    send = SessionCapability.SEND in supported,
                    delete = false,
                    archive = SessionCapability.ARCHIVE in supported,
                    rename = SessionCapability.RENAME in supported,
                    approvals = SessionCapability.APPROVAL in supported,
                    unarchive = SessionCapability.UNARCHIVE in supported,
                )
                controller
            }
        }
        // 先换掉底层通道再按原对话重开 follow，原稿与已显示的消息仍由同一个控制器持有。
        attached.forEach(WorkbenchController::retryTimeline)
        mutableAssistantVersion.update { it + 1 }
    }

    /** 关闭当前工作区控制器与镜像上下文，但保留底层 Host 通道以供同 Agent/同 Host 复用。 */
    private suspend fun retireWorkspaceContextKeepingChannel() {
        withContext(NonCancellable) {
            clearQuickControlBinding()
            var cleanupFailure: Throwable? = null
            suspend fun closeResource(close: suspend () -> Unit) {
                try {
                    close()
                } catch (error: Throwable) {
                    val first = cleanupFailure
                    if (first == null) cleanupFailure = error
                    else if (first !== error) first.addSuppressed(error)
                }
            }

            modelSequence.incrementAndGet()
            val main = controller.value
            val retiringAssistantWorkspace = synchronized(assistantSurfaceLock) {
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
            lastHydratedAtMs = 0L
            closeResource { ownerMediaSource?.close() }
            ownerMediaSource = null
            closeResource { ownerMedia?.retireConnection() }
            ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
            synchronized(backgroundOwnership) { ownerActive = false; keepAlive.stop() }
            workObserver?.cancelAndJoin(); workObserver = null
            reconcileObserver?.cancelAndJoin(); reconcileObserver = null

            // 助手借用主工作台的镜像，先等待助手提交在途发送的收尾状态。
            closeResource { retiringAssistantWorkspace?.closeAndAwait() }
            assistantControllers.values.forEach { assistant -> closeResource { assistant.closeAndAwait() } }
            assistantControllers.clear()
            val retiringSurfaces = synchronized(assistantSurfaceLock) {
                assistantSurfaces.values.toList().also { assistantSurfaces.clear() }
            }
            retiringSurfaces.forEach { surface ->
                surface.repo.detachOnline(StreamHealth.IDLE)
                surface.catalog.detach()
                closeResource { surface.online?.close() }
            }
            assistantWrappers.values.forEach { wrapper -> closeResource { wrapper.close(scope).join() } }
            assistantWrappers.clear()
            closeResource { main?.closeAndAwait() }
            closeResource { repository?.close() }
            repository = null
            workspaceOwnerJob?.cancelAndJoin(); workspaceOwnerJob = null
            hotRepository = null
            hotAttachments = null
            hotMediaSource = null
            hotCatalog = null
            activeThreadRef = null
            closeResource { ownerAttachmentDraftState?.close() }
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
            cleanupFailure?.let { throw it }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun closeChannelOnly() {
        clearQuickControlBinding()
        modelSequence.incrementAndGet()
        activeCarriers = emptyList()
        hydratedAgentForChannel = null
        lastHydratedAtMs = 0L
        val oldChannel = synchronized(stateLock) { channel.also { channel = null } }
        clearChannelTransport()
        oldChannel?.close()
    }

    /** 仅在退出登录、认证失败或重登替换时清空工作台控制器与全部通道。 */
    private suspend fun retireAllAndClearController() {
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

    private fun chooseTargetWorkspace(
        agent: AgentKey,
        workspaces: List<RemoteWorkspace>,
        preferredWorkspace: RemoteWorkspace?,
    ): RemoteWorkspace? {
        if (preferredWorkspace != null) {
            workspaces.firstOrNull { it.endpoint.key == preferredWorkspace.endpoint.key }?.let { return it }
        }
        val lastId = loadAgentLastWorkspaceId(agent)
        if (lastId != null) {
            workspaces.firstOrNull { it.endpoint.key.workspaceId == lastId }?.let { return it }
        }
        return workspaces.firstOrNull()
    }

    private fun loadSavedSelection(account: RemoteActiveAccount): RemoteWorkspace? {
        val saved = preferences.getString("selection:${profileId(account.origin)}:${account.accountId}", null) ?: return null
        return decodeWorkspaceArray(account, saved)
    }

    private fun loadSavedSelectionIfMatches(account: RemoteActiveAccount, key: EndpointKey): RemoteWorkspace? =
        loadSavedSelection(account)?.takeIf { it.endpoint.key == key }
            ?: endpointForKey(account, key)

    private fun decodeWorkspaceArray(account: RemoteActiveAccount, encoded: String): RemoteWorkspace? {
        val fields = runCatching { Json.parse(encoded) }.getOrNull() as? JsonValue.JArray ?: return null
        val values = fields.items.map { (it as? JsonValue.JString)?.value ?: return null }
        if (values.size != 5) return null
        val key = EndpointKey(
            RemoteServiceOrigin.fromCanonicalOrigin(account.origin),
            account.accountId,
            values[0],
            BackendId(values[1]),
            values[2],
        )
        return RemoteWorkspace(AgentEndpoint(key, values[3], EndpointAvailability.UNKNOWN), values[4])
    }

    private fun saveSelection(workspace: RemoteWorkspace) {
        val key = workspace.endpoint.key
        saveEndpoint(workspace)
        val profile = profileId(key.origin.value)
        preferences.edit()
            .putString(
                "selection:$profile:${key.accountId}",
                Json.canonical(Json.of(listOf(key.hostId, key.backendId.value, key.workspaceId, workspace.endpoint.displayName, workspace.path))),
            )
            .putString(
                "agent-last-workspace:$profile:${key.accountId}:${key.hostId}:${key.backendId.value}",
                key.workspaceId,
            )
            .commit()
    }

    private fun loadAgentLastWorkspaceId(agent: AgentKey): String? {
        val profile = profileId(agent.origin.value)
        return preferences.getString("agent-last-workspace:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", null)
    }

    private fun saveEndpoint(workspace: RemoteWorkspace) {
        val key = workspace.endpoint.key
        val encoded = Json.canonical(Json.of(listOf(key.hostId, key.backendId.value, key.workspaceId, workspace.endpoint.displayName, workspace.path)))
        check(preferences.edit().putString("endpoint:${profileId(key.origin.value)}:${key.accountId}:${endpointId(key)}", encoded).commit()) {
            "LOCAL_SAVE_FAILED"
        }
    }

    private fun saveAgentWorkspaces(agent: AgentKey, workspaces: List<RemoteWorkspace>) {
        val profile = profileId(agent.origin.value)
        val retainedKeys = workspaces.map { ws ->
            saveEndpoint(ws)
            "endpoint:$profile:${ws.endpoint.key.accountId}:${endpointId(ws.endpoint.key)}"
        }.toSet()
        val editor = preferences.edit()
        val endpointPrefix = "endpoint:$profile:${agent.accountId}:"
        preferences.all.keys.filter { it.startsWith(endpointPrefix) && it !in retainedKeys }.forEach { prefKey ->
            val raw = preferences.getString(prefKey, null) ?: return@forEach
            val existing = decodeWorkspaceArray(RemoteActiveAccount(agent.origin.value, agent.accountId, 0L), raw)
            if (existing != null && agent.matches(existing.endpoint.key)) {
                editor.remove(prefKey)
            }
        }
        val retainedIds = workspaces.map { it.endpoint.key.workspaceId }.toSet()
        val lastWorkspaceId = loadAgentLastWorkspaceId(agent)
        if (lastWorkspaceId != null && lastWorkspaceId !in retainedIds) {
            editor.remove("agent-last-workspace:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}")
        }
        val account = RemoteActiveAccount(agent.origin.value, agent.accountId, 0L)
        val savedSelection = loadSavedSelection(account)
        if (savedSelection != null && agent.matches(savedSelection.endpoint.key) &&
            workspaces.none { it.endpoint.key == savedSelection.endpoint.key }
        ) {
            editor.remove("selection:$profile:${agent.accountId}")
        }
        val encoded = Json.canonical(
            Json.of(
                workspaces.map { ws ->
                    val k = ws.endpoint.key
                    listOf(k.hostId, k.backendId.value, k.workspaceId, ws.endpoint.displayName, ws.path)
                },
            ),
        )
        editor.putString("agent-workspaces:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", encoded)
            .commit()
    }

    private fun loadCachedAgentWorkspaces(agent: AgentKey): List<RemoteWorkspace> {
        val profile = profileId(agent.origin.value)
        val encoded = preferences.getString("agent-workspaces:$profile:${agent.accountId}:${agent.hostId}:${agent.backendId.value}", null)
        if (encoded != null) {
            val array = runCatching { Json.parse(encoded) }.getOrNull() as? JsonValue.JArray
            if (array != null) {
                val list = mutableListOf<RemoteWorkspace>()
                array.items.forEach { item ->
                    val values = (item as? JsonValue.JArray)?.items?.mapNotNull { (it as? JsonValue.JString)?.value }
                    if (values != null && values.size == 5) {
                        val key = EndpointKey(agent.origin, agent.accountId, values[0], BackendId(values[1]), values[2])
                        if (agent.matches(key)) {
                            list += RemoteWorkspace(AgentEndpoint(key, values[3], EndpointAvailability.UNKNOWN), values[4])
                        }
                    }
                }
                return list.distinctBy { it.endpoint.key }
            }
        }
        val list = mutableListOf<RemoteWorkspace>()
        val prefix = "endpoint:$profile:${agent.accountId}:"
        preferences.all.keys.filter { it.startsWith(prefix) }.forEach { prefKey ->
            val raw = preferences.getString(prefKey, null) ?: return@forEach
            val ws = decodeWorkspaceArray(RemoteActiveAccount(agent.origin.value, agent.accountId, 0L), raw) ?: return@forEach
            if (agent.matches(ws.endpoint.key)) list += ws
        }
        return list.distinctBy { it.endpoint.key }
    }

    private fun saveDiscoveredAgents(account: RemoteActiveAccount, agents: List<DiscoveredAgent>) {
        val profile = profileId(account.origin)
        val encoded = Json.canonical(
            Json.of(
                agents.map {
                    listOf(it.key.hostId, it.key.backendId.value, it.hostName, it.backendName, it.displayName)
                },
            ),
        )
        preferences.edit().putString("agents:$profile:${account.accountId}", encoded).commit()
    }

    private fun loadDiscoveredAgents(account: RemoteActiveAccount): List<DiscoveredAgent> {
        val profile = profileId(account.origin)
        val encoded = preferences.getString("agents:$profile:${account.accountId}", null) ?: return emptyList()
        val array = runCatching { Json.parse(encoded) }.getOrNull() as? JsonValue.JArray ?: return emptyList()
        val origin = RemoteServiceOrigin.fromCanonicalOrigin(account.origin)
        return array.items.mapNotNull { item ->
            val values = (item as? JsonValue.JArray)?.items?.mapNotNull { (it as? JsonValue.JString)?.value } ?: return@mapNotNull null
            if (values.size != 5) return@mapNotNull null
            DiscoveredAgent(
                key = AgentKey(origin, account.accountId, values[0], BackendId(values[1])),
                hostName = values[2],
                backendName = values[3],
                displayName = values[4],
            )
        }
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

    private fun endpointForKey(account: RemoteActiveAccount, key: EndpointKey): RemoteWorkspace? {
        val encoded = preferences.getString("endpoint:${profileId(account.origin)}:${account.accountId}:${endpointId(key)}", null)
            ?: return null
        return decodeWorkspaceArray(account, encoded)
    }

    private fun endpointForNotification(target: ReplyNotificationTarget): RemoteWorkspace? {
        val account = agentConnection.value.account ?: return null
        if (target.profileId != profileId(account.origin) || target.accountId != account.accountId || target.agentId == null) return null
        val knownWorkspaces = workspaceContext.value.workspaces + synchronized(stateLock) {
            cachedWorkspacesByAgent.values.flatten()
        }
        knownWorkspaces.firstOrNull { endpointId(it.endpoint.key) == target.agentId }?.let { return it }
        val encoded = preferences.getString("endpoint:${target.profileId}:${target.accountId}:${target.agentId}", null) ?: return null
        return decodeWorkspaceArray(account, encoded)?.takeIf { endpointId(it.endpoint.key) == target.agentId }
    }
    private fun errorCodeOf(failure: Throwable): String = when (failure) {
        is TimeoutCancellationException -> "CONNECT_TIMEOUT"
        is RemoteRpcException -> failure.code
        is RemoteSessionException -> failure.code
        else -> failure.message?.takeIf { Regex("[A-Z0-9_]{3,128}").matches(it) } ?: "REMOTE_CONNECTION_FAILED"
    }

    private fun fail(failure: Exception) {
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
        saveDiscoveredAgents(account, merged)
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
                .forEach { add(AcpSessionCarrier(channel, it)) }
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
        createController(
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
    ): AssistantHandoffResult {
        val token = key.sessionToken
        if (!key.isValid() || !isRequestCurrent()) return handoffNotReady()
        val previous = synchronized(assistantHandoffLock) { preparedHandoffs[token] }
        if (previous?.key == key) {
            return if (SystemClock.elapsedRealtime() < previous.deadline) AssistantHandoffResult.Prepared(previous.target)
            else handoffTimedOut()
        }
        previous?.let { cancelAssistantHandoff(it.key) }
        fun remaining() = deadlineElapsedRealtimeMs - SystemClock.elapsedRealtime()
        val sender = assistantControllers[token] ?: return handoffNotReady()
        val receiver = controller.value ?: return handoffNotReady()
        val workspace = assistantWorkspace ?: return handoffNotReady()
        val access = assistantAccess()
        if (!access.connected) return AssistantHandoffResult.Rejected(AssistantHandoffReasons.notConnected(context))
        val identity = access.identity ?: return handoffNotReady()
        val profile = connectedProfileId ?: return handoffNotReady()
        fun stillCurrent() = isRequestCurrent() && assistantControllers[token] === sender &&
            controller.value === receiver && assistantWorkspace === workspace && assistantAccess() == access
        if (!stillCurrent()) return handoffNotReady()
        if (remaining() <= 0L) return handoffTimedOut()
        val initial = sender.state.value
        val initialReceiverThread = initial.activeThreadId ?: receiver.state.value.activeThreadId
        // 附件或首发可能在准备阶段超时。记录第一次请求时的草稿，重试才能识别期间的独立编辑。
        val initialReceiverEditor = receiver.assistantHandoffEditorSnapshot(initialReceiverThread) ?: return handoffNotReady()
        synchronized(assistantHandoffLock) {
            if (!stillCurrent()) return handoffNotReady()
            pinHandoffReceiver(token, receiver, initialReceiverThread, initialReceiverEditor)
        }

        // 首发已经排队时等待实际远端会话，避免导航到主工作台原来的对话。
        val conversation = if (initial.activeThreadId == null &&
            (initial.pendingBatch.isNotEmpty() || initial.creatingThread)
        ) {
            withTimeoutOrNull(remaining()) { sender.state.first { state ->
                state.activeThreadId != null || !stillCurrent() ||
                    (state.pendingBatch.isEmpty() && !state.creatingThread)
            }.activeThreadId } ?: return if (remaining() <= 0L) handoffTimedOut() else handoffNotReady()
        } else initial.activeThreadId
        val attachmentWait = minOf(remaining(), ASSISTANT_HANDOFF_ATTACHMENT_WAIT_MILLIS)
        if (attachmentWait <= 0L) return handoffTimedOut()
        if (!sender.awaitHandoffAttachments(attachmentWait)) return handoffAttachmentsNotReady()

        return selection.withLock {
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
    private fun handoffTimedOut() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_timeout))
    private fun handoffAttachmentsNotReady() = AssistantHandoffResult.Rejected(AssistantHandoffReasons.attachmentsNotReady(context))
    private fun handoffConflict() = AssistantHandoffResult.Rejected(context.getString(UiR.string.assistant_handoff_rejected))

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
            val stored = runCatching { readLocalOrganization(conversationScope(key)) }.getOrElse {
                android.util.Log.w("RemoteRuntime", "WORKSPACE_ORGANIZATION_READ_FAILED")
                ConversationOrganization()
            }
            key to stored
        }

    private fun mergeWorkspaceOrganizations(
        current: Map<EndpointKey, ConversationOrganization>,
        loaded: Map<EndpointKey, ConversationOrganization>,
    ): Map<EndpointKey, ConversationOrganization> = current + loaded.mapValues { (key, value) ->
        current[key]?.takeIf { it.revision > value.revision } ?: value
    }

    /** 按工作区保存会话顺序，允许当前工作区以外的排序直接落到本地。 */
    fun reorderWorkspaceThreads(workspaceKey: String, orderedIds: List<String>): Job =
        workspaceContext.value.workspaces.firstOrNull { endpointId(it.endpoint.key) == workspaceKey }
            ?.let { reorderWorkspaceThreads(it, orderedIds) } ?: CompletableDeferred(Unit)

    fun reorderWorkspaceThreads(workspace: RemoteWorkspace, orderedIds: List<String>): Job = scope.launch {
        val key = workspace.endpoint.key
        val order = orderedIds.toList()
        selection.withLock {
            val account = agentConnection.value.account ?: return@withLock
            if (key.origin.value != account.origin || key.accountId != account.accountId ||
                workspaceContext.value.workspaces.none { it.endpoint.key == key }
            ) return@withLock
            val local = conversationScope(key)
            val selectedController = controller.value?.takeIf { key == workspaceContext.value.activeWorkspace }
            val committed = try {
                if (selectedController != null) {
                    selectedController.state.first { !it.managingThreads }
                    selectedController.reorderThreads(order)
                    selectedController.state.first { !it.managingThreads }
                    withContext(Dispatchers.IO) { readLocalOrganization(local) }
                } else {
                    withContext(Dispatchers.IO) {
                        val stored = reorderStoredWorkspaceThreads(local, order)
                        EncryptedConversationMirror(context, local, localDocumentKeyProvider).let { mirror ->
                            try { mirror.updateCheckpointOrganization(stored) }
                            finally { mirror.closeNativeStore() }
                        }
                        stored
                    }
                }
            } catch (failure: Exception) {
                if (failure.isTrueCancellation()) throw failure
                if (agentConnection.value.account == account) fail(failure)
                return@withLock
            }
            updateLayerStates(workspaceTransform = { current ->
                if (agentConnection.value.account != account || current.workspaces.none { it.endpoint.key == key } ||
                    (current.organizationsByWorkspace[key]?.revision ?: -1L) > committed.revision
                ) current else current.copy(organizationsByWorkspace = current.organizationsByWorkspace + (key to committed))
            })
        }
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
        val myLossEpoch = networkLossEpoch.incrementAndGet()
        clearChannelTransport()
        clearQuickControlBinding()
        reconcileObserver?.cancel()
        ownerConversationScope?.let { nativeConversationNotifications.disconnectEndpoint(it.profileId, it.accountId, it.gatewayId) }
        refreshBackgroundWork()
        // 仅在 AUTH_REVOKED 态跳过；DISCONNECTED 态可能正处于首次 selectAgent/selectWorkspace 建链中途，必须纳入断网代际追踪。
        if (agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED) return
        // 先推进断网代际再读取 switchGeneration，保证更晚发起的切工作区/重连操作必在锁内看到并消费本代际断网。
        val lostTicket = switchGeneration.get()
        scope.launch {
            var handled = false
            var graceTarget: Pair<Long, RemoteWorkspace>? = null
            selection.withLock {
                // 若本代际断网已被更新操作消费，或已有更高代际断网事件入队，则本协程退出交由最新事件接管。
                if (myLossEpoch <= handledNetworkLossEpoch.get() || myLossEpoch < networkLossEpoch.get()) return@withLock
                handled = true
                val wasOnline = hotRepository?.isOnline == true
                consumePendingNetworkLossLocked(myLossEpoch)
                if (wasOnline) {
                    if (switchGeneration.get() == lostTicket) {
                        updateLayerStates(
                            agentTransform = {
                                it.copy(
                                    phase = AgentConnectionPhase.RECONNECTING,
                                    offlineConfirmed = false,
                                    reconnectingInPlace = false,
                                    errorCode = null,
                                )
                            },
                        )
                        val activeKey = workspaceContext.value.activeWorkspace
                        val activeAccount = agentConnection.value.account ?: accountRuntime.account.value
                        val ws = activeKey?.let { key ->
                            workspaceContext.value.workspaces.firstOrNull { it.endpoint.key == key }
                                ?: activeAccount?.let { loadSavedSelectionIfMatches(it, key) }
                        }
                        if (ws != null) graceTarget = lostTicket to ws
                    }
                } else {
                    controller.value?.setRemoteConversationOnline(false)
                }
            }
            if (!handled) return@launch
            // 断开处理排队或关闭句柄期间若网络已恢复，立即补发就地重连，避免空等宽限期或停在离线退避。
            if (networkConnected) {
                if (switchGeneration.get() == lostTicket &&
                    (graceTarget != null || agentConnection.value.phase == AgentConnectionPhase.OFFLINE)
                ) {
                    reconnectInPlaceInternal(forceClientControl = false, automaticGeneration = lostTicket)
                }
                return@launch
            }
            // 宽限期倒计时必须在释放 selection 锁后进行，避免阻塞用户就地重试或切换工作区。
            val (ticket, ws) = graceTarget ?: return@launch
            delayFn(recoveryPolicy.offlineGracePeriodMillis)
            if (switchGeneration.get() == ticket &&
                agentConnection.value.phase == AgentConnectionPhase.RECONNECTING &&
                hotRepository?.isOnline != true
            ) {
                updateLayerStates(
                    agentTransform = {
                        it.copy(
                            phase = AgentConnectionPhase.OFFLINE,
                            offlineConfirmed = true,
                            reconnectingInPlace = false,
                        )
                    },
                )
                startBackgroundReconnectLoop(ws, ticket)
            }
        }
    }

    fun onBackgroundSessionRestarted() {
        restoreSessionIfAvailable()
    }

    fun onBackgroundSessionStopped() {
        onNetworkLost()
    }

    private companion object {
        private const val WORKSPACE_HYDRATION_STALE_WINDOW_MS = 2_000L
    }
}
