package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.RTCStats
import org.webrtc.RTCStatsReport

@OptIn(ExperimentalCoroutinesApi::class)
class RtcTransportObserverTest {
    @Test fun 按两侧候选类型确认实际路由() {
        val cases = listOf(
            Triple(null, "host", null),
            Triple("srflx", null, null),
            Triple(null, null, null),
            Triple("", "host", null),
            Triple("host", " \t", null),
            Triple("unknown", "host", null),
            Triple("host", "unknown", null),
            Triple(1, "host", null),
            Triple(null, " relay ", "turn"),
            Triple("RELAY", null, "turn"),
            Triple("host", "host", "lan"),
            Triple(" SRFLX ", "host", "p2p"),
            Triple("host", "PRFLX", "p2p"),
        )
        for ((local, remote, expected) in cases) {
            assertEquals("local=$local, remote=$remote", expected, classifyIceCandidatePairTransport(local, remote))
        }
    }

    @Test fun 候选对缺失与无法分类使用同一错误码() {
        val reports = listOf(RTCStatsReport(0L, emptyMap()), candidatePairReport(null, "host"))
        for (report in reports) {
            val failure = assertThrows(RemoteRpcException::class.java) { readSelectedIceTransport(report) }
            assertEquals("RTC_SELECTED_PAIR_UNAVAILABLE", failure.code)
        }
    }

    @Test fun 异步刷新遇到不可分类候选对时保持未确认或最后确认路由() = runTest {
        lateinit var report: RTCStatsReport
        var queries = 0
        val fixture = Fixture(backgroundScope) {
            queries++
            readSelectedIceTransport(report)
        }
        val changes = listOf(
            Triple(null, "host", null),
            Triple("host", "host", RemoteTransportType.LAN),
            Triple("srflx", null, RemoteTransportType.LAN),
            Triple(null, "relay", RemoteTransportType.TURN),
            Triple("host", "unknown", RemoteTransportType.TURN),
        )
        for ((local, remote, expected) in changes) {
            report = candidatePairReport(local, remote)
            fixture.observer.requestRefresh()
            fixture.dispatchNext()
            runCurrent()
            assertEquals("local=$local, remote=$remote", expected, fixture.observer.observedTransport.value)
        }
        assertEquals(changes.size, queries)
        assertFalse(fixture.boundary.isClosed)
        assertEquals(0, fixture.closingCalls)
    }

    @Test fun 回调异步移交且密集事件合并成一次后续查询() = runTest {
        val firstResult = CompletableDeferred<String>()
        var queries = 0
        val fixture = Fixture(backgroundScope) {
            if (++queries == 1) firstResult.await() else "turn"
        }

        repeat(100) { fixture.observer.requestRefresh() }
        runCurrent()
        assertEquals(1, fixture.dispatched.size)
        assertEquals(0, queries)

        fixture.dispatchNext()
        runCurrent()
        assertEquals(1, queries)
        repeat(100) { fixture.observer.requestRefresh() }
        fixture.dispatchNext()
        runCurrent()
        assertEquals(1, queries)

        firstResult.complete("lan")
        runCurrent()
        assertEquals(2, queries)
        assertEquals(RemoteTransportType.TURN, fixture.observer.observedTransport.value)
    }

    @Test fun 统计失败超时和无效结果保留确认路由并继续监听() = runTest {
        var getStats: suspend () -> String = { "lan" }
        val fixture = Fixture(backgroundScope) { getStats() }
        assertEquals("lan", fixture.observer.selectedTransport())
        assertEquals(RemoteTransportType.LAN, fixture.observer.observedTransport.value)

        val failures = listOf<suspend () -> String>(
            { fixture.boundary.native(closeOnFailure = false) { throw RemoteRpcException("RTC_STATS_FAILED") } },
            { withTimeout(10) { awaitCancellation() } },
            { "relay" },
            { "unknown" },
        )
        for (failure in failures) {
            getStats = failure
            fixture.observer.requestRefresh()
            fixture.dispatchNext()
            runCurrent()
            advanceTimeBy(11)
            runCurrent()
            assertEquals(RemoteTransportType.LAN, fixture.observer.observedTransport.value)
            assertFalse(fixture.boundary.isClosed)
            assertEquals(0, fixture.closingCalls)
        }

        getStats = { "p2p" }
        fixture.observer.requestRefresh()
        fixture.dispatchNext()
        runCurrent()
        assertEquals(RemoteTransportType.P2P, fixture.observer.observedTransport.value)
    }

    @Test fun 关闭取消未完成查询并丢弃迟到结果和回调() = runTest {
        var queries = 0
        lateinit var nativeReply: CancellableContinuation<String>
        val fixture = Fixture(backgroundScope) {
            if (++queries == 1) "lan" else suspendCancellableCoroutine { nativeReply = it }
        }
        fixture.observer.selectedTransport()
        fixture.observer.requestRefresh()
        fixture.dispatchNext()
        runCurrent()
        assertTrue(nativeReply.isActive)

        fixture.observer.requestRefresh()
        fixture.boundary.close()
        assertTrue(nativeReply.isCancelled)
        nativeReply.resume("turn")
        fixture.dispatchNext()
        fixture.observer.requestRefresh()
        runCurrent()

        assertTrue(fixture.dispatched.isEmpty())
        assertEquals(2, queries)
        assertEquals(1, fixture.closingCalls)
        assertEquals(RemoteTransportType.LAN, fixture.observer.observedTransport.value)
    }

    @Test fun 刷新调度被拒绝仍保留连接并允许下一次派发() = runTest {
        val fixture = Fixture(backgroundScope) { "turn" }
        fixture.rejectDispatch = true
        fixture.observer.requestRefresh()
        assertEquals(0, fixture.closingCalls)

        fixture.rejectDispatch = false
        fixture.observer.requestRefresh()
        fixture.dispatchNext()
        runCurrent()
        assertEquals(RemoteTransportType.TURN, fixture.observer.observedTransport.value)
    }

    private fun candidatePairReport(localType: String?, remoteType: String?): RTCStatsReport = RTCStatsReport(
        0L,
        buildMap {
            put("transport", RTCStats(0L, "transport", "transport", mapOf("selectedCandidatePairId" to "pair")))
            put("pair", RTCStats(0L, "candidate-pair", "pair", mapOf(
                "localCandidateId" to "local", "remoteCandidateId" to "remote",
            )))
            if (localType != null) put("local", RTCStats(0L, "local-candidate", "local", mapOf("candidateType" to localType)))
            if (remoteType != null) put("remote", RTCStats(0L, "remote-candidate", "remote", mapOf("candidateType" to remoteType)))
        },
    )

    private class Fixture(scope: CoroutineScope, getStats: suspend () -> String) {
        val dispatched = ArrayDeque<Runnable>()
        var closingCalls = 0
        var rejectDispatch = false
        val boundary = RemoteRtcCallbackBoundary({}, ::onClosing, Executor { it.run() })
        val observer = RtcTransportObserver(scope, boundary, Executor {
            if (rejectDispatch) throw RejectedExecutionException()
            dispatched.addLast(it)
        }, getStats)

        fun dispatchNext() { dispatched.removeFirst().run() }

        private fun onClosing() {
            closingCalls++
            observer.close()
        }
    }
}
