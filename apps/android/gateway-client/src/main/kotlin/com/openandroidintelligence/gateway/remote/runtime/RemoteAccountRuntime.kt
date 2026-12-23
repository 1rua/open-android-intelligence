package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/** 单活动账号的生产入口；界面选择与聊天状态留给各自领域，不从旧 Core 凭据恢复。 */
class RemoteAccountRuntime(
    internal val context: Context,
    internal val scope: CoroutineScope,
    internal val vault: RemoteCredentialVault = RemoteCredentialVault(context),
    private val protector: RemoteIdentityProtector = AndroidRemoteIdentityProtector(),
    private val apiFactory: ((String) -> RemoteServerApi)? = null,
    internal val reconnectPolicy: RemoteReconnectPolicy = RemoteReconnectPolicy(),
    internal val reconnectRandom: () -> Double = { Random.nextDouble() },
) {
    internal val installation = vault.installationIdentityStore { RemoteInstallationIdentityStore.defaultDeviceName(context) }
    internal fun server(origin: String) = apiFactory?.invoke(origin) ?: RemoteServerApi(origin, deviceNameProvider = installation::deviceName)
    internal val mutableAccount = MutableStateFlow<RemoteActiveAccount?>(null)
    val account: StateFlow<RemoteActiveAccount?> = mutableAccount
    internal val mutableState = MutableStateFlow(RemoteAccountConnectionState.SIGNED_OUT)
    val state: StateFlow<RemoteAccountConnectionState> = mutableState
    internal val mutableHosts = MutableStateFlow<List<RemoteHostDevice>>(emptyList())
    internal val mutableClientFailure = MutableStateFlow<RemoteClientFailure?>(null)
    val clientFailureSnapshot: StateFlow<RemoteClientFailure?> = mutableClientFailure.asStateFlow()
    val hosts: StateFlow<List<RemoteHostDevice>> = mutableHosts.asStateFlow()
    internal val mutableClientControlGeneration = MutableStateFlow(0L)
    val clientControlGeneration: StateFlow<Long> = mutableClientControlGeneration.asStateFlow()
    private val mutableDataConnectionClosures = MutableSharedFlow<RemoteDataConnectionClosure>(
        extraBufferCapacity = 16,
        replay = 1,
    )
    val dataConnectionClosures = mutableDataConnectionClosures.asSharedFlow()
    internal val store = RemoteIdentityStore(vault, protector)
    internal val hostStandbyPolicy = RemoteHostStandbyPolicy(vault, store)
    internal val lifecycle = Mutex()
    val hostStandbyEnabled get() = hostStandbyPolicy.enabled
    val standbyActive get() = hostStandbyPolicy.active
    @Volatile private var loginJob: Job? = null
    internal var api: RemoteServerApi? = null
    @Volatile internal var client: RemoteSignalService? = null
    @Volatile internal var clientJob: Job? = null
    @Volatile internal var clientControlRestartJob: Job? = null
    @Volatile internal var clientSupervisor: CompletableJob? = null
    @Volatile internal var clientWorker: CoroutineScope? = null
    @Volatile internal var clientWake = RemoteReconnectSignal()
    @Volatile private var clientWorkRequested = true
    val clientWorkEnabled: Boolean get() = clientWorkRequested
    internal var clientAvailable = CompletableDeferred<RemoteSignalService>()
    internal val presenceQuery = RemotePresenceRefresh(
        scope, { mutableAccount.value }, { client }, { mutableClientControlGeneration.value }, ::listHostsLocked,
    )
    internal val credentials = RemoteAccountCredentials(vault, store, { api }, ::requireActive, ::rejectRole)
    internal val selectionGeneration = java.util.concurrent.atomic.AtomicLong(0)
    internal val selectionLock = Any()
    internal var pendingConnect: Deferred<RemoteRpcChannel>? = null
    internal val peers = AuthenticatedRemotePeers()
    private val historyPrefetch = RemoteHistoryPrefetchClient(context, vault, store)
    internal val sharedPrefetch = java.util.concurrent.atomic.AtomicReference<Job?>()
    private val historyPrefetchLease = RemoteHistoryPrefetchLease(selectionLock)
    val hasHistoryPrefetchLease: Boolean get() = historyPrefetchLease.isHeld
    fun cancelHistoryPrefetch() {
        sharedPrefetch.get()?.cancel()
        historyPrefetchLease.cancel()
    }
    fun currentHistoryPrefetchAccount(): RemoteActiveAccount? = vault.activeAccount()

    suspend fun withHistoryPrefetchClient(
        active: RemoteActiveAccount, hostId: String, network: RemotePrefetchNetwork,
        stillCurrent: () -> Boolean, read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
    ) = historyPrefetchLease.run(
        canAcquire = {
            !standbyActive.value && pendingConnect?.isCompleted != false && clientControlRestartJob == null &&
                peers.values.none { it.role == RemoteRole.CLIENT }
        },
        stillCurrent = stillCurrent,
        detach = {
            val closing = client
            closing?.stopTransportCreation()
            client = null
            if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
            closing to detachClientControlLocked()
        },
        onRelease = { mutableAccount.value?.let(::startClientWhenIdle) },
    ) { historyPrefetch.run(active, hostId, network, stillCurrent, read) }

    suspend fun login(origin: String, email: String, password: String): RemoteLoginResult =
        loginAuthorized(origin, vault.beginLoginAttempt()) { it.login(email, password) }
    suspend fun loginAccountToken(origin: String, token: String, loginAttemptId: String): RemoteLoginResult =
        loginAuthorized(origin, loginAttemptId) { it.accountFromToken(token) }
    private suspend fun loginAuthorized(origin: String, loginAttemptId: String, authorize: suspend (RemoteServerApi) -> RemoteAccountLogin): RemoteLoginResult {
        loginJob?.cancel()
        val operation = currentCoroutineContext()[Job]
        loginJob = operation
        return try {
            lifecycle.withLock {
                vault.requireLoginAttempt(loginAttemptId)
                cancelPrefetchAndRevokeLocal()
                val identities = installationIdentities()
                val server = server(origin)
                val epoch = vault.revokeActive()
                val login = authorize(server)
                ensureActiveAuthorization(epoch)
                val result = vault.credentialTransaction {
                    ensureActiveAuthorization(epoch)
                    RemoteLoginCoordinator(store, server).registerClient(server.origin, login.accountId, login.token, identities.client)
                }
                currentCoroutineContext().ensureActive()
                ensureActiveAuthorization(epoch)
                if (result.client.state == RemoteRoleRegistrationState.REGISTERED) {
                    val active = vault.activate(server.origin, login.accountId, epoch, loginAttemptId)
                    api = server
                    mutableAccount.value = active
                    startClientRole(active, null)
                }
                result
            }
        } finally {
            vault.cancelLoginAttempt(loginAttemptId)
            if (loginJob === operation) loginJob = null
        }
    }
    /** 配对只导入手机 Client，不额外申请账号级注册。 */
    suspend fun importPairing(value: RemotePairingImport) {
        loginJob?.cancel()
        val operation = currentCoroutineContext()[Job]
        loginJob = operation
        try {
            lifecycle.withLock {
                val server = server(RemoteServerApi.DEFAULT_ORIGIN)
                val clientScope = RemoteIdentityScope(server.origin, value.accountId, RemoteRole.CLIENT)
                val active = vault.activeAccount()
                // 保存成功后的进程退出可能留下临时配对票据。恢复时保留已续期凭据，不重复覆盖。
                if (active?.origin == server.origin && active.accountId == value.accountId) {
                    check(active.loginAttemptId == value.loginAttemptId) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
                    val existing = store.load(clientScope)
                    check(existing?.identity?.sameIdentity(value.credential.identity) == true) { "PAIRING_DEVICE_CONFLICT" }
                    value.credential.peers.forEach { expected ->
                        check(existing.peers.any { it.peerDeviceId == expected.peerDeviceId && it.matches(expected.publicKey) }) { "REMOTE_PEER_PIN_MISMATCH" }
                    }
                    api = server; mutableAccount.value = active; mutableState.value = RemoteAccountConnectionState.READY
                    startClientWhenIdle(active)
                    return@withLock
                }
                vault.requireLoginAttempt(value.loginAttemptId)
                vault.requireEpoch(value.epoch)
                cancelPrefetchAndRevokeLocal()
                val epoch = vault.authorizationEpoch()
                vault.credentialTransaction {
                    ensureActiveAuthorization(epoch)
                    // 配对授权不能复用旧的账号级 Host 记录；恢复后仍只具有本次 Client 权限。
                    store.clear(RemoteIdentityScope(server.origin, value.accountId, RemoteRole.HOST))
                    store.save(clientScope, value.credential)
                    currentCoroutineContext().ensureActive()
                    ensureActiveAuthorization(epoch)
                    val saved = vault.activate(server.origin, value.accountId, epoch, value.loginAttemptId)
                    api = server; mutableAccount.value = saved; mutableState.value = RemoteAccountConnectionState.READY
                }
                startClientWhenIdle(mutableAccount.value ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED"))
            }
        } finally { if (loginJob === operation) loginJob = null }
    }
    private fun ensureActiveAuthorization(epoch: Long) { vault.requireEpoch(epoch) }
    private fun installationIdentities(): RemoteInstallationIdentities {
        installation.existingIdentities()?.let { return it }
        val active = vault.activeAccount()
        return installation.loadOrCreate(
            active?.let { store.load(RemoteIdentityScope(it.origin, it.accountId, RemoteRole.CLIENT))?.identity },
            active?.let { store.load(RemoteIdentityScope(it.origin, it.accountId, RemoteRole.HOST))?.identity },
        )
    }
    /** 同步检查本机凭据信封中是否存在未被撤销的活动账号（纯本地校验，不访问网络）。 */
    fun peekRestorableAccount(): RemoteActiveAccount? =
        mutableAccount.value ?: runCatching { vault.activeAccount() }.getOrNull()

    suspend fun restore(): RemoteActiveAccount? = lifecycle.withLock {
        mutableAccount.value ?: vault.activeAccount()?.let { restoreLocked(it) }
    }

    private suspend fun restoreLocked(active: RemoteActiveAccount): RemoteActiveAccount? {
        // 终态文件暂不可读时交由冷启动重试，不能把一次读取失败缓存成永久撤权。
        val failures = vault.roleFailures(active)
        val client = store.readStoredRole(active, RemoteRole.CLIENT)
        if (client.first == null && client.second == null && failures.clientDenial == null) return null
        val restoredServer = prepareRestoredServer(active, client)
        val error = clientRoleError(failures, client)
        // 临时锁定 Client 时继续保留用户许可，实际服务接管仍须读取真实角色凭据。
        val standbyEnabled = error == null && hostStandbyPolicy.readStoredStandbyGrant(active)
        val operation = currentCoroutineContext()
        synchronized(selectionLock) {
            operation.ensureActive()
            vault.requireCurrent(active)
            operation.ensureActive()
            api = restoredServer
            // 观察账号的前台可以立即刷新。先完成授权状态发布，避免旧状态触发错误连接或半恢复。
            publishClientRole(active, error, standbyEnabled)
            mutableAccount.value = active
            if (error == null && mutableAccount.value == active) startClientWhenIdle(active, authorizationVerified = true)
        }
        return active
    }

    private fun prepareRestoredServer(active: RemoteActiveAccount, client: Pair<RemoteRoleCredential?, String?>): RemoteServerApi {
        if (installation.existingIdentities() == null) {
            client.second?.let { throw RemoteRpcException(it) }
            val legacyHost = store.readStoredRole(active, RemoteRole.HOST).first?.identity
            installation.loadOrCreate(client.first?.identity, legacyHost)
        }
        return server(active.origin)
    }

    /** 服务在提交前台通知后复用同一 Client。此处不创建工作台或恢复会话。 */
    suspend fun restoreForStandby(): RemoteActiveAccount? = lifecycle.withLock {
        if (mutableClientFailure.value != null) return@withLock null
        val active = vault.activeAccount() ?: return@withLock null
        val current = mutableAccount.value
        if (current != null && current != active) return@withLock null
        val credential = hostStandbyPolicy.readStoredStandby(active) ?: return@withLock null
        val restoredServer = if (current == null) prepareRestoredServer(active, credential to null) else null
        val operation = currentCoroutineContext()
        synchronized(selectionLock) {
            operation.ensureActive()
            // Client 收到撤权和服务接管按同一把锁发布，已撤权的 Client 不能恢复待命。
            if (!canPublishStandby(current)) return@synchronized null
            vault.requireCurrent(active)
            operation.ensureActive()
            if (restoredServer != null) {
                api = restoredServer
                // 前台看到新账号时可以立即请求刷新，先就绪可避免覆盖已推进的连接阶段。
                mutableState.value = RemoteAccountConnectionState.READY
                mutableAccount.value = active
            }
            publishRestoredStandby(active)
        }
    }

    /** 账号和待命订阅均可同步重入，激活服务前后都核对内存中的角色终态。调用方持有选择锁。 */
    private fun publishRestoredStandby(active: RemoteActiveAccount): RemoteActiveAccount? {
        if (!canPublishStandby(active)) return null
        hostStandbyPolicy.publish(true)
        hostStandbyPolicy.serviceRunning(true)
        if (!canPublishStandby(active)) return null
        startClientWhenIdle(active, authorizationVerified = true)
        return active.takeIf(::canPublishStandby)
    }

    private fun canPublishStandby(expected: RemoteActiveAccount?) =
        mutableClientFailure.value == null && mutableAccount.value == expected

    fun canRestoreHostStandby(): Boolean = hostStandbyPolicy.canRestore()

    suspend fun setHostStandbyEnabled(active: RemoteActiveAccount, enabled: Boolean): Boolean = lifecycle.withLock {
        if (mutableAccount.value != active || !hostStandbyPolicy.save(active, enabled)) return@withLock false
        hostStandbyPolicy.publish(enabled)
        true
    }

    fun stopHostStandby() = hostStandbyPolicy.serviceRunning(false)

    /** 后台不能仅凭缓存目录授权。配对或先前连接必须已经固定了该电脑的身份。 */
    fun hasTrustedHost(active: RemoteActiveAccount, hostId: String): Boolean {
        requireActive(active)
        val scope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT)
        val client = store.load(scope) ?: return false
        return client.peers.any { it.peerRole == RemoteRole.HOST && it.peerDeviceId.value == hostId }
    }

    suspend fun listHosts(): List<RemoteHostDevice> = presenceQuery.list(current())

    private suspend fun listHostsLocked(active: RemoteActiveAccount, canPublish: () -> Boolean): List<RemoteHostDevice>? {
        requireActive(active)
        if (mutableClientFailure.value != null) return emptyList()
        val localHost = store.readStoredRole(active, RemoteRole.HOST).first?.identity?.deviceId?.value
        val installationHost = installation.existingIdentities()?.legacyHost?.deviceId?.value
        val previous = mutableHosts.value.associateBy(RemoteHostDevice::deviceId)
        val devices = try {
            credentials.read(active, RemoteRole.CLIENT, canPublish) { server, token -> server.listHosts(token, previous) }
                .filter { it.deviceId != localHost && it.deviceId != installationHost }
        } catch (failure: RemoteRpcException) {
            if (!canPublish()) return null
            throw failure
        }
        return synchronized(selectionLock) {
            requireActive(active)
            when {
                !canPublish() -> null
                mutableClientFailure.value != null -> emptyList()
                else -> devices.also { mutableHosts.value = it }
            }
        }
    }
    suspend fun connect(hostDeviceId: String): RemoteRpcChannel {
        val active = current()
        val selection: Long
        val operation: Deferred<RemoteRpcChannel>
        synchronized(selectionLock) {
            requireActive(active)
            if (!clientWorkEnabled) throw RemoteRpcException("CLIENT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            cancelHistoryPrefetch()
            selection = selectionGeneration.incrementAndGet()
            pendingConnect?.cancel()
            client?.cancelPendingSelection()
            if (client?.connected != true && clientAvailable.isCompleted && mutableClientFailure.value == null) {
                clientAvailable = CompletableDeferred()
            }
            operation = scope.async(start = CoroutineStart.LAZY) { connectSelected(active, hostDeviceId, selection) }
            pendingConnect = operation
            operation.start()
        }
        return try { operation.await() } finally {
            synchronized(selectionLock) { if (pendingConnect === operation) pendingConnect = null }
            if (!currentCoroutineContext().isActive) operation.cancel()
        }
    }
    private fun requireSelection(active: RemoteActiveAccount, selection: Long) {
        requireActive(active)
        if (selectionGeneration.get() != selection) throw RemoteRpcException("CONNECTION_REPLACED", RemoteDeliveryOutcome.NOT_SENT)
    }
    private suspend fun connectSelected(active: RemoteActiveAccount, hostDeviceId: String, selection: Long): RemoteRpcChannel {
        currentCoroutineContext().ensureActive(); requireSelection(active, selection)
        val peer = credentials.authorize(active, RemoteRole.CLIENT, hostDeviceId, RemoteRole.HOST)
        currentCoroutineContext().ensureActive(); requireSelection(active, selection)
        val service = withTimeout(30_000) {
            synchronized(selectionLock) { requireSelection(active, selection); clientAvailable }.await()
        }
        currentCoroutineContext().ensureActive(); requireSelection(active, selection)
        return connectAuthorizedClientTunnel(peer, service, { requireSelection(active, selection) }, ::peerClosed)
    }
    internal fun peerClosed(connection: RemoteRpcConnectionScope, code: String) {
        peers.remove(connection)
        mutableDataConnectionClosures.tryEmit(clientTunnelClosure(connection, code))
    }
    fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer = peers.requireCurrent(connectionId)
    suspend fun logout() {
        loginJob?.cancel(); loginJob = null
        lifecycle.withLock { cancelPrefetchAndRevokeLocal() }
    }
    private fun cancelPrefetchAndRevokeLocal() {
        cancelHistoryPrefetch()
        revokeLocal()
    }

    private fun shouldRefreshClientControl(active: RemoteActiveAccount) =
        clientWorkEnabled && clientControlRestartJob == null && !hasHistoryPrefetchLease &&
            mutableAccount.value == active && mutableClientFailure.value == null

    /** 工作台和待命均空闲后才退役 Client，保留账号与本地历史。 */
    fun setClientWorkEnabled(enabled: Boolean) {
        val retiring = synchronized(selectionLock) {
            if (clientWorkRequested == enabled) return
            clientWorkRequested = enabled
            val active = mutableAccount.value ?: return
            if (enabled) {
                if (shouldRefreshClientControl(active)) startClientWhenIdle(active)
                return
            }
            if (hasHistoryPrefetchLease || clientControlRestartJob != null || clientSupervisor == null) return
            retireClientControlLocked(active, ClientControlRetirement.IDLE)
        }
        retiring.start()
    }

    fun refreshControlConnection() {
        val active = mutableAccount.value ?: return
        var refreshClient = false
        synchronized(selectionLock) {
            if (mutableAccount.value != active) return
            if (shouldRefreshClientControl(active)) {
                val job = clientJob
                if (job == null || !job.isActive) startClientWhenIdle(active)
                refreshClient = true
            }
        }
        if (refreshClient) wakeClientReconnect(forceImmediate = false)
        if (refreshClient) client?.let { presenceQuery.request(active, it, explicit = true) }
    }

    /** 手动刷新结束现有连接代次，由新的 Client 控制连接统一恢复。 */
    fun forceClientControlReconnect() {
        val restart = synchronized(selectionLock) {
            val active = mutableAccount.value ?: return
            if (!clientWorkEnabled || mutableClientFailure.value != null ||
                clientControlRestartJob != null) return
            if (hasHistoryPrefetchLease) return cancelHistoryPrefetch()
            retireClientControlLocked(active, ClientControlRetirement.FORCED)
        }
        restart.start()
    }

    private fun retireClientControlLocked(active: RemoteActiveAccount, reason: ClientControlRetirement): Job {
        val closing = client
        val job = scope.retireClientControl(closing, clientSupervisor, reason) { retired, canRestart ->
            synchronized(selectionLock) {
                if (clientControlRestartJob !== retired) return@synchronized
                clientControlRestartJob = null
                if (canRestart && mutableAccount.value == active) startClientWhenIdle(active)
            }
        }
        // 通道先失去建连资格，前台回到同一账号时等待旧连接清理完毕。
        clientControlRestartJob = job
        closing?.stopTransportCreation()
        selectionGeneration.incrementAndGet()
        val previousAvailability = clientAvailable
        clientAvailable = CompletableDeferred()
        client = null
        detachClientControlLocked()
        mutableState.value = reason.phase
        previousAvailability.completeExceptionally(RemoteRpcException(reason.requestCode, RemoteDeliveryOutcome.NOT_SENT))
        return job
    }
}
