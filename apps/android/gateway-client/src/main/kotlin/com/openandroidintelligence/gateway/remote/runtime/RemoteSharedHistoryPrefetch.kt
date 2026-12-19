package com.openandroidintelligence.gateway.remote.runtime

import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.network.RemotePrefetchNetwork
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTunnel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** 仅借用同账号同主机已认证的连接。与专用预取不同，取消或退出不能接管、关闭或重启控制连接。 */
suspend fun RemoteAccountRuntime.withStandbyHistoryPrefetch(
    active: RemoteActiveAccount,
    channel: RemoteRpcChannel,
    network: RemotePrefetchNetwork,
    stillCurrent: () -> Boolean,
    read: suspend (RemoteRpcChannel, () -> Boolean) -> Unit,
) = coroutineScope {
    val connection = channel.scope
    val tunnel = client?.tunnels?.get(connection.connectionId) ?: return@coroutineScope
    val job = coroutineContext.job
    val generation = clientControlGeneration.value
    val lease = SharedPrefetchLease(this@withStandbyHistoryPrefetch, active, tunnel, generation, job, network, stillCurrent)
    if (connection.accountId != active.accountId || connection.origin != active.origin || tunnel.connectionScope != connection) {
        throw RemoteRpcException("HISTORY_PREFETCH_SCOPE_MISMATCH")
    }
    if (!lease.current() || !sharedPrefetch.compareAndSet(null, job)) return@coroutineScope
    try {
        requireActive(active)
        val borrowed = SharedHistoryChannel(channel, tunnel, network, lease::current)
        read(borrowed, borrowed::isCurrent)
    } finally {
        sharedPrefetch.compareAndSet(job, null)
    }
}

/** 只有同一授权、控制连接代次和数据隧道仍在用时，才允许继续读取或提交缓存。 */
private class SharedPrefetchLease(
    private val runtime: RemoteAccountRuntime,
    private val active: RemoteActiveAccount,
    private val tunnel: RemoteSignalTunnel,
    private val generation: Long,
    private val task: Job,
    private val network: RemotePrefetchNetwork,
    private val stillCurrent: () -> Boolean,
) {
    fun current(): Boolean {
        if (!task.isActive || !runtime.standbyActive.value || !stillCurrent()) return false
        if (runtime.account.value != active || runtime.clientFailureSnapshot.value != null) return false
        if (runtime.clientControlGeneration.value != generation || runtime.client?.tunnels?.get(tunnel.id) !== tunnel) return false
        return tunnel.authorized && network.isAvailable()
    }
}

/** 只给每次只读 RPC 附加网络与用户工作检查。换路时拒绝尚未发出的请求，不拆除原通道。 */
private class SharedHistoryChannel(
    private val channel: RemoteRpcChannel,
    private val tunnel: RemoteSignalTunnel,
    private val network: RemotePrefetchNetwork,
    private val current: () -> Boolean,
) : RemoteRpcChannel by channel {
    @Volatile private var route: (() -> Boolean)? = null

    fun isCurrent() = current() && route?.invoke() != false

    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
        if (!isCurrent()) throw CancellationException("HISTORY_PREFETCH_SUPERSEDED")
        val verified = tunnel.verifyPrefetchRoute(network)
        route = verified
        val guard = RemoteRpcSendGuard(this) { current() && verified() }
        return withContext(guard) {
            if (!isCurrent()) throw CancellationException("HISTORY_PREFETCH_SUPERSEDED")
            channel.invoke(method, params, requestId, timeoutMs)
        }
    }

    override suspend fun close(): Unit = throw RemoteRpcException("HISTORY_PREFETCH_BORROWED_CONNECTION")
}
