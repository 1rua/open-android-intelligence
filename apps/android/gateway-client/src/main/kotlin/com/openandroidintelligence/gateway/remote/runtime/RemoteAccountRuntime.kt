package com.openandroidintelligence.gateway.remote.runtime

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.*
import com.openandroidintelligence.gateway.remote.authproduction.*
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault.Companion.RETRYABLE_HOST_REGISTRATION_ERRORS
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import java.util.concurrent.ConcurrentHashMap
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
    private val context: Context,
    private val scope: CoroutineScope,
    private val hostHandler: RemoteRpcHostHandler? = null,
    private val vault: RemoteCredentialVault = RemoteCredentialVault(context),
    private val protector: RemoteIdentityProtector = AndroidRemoteIdentityProtector(),
    private val apiFactory: ((String) -> RemoteServerApi)? = null,
    private val reconnectPolicy: RemoteReconnectPolicy = RemoteReconnectPolicy(),
    private val reconnectRandom: () -> Double = { Random.nextDouble() },
) {
    private val installation = vault.installationIdentityStore { RemoteInstallationIdentityStore.defaultDeviceName(context) }
    private fun server(origin: String) = apiFactory?.invoke(origin) ?: RemoteServerApi(origin, deviceNameProvider = installation::deviceName)
    private val mutableAccount = MutableStateFlow<RemoteActiveAccount?>(null)
    val account: StateFlow<RemoteActiveAccount?> = mutableAccount
    private val mutableState = MutableStateFlow(RemoteAccountConnectionState.SIGNED_OUT)
    val state: StateFlow<RemoteAccountConnectionState> = mutableState
    private val mutableHosts = MutableStateFlow<List<RemoteHostDevice>>(emptyList())
    private val mutableClientFailure = MutableStateFlow<RemoteClientFailure?>(null)
    val clientFailureSnapshot: StateFlow<RemoteClientFailure?> = mutableClientFailure.asStateFlow()
    val hosts: StateFlow<List<RemoteHostDevice>> = mutableHosts.asStateFlow()
    private val mutableClientControlGeneration = MutableStateFlow(0L)
    val clientControlGeneration: StateFlow<Long> = mutableClientControlGeneration.asStateFlow()
    private val mutableDataConnectionClosures = MutableSharedFlow<RemoteDataConnectionClosure>(
        extraBufferCapacity = 16,
        replay = 1,
    )
    val dataConnectionClosures = mutableDataConnectionClosures.asSharedFlow()
    private val store = RemoteIdentityStore(vault, protector)
    private val hostStandbyPolicy = RemoteHostStandbyPolicy(vault, store)
    private val pushClient = RemotePushClientConnection(context, vault, store, ::server)
    private val lifecycle = Mutex()
    private val mutableHostStandby = MutableStateFlow(false)
    val hostStandby = mutableHostStandby.asStateFlow()
    val hostStandbyEnabled get() = hostStandbyPolicy.enabled
    private val mutableHostState = MutableStateFlow(RemoteHostConnectionState.STOPPED)
    val hostState: StateFlow<RemoteHostConnectionState> = mutableHostState
    private val mutableHostFailure = MutableStateFlow<RemoteHostFailure?>(null)
    val hostFailure = mutableHostFailure.asStateFlow()
    @Volatile private var loginJob: Job? = null
    @Volatile private var hostRegistrationRecoveryJob: Job? = null
    @Volatile private var hostRegistrationRecoveryEpoch: RemoteActiveAccount? = null
    private var api: RemoteServerApi? = null
    private var host: RemoteHostControl? = null
    @Volatile private var client: RemoteSignalService? = null
    @Volatile private var clientJob: Job? = null
    @Volatile private var clientControlRestartJob: Job? = null
    @Volatile private var clientSupervisor: CompletableJob? = null
    @Volatile private var clientWorker: CoroutineScope? = null
    @Volatile private var clientWake = RemoteReconnectSignal()
    @Volatile private var standbyAwaitingForeground: RemoteActiveAccount? = null
    @Volatile private var clientWorkRequested = true
    val clientWorkEnabled: Boolean get() = clientWorkRequested
    private var clientAvailable = CompletableDeferred<RemoteSignalService>()
    private val hostRegistrationWake = Channel<Unit>(Channel.CONFLATED)
    private val presenceQuery = RemotePresenceRefresh(
        scope, { mutableAccount.value }, { client }, { mutableClientControlGeneration.value }, ::listHostsLocked,
    )
    private val credentials = RemoteAccountCredentials(vault, store, { api }, ::requireActive, ::rejectRole)
    private val selectionGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private val selectionLock = Any()
    private var pendingConnect: Deferred<RemoteRpcChannel>? = null
    private val peers = ConcurrentHashMap<String, AuthenticatedRemotePeer>()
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
            // 待命恢复只启动 Host；普通前台恢复在这里补齐尚未启动的 Client。
            if (standbyAwaitingForeground == current && mutableClientFailure.value == null) {
                val failures = vault.roleFailures(current)
                val client = store.readStoredRole(current, RemoteRole.CLIENT)
                val clientError = clientRoleError(failures, client)
                startClientRole(current, clientError)
                standbyAwaitingForeground = null
            }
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
        // 旧 Host 记录与本次待补注册不能共存：先持久终止，等待显式重新登录或后续迁移切片。
        val oldHostRegistration = hostCredential != null && failures.hostStop == null &&
            failures.hostRegistration in RETRYABLE_HOST_REGISTRATION_ERRORS
        if (oldHostRegistration) {
            val failure = RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, OLD_HOST_REGISTRATION_CONFLICT)
            try { vault.stopHostUntilLogin(active, failure) }
            catch (_: Exception) { failClosedActive(active); return@withLock active }
        }
        when {
            oldHostRegistration -> publishHost(RemoteHostConnectionState.FAILED,
                RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, OLD_HOST_REGISTRATION_CONFLICT))
            failures.hostStop != null -> publishHost(RemoteHostConnectionState.FAILED, failures.hostStop)
            hostCredential != null || hostReceipt.second == "REMOTE_IDENTITY_LOCKED" -> startHost(active, server)
            hostReceipt.second != null -> publishHost(RemoteHostConnectionState.FAILED,
                RemoteHostFailure(RemoteHostFailureStage.CREDENTIAL, requireNotNull(hostReceipt.second)))
            failures.hostRegistration != null -> publishHost(RemoteHostConnectionState.FAILED,
                RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, failures.hostRegistration))
        }
        if (hostCredential == null && hostReceipt.second == null && failures.hostStop == null &&
            failures.hostRegistration in RETRYABLE_HOST_REGISTRATION_ERRORS && clientError == null) scheduleHostRegistrationRecovery(active)
        active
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

    private fun refreshHostWork() {
        scope.launch {
            lifecycle.withLock {
                val active = mutableAccount.value ?: return@withLock
                if (hostStandbyPolicy.mayRun(active)) {
                    if (hostStandbyPolicy.hasHostRole(active)) api?.let { startHost(active, it) }
                } else stopIdleHost(active)
            }
        }
    }

    private fun startClientRole(active: RemoteActiveAccount, error: String?) = synchronized(selectionLock) {
        requireActive(active)
        mutableClientFailure.value = error?.let { RemoteClientFailure(active, it) }
        if (error != null) android.util.Log.w("RemoteAccountRuntime", "CLIENT_UNAVAILABLE $error")
        mutableState.value = if (error == null) RemoteAccountConnectionState.READY else RemoteAccountConnectionState.DISCONNECTED
        if (error == null) startClientWhenIdle(active)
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
    private fun peerClosed(connection: RemoteRpcConnectionScope, code: String) {
        peers.computeIfPresent(connection.connectionId) { _, peer -> peer.takeUnless { it.scope == connection } }
        mutableDataConnectionClosures.tryEmit(clientTunnelClosure(connection, code))
        runCatching { hostHandler?.connectionClosed(connection) }.onFailure { failure ->
            failure.rethrowRemoteFatalOrCancellation()
            android.util.Log.w(RemoteHostControl.TAG, "PEER_CLEANUP_FAILED")
        }
    }
    fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer = peers[connectionId] ?: throw RemoteRpcException("CONNECTION_BINDING_MISMATCH")
    suspend fun logout() {
        loginJob?.cancel(); loginJob = null
        hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
        lifecycle.withLock { cancelPrefetchAndRevokeLocal() }
    }
    private fun cancelPrefetchAndRevokeLocal() {
        cancelHistoryPrefetch()
        revokeLocal()
    }

    private fun revokeLocal() {
        pushClient.cancel()
        var old = mutableAccount.value
        val closingHost = synchronized(selectionLock) {
            hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
            standbyAwaitingForeground = null
            selectionGeneration.incrementAndGet(); pendingConnect?.cancel(); pendingConnect = null
            resetHostStandby()
            mutableAccount.value = null
            mutableClientFailure.value = null
            mutableState.value = RemoteAccountConnectionState.DISCONNECTED
            publishHost(RemoteHostConnectionState.STOPPED, null)
            host.also { host = null }
        }
        val closingClient = synchronized(selectionLock) {
            val closingSupervisor = detachClientControlLocked()
            clientAvailable.completeExceptionally(RemoteRpcException("CLIENT_CLOSED"))
            clientAvailable = CompletableDeferred()
            client.also { client = null } to closingSupervisor
        }
        mutableHosts.value = emptyList()
        val closingPeers = peers.values.toList()
        api = null
        var revocationFailed = false
        var cleanupFailed = false
        var identityPreserved = false
        try {
            // 冷启动尚未 restore 时仍须清理磁盘活动账号，并先保住升级前唯一的安装密钥。
            if (old == null) old = vault.activeAccount()
            old?.takeIf { installation.existingIdentities() == null }?.let { active ->
                installation.loadOrCreate(
                    store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT))?.identity,
                    store.load(RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST))?.identity,
                )
            }
            identityPreserved = true
        } catch (_: Exception) { cleanupFailed = true }
        // 身份迁移失败也必须撤销账号、关闭连接；保留不可用旧材料，不能误删唯一密钥。
        try { vault.revokeActive() }
        catch (_: Exception) { revocationFailed = true }
        try {
            closeRemoteConnectionResources(
                { closingHost?.stop(); Unit },
                { closingClient?.first?.close(); Unit },
                { closingClient?.second?.cancel(); Unit },
                *closingPeers.map { peer -> { peerClosed(peer.scope, "CLIENT_CLOSED") } }.toTypedArray(),
                { if (!revocationFailed && identityPreserved) old?.let { store.clearAccount(it.origin, it.accountId) } },
            )
        } catch (_: Exception) { cleanupFailed = true }
        if (revocationFailed || cleanupFailed) throw RemoteRpcException("REMOTE_LOGOUT_INCOMPLETE")
        mutableState.value = RemoteAccountConnectionState.SIGNED_OUT
    }
    private fun startClientWhenIdle(active: RemoteActiveAccount) = synchronized(selectionLock) {
        if (clientWorkEnabled && !hasHistoryPrefetchLease) startClient(active)
    }
    /** 账号控制面与 Host 业务隧道分别拥有生命周期；登录后不等待选工作区才上线。 */
    private fun startClient(active: RemoteActiveAccount): Unit = synchronized(selectionLock) {
        if (clientJob?.isCompleted == false || mutableClientFailure.value != null) {
            return@synchronized
        }
        requireActive(active)
        val worker = clientWorker?.takeIf { clientSupervisor?.isActive == true } ?: run {
            val supervisor = SupervisorJob(scope.coroutineContext[Job])
            clientSupervisor = supervisor
            clientWake = RemoteReconnectSignal()
            CoroutineScope(scope.coroutineContext + supervisor).also { clientWorker = it }
        }
        val retiring = clientControlRestartJob
        val wake = clientWake
        val job = worker.launch(start = CoroutineStart.LAZY) {
            var retryAttempt = 0
            var rejectedToken: String? = null
            var refreshedAfterRejection = false
            val runningJob = coroutineContext.job
            fun ownsControl() = clientJob === runningJob && mutableAccount.value == active
            try {
                // 退役中重新登录也先等旧任务结束，休眠状态下禁止建立下一代连接。
                retiring?.join()
                while (isActive && ownsControl() && mutableClientFailure.value == null) {
                    var service: RemoteSignalService? = null
                    var usedToken: String? = null
                    var failureCode: String? = null
                    var refreshRejected = false
                    try {
                        val server = api ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
                        val credential = credentials.load(active, RemoteRole.CLIENT, rejectedToken)
                        usedToken = credential.tokens.accessToken
                        if (rejectedToken != null) refreshedAfterRejection = true
                        rejectedToken = null
                        val ended = CompletableDeferred<String>()
                        val requireCurrentControl = {
                            if (!ownsControl() || client !== service) throw RemoteRpcException("CLIENT_CLOSED")
                            requireActive(active)
                        }
                        val current = RemoteSignalService(context, worker, server,
                            RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT), credential,
                            requireCurrentControl, { id, role -> credentials.authorize(active, RemoteRole.CLIENT, id, role) },
                            onAuthenticatedPeer = { authenticated -> synchronized(selectionLock) {
                                requireCurrentControl(); peers[authenticated.scope.connectionId] = authenticated
                            } }, onPeerClosed = ::peerClosed,
                            onClosed = { ended.complete(it) },
                            onHeartbeat = { service?.let { source -> presenceQuery.request(active, source) } },
                            iceServers = { id -> credentials.read(active, RemoteRole.CLIENT) { api, token -> api.iceServers(token, id) } })
                        service = current
                        synchronized(selectionLock) {
                            if (!ownsControl()) return@launch
                            requireActive(active); client = current
                            mutableState.value = RemoteAccountConnectionState.CONNECTING
                        }
                        current.startClient()
                        val online = synchronized(selectionLock) {
                            requireCurrentControl()
                            if (!current.connected || mutableClientFailure.value != null) return@synchronized false
                            mutableState.value = RemoteAccountConnectionState.CONNECTED
                            if (!ownsControl()) return@synchronized false
                            clientAvailable.complete(current)
                            if (!ownsControl()) return@synchronized false
                            mutableClientControlGeneration.value += 1
                            true
                        }
                        if (online) {
                            android.util.Log.d("OAI-Remote-Client", "CONTROL_ONLINE")
                            retryAttempt = 0
                            wake.clear()
                            refreshedAfterRejection = false
                            presenceQuery.request(active, current)
                        }
                        // 握手确认后也可能立即被接管，是否重连由该连接的首次关闭原因决定。
                        failureCode = safeClientErrorCode(ended.await(), "TRANSPORT_CLOSED")
                        android.util.Log.d("OAI-Remote-Client", "CONTROL_CLOSED $failureCode")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        // 只重建认证与传输，绝不重放旧隧道上的业务写入。
                        failureCode = when (error) {
                            is RemoteIdentityLockedException -> "REMOTE_IDENTITY_LOCKED"
                            is RemoteIdentityCorruptedException -> "REMOTE_IDENTITY_CORRUPTED"
                            is RemoteRpcException -> safeClientErrorCode(error.code, "CONTROL_CONNECTION_FAILED")
                            else -> "CONTROL_CONNECTION_FAILED"
                        }
                    } finally {
                        withContext(NonCancellable) {
                            // 清理失败只记录固定分类，不能从 finally 逃逸并杀死重连循环。
                            runCatching { service?.closeAndAwaitCleanup() }.onFailure {
                                android.util.Log.w("RemoteAccountRuntime", "CLIENT_CONNECTION_CLEANUP_FAILED")
                            }
                            // 取消可能抢在 ended.await 恢复前到达，仍保留该 WS 已确定的服务端终态。
                            val code = service?.closeCode?.takeUnless { it == "CLIENT_CLOSED" }
                                ?.let { safeClientErrorCode(it, "TRANSPORT_CLOSED") } ?: failureCode
                            refreshRejected = code in clientReauthorizationCodes && !refreshedAfterRejection && usedToken != null
                            if (code != null && code in remoteTerminalControlCodes && !refreshRejected && mutableClientFailure.value == null) {
                                persistClientTerminal(active, code)
                            }
                            synchronized(selectionLock) {
                                if (ownsControl()) {
                                    if (client === service) client = null
                                    if (mutableClientFailure.value == null) {
                                        if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
                                        mutableState.value = RemoteAccountConnectionState.DISCONNECTED
                                    }
                                }
                            }
                        }
                    }
                    if (!ownsControl() || mutableClientFailure.value != null) return@launch
                    if (refreshRejected) rejectedToken = usedToken
                    wake.await(nextClientRetryDelay(retryAttempt++))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // 非预期循环异常仍由独立 supervisor 隔离；账号有效时重新拉起保持器。
                android.util.Log.e("RemoteAccountRuntime", "CLIENT_RECONNECT_LOOP_RECOVERED")
                synchronized(selectionLock) {
                    if (ownsControl() && mutableClientFailure.value == null) {
                        clientJob = null
                        startClientWhenIdle(active)
                    }
                }
            } finally {
                synchronized(selectionLock) {
                    if (clientJob === runningJob) clientJob = null
                }
            }
        }
        clientJob = job
        job.start()
        Unit
    }

    /** 带 ±20% 对称抖动的 1、2、4…30 秒退避；随机源可注入以保证测试确定性。 */
    private fun nextClientRetryDelay(attempt: Int): Long = reconnectPolicy.delayMs(attempt, reconnectRandom)

    private fun wakeClientReconnect(forceImmediate: Boolean) {
        if (forceImmediate || mutableState.value != RemoteAccountConnectionState.CONNECTED) {
            clientWake.wake()
        }
    }
    private fun persistClientTerminal(active: RemoteActiveAccount, code: String) {
        if (mutableAccount.value != active) return
        try {
            vault.stopClientUntilLogin(active, code)
            synchronized(selectionLock) {
                if (mutableAccount.value == active) {
                    mutableClientFailure.value = RemoteClientFailure(active, code)
                    mutableState.value = RemoteAccountConnectionState.DISCONNECTED
                    if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
                    clientAvailable.completeExceptionally(RemoteRpcException(code))
                }
            }
        } catch (_: Exception) {
            failClosedActive(active)
        }
    }
    /** 角色围栏与账号级撤销都不可写时，只能立即关闭两个角色，避免内存状态放开未持久化终态。 */
    private fun failClosedActive(active: RemoteActiveAccount) {
        runCatching { vault.failClosed(active) }
        var closingHost: RemoteHostControl? = null
        var closingClient: RemoteSignalService? = null
        var closingClientSupervisor: CompletableJob? = null
        var closingPeers: List<AuthenticatedRemotePeer> = emptyList()
        synchronized(selectionLock) {
            if (mutableAccount.value == active) {
                hostRegistrationRecoveryJob?.cancel(); hostRegistrationRecoveryJob = null; hostRegistrationRecoveryEpoch = null
                standbyAwaitingForeground = null
                selectionGeneration.incrementAndGet()
                pendingConnect?.cancel(); pendingConnect = null
                mutableAccount.value = null
                mutableClientFailure.value = RemoteClientFailure(active, "REMOTE_CREDENTIAL_PERSISTENCE_FAILED")
                mutableState.value = RemoteAccountConnectionState.SIGNED_OUT
                mutableHosts.value = emptyList()
                resetHostStandby()
                publishHost(RemoteHostConnectionState.FAILED,
                    RemoteHostFailure(RemoteHostFailureStage.CONTROL, "REMOTE_CREDENTIAL_PERSISTENCE_FAILED"))
                closingHost = host.also { host = null }
                closingClient = client.also { client = null }
                closingClientSupervisor = detachClientControlLocked()
                if (clientAvailable.isCompleted) clientAvailable = CompletableDeferred()
                clientAvailable.completeExceptionally(RemoteRpcException("REMOTE_CREDENTIAL_PERSISTENCE_FAILED"))
                closingPeers = peers.values.toList()
                api = null
            }
        }
        runCatching {
            closeRemoteConnectionResources(
                { closingClientSupervisor?.cancel(); Unit },
                { closingHost?.stop(); Unit },
                { closingClient?.close(); Unit },
                *closingPeers.map { peer -> { peerClosed(peer.scope, "CLIENT_CLOSED") } }.toTypedArray(),
            )
        }
    }

    /** 必须在 selectionLock 内调用；返回的 supervisor 由调用方在锁外取消。 */
    private fun detachClientControlLocked(): CompletableJob? {
        clientJob = null
        clientWake.close()
        val closing = clientSupervisor
        clientSupervisor = null
        clientWorker = null
        return closing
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
    /** 首次 Host 注册的网络失败只做有界退避，网络回调通过同一入口唤醒，不能叠加任务。 */
    private fun scheduleHostRegistrationRecovery(active: RemoteActiveAccount) {
        synchronized(selectionLock) {
            if (mutableAccount.value != active) return
            if (standbyAwaitingForeground == active || mutableClientFailure.value != null) return
            val failure = mutableHostFailure.value
            if (failure?.stage != RemoteHostFailureStage.REGISTRATION || failure.code !in hostRegistrationCredentialRetryCodes) return
            if (hostRegistrationRecoveryJob?.isActive == true) {
                if (hostRegistrationRecoveryEpoch == active) {
                    hostRegistrationWake.trySend(Unit)
                    return
                }
                hostRegistrationRecoveryJob?.cancel()
            }
            while (hostRegistrationWake.tryReceive().isSuccess) Unit
            val owner = scope.launch(start = CoroutineStart.LAZY) {
                recoverOwnedHost(active)
            }
            hostRegistrationRecoveryJob = owner
            hostRegistrationRecoveryEpoch = active
            owner.start()
        }
    }
    private suspend fun recoverOwnedHost(active: RemoteActiveAccount) {
        var retry = 1_000L
        var pendingCommit: RemoteRoleCredential? = null
        val runningJob = currentCoroutineContext()[Job]
        try {
            while (currentCoroutineContext().isActive) {
                currentCoroutineContext().ensureActive()
                val outcome = pendingCommit?.let { commitOwnedHostRegistration(active, it) }
                    ?: attemptOwnedHostRegistration(active)
                when (outcome) {
                    HostRegistrationAttempt.Done -> return
                    is HostRegistrationAttempt.Stop -> {
                        stopHostRegistrationRecovery(active, outcome.code)
                        return
                    }
                    is HostRegistrationAttempt.Retry -> {
                        pendingCommit = outcome.pendingCommit
                        publishHostRegistrationFailure(active, outcome.code)
                        withTimeoutOrNull(retry) { hostRegistrationWake.receive() }
                        retry = (retry * 2).coerceAtMost(30_000L)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (isCurrentAccount(active)) stopHostRegistrationRecovery(active, "REMOTE_CREDENTIAL_MISSING")
        } finally {
            synchronized(selectionLock) {
                if (hostRegistrationRecoveryJob === runningJob) {
                    hostRegistrationRecoveryJob = null
                    hostRegistrationRecoveryEpoch = null
                }
            }
        }
    }
    private fun hostRegistrationAccountBlocked(active: RemoteActiveAccount): HostRegistrationAttempt? = try {
        requireActive(active)
        null
    } catch (_: RemoteIdentityLockedException) {
        HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
    } catch (_: IllegalStateException) {
        HostRegistrationAttempt.Done
    }
    private suspend fun attemptOwnedHostRegistration(active: RemoteActiveAccount): HostRegistrationAttempt {
        hostRegistrationAccountBlocked(active)?.let { return it }
        if (standbyAwaitingForeground == active || mutableClientFailure.value != null) return HostRegistrationAttempt.Done
        val failures = try { vault.roleFailures(active) } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            hostRegistrationAccountBlocked(active)?.let { return it }
            return if (error is RemoteIdentityLockedException) HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
            else HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
        }
        if (failures.hostRegistration !in RETRYABLE_HOST_REGISTRATION_ERRORS || failures.hostStop != null ||
            failures.clientRegistration != null || failures.clientStop != null) return HostRegistrationAttempt.Done
        storedHostRegistrationBlock(active)?.let { return HostRegistrationAttempt.Stop(it) }
        val server = api ?: return HostRegistrationAttempt.Done
        val client = try { credentials.load(active, RemoteRole.CLIENT) } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            hostRegistrationAccountBlocked(active)?.let { return it }
            // Client 密钥暂锁属于可恢复暂态，不得落盘为 Host 永久缺票终态。
            if (error is RemoteIdentityLockedException) return HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
            val code = when (error) {
                is RemoteIdentityCorruptedException -> "REMOTE_IDENTITY_CORRUPTED"
                is RemoteRpcException -> error.code
                else -> null
            }
            if (code in hostRegistrationCredentialRetryCodes) return HostRegistrationAttempt.Retry(requireNotNull(code))
            // 客户端已落盘终态时不再叠加覆盖 Host 终态；其余不可恢复缺票停止 Host 补偿。
            return if (runCatching { vault.roleFailures(active).clientStop }.getOrNull() == null) {
                HostRegistrationAttempt.Stop(code ?: "REMOTE_CREDENTIAL_MISSING")
            } else HostRegistrationAttempt.Done
        }
        hostRegistrationAccountBlocked(active)?.let { return it }
        currentCoroutineContext().ensureActive()
        val identity = try { installation.loadOrCreate(client.identity, null).host }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            hostRegistrationAccountBlocked(active)?.let { return it }
            return when (error) {
                is RemoteIdentityLockedException -> HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
                is RemoteIdentityCorruptedException -> HostRegistrationAttempt.Stop("REMOTE_IDENTITY_CORRUPTED")
                else -> HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
            }
        }
        storedHostRegistrationBlock(active)?.let { return HostRegistrationAttempt.Stop(it) }
        val hostScope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST)
        // 本次尝试发起前排空更早的唤醒信号；请求飞行期间新到达的网络事件仍可唤醒下次重试。
        while (hostRegistrationWake.tryReceive().isSuccess) Unit
        val issued = try {
            // 网络请求不持有 lifecycle 锁；提交前由 vault 的活动账号与 epoch 共同校验迟到结果。
            try {
                server.registerOwnedHost(hostScope, identity, client.tokens.accessToken)
            } catch (authorization: RemoteRpcException) {
                if (authorization.code !in clientReauthorizationCodes) throw authorization
                // 与 Host 控制连接相同：只按既有存储规则续期一次，连续拒绝转为持久终态。
                val refreshed = credentials.load(active, RemoteRole.CLIENT, client.tokens.accessToken)
                server.registerOwnedHost(hostScope, identity, refreshed.tokens.accessToken)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            hostRegistrationAccountBlocked(active)?.let { return it }
            return when (failure) {
                is RemoteIdentityLockedException -> HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED")
                is RemoteIdentityCorruptedException -> HostRegistrationAttempt.Stop("REMOTE_IDENTITY_CORRUPTED")
                is RemoteRpcException -> {
                    if (failure.code in hostRegistrationCredentialRetryCodes) HostRegistrationAttempt.Retry(failure.code)
                    else HostRegistrationAttempt.Stop(failure.code)
                }
                else -> HostRegistrationAttempt.Stop("REMOTE_CREDENTIAL_MISSING")
            }
        }
        return commitOwnedHostRegistration(active, issued)
    }
    private suspend fun commitOwnedHostRegistration(active: RemoteActiveAccount, issued: RemoteRoleCredential): HostRegistrationAttempt {
        if (mutableAccount.value != active) return HostRegistrationAttempt.Done
        val server = api ?: return HostRegistrationAttempt.Done
        val hostScope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.HOST)
        currentCoroutineContext().ensureActive()
        return when (vault.completeHostRegistration(active, issued)) {
            RemoteCredentialVault.HostRegistrationCommitResult.Committed -> {
                // 与 revokeLocal/importPairing 共用 selectionLock，闭合解除撤销标记与注销/配对之间的 TOCTOU 窗口。
                val readyToStart = synchronized(selectionLock) {
                    if (!isCurrentAccount(active)) false else {
                        store.restoreCommitted(hostScope)
                        true
                    }
                }
                if (readyToStart) {
                    android.util.Log.i(RemoteHostControl.TAG, "REGISTERED")
                    startHost(active, server)
                }
                HostRegistrationAttempt.Done
            }
            RemoteCredentialVault.HostRegistrationCommitResult.ExistingHostConflict ->
                HostRegistrationAttempt.Stop(storedHostRegistrationBlock(active) ?: OLD_HOST_REGISTRATION_CONFLICT)
            RemoteCredentialVault.HostRegistrationCommitResult.IdentityConflict ->
                HostRegistrationAttempt.Stop(OLD_HOST_REGISTRATION_CONFLICT)
            RemoteCredentialVault.HostRegistrationCommitResult.CredentialsLocked ->
                // 服务端已完成注册。解锁后提交原响应，避免重复发起注册。
                HostRegistrationAttempt.Retry("REMOTE_IDENTITY_LOCKED", pendingCommit = issued)
            RemoteCredentialVault.HostRegistrationCommitResult.NotEligible -> HostRegistrationAttempt.Done
        }
    }
    private fun storedHostRegistrationBlock(active: RemoteActiveAccount): String? {
        val receipt = store.readStoredRole(active, RemoteRole.HOST)
        return when {
            receipt.first != null -> OLD_HOST_REGISTRATION_CONFLICT
            receipt.second != null -> receipt.second
            else -> null
        }
    }
    private fun isCurrentAccount(active: RemoteActiveAccount): Boolean =
        mutableAccount.value == active && runCatching { vault.requireCurrent(active) }.isSuccess
    private fun stopHostRegistrationRecovery(active: RemoteActiveAccount, code: String) {
        if (!isCurrentAccount(active)) return
        val safe = safeRoleErrorCode(code, "CONTROL_CONNECTION_FAILED")
        try { vault.stopHostUntilLogin(active, RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, safe)) }
        catch (_: Exception) { failClosedActive(active); return }
        publishHostRegistrationFailure(active, safe)
    }
    private fun publishHostRegistrationFailure(active: RemoteActiveAccount, code: String) {
        synchronized(selectionLock) {
            if (mutableAccount.value != active) return
            val current = mutableHostFailure.value
            if (current?.stage == RemoteHostFailureStage.REGISTRATION && current.code == code) return
            publishHost(RemoteHostConnectionState.FAILED, RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, code))
        }
    }
    private fun startHost(active: RemoteActiveAccount, server: RemoteServerApi) {
        val handler = hostHandler ?: return
        synchronized(selectionLock) {
            requireActive(active)
            if (host != null) return
            hostStandbyPolicy.publish(active.takeIf(hostStandbyPolicy::hasStoredStandby))
            if (!hostStandbyPolicy.mayRun(active)) return
            val owner = createHostControl(active, server, handler)
            host = owner
            mutableHostStandby.value = true
            owner.start()
        }
    }

    private suspend fun stopIdleHost(active: RemoteActiveAccount) {
        val closing = synchronized(selectionLock) {
            if (mutableAccount.value != active || hostStandbyPolicy.mayRun(active) || host == null) return
            host.also {
                host = null
                mutableHostStandby.value = false
                if (mutableHostState.value != RemoteHostConnectionState.FAILED) publishHost(RemoteHostConnectionState.STOPPED, null)
            }
        }
        closing?.stopAndAwaitCleanup()
    }

    private fun resetHostStandby() {
        mutableHostStandby.value = false
        hostStandbyPolicy.serviceActive = false
        hostStandbyPolicy.publish(null)
    }

    private fun requireHostWork(active: RemoteActiveAccount) {
        if (!hostStandbyPolicy.mayRun(active)) throw RemoteRpcException("CLIENT_CLOSED")
        requireActive(active)
    }

    private fun createHostControl(active: RemoteActiveAccount, server: RemoteServerApi, handler: RemoteRpcHostHandler) =
        createAccountHostControl(
            context, scope, server, active, handler, reconnectPolicy, reconnectRandom,
            requireCurrent = { requireHostWork(active) }, credential = { credentials.load(active, RemoteRole.HOST, it) },
            authorize = { id, role -> credentials.authorize(active, RemoteRole.HOST, id, role) },
            onPeer = { peer -> synchronized(selectionLock) { requireHostWork(active); peers[peer.scope.connectionId] = peer } },
            onPeerClosed = ::peerClosed, iceServers = { id ->
                credentials.read(active, RemoteRole.HOST) { api, token -> api.iceServers(token, id) }
            },
            onTerminal = { failure, requiresLogin -> hostTerminal(active, failure, requiresLogin) },
            publish = { source, state, failure -> synchronized(selectionLock) {
                if (mutableAccount.value == active && host === source) publishHost(state, failure)
            } },
        )

    private fun hostTerminal(active: RemoteActiveAccount, failure: RemoteHostFailure, persist: Boolean): RemoteTerminalPersistence {
        synchronized(selectionLock) { if (mutableAccount.value == active) resetHostStandby() }
        return persistHostTerminal(vault, active, failure, persist, ::failClosedActive)
    }

    private fun publishHost(state: RemoteHostConnectionState, failure: RemoteHostFailure?) =
        publishHostControlState(mutableHostState, mutableHostFailure, state, failure)
    private fun requireActive(active: RemoteActiveAccount) {
        check(mutableAccount.value == active) { "REMOTE_AUTHORIZATION_SUPERSEDED" }
        vault.requireCurrent(active)
    }
    private fun current(): RemoteActiveAccount = mutableAccount.value?.also(::requireActive) ?: throw RemoteRpcException("ACCOUNT_AUTH_REQUIRED")
    private fun rejectRole(active: RemoteActiveAccount, role: RemoteRole, code: String) {
        if (role == RemoteRole.CLIENT) {
            persistClientTerminal(active, code)
            synchronized(selectionLock) { client.takeIf { mutableAccount.value == active } }?.credentialRejected(code)
        } else {
            val failure = RemoteHostFailure(RemoteHostFailureStage.CREDENTIAL, code)
            if (hostTerminal(active, failure, persist = true) == RemoteTerminalPersistence.FAILED_CLOSED) {
                throw RemoteRpcException("REMOTE_CREDENTIAL_PERSISTENCE_FAILED")
            }
            synchronized(selectionLock) { host.takeIf { mutableAccount.value == active } }?.credentialRejected(code)
        }
    }
}
