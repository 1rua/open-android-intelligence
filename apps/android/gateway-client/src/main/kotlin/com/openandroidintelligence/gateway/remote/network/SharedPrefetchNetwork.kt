package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

/** 只记录每条 WebSocket 所用的本地套接字，连接方式和路由仍由原工厂决定。 */
internal class RemoteSocketRoute(private val original: SocketFactory) : SocketFactory() {
    @Volatile private var socket: Socket? = null

    fun localAddress(): InetAddress? = socket?.takeIf { it.isConnected && !it.isClosed }?.localAddress

    override fun createSocket(): Socket = original.createSocket().also { socket = it }
    override fun createSocket(host: String, port: Int): Socket = original.createSocket(host, port)
    override fun createSocket(address: InetAddress, port: Int): Socket = original.createSocket(address, port)
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        original.createSocket(host, port, local, localPort)
    override fun createSocket(address: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        original.createSocket(address, port, local, localPort)
}

/** 普通通道不限制 ICE。共享预取需要单独核实当前候选对，换路只撤销预取的发送权。 */
internal class SharedPrefetchRtcRoute {
    private val revision = AtomicLong()

    fun changed() {
        revision.incrementAndGet()
    }

    suspend fun verify(network: RemotePrefetchRtcNetwork, read: suspend () -> RTCStatsReport): () -> Boolean {
        val version = revision.get()
        val report = withTimeoutOrNull(RTC_ROUTE_TIMEOUT_MILLIS) {
            val first = read().timestampUs
            var sample: RTCStatsReport
            do {
                delay(50L)
                sample = read()
            } while (sample.timestampUs == first && revision.get() == version)
            sample
        } ?: throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
        var local: RTCStats? = null
        readSelectedIceTransport(report, requireSelectedPair = true) { local = it }
        val valid = { revision.get() == version && network.accepts(local) }
        if (!valid()) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
        return valid
    }
}
