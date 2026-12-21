package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteAccountRecords
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.remote.runtime.withStandbyHistoryPrefetch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow

private val NO_HOST_STANDBY = MutableStateFlow(false)
private val NO_CLIENT_CONTROL_GENERATION = MutableStateFlow(0L)
private val NO_CLIENT_FAILURE = MutableStateFlow<RemoteClientFailure?>(null)

/** App 只需要账号生命周期和真实连接，不了解凭据、Noise 或信令的实现细节。 */
interface RemoteAccountConnection {
    val account: StateFlow<RemoteActiveAccount?>
    val state: StateFlow<RemoteAccountConnectionState>
    /** 后台待命既需要账号授权，也需要 Android 前台服务已经接管。 */
    val standbyActive: StateFlow<Boolean> get() = NO_HOST_STANDBY
    val hostStandbyEnabled: StateFlow<Boolean> get() = NO_HOST_STANDBY
    suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean): Boolean = false
    val hosts: Flow<List<RemoteHostDevice>> get() = kotlinx.coroutines.flow.emptyFlow()
    /** Client 控制面每完成一次 hello.ack 递增；用于唤醒已失效的数据面。 */
    val clientControlGeneration: StateFlow<Long> get() = NO_CLIENT_CONTROL_GENERATION
    /** 当前 Client 角色确认不可用的原因。访问票刷新期间保持为空。 */
    val clientFailureSnapshot: StateFlow<RemoteClientFailure?> get() = NO_CLIENT_FAILURE
    /** 数据隧道终止信号；使用 scope 精确匹配当前连接，避免迟到旧事件覆盖新连接。 */
    val dataConnectionClosures: Flow<RemoteDataConnectionClosure> get() = kotlinx.coroutines.flow.emptyFlow()
    suspend fun login(origin: String, email: String, password: String): RemoteLoginResult
    suspend fun loginAccountToken(origin: String, token: String, loginAttemptId: String): RemoteLoginResult = error("REMOTE_LOGIN_UNAVAILABLE")
    suspend fun importPairing(value: com.openandroidintelligence.gateway.remote.auth.RemotePairingImport): Unit = error("REMOTE_LOGIN_UNAVAILABLE")
    /** 同步读取本机已存且未撤销的活动账号摘要，用于冷启动首帧路由，不触发网络或写操作。 */
    fun peekRestorableAccount(): RemoteActiveAccount? = account.value
    suspend fun restoreForStandby(): RemoteActiveAccount? = restore()
    suspend fun restore(): RemoteActiveAccount?
    fun hasTrustedHost(active: RemoteActiveAccount, hostId: String): Boolean = false
    fun accountRecords(namespace: String): RemoteAccountRecords = error("REMOTE_RECORDS_UNAVAILABLE")
    suspend fun listHosts(): List<RemoteHostDevice>
    suspend fun connect(hostDeviceId: String): RemoteRpcChannel
    fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer
    suspend fun logout()
    /** 网络恢复或前台恢复时打断退避；实施方负责合并重复唤醒。 */
    fun refreshControlConnection() = Unit
    /** 工作台不可见且无在途会话时，允许聊天 Client 休眠。 */
    val clientWorkEnabled: Boolean get() = true
    fun setClientWorkEnabled(enabled: Boolean) = Unit
    /** 手动刷新专用：只重建 Client 控制面及依赖它的数据面。 */
    fun forceClientControlReconnect() = Unit
}

internal class ProductionRemoteAccountConnection(context: Context, scope: CoroutineScope) : RemoteAccountConnection {
    private val vault = RemoteCredentialVault(context)
    private val runtime = RemoteAccountRuntime(context, scope, vault)
    override fun accountRecords(namespace: String) = RemoteAccountRecords(vault, namespace)
    val hasHistoryPrefetchLease get() = runtime.hasHistoryPrefetchLease
    fun cancelHistoryPrefetch() = runtime.cancelHistoryPrefetch()
    fun currentHistoryPrefetchAccount() = runtime.currentHistoryPrefetchAccount()
    suspend fun withHistoryPrefetchClient(
        account: RemoteActiveAccount, hostId: String, network: RemotePrefetchNetwork,
        shared: RemoteRpcChannel?, stillCurrent: () -> Boolean, read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
    ) {
        if (shared != null) runtime.withStandbyHistoryPrefetch(account, shared, network, stillCurrent, read)
        else runtime.withHistoryPrefetchClient(account, hostId, network, stillCurrent, read)
    }
    override val hostStandbyEnabled get() = runtime.hostStandbyEnabled
    override suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean) =
        withContext(Dispatchers.IO) { runtime.setHostStandbyEnabled(account, enabled) }
    fun canRestoreHostStandby() = runtime.canRestoreHostStandby()
    fun stopHostStandby() = runtime.stopHostStandby()
    override val account = runtime.account
    override val state = runtime.state
    override val standbyActive = runtime.standbyActive
    override val hosts = runtime.hosts
    override val clientControlGeneration = runtime.clientControlGeneration
    override val clientFailureSnapshot = runtime.clientFailureSnapshot
    override val dataConnectionClosures = runtime.dataConnectionClosures
    override suspend fun login(origin: String, email: String, password: String) =
        runtime.login(origin, email, password)
    override suspend fun loginAccountToken(origin: String, token: String, loginAttemptId: String) =
        runtime.loginAccountToken(origin, token, loginAttemptId)
    override suspend fun importPairing(value: com.openandroidintelligence.gateway.remote.auth.RemotePairingImport) = runtime.importPairing(value)
    override fun peekRestorableAccount(): RemoteActiveAccount? = runtime.peekRestorableAccount()
    override suspend fun restoreForStandby() = runtime.restoreForStandby()
    override suspend fun restore() = runtime.restore()
    override fun hasTrustedHost(active: RemoteActiveAccount, hostId: String) = runtime.hasTrustedHost(active, hostId)
    override suspend fun listHosts() = runtime.listHosts()
    override suspend fun connect(hostDeviceId: String) = runtime.connect(hostDeviceId)
    override fun authenticatedPeer(connectionId: String) = runtime.authenticatedPeer(connectionId)
    override suspend fun logout() = runtime.logout()
    override fun refreshControlConnection() = runtime.refreshControlConnection()
    override val clientWorkEnabled get() = runtime.clientWorkEnabled
    override fun setClientWorkEnabled(enabled: Boolean) = runtime.setClientWorkEnabled(enabled)
    override fun forceClientControlReconnect() = runtime.forceClientControlReconnect()
}
