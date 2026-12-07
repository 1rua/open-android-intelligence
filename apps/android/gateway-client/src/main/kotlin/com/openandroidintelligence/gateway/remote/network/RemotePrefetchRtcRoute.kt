package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelPort
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.RTCStatsReport

/** 每个后台 Peer 单独确认候选对，显示用的最后一路由不参与发送准入。 */
internal class RemotePrefetchRtcRoute(
    private val network: RemotePrefetchRtcNetwork,
    private val requireCurrent: () -> Unit,
    private val closePeer: () -> Unit,
) {
    private data class Route(val generation: Long = 0, val confirmed: Long? = null, val closed: Boolean = false) {
        val canSend: Boolean get() = !closed && confirmed == generation
    }

    private val routeState = MutableStateFlow(Route())

    /** 原生回调立即撤销确认，实际验路由异步统计任务完成。 */
    fun invalidate() = routeState.update { if (it.closed) it else it.copy(generation = it.generation + 1) }

    fun close() = routeState.update { it.copy(closed = true) }

    suspend fun measure(read: suspend () -> RTCStatsReport): String {
        while (true) {
            val route = routeState.value
            if (route.closed) throw RemoteRpcException("RTC_CLOSED")
            val report = readCurrentReport(route, read) ?: continue
            confirm(route, report)?.let { return it }
        }
    }

    private suspend fun confirm(route: Route, report: RTCStatsReport): String? {
        if (routeState.value != route) return null
        requireCurrent()
        val measured = try {
            readSelectedIceTransport(report, requireSelectedPair = true) {
                if (!network.accepts(it)) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
            }
        } catch (failure: RemoteRpcException) {
            if (reject(route, failure)) throw failure
            return null
        }
        currentCoroutineContext().ensureActive()
        return measured.takeIf { routeState.compareAndSet(route, route.copy(confirmed = route.generation)) }
    }

    private suspend fun readCurrentReport(route: Route, read: suspend () -> RTCStatsReport): RTCStatsReport? {
        if (route.canSend) return read()
        // 首份报告可能来自换路前的缓存或在途采集，等时间戳不同的下一份报告。
        val first = read().timestampUs
        while (routeState.value == route) {
            delay(STATS_CACHE_MILLIS)
            if (routeState.value != route) return null
            val report = read()
            if (report.timestampUs != first) return report
        }
        return null
    }

    private fun reject(route: Route, failure: RemoteRpcException): Boolean {
        val shouldClose = route.confirmed != null && failure.code == "HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE"
        val next = route.copy(generation = route.generation + 1, closed = shouldClose)
        if (!routeState.compareAndSet(route, next)) return false
        if (shouldClose) closePeer()
        return true
    }

    suspend fun sendCiphertext(carrier: RtcDataChannelTransport, bytes: ByteArray, requestRefresh: () -> Unit) {
        awaitQualified(requestRefresh)
        carrier.sendCiphertext(bytes)
    }

    private suspend fun awaitQualified(requestRefresh: () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (!routeState.value.canSend) requestRefresh()
        val route = withTimeoutOrNull(RTC_ROUTE_TIMEOUT_MILLIS) { routeState.first { it.canSend || it.closed } }
        if (route == null) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
        if (route.closed) throw RemoteRpcException("RTC_CLOSED")
    }

    fun guard(port: RtcDataChannelPort): RtcDataChannelPort = object : RtcDataChannelPort by port {
        override fun sendBinary(bytes: ByteArray): Boolean {
            val route = routeState.value
            requireCurrent()
            network.requireAvailable()
            // 分片实际交给原生通道前再次核对，覆盖排队与分片之间的换路。
            if (!route.canSend || routeState.value != route) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
            return port.sendBinary(bytes)
        }
    }

    private companion object {
        const val STATS_CACHE_MILLIS = 50L
    }
}
