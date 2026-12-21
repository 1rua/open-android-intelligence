package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.diagnostics.GatewayLog.RtcWarning
import com.openandroidintelligence.gateway.remote.transport.runRtcCloseStep
import com.openandroidintelligence.gateway.remote.auth.safeRoleErrorCode
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.runtime.value
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** 管理隧道的 RTC 代次、单次 Peer 初始化和路由观察任务。 */
internal class RemoteTunnelRtc(
    private val worker: CoroutineScope,
    private val stateLock: Any,
    private val canUseRtc: () -> Boolean,
    private val isRtcDisabled: () -> Boolean,
    private val disableRtc: () -> Unit,
    private val createPeer: suspend (Long) -> RemoteRtcPeerSession?,
    private val onAdopted: (Long, RemoteRtcPeerSession) -> Unit,
) {
    // 隧道读取代次和 Peer 时持有共享状态锁。
    var generation = 0L
        private set
    private var peer: RemoteRtcPeerSession? = null
    private var initTask: Deferred<RemoteRtcPeerSession?>? = null
    private var observerJob: Job? = null

    fun isActive(epoch: Long): Boolean = synchronized(stateLock) {
        canUseRtc() && !isRtcDisabled() && generation == epoch
    }

    fun activeGeneration(): Long? = synchronized(stateLock) { generation.takeIf(::isActive) }

    suspend fun verifyPrefetchRoute(network: RemotePrefetchNetwork): () -> Boolean {
        val owner = synchronized(stateLock) { peer } ?: throw RemoteRpcException("RTC_CLOSED")
        val route = owner.verifyPrefetchRoute(network)
        return { synchronized(stateLock) { peer === owner } && route() }
    }

    suspend fun sendCiphertext(carrier: RtcDataChannelTransport, bytes: ByteArray, prefetch: Boolean) {
        if (!prefetch) {
            carrier.sendCiphertext(bytes)
            return
        }
        val owner = synchronized(stateLock) { peer } ?: throw RemoteRpcException("RTC_CLOSED")
        owner.sendPrefetchCiphertext(carrier, bytes)
    }

    suspend fun peerForSignal(type: String): Pair<Long, RemoteRtcPeerSession>? = when (type) {
        // Offer 和 ICE 共享初始化任务，等待 TURN 凭据时不持有状态锁。
        "signal.offer", "signal.ice" -> ensurePeer()
        "signal.answer" -> synchronized(stateLock) {
            val epoch = activeGeneration() ?: return@synchronized null
            epoch to (peer ?: throw RemoteRpcException("RTC_UNAVAILABLE"))
        }
        else -> null
    }

    fun invalidate(): InvalidatedRtc = synchronized(stateLock) {
        disableRtc()
        generation++
        InvalidatedRtc(peer, initTask, observerJob).also {
            peer = null
            initTask = null
            observerJob = null
        }
    }

    suspend fun ensurePeer(): Pair<Long, RemoteRtcPeerSession>? {
        val (epoch, task) = synchronized(stateLock) {
            val epoch = generation
            if (!isActive(epoch)) return null
            peer?.let { return epoch to it }
            val task = initTask ?: worker.async(start = CoroutineStart.LAZY) { initializePeer(epoch) }
                .also { initTask = it }
            epoch to task
        }
        val resolved = try {
            task.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (!isActive(epoch)) return null
            throw cancelled
        } ?: return null
        return if (isActive(epoch)) epoch to resolved else null
    }

    private suspend fun initializePeer(epoch: Long): RemoteRtcPeerSession? {
        val created = createPeer(epoch) ?: return null
        val adopted = synchronized(stateLock) {
            if (!isActive(epoch)) return@synchronized false
            peer = created
            true
        }
        if (adopted) {
            onAdopted(epoch, created)
            return created
        }
        // 迟到的原生连接只回收自身，不能挂到已接管的 Relay 上。
        try {
            created.close()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            logRtcFailure("RTC_STALE_PEER_CLOSE_FAILED", failure)
        } catch (failure: IOException) {
            logRtcFailure("RTC_STALE_PEER_CLOSE_FAILED", failure)
        }
        return null
    }

    fun observeTransport(
        epoch: Long,
        owner: RemoteRtcPeerSession,
        hasCarrier: () -> Boolean,
        onRoute: (RemoteTransportType) -> Unit,
    ) {
        val observer = synchronized(stateLock) {
            if (!owns(epoch, owner) || !hasCarrier() || observerJob != null) return
            // 先登记再在锁外启动，让关闭可以取消尚未启动的观察任务。
            worker.launch(start = CoroutineStart.LAZY) { collectRoute(epoch, owner, onRoute) }
                .also { observerJob = it }
        }
        observer.start()
    }

    fun owns(epoch: Long, owner: RemoteRtcPeerSession): Boolean = synchronized(stateLock) {
        isActive(epoch) && peer === owner
    }

    private suspend fun collectRoute(
        epoch: Long,
        owner: RemoteRtcPeerSession,
        onRoute: (RemoteTransportType) -> Unit,
    ) {
        try {
            owner.observedTransport.collect { updated ->
                if (updated == null || updated == RemoteTransportType.RELAY) return@collect
                synchronized(stateLock) { if (owns(epoch, owner)) onRoute(updated) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IllegalStateException) {
            logRtcFailure("RTC_ROUTE_OBSERVATION_FAILED", failure)
        } catch (failure: IOException) {
            logRtcFailure("RTC_ROUTE_OBSERVATION_FAILED", failure)
        }
    }
}

internal data class InvalidatedRtc(
    val peer: RemoteRtcPeerSession?,
    val initTask: Job?,
    val observerJob: Job?,
)

internal data class HostRtcOpen(
    val peer: RemoteRtcPeerSession,
    val carrier: RtcDataChannelTransport,
    val measuredTransport: RemoteTransportType?,
)

/** 数据通道已打开时，统计暂不可用只影响路由观测。 */
internal suspend fun RemoteRtcPeerSession.readInitialRtcTransport(): RemoteTransportType? = try {
    RemoteTransportType.fromWireValue(selectedTransport())?.takeUnless { it == RemoteTransportType.RELAY }
} catch (failure: TimeoutCancellationException) {
    currentCoroutineContext().ensureActive()
    logRtcFailure("RTC_INITIAL_ROUTE_TIMEOUT", failure)
    null
} catch (failure: RemoteRpcException) {
    if (failure.code != "RTC_SELECTED_PAIR_UNAVAILABLE") throw failure
    logRtcFailure("RTC_INITIAL_ROUTE_UNAVAILABLE", failure)
    null
}

internal fun negotiatedRtcWireValue(measured: RemoteTransportType?, allowed: List<String>): String? = when {
    measured == null -> null
    measured.wireValue in allowed -> measured.wireValue
    measured == RemoteTransportType.LAN && "p2p" in allowed -> "p2p"
    else -> null
}

internal suspend fun RemoteRtcPeerSession.acceptRtcSignal(type: String, payload: JsonValue.JObject) {
    when (type) {
        "signal.offer" -> acceptOffer(payload.requiredText("sdp"))
        "signal.answer" -> acceptAnswer(payload.requiredText("sdp"))
        "signal.ice" -> acceptIce(payload.value("candidate").objectValue())
    }
}

internal suspend fun readRtcIceServers(load: suspend () -> List<RemoteIceServer>): List<RemoteIceServer> {
    try {
        return load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        logRtcFailure("RTC_ICE_SERVERS_UNAVAILABLE", failure)
    } catch (failure: IllegalArgumentException) {
        logRtcFailure("RTC_ICE_SERVERS_UNAVAILABLE", failure)
    } catch (failure: IOException) {
        logRtcFailure("RTC_ICE_SERVERS_UNAVAILABLE", failure)
    }
    return emptyList()
}

internal suspend fun rtcFallback(failure: Exception): Nothing? {
    // 局部协商失败可以回退，外部取消不能再创建 Relay。
    currentCoroutineContext().ensureActive()
    logRtcFailure("RTC_CLIENT_SELECTION_FAILED", failure)
    return null
}

private val rtcLogger = Logger.getLogger("RemoteRtcPeer")

internal fun logRtcFailure(event: String, failure: Throwable) {
    // 异常正文可能包含连接地址或凭据，仅记录固定错误码和异常类型。
    val kind = if (failure is RemoteRpcException) safeRoleErrorCode(failure.code, "REMOTE_RPC_FAILED")
        else failure.javaClass.simpleName
    rtcLogger.log(Level.WARNING, "{0}: {1}", arrayOf(event, kind))
}

internal fun CoroutineScope.cleanupRtcAsync(closingPeer: RemoteRtcPeerSession?, cancellingInit: Job?) {
    if (closingPeer == null && cancellingInit == null) return
    fun closePeer() {
        cancellingInit?.cancel()
        if (closingPeer != null) runRtcCloseStep(RtcWarning.RTC_PORT_CLOSE_FAILED, action = closingPeer::close)
    }
    if (!isActive) return closePeer()
    try {
        launch(NonCancellable) { closePeer() }
    } catch (failure: java.util.concurrent.RejectedExecutionException) {
        logRtcFailure("RTC_CLEANUP_DISPATCH_FAILED", failure)
        closePeer()
    }
}
