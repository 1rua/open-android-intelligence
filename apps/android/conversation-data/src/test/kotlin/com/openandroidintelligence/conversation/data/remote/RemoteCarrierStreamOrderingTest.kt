package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteCarrierStreamOrderingTest {
    @Test fun 分片等待不被其他订阅的回放压满并且收尾事件按序到达() = runTest {
        val host = RemoteStreamTestHost()
        val scope = RemoteRpcConnectionScope(
            "https://fixture-origin.example", "fixture-account", "fixture-host", "fixture-client", "fixture-connection", 301,
        )
        val rpc = RemoteRpcSession(scope, setOf("codex.appserver.v1"), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val first = backgroundScope.async {
            runCatching { carrier.follow("fixture-thread").filter { it.text("type") != "remote-stream-ready" }.toList() }
        }
        val other = backgroundScope.async {
            runCatching { carrier.follow("fixture-other").filter { it.text("type") != "remote-stream-ready" }.toList() }
        }
        try {
            runCurrent()
            val chunked = host.replyFrame("fixture-chunked")
            host.offerTransfer(chunked)
            runCurrent()
            assertTrue(host.readRequest.isCompleted)

            val others = List(320) { obj("method" to "fixture-other-$it") }
            for (frame in others) {
                host.offerFrame(frame, "fixture-other")
                runCurrent()
            }
            val last = host.replyFrame("fixture-last")
            host.offerFrame(last, "fixture-thread")
            host.finishStream("fixture-thread")
            host.finishStream("fixture-other")
            runCurrent()

            assertFalse("分片仍在读取，订阅应当继续等待", first.isCompleted)
            val closed = obj("type" to "remote-stream-closed", "reason" to "completed")
            assertEquals(others + closed, other.await().getOrThrow())
            host.completeTransfer(chunked)
            runCurrent()
            assertEquals(listOf(chunked, last, closed).map(Json::canonical), first.await().getOrThrow().map(Json::canonical))
            assertEquals(1, carrier.workspaces().size)
        } finally {
            first.cancel()
            other.cancel()
            rpc.close()
        }
    }
}
