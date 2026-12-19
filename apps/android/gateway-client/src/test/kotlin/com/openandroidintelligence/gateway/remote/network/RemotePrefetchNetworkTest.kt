package com.openandroidintelligence.gateway.remote.network

import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.transport.RtcChannelIdentity
import com.openandroidintelligence.gateway.remote.transport.RtcChannelState
import com.openandroidintelligence.gateway.remote.transport.RtcChunkCodec
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelPort
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.remote.transport.RtcTransportException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class RemotePrefetchNetworkTest {
    private val assigned = InetAddresses.parseNumericAddress("192.168.10.4")
    private val other = InetAddresses.parseNumericAddress("192.168.11.4")
    private val dual = PrefetchWifiAddresses(setOf(assigned), setOf(other), isOnlyWifi = false)

    @Test fun 共享待命通道只允许新鲜且匹配任务网络的候选对() = runTest {
        val route = SharedPrefetchRtcRoute()
        var online = true
        var timestamp = 0L
        val network = RemotePrefetchRtcNetwork({ online }, { dual })
        val valid = route.verify(network) { pairReport(++timestamp, candidate("host", "192.168.10.4")) }
        assertTrue(valid())
        route.changed()
        assertFalse(valid())
        val wrong = runCatching {
            route.verify(network) { pairReport(++timestamp, candidate("host", "192.168.11.4")) }
        }
        assertEquals("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE", (wrong.exceptionOrNull() as RemoteRpcException).code)
        val renewed = route.verify(network) { pairReport(++timestamp, candidate("host", "192.168.10.4")) }
        assertTrue(renewed())
        online = false
        assertFalse(renewed())
    }

    @Test fun 双WiFi优先使用本地地址而不是WiFi类型() {
        val policy = RemotePrefetchRtcNetwork({ true }, { dual })
        assertTrue(policy.accepts(candidate("host", "192.168.10.4")))
        assertFalse(policy.accepts(candidate("host", "192.168.11.4")))
        assertFalse(policy.accepts(candidate("host", "192.168.10.4", type = "cellular")))
        assertFalse(policy.accepts(candidate("host", "匿名.local")))
        assertFalse(policy.accepts(null))
        val overlapping = RemotePrefetchRtcNetwork({ true }, { dual.copy(otherWifi = setOf(assigned)) })
        assertFalse(overlapping.accepts(candidate("host", "192.168.10.4")))
    }

    @Test fun P2P与TURN按基址确认且沿用原候选对类型() {
        val policy = RemotePrefetchRtcNetwork({ true }, { dual })
        assertEquals("lan", selected(candidate("host", "192.168.10.4"), policy))
        assertEquals("p2p", selected(candidate("srflx", "203.0.113.2", "192.168.10.4"), policy))
        assertEquals("turn", selected(candidate("relay", "203.0.113.5", "192.168.10.4"), policy))
        assertThrows(RemoteRpcException::class.java) { selected(candidate("srflx", "203.0.113.2", "192.168.11.4"), policy) }
    }

    @Test fun 唯一WiFi可接受被脱敏的WiFi候选且候选收集仍包含WiFi() {
        var available = true
        val policy = RemotePrefetchRtcNetwork({ available }, { dual.copy(otherWifi = emptySet(), isOnlyWifi = true) })
        assertTrue(policy.accepts(candidate("srflx", "203.0.113.2")))
        assertFalse(policy.accepts(candidate("srflx", "203.0.113.2", type = "unknown")))
        assertEquals(0, policy.options.networkIgnoreMask and PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI)
        assertTrue(policy.options.networkIgnoreMask and PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR != 0)
        available = false
        assertFalse(policy.accepts(candidate("host", "192.168.10.4")))
    }

    @Test fun `换路立即阻止新查询且缓存报告不能恢复发送`() = runTest {
        val rtc = RtcFixture(backgroundScope)
        assertEquals("lan", rtc.confirmInitial())
        rtc.send()
        rtc.pairChanged()
        val request = async { rtc.send() }
        runCurrent()
        assertEquals(1, rtc.port.writes)
        assertEquals(RemoteTransportType.LAN, rtc.observer.observedTransport.value)
        rtc.dispatchRefresh()
        runCurrent()
        advanceTimeBy(150)
        runCurrent()
        assertEquals(1, rtc.port.writes)
        assertFalse(request.isCompleted)

        rtc.report = pairReport(3, candidate("srflx", "203.0.113.2", "192.168.10.4"))
        advanceTimeBy(100)
        runCurrent()
        request.await()
        assertEquals(2, rtc.port.writes)
        assertEquals(RemoteTransportType.P2P, rtc.observer.observedTransport.value)
    }

    @Test fun `再一次换路使在途报告失效且错误WiFi不会收到查询`() = runTest {
        val rtc = RtcFixture(backgroundScope)
        rtc.confirmInitial()
        rtc.pairChanged()
        rtc.dispatchRefresh()
        runCurrent()
        val late = CompletableDeferred<RTCStatsReport>()
        rtc.nextReport = { late.await() }
        advanceTimeBy(50)
        runCurrent()
        rtc.pairChanged()
        val request = async { runCatching { rtc.send() }.exceptionOrNull() }
        late.complete(pairReport(3, candidate("relay", "203.0.113.5", "192.168.10.4")))
        runCurrent()
        assertFalse(request.isCompleted)
        assertEquals(0, rtc.port.writes)

        rtc.report = pairReport(4, candidate("host", "192.168.11.4"))
        advanceTimeBy(100)
        runCurrent()
        assertEquals("RTC_CLOSED", (request.await() as RemoteRpcException).code)
        assertTrue(rtc.boundary.isClosed)
        assertEquals(0, rtc.port.writes)
    }

    @Test fun `只有被提名的统计无法恢复发送且等待支持取消和超时`() = runTest {
        val rtc = RtcFixture(backgroundScope)
        rtc.confirmInitial()
        rtc.pairChanged()
        val cancelled = launch { rtc.send() }
        runCurrent()
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)

        val request = async { runCatching { rtc.send() }.exceptionOrNull() }
        rtc.dispatchRefresh()
        runCurrent()
        val nominated = pairReport(3, candidate("host", "192.168.10.4"), selected = false)
        assertEquals("lan", readSelectedIceTransport(nominated))
        rtc.report = nominated
        advanceTimeBy(RTC_ROUTE_TIMEOUT_MILLIS + 1)
        assertEquals("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE", (request.await() as RemoteRpcException).code)
        assertEquals(0, rtc.port.writes)
    }

    @Test fun `后续分片遇到拔电计量网络或换路时不能交给原生通道`() = runTest {
        val changes: List<(RtcFixture) -> Unit> = listOf(
            { it.charging = false }, { it.wifiAvailable = false }, { it.pairChanged() },
        )
        for (change in changes) {
            val rtc = RtcFixture(backgroundScope)
            rtc.confirmInitial()
            rtc.port.onWrite = { change(rtc) }
            val failure = runCatching { rtc.send(ByteArray(RtcChunkCodec.PAYLOAD_BYTES + 1)) }.exceptionOrNull()
            assertTrue(failure is CancellationException || failure is RtcTransportException)
            assertEquals(1, rtc.port.writes)
        }
    }

    @Suppress("DEPRECATION") // Robolectric 使用网络类型建立默认网络映射。
    @Test fun `只有任务网络可安全用于原生选路时才探测直连`() {
        val manager = requireNotNull(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
        val connectivity = shadowOf(manager)
        val wifiInfo = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true)
        connectivity.setActiveNetworkInfo(wifiInfo)
        val assignedWifi = requireNotNull(manager.activeNetwork)
        val meteredWifi = ShadowNetwork.newInstance(42)
        connectivity.setNetworkCapabilities(assignedWifi, wifiCapabilities(unmetered = true))
        val route = RemotePrefetchNetwork(manager, assignedWifi)
        route.requireRtcAvailable()

        connectivity.addNetwork(meteredWifi, wifiInfo)
        connectivity.setNetworkCapabilities(meteredWifi, wifiCapabilities(unmetered = false))
        assertTrue(route.isAvailable())
        assertThrows(RemoteRpcException::class.java) { route.requireRtcAvailable() }

        connectivity.removeNetwork(meteredWifi)
        connectivity.setActiveNetworkInfo(null)
        assertThrows(RemoteRpcException::class.java) { route.requireRtcAvailable() }
    }

    private fun wifiCapabilities(unmetered: Boolean): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        if (unmetered) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Test fun 前台取消短时租约且第二个任务无法挤占现有租约() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val directory = Files.createTempDirectory("remote-history-prefetch-lease").toFile()
        val vault = RemoteCredentialVault(directory, TestProtector())
        val active = vault.activate("https://remote.example", "owner", vault.revokeActive())
        val runtime = RemoteAccountRuntime(context, this, vault = vault)
        val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val network = RemotePrefetchNetwork(manager, ShadowNetwork.newInstance(14))
        val entered = CompletableDeferred<Unit>()
        val checks = AtomicInteger()
        val released = CountDownLatch(1)
        val attempt = launch(Dispatchers.IO) {
            runtime.withHistoryPrefetchClient(active, "host", network, {
                if (checks.incrementAndGet() == 2) {
                    entered.complete(Unit)
                    check(released.await(5, TimeUnit.SECONDS))
                }
                true
            }) { _, _ -> error("HISTORY_PREFETCH_UNEXPECTED_CONNECTION") }
        }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(runtime.hasHistoryPrefetchLease)
            runtime.withHistoryPrefetchClient(active, "host", network, {
                error("HISTORY_PREFETCH_DUPLICATE_LEASE")
            }) { _, _ -> error("HISTORY_PREFETCH_UNEXPECTED_CONNECTION") }
            runtime.cancelHistoryPrefetch()
        } finally {
            released.countDown()
        }
        withTimeout(5_000) { attempt.join() }
        assertTrue(attempt.isCancelled)
        assertFalse(runtime.hasHistoryPrefetchLease)
        assertNull(runtime.account.value)
        assertFalse(runtime.standbyActive.value)
    }

    @Test fun `前台可在后台资格检查期间撤销连接租约`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val vault = RemoteCredentialVault(Files.createTempDirectory("remote-prefetch-check").toFile(), TestProtector())
        val active = vault.activate("https://remote.example", "owner", vault.revokeActive())
        val runtime = RemoteAccountRuntime(context, this, vault = vault)
        val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val network = RemotePrefetchNetwork(manager, ShadowNetwork.newInstance(14))
        val entered = CompletableDeferred<Unit>()
        val released = CountDownLatch(1)
        val attempt = launch(Dispatchers.IO) {
            runtime.withHistoryPrefetchClient(active, "host", network, {
                entered.complete(Unit)
                check(released.await(5, TimeUnit.SECONDS))
                true
            }) { _, _ -> error("HISTORY_PREFETCH_UNEXPECTED_CONNECTION") }
        }
        try {
            withTimeout(5_000) { entered.await() }
            assertTrue(runtime.hasHistoryPrefetchLease)
            runtime.cancelHistoryPrefetch()
        } finally {
            released.countDown()
        }
        withTimeout(5_000) { attempt.join() }
        assertTrue(attempt.isCancelled)
        assertFalse(runtime.hasHistoryPrefetchLease)
    }

    private class TestProtector : RemoteIdentityProtector {
        private val keys = mutableSetOf<String>()
        override fun hasKey(scopeKey: String) = scopeKey in keys
        override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray): ByteArray =
            plaintext.copyOf().also { keys += scopeKey }
        override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
    }

    private fun candidate(kind: String, address: String, related: String? = null, type: String = "wifi"): RTCStats {
        val fields = mutableMapOf<String, Any>("candidateType" to kind, "address" to address, "networkType" to type)
        if (related != null) fields["relatedAddress"] = related
        return RTCStats(0, "local-candidate", "local", fields)
    }

    private fun selected(local: RTCStats, policy: RemotePrefetchRtcNetwork): String {
        return readSelectedIceTransport(pairReport(0, local)) {
            if (!policy.accepts(it)) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
        }
    }

    private fun pairReport(timestamp: Long, local: RTCStats, selected: Boolean = true): RTCStatsReport =
        RTCStatsReport(timestamp, buildMap {
            if (selected) put("transport", RTCStats(timestamp, "transport", "transport", mapOf("selectedCandidatePairId" to "pair")))
            put("pair", RTCStats(timestamp, "candidate-pair", "pair", mapOf(
                "localCandidateId" to "local", "remoteCandidateId" to "remote", "state" to "succeeded", "nominated" to true,
            )))
            put("local", local)
            put("remote", RTCStats(timestamp, "remote-candidate", "remote", mapOf("candidateType" to "host")))
        })

    private inner class RtcFixture(scope: CoroutineScope) {
        private val tasks = ArrayDeque<Runnable>()
        private val local = candidate("host", "192.168.10.4")
        val port = RecordingRtcPort()
        var charging = true
        var wifiAvailable = true
        var report = pairReport(1, local)
        var nextReport: (suspend () -> RTCStatsReport)? = null
        private val route = RemotePrefetchRtcRoute(
            RemotePrefetchRtcNetwork({ wifiAvailable }, { dual }),
            requireCurrent = { if (!charging) throw CancellationException("HISTORY_PREFETCH_SUPERSEDED") },
            closePeer = ::close,
        )
        private val carrier = RtcDataChannelTransport(port.identity, route.guard(port), scope)
        val boundary = RemoteRtcCallbackBoundary({}, ::onClosing, Executor { it.run() })
        val observer = RtcTransportObserver(scope, boundary, Executor { tasks.addLast(it) }) {
            route.measure(::readStats)
        }

        suspend fun confirmInitial(): String {
            nextReport = { pairReport(1, local) }
            report = pairReport(2, local)
            return observer.selectedTransport()
        }

        private suspend fun readStats(): RTCStatsReport {
            val next = nextReport
            nextReport = null
            return next?.invoke() ?: report
        }

        fun pairChanged() {
            route.invalidate()
            observer.requestRefresh()
        }

        fun dispatchRefresh() = tasks.removeFirst().run()

        suspend fun send(bytes: ByteArray = byteArrayOf(1)) = route.sendCiphertext(carrier, bytes, observer::requestRefresh)

        private fun close() = boundary.close()

        private fun onClosing() {
            route.close()
            observer.close()
            carrier.close()
        }
    }

    private class RecordingRtcPort : RtcDataChannelPort {
        override val identity = RtcChannelIdentity(RemoteConnectionBinding("connection", "host", "client"), 1)
        override val label = RtcDataChannelTransport.CHANNEL_LABEL
        override val state = RtcChannelState.OPEN
        override val bufferedAmount = 0L
        var writes = 0
            private set
        var onWrite: () -> Unit = {}

        override fun observe(observer: RtcDataChannelPort.Observer?) = Unit

        override fun sendBinary(bytes: ByteArray): Boolean {
            writes++
            onWrite()
            return true
        }

        override fun close() = Unit
    }
}
