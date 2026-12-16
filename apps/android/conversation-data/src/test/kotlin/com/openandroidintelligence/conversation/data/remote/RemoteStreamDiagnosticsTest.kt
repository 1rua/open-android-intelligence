package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.ports.ConversationScope
import com.openandroidintelligence.conversation.ports.PageRequest
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteMessageTransport
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSession
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteStreamDiagnosticsTest {
    private val identity = RemoteRpcConnectionScope(
        "https://fixture-origin.example", "fixture-account", "fixture-host", "fixture-client", "fixture-connection", 47,
    )

    @Test fun `订阅仍在等待分片时日志可定位并与取回完成对应`() = runTest {
        val host = StreamHost()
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

    @Test fun `下游仍未接收时记录流发送等待并在恢复后结束`() = runTest {
        val host = StreamHost()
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
        val host = StreamHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        val holdCollector = CompletableDeferred<Unit>()
        val received = mutableListOf<String>()
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        withConnectionLogs { logs ->
            val collector = backgroundScope.launch {
                repository.observeEvents(scope).collect { event ->
                    val id = (event as? VerifiedConversationEvent.TimelineUpsert)?.message?.id ?: return@collect
                    received += id
                    if (id == "fixture-first") holdCollector.await()
                }
            }
            try {
                repository.timeline(local, PageRequest())
                host.offerReply("fixture-first")
                runCurrent()
                host.offerReply("fixture-second")
                runCurrent()
                assertEquals(listOf("fixture-first"), received)

                advanceTimeBy(500)
                runCurrent()
                val stages = listOf("REPOSITORY_SEND", "REPOSITORY_CONSUME")
                val waiting = stages.map { logs.waits(it).single() }
                assertTrue(waiting.all { it.text("result") == "WAITING" && it.number("generation") == 47L })

                holdCollector.complete(Unit)
                runCurrent()
                assertEquals(listOf("fixture-first", "fixture-second"), received)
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
        val host = StreamHost()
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
        val host = StreamHost()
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

    @Test fun 回放在慢日志阈值前压满队列也能关联界面和仓储阻塞() = runTest {
        val host = StreamHost()
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val carrier = CodexSessionCarrier(rpc)
        val local = RemoteLocalIds.encode("fixture-thread")
        val repository = RemoteConversationRepository(carrier, carrier.workspaces().single(), backgroundScope, { local })
        val blocked = CompletableDeferred<Unit>()
        val scope = ConversationScope("fixture-profile", "fixture-endpoint", "fixture-account", "fixture-install")
        withConnectionLogs { logs ->
            val collector = backgroundScope.launch {
                repository.observeEvents(scope).collect { blocked.await() }
            }
            try {
                repository.timeline(local, PageRequest())
                // 现场第二次重连回放 197 帧，逐帧让出 RPC 调度权，保持界面暂停。
                repeat(197) {
                    host.offerReply("fixture-reply-$it")
                    runCurrent()
                }
                val full = logs.events("RPC_QUEUE").single { it.text("result") == "FULL" }
                assertEquals("SUBSCRIBER", full.text("reason"))
                assertEquals(1L, full.number("repositoryConsume"))
                assertEquals(1L, full.number("repositorySend"))
                assertEquals(1L, full.number("carrierSend"))
                assertTrue(logs.raw.none { "fixture-" in it })
            } finally {
                blocked.complete(Unit)
                collector.cancel()
                repository.close()
                rpc.close()
            }
        }
    }

    @Test fun 分片读取完成后关闭应答迟到也能在队列满时观察() = runTest {
        val host = StreamHost(holdClose = true)
        val rpc = RemoteRpcSession(identity, emptySet(), host, backgroundScope)
        val value = obj("method" to "fixture-message")
        withConnectionLogs { logs ->
            val received = backgroundScope.async { CodexSessionCarrier(rpc).follow("fixture-thread").first { it == value } }
            try {
                runCurrent()
                host.offerTransfer(value)
                runCurrent()
                host.completeTransfer(value)
                runCurrent()
                assertEquals("COMPLETED", logs.events("STREAM_TRANSFER_READ").last().text("result"))
                assertFalse(received.isCompleted)
                repeat(151) {
                    host.offerReply("fixture-reply-$it")
                    runCurrent()
                }
                val full = logs.events("RPC_QUEUE").single { it.text("result") == "FULL" }
                assertEquals("SUBSCRIBER", full.text("reason"))
                assertEquals(1L, full.number("transferClose"))
            } finally {
                received.cancel()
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

    private class StreamHost(private val holdClose: Boolean = false) : RemoteMessageTransport {
        private var onMessage: ((ByteArray) -> Unit)? = null
        private var eventSequence = 0L
        val opened = CompletableDeferred<String>()
        val readRequest = CompletableDeferred<String>()

        override suspend fun send(bytes: ByteArray) {
            val request = RemoteWireJson.decode(bytes)
            val id = request.requiredText("id")
            val payload = requireNotNull(request.at("payload"))
            val params = requireNotNull(payload.at("params"))
            when (payload.requiredText("method")) {
                "codex.app.call" -> respond(id, workspaceResult(params))
                "codex.app.transfer.open", "codex.app.transfer.chunk" -> respond(id, obj())
                "codex.app.transfer.commit" -> respond(id, obj("kind" to "inline",
                    "response" to obj("records" to emptyList<JsonValue>(), "cursor" to 0L)))
                "codex.app.stream.open" -> {
                    respond(id, obj())
                    opened.complete(params.requiredText("streamId"))
                }
                "codex.app.transfer.read" -> readRequest.complete(id)
                "codex.app.transfer.close" -> if (!holdClose) respond(id, obj())
                "codex.app.stream.close" -> respond(id, obj())
                else -> error("收到超出订阅协议的请求")
            }
        }

        private fun workspaceResult(params: JsonValue): JsonValue {
            require(params.requiredText("method") == "project/list") { "收到超出工作区协议的请求" }
            val project = obj("id" to "fixture-project", "roots" to listOf(obj("path" to "/fixture-dir")))
            return obj("data" to listOf(project))
        }

        suspend fun offerFrame(value: JsonValue) =
            deliver("event", obj("seq" to ++eventSequence, "event" to "codex.app.frame",
                "data" to obj("streamId" to opened.await(), "frame" to value)))

        suspend fun offerReply(id: String) = offerFrame(obj(
            "method" to "item/completed",
            "params" to obj("threadId" to "fixture-thread", "turnId" to "fixture-turn",
                "item" to obj("id" to id, "type" to "agentMessage", "text" to "fixture-text")),
        ))

        suspend fun offerTransfer(value: JsonValue) {
            val descriptor = obj(
                "kind" to "chunked", "transferId" to "fixture-transfer",
                "totalBytes" to Json.canonical(value).encodeToByteArray().size, "totalChunks" to 1,
            )
            deliver("event", obj("seq" to ++eventSequence, "event" to "codex.app.frame",
                "data" to obj("streamId" to opened.await(), "transfer" to descriptor)))
        }

        suspend fun completeTransfer(value: JsonValue) {
            val data = Base64.getEncoder().encodeToString(Json.canonical(value).encodeToByteArray())
            respond(readRequest.await(), obj("transferId" to "fixture-transfer", "index" to 0, "data" to data))
        }

        suspend fun rejectTransfer() =
            deliver("rpc.error", obj("requestId" to readRequest.await(),
                "code" to "FIXTURE_PRIVATE_ERROR", "message" to "fixture-error-message"))

        private fun respond(id: String, result: JsonValue) =
            deliver("rpc.response", obj("requestId" to id, "result" to result))

        private fun deliver(type: String, payload: JsonValue) {
            onMessage?.invoke(Json.canonical(obj("v" to 1, "id" to "fixture-envelope", "timestamp" to 1,
                "type" to type, "payload" to payload)).encodeToByteArray())
        }

        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            onMessage = handler
            return AutoCloseable { onMessage = null }
        }

        override fun onClose(handler: (String) -> Unit) = AutoCloseable {}
        override suspend fun close() = Unit
    }
}
