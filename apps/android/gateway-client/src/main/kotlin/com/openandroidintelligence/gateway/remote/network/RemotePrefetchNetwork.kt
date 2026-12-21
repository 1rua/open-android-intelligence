package com.openandroidintelligence.gateway.remote.network

import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.net.InetAddress
import java.net.Proxy
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats

/** 后台连接只接受 Job 分配的非计量 Wi-Fi。每条连接独立绑定，避免改变前台和 Host 的路由。 */
class RemotePrefetchNetwork(private val connectivity: ConnectivityManager, val network: Network) {
    fun isAvailable(): Boolean = isEligible(connectivity.getNetworkCapabilities(network))

    internal fun httpClient(): OkHttpClient = RemoteServerApi.defaultHttpClient().newBuilder()
        .connectionPool(ConnectionPool())
        .proxy(Proxy.NO_PROXY)
        .socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                requireAvailable()
                return network.getAllByName(hostname).toList()
            }
        })
        .build()

    internal fun requireAvailable() {
        if (!isAvailable()) throw RemoteRpcException("HISTORY_PREFETCH_WIFI_LOST")
    }

    /** 普通中继连接没有绑定任务 Wi-Fi，必须用实际本地地址排除蜂窝、VPN 和其他网络。 */
    @Suppress("DEPRECATION") // 需要核对所有可见网络的地址，不能只检查默认网络。
    internal fun acceptsRelay(address: InetAddress?): Boolean {
        if (address == null || !isAvailable() || connectivity.activeNetwork != network) return false
        if (address !in addressesOf(network)) return false
        return connectivity.allNetworks.none { it != network && address in addressesOf(it) }
    }

    internal fun rtcNetwork(): RemotePrefetchRtcNetwork {
        requireRtcAvailable()
        return RemotePrefetchRtcNetwork(::canUseRtc, ::wifiAddresses)
    }

    internal fun requireRtcAvailable() {
        // 原生 ICE 可能探测系统默认路径，默认网络也需要是合格 Wi-Fi。
        if (!canUseRtc()) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
    }

    private fun canUseRtc(): Boolean {
        if (!isAvailable() || connectivity.activeNetwork != network) return false
        // 原生 ICE 会枚举 Wi-Fi 接口，计量网络也在候选范围内时改用已绑定的后备连接。
        return visibleWifi().all { isEligible(connectivity.getNetworkCapabilities(it)) }
    }

    @Suppress("DEPRECATION") // 同步取得设备当前可见的 Wi-Fi 列表，核对候选的网络归属。
    private fun visibleWifi(): List<Network> = connectivity.allNetworks.filter {
        connectivity.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun wifiAddresses(): PrefetchWifiAddresses {
        val wifi = visibleWifi()
        return PrefetchWifiAddresses(addressesOf(network), wifi.filterNot { it == network }.flatMap(::addressesOf).toSet(),
            wifi.singleOrNull() == network)
    }

    private fun addressesOf(network: Network): Set<InetAddress> = connectivity.getLinkProperties(network)
        ?.linkAddresses.orEmpty().map { it.address }.toSet()

    companion object {
        fun request(): NetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        fun isEligible(capabilities: NetworkCapabilities?): Boolean = capabilities != null &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}

internal data class PrefetchWifiAddresses(
    val assigned: Set<InetAddress>,
    val otherWifi: Set<InetAddress>,
    val isOnlyWifi: Boolean,
)

internal class RemotePrefetchRtcNetwork(
    private val isAvailable: () -> Boolean,
    private val addresses: () -> PrefetchWifiAddresses,
) {
    val options: PeerConnectionFactory.Options get() = PeerConnectionFactory.Options().apply {
        networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI.inv()
    }

    fun requireAvailable() {
        if (!isAvailable()) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
    }

    fun accepts(candidate: RTCStats?): Boolean {
        if (!isAvailable() || candidate == null) return false
        val fields = candidate.members
        val type = fields["networkType"] as? String
        if (fields["vpn"] == true || type != null && type !in setOf("unknown", "wifi")) return false
        val wifi = addresses()
        val local = localCandidateAddress(fields, wifi)
        if (local != null) return local in wifi.assigned && local !in wifi.otherWifi
        // 脱敏或中继候选可能没有本地基址。类型只在唯一可见 Wi-Fi 就是任务网络时提供证据。
        return wifi.isOnlyWifi && type == "wifi"
    }

    private fun localCandidateAddress(fields: Map<String, Any>, wifi: PrefetchWifiAddresses): InetAddress? {
        val address = numericCandidateAddress(fields["address"]) ?: numericCandidateAddress(fields["ip"])
        if (fields["candidateType"] == "host") return address
        val related = numericCandidateAddress(fields["relatedAddress"])
        if (related != null) return related
        // P2P 或 TURN 的公布地址可能在公网。只有它恰是本地接口地址时才作为归属证据。
        return address?.takeIf { it in wifi.assigned || it in wifi.otherWifi }
    }

    private fun numericCandidateAddress(raw: Any?): InetAddress? {
        val address = (raw as? String)?.substringBefore('%') ?: return null
        if (!InetAddresses.isNumericAddress(address)) return null
        return InetAddresses.parseNumericAddress(address).takeUnless { it.isAnyLocalAddress }
    }
}

internal fun createPeerFactory(prefetch: RemotePrefetchRtcNetwork?): PeerConnectionFactory =
    PeerConnectionFactory.builder().apply { prefetch?.options?.let(::setOptions) }.createPeerConnectionFactory()

internal fun RemotePrefetchNetwork.requireMeasuredRtc(transport: RemoteTransportType?) {
    if (transport == null) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
}

/** 策略随临时 Client 的协程作用域传递，普通 Client 与 Host 沿用默认选路。 */
internal class RemotePrefetchRoute(val network: RemotePrefetchNetwork) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemotePrefetchRoute>
}
