package com.openandroidintelligence.mobile

import android.content.Context
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.AuthenticatedRemotePeer
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemotePushPeerChannel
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
    val hostStandby: StateFlow<Boolean> get() = NO_HOST_STANDBY
    /** 当前授权允许后台待命；前台在线状态由 hostState 单独报告。 */
    val hostStandbyEnabled: StateFlow<Boolean> get() = NO_HOST_STANDBY
    suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean): Boolean = false
    val hostState: StateFlow<RemoteHostConnectionState>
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
    suspend fun listHosts(): List<RemoteHostDevice>
    suspend fun connect(hostDeviceId: String): RemoteRpcChannel
    suspend fun <T> withPushHost(account: RemoteActiveAccount, hostDeviceId: String, action: suspend (RemotePushPeerChannel) -> T): T =
        error("REMOTE_PUSH_CONNECTION_UNAVAILABLE")
    fun authenticatedPeer(connectionId: String): AuthenticatedRemotePeer
    suspend fun logout()
    /** 网络恢复或前台恢复时打断退避；实施方负责合并重复唤醒。 */
    fun refreshControlConnection() = Unit
    /** 工作台不可见且无在途会话时，允许聊天 Client 休眠。 */
    val clientWorkEnabled: Boolean get() = true
    fun setClientWorkEnabled(enabled: Boolean) = Unit
    /** 手动刷新专用：只重建 Client 控制面及依赖它的数据面，不重启 Virtual Host。 */
    fun forceClientControlReconnect() = Unit
}

internal class ProductionRemoteAccountConnection(context: Context, scope: CoroutineScope, host: RemoteRpcHostHandler) : RemoteAccountConnection {
    private val runtime = RemoteAccountRuntime(context, scope, host).apply { setHostForegroundVisible(false) }
    val hasHistoryPrefetchLease get() = runtime.hasHistoryPrefetchLease
    fun cancelHistoryPrefetch() = runtime.cancelHistoryPrefetch()
    fun currentHistoryPrefetchAccount() = runtime.currentHistoryPrefetchAccount()
    suspend fun withHistoryPrefetchClient(
        account: RemoteActiveAccount, hostId: String, network: RemotePrefetchNetwork,
        stillCurrent: () -> Boolean, read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
    ) = runtime.withHistoryPrefetchClient(account, hostId, network, stillCurrent, read)
    override val hostStandbyEnabled get() = runtime.hostStandbyEnabled
    override suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean) =
        withContext(Dispatchers.IO) { runtime.setHostStandbyEnabled(account, enabled) }
    fun canRestoreHostStandby() = runtime.canRestoreHostStandby()
    fun stopHostStandby() = runtime.stopHostStandby()
    fun setHostForegroundVisible(visible: Boolean) = runtime.setHostForegroundVisible(visible)
    override val account = runtime.account
    override val state = runtime.state
    override val hostStandby = runtime.hostStandby
    override val hostState = runtime.hostState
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
    override suspend fun listHosts() = runtime.listHosts()
    override suspend fun connect(hostDeviceId: String) = runtime.connect(hostDeviceId)
    override suspend fun <T> withPushHost(account: RemoteActiveAccount, hostDeviceId: String, action: suspend (RemotePushPeerChannel) -> T): T =
        runtime.withPushHost(account, hostDeviceId, action)
    override fun authenticatedPeer(connectionId: String) = runtime.authenticatedPeer(connectionId)
    override suspend fun logout() = runtime.logout()
    override fun refreshControlConnection() = runtime.refreshControlConnection()
    override val clientWorkEnabled get() = runtime.clientWorkEnabled
    override fun setClientWorkEnabled(enabled: Boolean) = runtime.setClientWorkEnabled(enabled)
    override fun forceClientControlReconnect() = runtime.forceClientControlReconnect()
}
