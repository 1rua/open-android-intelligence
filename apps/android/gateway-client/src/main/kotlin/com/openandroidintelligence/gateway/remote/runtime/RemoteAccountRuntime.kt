package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault.Companion.RETRYABLE_HOST_REGISTRATION_ERRORS
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/** 单活动账号的生产入口；界面选择与聊天状态留给各自领域，不从旧 Core 凭据恢复。 */
class RemoteAccountRuntime(
    internal val context: Context,
    internal val scope: CoroutineScope,
    internal val hostHandler: RemoteRpcHostHandler? = null,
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
    internal val pushClient = RemotePushClientConnection(context, vault, store, ::server)
    internal val lifecycle = Mutex()
    internal val mutableHostStandby = MutableStateFlow(false)
    val hostStandby = mutableHostStandby.asStateFlow()
    val hostStandbyEnabled get() = hostStandbyPolicy.enabled
    internal val mutableHostState = MutableStateFlow(RemoteHostConnectionState.STOPPED)
    val hostState: StateFlow<RemoteHostConnectionState> = mutableHostState
    internal val mutableHostFailure = MutableStateFlow<RemoteHostFailure?>(null)
    val hostFailure = mutableHostFailure.asStateFlow()
    @Volatile private var loginJob: Job? = null
    @Volatile internal var hostRegistrationRecoveryJob: Job? = null
    @Volatile internal var hostRegistrationRecoveryEpoch: RemoteActiveAccount? = null
    internal var api: RemoteServerApi? = null
    internal var host: RemoteHostControl? = null
    @Volatile internal var client: RemoteSignalService? = null
    @Volatile internal var clientJob: Job? = null
    @Volatile internal var clientControlRestartJob: Job? = null
    @Volatile internal var clientSupervisor: CompletableJob? = null
    @Volatile internal var clientWorker: CoroutineScope? = null
    @Volatile internal var clientWake = RemoteReconnectSignal()
    @Volatile internal var standbyAwaitingForeground: RemoteActiveAccount? = null
    @Volatile private var clientWorkRequested = true
    val clientWorkEnabled: Boolean get() = clientWorkRequested
    internal var clientAvailable = CompletableDeferred<RemoteSignalService>()
    internal val hostRegistrationWake = Channel<Unit>(Channel.CONFLATED)
    internal val presenceQuery = RemotePresenceRefresh(
        scope, { mutableAccount.value }, { client }, { mutableClientControlGeneration.value }, ::listHostsLocked,
    )
    internal val credentials = RemoteAccountCredentials(vault, store, { api }, ::requireActive, ::rejectRole)
    internal val selectionGeneration = java.util.concurrent.atomic.AtomicLong(0)
    internal val selectionLock = Any()
    internal var pendingConnect: Deferred<RemoteRpcChannel>? = null
    internal val peers = AuthenticatedRemotePeers()
    private val historyPrefetch = RemoteHistoryPrefetchClient(context, vault, store)
    private val historyPrefetchLease = RemoteHistoryPrefetchLease(selectionLock)
    val hasHistoryPrefetchLease: Boolean get() = historyPrefetchLease.isHeld
    fun cancelHistoryPrefetch() = historyPrefetchLease.cancel()
    fun currentHistoryPrefetchAccount(): RemoteActiveAccount? = vault.activeAccount()

    suspend fun withHistoryPrefetchClient(
        active: RemoteActiveAccount, hostId: String, network: RemotePrefetchNetwork,
        stillCurrent: () -> Boolean, read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
    ) = historyPrefetchLease.run(
        canAcquire = {
            pendingConnect?.isCompleted != false && clientControlRestartJob == null &&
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
        onRelease = { mutableAccount.value?.takeUnless { it == standbyAwaitingForeground }?.let(::startClientWhenIdle) },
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
                    val recovery = installation.reauthorizeHost(identities, vault, epoch, loginAttemptId)
                    RemoteLoginCoordinator(store, server).registerRoles(server.origin, login.accountId, login.token,
                        identities.client, identities.host, recovery)
                }
                currentCoroutineContext().ensureActive()
                ensureActiveAuthorization(epoch)
                if (result.client.state == RemoteRoleRegistrationState.REGISTERED || result.host.state == RemoteRoleRegistrationState.REGISTERED) {
                    val active = vault.activate(server.origin, login.accountId, epoch, loginAttemptId,
                        result.client.errorCode, result.host.errorCode)
                    api = server; mutableAccount.value = active
                    startClientRole(active, result.client.errorCode)
                    if (result.host.state == RemoteRoleRegistrationState.REGISTERED) {
                        android.util.Log.i(RemoteHostControl.TAG, "REGISTERED")
                        startHost(active, server)
                    }
                }
                if (result.host.state == RemoteRoleRegistrationState.FAILED) {
                    publishHost(RemoteHostConnectionState.FAILED, RemoteHostFailure(RemoteHostFailureStage.REGISTRATION,
                        result.host.errorCode ?: "REMOTE_ROLE_REGISTRATION_FAILED"))
                    if (result.client.state == RemoteRoleRegistrationState.REGISTERED &&
                        result.host.errorCode in RETRYABLE_HOST_REGISTRATION_ERRORS) {
                        mutableAccount.value?.let(::scheduleHostRegistrationRecovery)
                    }
                }
                result
            }
        } finally {
            vault.cancelLoginAttempt(loginAttemptId)
            if (loginJob === operation) loginJob = null
        }
    }
    /** 配对只导入手机 Client；不请求上游禁止的账号级注册，也不派生虚拟 Host。 */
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
                    mutableHostState.value = RemoteHostConnectionState.STOPPED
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
        val current = mutableAccount.value
        if (current != null) {
            resumeForegroundClient(current)
            return@withLock current
        }
        val active = vault.activeAccount() ?: return@withLock null
        val server = server(active.origin)
        val failures = vault.roleFailures(active)
        val client = store.readStoredRole(active, RemoteRole.CLIENT)
        val hostReceipt = store.readStoredRole(active, RemoteRole.HOST)
        val hostCredential = hostReceipt.first
        if (client.first == null && hostCredential == null && client.second == null && hostReceipt.second == null) { vault.revokeActive(); return@withLock null }
        if (installation.existingIdentities() == null) {
            // 升级时必须保住两个旧身份，无法解密的旧角色不可被新密钥替换。
            (client.second ?: hostReceipt.second)?.let { throw RemoteRpcException(it) }
            installation.loadOrCreate(client.first?.identity, hostCredential?.identity)
        }
        currentCoroutineContext().ensureActive()
        vault.requireCurrent(active)
        api = server; mutableAccount.value = active
        val clientError = clientRoleError(failures, client)
        startClientRole(active, clientError)
        restoreHostRole(active, server, failures, hostReceipt, clientError)
        active
    }

    private fun resumeForegroundClient(current: RemoteActiveAccount) {
        // 待命恢复只启动 Host；普通前台恢复在这里补齐尚未启动的 Client。
        if (standbyAwaitingForeground == current && mutableClientFailure.value == null) {
            val failures = vault.roleFailures(current)
            val client = store.readStoredRole(current, RemoteRole.CLIENT)
            val clientError = clientRoleError(failures, client)
            startClientRole(current, clientError)
            standbyAwaitingForeground = null
        }
    }

    /**
     * 开机、覆盖安装和系统服务重建只核对并恢复 Host 角色，不触发 Client 普通冷启动。
     * 这里必须在启动 Host 前完成本地授权与角色终态检查，避免后台流程进入 UI 恢复链路。
     */
    suspend fun restoreForStandby(): RemoteActiveAccount? = lifecycle.withLock {
        val active = vault.activeAccount() ?: return@withLock null
        if (!hostStandbyPolicy.hasStoredStandby(active)) return@withLock null
        mutableAccount.value?.let { current ->
            if (current != active) return@withLock null
            hostStandbyPolicy.serviceActive = true
            api?.let { startHost(current, it) }
            return@withLock current
        }
        if (!hostStandbyPolicy.ensureInstallation(active, installation)) return@withLock null
        currentCoroutineContext().ensureActive()
        vault.requireCurrent(active)
        val server = server(active.origin)
        // 账号可被网络监听器看到前，先限定这次后台恢复只运行 Host。
        standbyAwaitingForeground = active
        api = server
        hostStandbyPolicy.serviceActive = true
        mutableClientFailure.value = null
        mutableState.value = RemoteAccountConnectionState.DISCONNECTED
        mutableAccount.value = active
        startHost(active, server)
        active
    }

    fun canRestoreHostStandby(): Boolean = hostStandbyPolicy.canRestore()

    suspend fun setHostStandbyEnabled(active: RemoteActiveAccount, enabled: Boolean): Boolean = lifecycle.withLock {
        if (mutableAccount.value != active || !hostStandbyPolicy.save(active, enabled)) return@withLock false
        hostStandbyPolicy.publish(active.takeIf { enabled })
        refreshHostWork()
        true
    }

    fun setHostForegroundVisible(visible: Boolean) {
        if (hostStandbyPolicy.foregroundVisible == visible) return
        hostStandbyPolicy.foregroundVisible = visible
        refreshHostWork()
    }

    fun stopHostStandby() {
        hostStandbyPolicy.serviceActive = false
        refreshHostWork()
    }

    suspend fun listHosts(): List<RemoteHostDevice> = presenceQuery.list(current())

    private suspend fun listHostsLocked(active: RemoteActiveAccount, canPublish: () -> Boolean): List<RemoteHostDevice>? {
        requireActive(active)
        if (mutableClientFailure.value != null) return emptyList()
        val localHost = store.readStoredRole(active, RemoteRole.HOST).first?.identity?.deviceId?.value
        val installationHost = installation.loadOrCreate().host.deviceId.value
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
    suspend fun <T> withPushHost(account: RemoteActiveAccount, hostId: String, action: suspend (RemotePushPeerChannel) -> T): T =
        pushClient.withHost(account, hostId, action)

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
        runCatching { hostHandler?.connectionClosed(connection) }.onFailure { failure ->
            failure.rethrowRemoteFatalOrCancellation()
            android.util.Log.w(RemoteHostControl.TAG, "PEER_CLEANUP_FAILED")
        }
    }
    fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer = peers.requireCurrent(connectionId)
    suspend fun logout() {
        loginJob?.cancel(); loginJob = null
        hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
        lifecycle.withLock { cancelPrefetchAndRevokeLocal() }
    }
    private fun cancelPrefetchAndRevokeLocal() {
        cancelHistoryPrefetch()
        revokeLocal()
    }

    private fun shouldRefreshClientControl(active: RemoteActiveAccount) =
        clientWorkEnabled && clientControlRestartJob == null && !hasHistoryPrefetchLease &&
            standbyAwaitingForeground != active && mutableClientFailure.value == null

    /** 空闲休眠只退役当前聊天 Client。账号、被控角色和专用短连接继续独立管理。 */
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
        scheduleHostRegistrationRecovery(active)
        var refreshClient = false
        synchronized(selectionLock) {
            if (mutableAccount.value != active) return
            if (mutableHostState.value == RemoteHostConnectionState.FAILED) host?.wake()
            // 只有同一账号仍停留在 Host-only 待命时才阻断 Client；普通账号即使旧 job
            // 已清空，也继续允许网络恢复重新启动 Client。
            if (shouldRefreshClientControl(active)) {
                val job = clientJob
                if (job == null || !job.isActive) startClientWhenIdle(active)
                refreshClient = true
            }
        }
        if (refreshClient) wakeClientReconnect(forceImmediate = false)
        if (refreshClient) client?.let { presenceQuery.request(active, it, explicit = true) }
    }

    /** 手动刷新只重启 Client 控制角色；Virtual Host 继续独立在线，避免影响远端控机。 */
    fun forceClientControlReconnect() {
        val restart = synchronized(selectionLock) {
            val active = mutableAccount.value ?: return
            if (!clientWorkEnabled || mutableClientFailure.value != null ||
                standbyAwaitingForeground == active || clientControlRestartJob != null) return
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
