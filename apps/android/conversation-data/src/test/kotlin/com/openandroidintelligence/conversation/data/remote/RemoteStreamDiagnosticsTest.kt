package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteStreamDiagnosticsTest {
    private val identity = RemoteRpcConnectionScope(
        "https://fixture-origin.example", "fixture-account", "fixture-host", "fixture-client", "fixture-connection", 47,
    )

    @Test fun `订阅仍在等待分片时日志可定位并与取回完成对应`() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val reply = obj("method" to "fixture-message")
        withConnectionLogs { logs ->
            val received = backgroundScope.async { CodexSessionCarrier(rpc).follow("fixture-thread").first { it == reply } }
            try {
                runCurrent()
                host.offerTransfer(reply)
                runCurrent()

                assertTrue(host.readRequest.isCompleted)
                assertFalse(received.isCompleted)
                val started = logs.events("STREAM_TRANSFER_READ").single()
                assertEquals("STARTED", started.text("result"))
                assertEquals("CHUNKED_FRAME", started.text("reason"))
                assertEquals(47L, started.number("generation"))
                assertNotNull(started.number("operation"))

                host.completeTransfer(reply)
                runCurrent()
                assertEquals(reply, received.await())
                val completed = logs.events("STREAM_TRANSFER_READ").last()
                assertEquals("COMPLETED", completed.text("result"))
                assertEquals(started.number("operation"), completed.number("operation"))
                assertEquals(47L, completed.number("generation"))
                assertTrue(requireNotNull(completed.number("durationMs")) >= 0L)
                assertTrue(logs.raw.none { "fixture-" in it || "FIXTURE_PRIVATE_ERROR" in it || host.opened.getCompleted() in it })
            } finally {
                received.cancel()
                rpc.close()
            }
        }
    }

    @Test fun 同连接另一个会话的高频事件不能挤断等待分片的会话() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val first = obj("method" to "fixture-first")
        val last = obj("method" to "fixture-last")
        val received = backgroundScope.async {
            runCatching { carrier.follow("fixture-thread").first { it == last } }
        }
        runCurrent()
        val other = backgroundScope.launch { carrier.follow("fixture-other").collect {} }
        try {
            runCurrent()
            host.offerTransfer(first)
            runCurrent()
            // 原会话等待大帧，后续少量正文仍应在取回后按序交付。
            repeat(24) {
                host.offerReply("fixture-reply-$it")
                runCurrent()
            }
            repeat(300) {
                host.offerFrame(first, "fixture-other")
                runCurrent()
            }
            host.completeTransfer(first)
            host.offerFrame(last, "fixture-thread")
            runCurrent()
            assertTrue(received.isCompleted)
            assertEquals(last, received.await().getOrThrow())
        } finally {
            other.cancel()
            received.cancel()
            rpc.close()
        }
    }

    @Test fun `下游仍未接收时记录流发送等待并在恢复后结束`() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val first = obj("method" to "fixture-first")
        val second = obj("method" to "fixture-second")
        val holdCollector = CompletableDeferred<Unit>()
        val delivered = mutableListOf<JsonValue>()
        withConnectionLogs { logs ->
            val collector = backgroundScope.launch {
                CodexSessionCarrier(rpc).follow("fixture-thread").buffer(0).collect { value ->
                    delivered += value
                    if (value == first) holdCollector.await()
                }
            }
            try {
                runCurrent()
                host.offerFrame(first)
                runCurrent()
                host.offerFrame(second)
                runCurrent()
                assertEquals(listOf(first), delivered.filter { it == first || it == second })

                advanceTimeBy(500)
                runCurrent()
                val waiting = logs.waits("CARRIER_SEND").single()
                assertEquals("WAITING", waiting.text("result"))
                assertEquals(47L, waiting.number("generation"))

                holdCollector.complete(Unit)
                runCurrent()
                assertEquals(listOf(first, second), delivered.filter { it == first || it == second })
                val completed = logs.waits("CARRIER_SEND").last()
                assertEquals("COMPLETED", completed.text("result"))
                assertEquals(waiting.number("operation"), completed.number("operation"))
                assertTrue(logs.raw.none { "fixture-" in it })
            } finally {
                collector.cancel()
                rpc.close()
            }
        }
    }

    @Test fun `仓储订阅卡住时能区分消费者耗时和发送等待并保持投递顺序`() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        val holdCollector = CompletableDeferred<Unit>()
        val received = mutableListOf<String>()
        val expected = List(11) { "fixture-reply-$it" }
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        withConnectionLogs { logs ->
            val collector = backgroundScope.launch {
                repository.observeEvents(scope).collect { event ->
                    val id = (event as? VerifiedConversationEvent.TimelineUpsert)?.message?.id ?: return@collect
                    received += id
                    if (id == expected.first()) holdCollector.await()
                }
            }
            try {
                repository.timeline(local, PageRequest())
                expected.forEach {
                    host.offerReply(it)
                    runCurrent()
                }
                assertEquals(expected.take(1), received)

                advanceTimeBy(500)
                runCurrent()
                val stages = listOf("REPOSITORY_SEND", "REPOSITORY_CONSUME")
                val waiting = stages.map { logs.waits(it).single() }
                assertTrue(waiting.all { it.text("result") == "WAITING" && it.number("generation") == 47L })

                holdCollector.complete(Unit)
                runCurrent()
                assertEquals(expected, received)
                stages.zip(waiting).forEach { (stage, start) ->
                    val completed = logs.waits(stage).last()
                    assertEquals("COMPLETED", completed.text("result"))
                    assertEquals(start.number("operation"), completed.number("operation"))
                }
                assertTrue(logs.raw.none { "fixture-" in it })
            } finally {
                collector.cancel()
                repository.close()
                rpc.close()
            }
        }
    }

    @Test fun `仓储事件回调挂起时记录等待并在恢复后发布给订阅方`() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val holdCallback = CompletableDeferred<Unit>()
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            onEvent = { _, _ -> holdCallback.await() })
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        withConnectionLogs { logs ->
            val observed = backgroundScope.async { repository.observeEvents(scope).first() }
            try {
                repository.timeline(local, PageRequest())
                host.offerReply("fixture-message")
                runCurrent()
                advanceTimeBy(500)
                runCurrent()
                assertFalse(observed.isCompleted)
                val waiting = logs.waits("REPOSITORY_ON_EVENT").single()
                assertEquals("WAITING", waiting.text("result"))
                assertEquals(47L, waiting.number("generation"))

                holdCallback.complete(Unit)
                runCurrent()
                assertEquals("fixture-message", (observed.await() as VerifiedConversationEvent.TimelineUpsert).message.id)
                val completed = logs.waits("REPOSITORY_ON_EVENT").last()
                assertEquals("COMPLETED", completed.text("result"))
                assertEquals(waiting.number("operation"), completed.number("operation"))
            } finally {
                observed.cancel()
                repository.close()
                rpc.close()
            }
        }
    }

    @Test fun `分片被宿主拒绝时保留错误并且连接日志自动脱敏`() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        withConnectionLogs { logs ->
            val received = backgroundScope.async {
                runCatching { CodexSessionCarrier(rpc).follow("fixture-thread").first { it.text("method") != null } }
            }
            try {
                runCurrent()
                host.offerTransfer(obj("method" to "fixture-message"))
                runCurrent()
                host.rejectTransfer()
                runCurrent()

                val failed = received.await().exceptionOrNull() as RemoteRpcException
                assertEquals("FIXTURE_PRIVATE_ERROR", failed.code)
                val events = logs.events("STREAM_TRANSFER_READ")
                assertEquals(listOf("STARTED", "FAILED"), events.map { it.text("result") })
                assertEquals(events.first().number("operation"), events.last().number("operation"))
                assertTrue(logs.raw.none { "fixture-" in it || "FIXTURE_PRIVATE_ERROR" in it || host.opened.getCompleted() in it })
            } finally {
                received.cancel()
                rpc.close()
            }
        }
    }

    @Test fun 第一次补读期间再次积压会通知每个窗口并保留新缺口() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        var held = CompletableDeferred<Unit>()
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local },
            onEvent = { _, _ -> held.await() })
        val surface = repository.openSurface { local }
        suspend fun overflow(batch: String) {
            held = CompletableDeferred()
            repeat(420) {
                host.offerFrame(host.replyFrame("$batch-$it"), "fixture-thread")
                runCurrent()
            }
            held.complete(Unit)
            runCurrent()
        }
        try {
            repository.timeline(local, PageRequest())
            overflow("first")
            val first = requireNotNull(repository.streamFailureDetail.first())
            assertEquals("EVENT_DELIVERY_FAILED", first.failure.code)
            host.holdHistory = CompletableDeferred()
            val reading = backgroundScope.async { repository.timeline(local, PageRequest()) }
            runCurrent()
            assertFalse(reading.isCompleted)
            overflow("second")
            host.holdHistory?.complete(Unit)
            reading.await()
            val second = requireNotNull(repository.streamFailureDetail.first())
            assertEquals("EVENT_DELIVERY_FAILED", second.failure.code)
            assertNotEquals(first, second)
            assertEquals(second, surface.streamFailureDetail.first())
            surface.timeline(local, PageRequest())
            assertNull(repository.streamFailureDetail.first())
        } finally {
            held.complete(Unit)
            host.holdHistory?.complete(Unit)
            surface.close()
            repository.close()
            rpc.close()
        }
    }

    @Test fun 回放在慢日志阈值前压满队列也能关联界面和仓储阻塞() = runTest {
        val host = RemoteStreamTestHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        val blocked = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        withConnectionLogs { logs ->
            val collector = backgroundScope.launch {
                repository.observeEvents(scope).collect { event ->
                    blocked.await()
                    if ((event as? VerifiedConversationEvent.TimelineUpsert)?.message?.id == "fixture-resumed") resumed.complete(Unit)
                }
            }
            try {
                repository.timeline(local, PageRequest())
                val originalStream = host.streamId("fixture-thread")
                // 逐帧调度并保持界面暂停，超过订阅与各级缓冲的总容量。
                repeat(420) {
                    host.offerReply("fixture-reply-$it")
                    runCurrent()
                }
                verifySubscriberBacklog(logs)
                assertTrue(logs.raw.none { "fixture-" in it })
                assertEquals(1, carrier.workspaces().size)

                blocked.complete(Unit)
                runCurrent()
                val failure = requireNotNull(repository.streamFailureDetail.first())
                assertEquals("EVENT_DELIVERY_FAILED", failure.failure.code)
                assertTrue("同一连接上的历史请求可以重建订阅", failure.canRetry)
                // 重开订阅只能接收之后的新帧，读回遗漏的历史前仍需保留重试入口。
                verifyRejectedHistory(host, repository, local)
                assertNotEquals(originalStream, host.streamId("fixture-thread"))
                assertEquals(failure, repository.streamFailureDetail.first())
                repository.timeline(local, PageRequest())
                assertNull(repository.streamFailureDetail.first())
                host.offerFrame(host.replyFrame("fixture-resumed"), "fixture-thread")
                runCurrent()
                assertTrue(resumed.isCompleted)
            } finally {
                blocked.complete(Unit)
                collector.cancel()
                repository.close()
                rpc.close()
            }
        }
    }

    private fun verifySubscriberBacklog(logs: ConnectionLogs) {
        val full = logs.events("RPC_QUEUE").single { it.text("result") == "FULL" }
        assertEquals("SUBSCRIBER", full.text("reason"))
        assertEquals(1L, full.number("repositoryConsume"))
        assertEquals(1L, full.number("repositorySend"))
        assertEquals(1L, full.number("carrierSend"))
    }

    private suspend fun verifyRejectedHistory(host: RemoteStreamTestHost, repository: RemoteConversationRepository, local: String) {
        host.rejectHistory = true
        val rejected = runCatching { repository.timeline(local, PageRequest()) }.exceptionOrNull()
        assertEquals("HISTORY_UNAVAILABLE", (rejected as RemoteRpcException).code)
        host.rejectHistory = false
    }

    @Test fun 分片读取完成后关闭应答迟到仍按序交付后续帧() = runTest {
        val host = RemoteStreamTestHost(holdClose = true)
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val value = obj("method" to "fixture-message")
        val following = host.deltaFrame("fixture-reply", "后续正文")
        val delivered = mutableListOf<JsonValue>()
        withConnectionLogs { logs ->
            val received = backgroundScope.launch {
                CodexSessionCarrier(rpc).follow("fixture-thread").collect { delivered += it }
            }
            try {
                runCurrent()
                host.offerTransfer(value)
                runCurrent()
                host.completeTransfer(value)
                runCurrent()
                assertEquals("COMPLETED", logs.events("STREAM_TRANSFER_READ").last().text("result"))
                assertTrue("关闭应答仍在等待时已读完的内容应可见", value in delivered)
                host.offerFrame(following)
                host.finishStream()
                runCurrent()
                val ended = obj("type" to "remote-stream-closed", "reason" to "completed")
                assertEquals(listOf(value, following, ended).map(Json::canonical),
                    delivered.filterNot { it.text("type") == "remote-stream-ready" }.map(Json::canonical))
                advanceTimeBy(5_001)
                runCurrent()
                assertEquals("TRANSFER_CLOSE", logs.events("STREAM_CLEANUP").single().text("reason"))
                assertEquals(1, CodexSessionCarrier(rpc).workspaces().size)
            } finally {
                received.cancel()
                rpc.close()
            }
        }
    }

    @Test fun 分片关闭超时只记录固定原因并继续投递成功读取的正文() = runTest {
        val host = RemoteStreamTestHost(holdClose = true)
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val value = obj("method" to "fixture-private-payload")
        withConnectionLogs { logs ->
            try {
                val received = backgroundScope.async { CodexSessionCarrier(rpc).follow("fixture-thread").first { it == value } }
                runCurrent()
                host.offerTransfer(value)
                runCurrent()
                host.completeTransfer(value)
                advanceTimeBy(5_001)
                runCurrent()
                assertEquals(value, received.await())
                val event = logs.events("STREAM_CLEANUP").single()
                assertEquals("TRANSFER_CLOSE", event.text("reason"))
                assertFalse(event.toString().contains("fixture-private"))
                assertEquals(1, CodexSessionCarrier(rpc).workspaces().size)
            } finally {
                rpc.close()
            }
        }
    }

    private suspend fun withConnectionLogs(block: suspend (ConnectionLogs) -> Unit) {
        val logs = ConnectionLogs()
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "OaiConnection") logs.raw.add(message) }
        try {
            block(logs)
        } finally {
            GatewayLog.sink = previous
        }
    }

    private class ConnectionLogs {
        val raw = ConcurrentLinkedQueue<String>()
        fun events(type: String) = raw.map(RemoteWireJson::parse).filter { it.text("type") == type }
        fun waits(reason: String) = events("STREAM_BACKPRESSURE").filter { it.text("reason") == reason }
    }
}
