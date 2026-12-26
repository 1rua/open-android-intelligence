package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRpcSessionTest {
    private val identity = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
    private class Wire : RemoteMessageTransport {
        var receive: ((ByteArray) -> Unit)? = null
        var closed: ((String) -> Unit)? = null
        val writes = mutableListOf<ByteArray>()
        var afterWrite: ((ByteArray) -> Unit)? = null
        var closes = 0
        var failMessageDetach = false
        var beforeWrite: suspend () -> Unit = {}
        override suspend fun send(bytes: ByteArray) {
            beforeWrite()
            writes += bytes
            afterWrite?.invoke(bytes)
        }
        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable { receive = handler; return AutoCloseable { receive = null; if (failMessageDetach) throw IllegalStateException("模拟订阅解绑失败") } }
        override fun onClose(handler: (String) -> Unit): AutoCloseable { closed = handler; return AutoCloseable { closed = null } }
        override suspend fun close() { closes++ }
        fun respond(type: String, payload: JsonValue.JObject, id: String = "response") { receive?.invoke(Json.canonical(obj("v" to 1, "id" to id, "timestamp" to 1,
            "type" to type, "payload" to payload)).encodeToByteArray()) }
    }

    @Test fun RPC会话透传同一个路由流及后续变化() = runTest {
        val routes = MutableStateFlow<RemoteTransportType?>(null)
        val transport = object : RemoteMessageTransport by Wire() {
            override val activeTransport = routes.asStateFlow()
        }
        val channel: RemoteRpcChannel = RemoteRpcSession(identity, emptySet(), transport, backgroundScope)

        assertSame(transport.activeTransport, channel.activeTransport)
        assertNull(channel.activeTransport.value)
        routes.value = RemoteTransportType.LAN
        assertEquals(RemoteTransportType.LAN, channel.activeTransport.value)
        routes.value = RemoteTransportType.TURN
        assertEquals(RemoteTransportType.TURN, channel.activeTransport.value)
        channel.close()
    }

    @Test fun 旧RPC和消息通道实现默认没有路由() {
        val legacy = object : RemoteRpcChannel {
            override val scope = identity
            override val capabilities = emptySet<String>()
            override val events = emptyFlow<RemoteRpcEvent>()
            override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long) = obj()
            override suspend fun close() = Unit
        }

        assertNull(legacy.activeTransport.value)
        assertNull(Wire().activeTransport.value)
    }

    @Test fun 真实连接三种关闭均通知一次且普通观察取消不关闭连接() = runTest {
        for (reason in listOf("transport", "local", "parent")) {
            val wire = Wire(); val owner = SupervisorJob(backgroundScope.coroutineContext[Job])
            val notified = mutableListOf<RemoteRpcConnectionScope>(); val network = mutableListOf<String>()
            val host = object : RemoteRpcHostHandler {
                override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj()
                override fun events(scope: RemoteRpcConnectionScope) = kotlinx.coroutines.flow.flow<RemoteRpcEvent> { awaitCancellation() }
                override fun connectionClosed(scope: RemoteRpcConnectionScope) { notified += scope }
            }
            val session = RemoteRpcSession(identity, emptySet(), wire, CoroutineScope(backgroundScope.coroutineContext + owner), host,
                onClosed = { network += it })
            val observer = backgroundScope.launch { session.events.collect() }
            runCurrent(); observer.cancelAndJoin(); assertTrue(notified.isEmpty())
            when (reason) {
                "transport" -> wire.closed!!("TRANSPORT_CLOSED")
                "local" -> session.close()
                else -> owner.cancel()
            }
            runCurrent(); assertEquals(listOf(identity), notified); assertEquals(1, network.size)
            session.close(); runCurrent(); assertEquals(listOf(identity), notified)
            owner.cancel()
        }
    }

    @Test fun 单个解绑与关闭通知失败仍结束待响应事件和所有传输订阅() = runTest {
        val wire = Wire(); val closedScopes = mutableListOf<RemoteRpcConnectionScope>()
        val host = object : RemoteRpcHostHandler {
            override fun events(scope: RemoteRpcConnectionScope) = kotlinx.coroutines.flow.flow<RemoteRpcEvent> { awaitCancellation() }
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj()
            override fun connectionClosed(scope: RemoteRpcConnectionScope) { closedScopes += scope; throw IllegalStateException("模拟账本关闭失败") }
        }
        val session = RemoteRpcSession(identity, emptySet(), wire, backgroundScope, host) { throw IllegalStateException("模拟关闭通知失败") }
        val waiting = async { runCatching { session.invoke("session/prompt", obj(), "pending", 1000) }.exceptionOrNull() }
        val observer = backgroundScope.launch { runCatching { session.events.collect() } }
        runCurrent(); wire.failMessageDetach = true
        val failure = runCatching { wire.closed!!("TRANSPORT_CLOSED") }.exceptionOrNull() as RemoteRpcException
        assertEquals("CONNECTION_CLEANUP_FAILED", failure.code)
        runCurrent(); assertTrue(observer.isCompleted)
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, (waiting.await() as RemoteRpcException).deliveryOutcome)
        assertEquals(listOf(identity), closedScopes)
        assertNull(wire.receive); assertNull(wire.closed); assertTrue(wire.closes > 0)
        session.close(); assertEquals(1, closedScopes.size)
    }
    @Test fun 响应同步到达时等待已在发送前登记() = runTest {
        val wire = Wire(); val channel = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        wire.afterWrite = { wire.respond("rpc.response", obj("requestId" to "request", "result" to "ok")) }
        val result = async { channel.invoke("session/prompt", obj(), "request", 1000) }
        runCurrent(); assertEquals(JsonValue.JString("ok"), result.await()); assertEquals(1, wire.writes.size)
        channel.close()
    }
    @Test fun 已发送断线保持未知且关闭后不能自动重发() = runTest {
        val wire = Wire(); val channel = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        val result = async { runCatching { channel.invoke("session/prompt", obj(), "request", 1000) }.exceptionOrNull() }
        runCurrent(); assertEquals(1, wire.writes.size)
        wire.closed!!("TRANSPORT_CLOSED"); runCurrent()
        val failure = result.await() as RemoteRpcException
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, failure.deliveryOutcome)
        assertFalse(failure.confirmedNotDelivered)
        val next = runCatching { channel.invoke("session/prompt", obj(), "next", 1000) }.exceptionOrNull() as RemoteRpcException
        assertEquals(RemoteDeliveryOutcome.NOT_SENT, next.deliveryOutcome); assertEquals(1, wire.writes.size)
        assertTrue(next.confirmedNotDelivered)
        assertNull(wire.receive); assertTrue(wire.closes > 0)
    }
    @Test fun 明确拒绝与发送后超时分别返回拒绝和未知() = runTest {
        val wire = Wire(); val channel = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        val rejected = async { runCatching { channel.invoke("unsupported", obj(), "reject", 1000) }.exceptionOrNull() }
        runCurrent()
        wire.respond("rpc.error", obj("requestId" to "reject", "code" to "METHOD_NOT_FOUND", "message" to "合成错误原文",
            "details" to obj("upstream" to obj("code" to 429, "message" to "合成错误详情"))))
        runCurrent()
        val failure = rejected.await() as RemoteRpcException
        assertEquals("METHOD_NOT_FOUND", failure.code)
        assertEquals(RemoteDeliveryOutcome.REJECTED, failure.deliveryOutcome)
        assertFalse(failure.confirmedNotDelivered)
        assertEquals(RemoteRpcFailureOrigin.REMOTE, failure.origin)
        assertEquals("METHOD_NOT_FOUND", failure.diagnostic?.wireCode)
        assertEquals(Json.canonical(obj("code" to "METHOD_NOT_FOUND", "message" to "合成错误原文",
            "details" to obj("upstream" to obj("code" to 429, "message" to "合成错误详情")))),
            failure.diagnostic?.fields?.let(Json::canonical))
        assertFalse(failure.toString().contains("合成错误"))
        val timeout = async { runCatching { channel.invoke("session/prompt", obj(), "timeout", 1000) }.exceptionOrNull() }
        runCurrent(); advanceTimeBy(1001); runCurrent()
        val localTimeout = timeout.await() as RemoteRpcException
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, localTimeout.deliveryOutcome)
        assertEquals(RemoteRpcFailureOrigin.LOCAL_TRANSPORT, localTimeout.origin)
        assertNull(localTimeout.diagnostic)
        assertEquals(2, wire.writes.size); channel.close()
    }
    @Test fun 订阅或单次业务异常不关闭隧道及同一父级的主动客户端() = runTest {
        val inbound = Wire()
        val outbound = Wire()
        val closures = mutableListOf<String>()
        var eventAttempts = 0
        val host = object : RemoteRpcHostHandler {
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) =
                when (method) {
                    "failed" -> throw AssertionError("私有插件输入")
                    "cancelled" -> throw CancellationException("本次操作取消")
                    else -> obj("ready" to true)
                }
            override fun events(scope: RemoteRpcConnectionScope) = flow {
                if (eventAttempts++ == 0) throw IllegalStateException("私有投影内容")
                emit(RemoteRpcEvent("恢复采集", obj()))
                awaitCancellation()
            }
            override suspend fun failEventStreams(scope: RemoteRpcConnectionScope, emitFailure: suspend (RemoteRpcEvent) -> Unit) {
                emitFailure(RemoteRpcEvent("harness.remote.stream.closed", obj("streamId" to "affected-stream")))
            }
        }
        val session = RemoteRpcSession(identity, emptySet(), inbound, backgroundScope, host, closures::add)
        val activeClient = RemoteRpcSession(identity.copy(connectionId = "active-client"), emptySet(), outbound, backgroundScope)
        runCurrent()
        inbound.respond("rpc.request", obj("method" to "failed", "params" to obj()), "failed-id")
        inbound.respond("rpc.request", obj("method" to "cancelled", "params" to obj()), "cancelled-id")
        inbound.respond("rpc.request", obj("method" to "healthy", "params" to obj()), "healthy-id")
        inbound.respond("rpc.request", obj("method" to "harness.remote.stream.open", "params" to obj()), "stream-id")
        val unrelated = async { activeClient.invoke("session/list", obj(), "active-id", 1000) }
        runCurrent()
        outbound.respond("rpc.response", obj("requestId" to "active-id", "result" to "still-online"))
        runCurrent()

        assertEquals(JsonValue.JString("still-online"), unrelated.await())
        val responses = inbound.writes.map { it.decodeToString() }
        assertEquals(5, responses.size)
        assertEquals(2, eventAttempts)
        assertTrue(responses.any { it.contains("stream-id") && it.contains("ready") })
        assertTrue(responses.any { it.contains("affected-stream") && it.contains("harness.remote.stream.closed") })
        assertTrue(responses.any { it.contains("恢复采集") })
        assertTrue(responses.any { it.contains("failed-id") && it.contains("RPC_FAILED") })
        assertTrue(responses.any { it.contains("healthy-id") && it.contains("ready") })
        assertTrue(responses.none { it.contains("私有") || it.contains("cancelled-id") })
        assertEquals(emptyList<String>(), closures)
        assertEquals(0, inbound.closes)
        session.close()
        activeClient.close()
    }

    @Test fun 调用方超时不会中断已进入传输的写入或关闭连接() = runTest {
        val wire = Wire()
        val session = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        val allowWrite = CompletableDeferred<Unit>()
        wire.beforeWrite = { allowWrite.await() }
        val result = async { runCatching { session.invoke("slow", obj(), "timed-out", 10) }.exceptionOrNull() }
        runCurrent()
        advanceTimeBy(11)
        runCurrent()
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, (result.await() as RemoteRpcException).deliveryOutcome)
        allowWrite.complete(Unit)
        runCurrent()
        assertEquals(1, wire.writes.size)
        assertEquals(0, wire.closes)
        val next = async { session.invoke("healthy", obj(), "next", 1000) }
        runCurrent()
        wire.respond("rpc.response", obj("requestId" to "next", "result" to "ok"))
        assertEquals(JsonValue.JString("ok"), next.await())
        session.close()
    }

    @Test fun 外层超时撤销未发送的登记并保留超时归属() = runTest {
        val wire = Wire()
        val tasks = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                tasks.addLast(block)
            }
        }
        val worker = CoroutineScope(backgroundScope.coroutineContext + dispatcher)
        val session = RemoteRpcSession(identity, emptySet(), wire, worker)
        tasks.removeFirst().run()
        try {
            val evidence = RemoteRpcCancellationEvidence(identity, "pending")
            val response = withTimeoutOrNull(10) {
                withContext(evidence) { session.invoke("method", obj(), "pending", 1000) }
            }
            assertNull(response)
            assertTrue(evidence.retiredBeforeSend)
            assertEquals(1, tasks.size)
            tasks.removeFirst().run()
            assertTrue(wire.writes.isEmpty())
        } finally {
            session.close()
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    @Test fun 外层超时保留已交给传输的写入且不报告未发送() = runTest {
        val wire = Wire()
        val enteredTransport = CompletableDeferred<Unit>()
        val allowWrite = CompletableDeferred<Unit>()
        wire.beforeWrite = { enteredTransport.complete(Unit); allowWrite.await() }
        val session = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        val evidence = RemoteRpcCancellationEvidence(identity, "in-transport")
        val waiting = async {
            withTimeoutOrNull(10) {
                withContext(evidence) { session.invoke("method", obj(), "in-transport", 1000) }
            }
        }
        enteredTransport.await()
        assertNull(waiting.await())
        assertFalse(evidence.retiredBeforeSend)
        assertTrue(wire.writes.isEmpty())
        allowWrite.complete(Unit)
        runCurrent()
        assertEquals(1, wire.writes.size)
        session.close()
    }

    @Test fun 受保护请求等待发送权时可超时和取消且均未发送() = runTest {
        val wire = Wire()
        val unlockSend = CompletableDeferred<Unit>()
        val transport = object : RemoteMessageTransport by wire {
            override suspend fun send(bytes: ByteArray, canSend: () -> Boolean) {
                unlockSend.await()
                if (canSend()) wire.send(bytes)
            }
        }
        val session = RemoteRpcSession(identity, emptySet(), transport, backgroundScope)
        val evidence = RemoteRpcCancellationEvidence(identity, "cancelled")
        val targetLock = Any()
        try {
            val timeout = async {
                runCatching {
                    withContext(RemoteRpcSendGuard(targetLock) { true }) { session.invoke("stop", obj(), "timeout", 10) }
                }.exceptionOrNull() as RemoteRpcException
            }
            val cancelled = async {
                withTimeoutOrNull(10) {
                    withContext(evidence + RemoteRpcSendGuard(targetLock) { true }) { session.invoke("stop", obj(), "cancelled") }
                }
            }
            runCurrent()
            advanceTimeBy(11)
            assertEquals("RPC_TIMEOUT", timeout.await().code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, timeout.await().deliveryOutcome)
            assertNull(cancelled.await())
            assertTrue(evidence.retiredBeforeSend)

            unlockSend.complete(Unit)
            runCurrent()
            assertTrue(wire.writes.isEmpty())
            assertEquals(0, wire.closes)
        } finally {
            session.close()
        }
    }

    @Test fun 发送身份检查与认领都持有目标锁() {
        val targetLock = Any()
        val boundary = mutableListOf<String>()
        val guard = RemoteRpcSendGuard(targetLock) {
            assertTrue(Thread.holdsLock(targetLock))
            boundary += "check"
            true
        }
        val claimed = guard.claimIfCurrent {
            assertTrue(Thread.holdsLock(targetLock))
            boundary += "claim"
            true
        }
        assertTrue(claimed.getOrThrow())
        assertEquals(listOf("check", "claim"), boundary)
        assertFalse(Thread.holdsLock(targetLock))
    }

    @Test fun 同步事件回调执行时其他线程可登记RPC() = runTest {
        val wire = Wire()
        val session = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        try {
            val registration = FutureTask {
                runBlocking {
                    launch(start = CoroutineStart.UNDISPATCHED) { session.invoke("next", obj()) }.cancelAndJoin()
                }
            }
            val observed = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                val event = session.events.first()
                // 订阅者可能在投递线程直接执行。另一线程的登记必须能在回调返回前完成。
                thread(isDaemon = true, block = registration::run)
                registration.get(5, TimeUnit.SECONDS)
                event.event
            }
            wire.respond("event", obj("event" to "session.changed", "data" to obj(), "seq" to 1))
            assertEquals("session.changed", observed.await())
        } finally {
            session.close()
        }
    }

    @Test fun 关闭结束旧事件且迟到帧不能投给新连接() = runTest {
        val wire = Wire(); val old = RemoteRpcSession(identity, emptySet(), wire, backgroundScope)
        val observed = mutableListOf<RemoteRpcEvent>()
        val observer = backgroundScope.launch { runCatching { old.events.collect { observed += it } } }
        runCurrent(); wire.respond("event", obj("event" to "session.changed", "data" to "before", "seq" to 1)); runCurrent()
        assertEquals(1, observed.size); old.close(); runCurrent(); assertTrue(observer.isCompleted)
        wire.respond("event", obj("event" to "session.changed", "data" to "late", "seq" to 2)); runCurrent(); assertEquals(1, observed.size)
    }
}
