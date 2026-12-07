package com.openandroidintelligence.gateway.remote.network

import android.net.ConnectivityManager
import android.net.InetAddresses
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemotePrefetchNetworkTest {
    private val assigned = InetAddresses.parseNumericAddress("192.168.10.4")
    private val other = InetAddresses.parseNumericAddress("192.168.11.4")
    private val dual = PrefetchWifiAddresses(setOf(assigned), setOf(other), isOnlyWifi = false)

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
        assertFalse(runtime.hostStandby.value)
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
        val report = RTCStatsReport(0, mapOf(
            "transport" to RTCStats(0, "transport", "transport", mapOf("selectedCandidatePairId" to "pair")),
            "pair" to RTCStats(0, "candidate-pair", "pair", mapOf("localCandidateId" to "local", "remoteCandidateId" to "remote")),
            "local" to local,
            "remote" to RTCStats(0, "remote-candidate", "remote", mapOf("candidateType" to "host")),
        ))
        return readSelectedIceTransport(report) {
            if (!policy.accepts(it)) throw RemoteRpcException("HISTORY_PREFETCH_RTC_WIFI_UNAVAILABLE")
        }
    }
}
