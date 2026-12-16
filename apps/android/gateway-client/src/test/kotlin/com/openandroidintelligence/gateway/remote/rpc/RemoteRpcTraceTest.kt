package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRpcTraceTest {
    private val scope = RemoteRpcConnectionScope("private-origin", "private-account", "private-host",
        "private-client", "private-connection", 42)
    private val records = mutableListOf<String>()

    @Test fun 接收队列满能在通道关闭前判明积压且不泄漏消息与身份() = runTest {
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, data -> if (tag == "OaiConnection") records += data }
        try {
            val wire = EventWire()
            val session = RemoteRpcSession(scope, emptySet(), wire, backgroundScope)
            // 不推进收包协程，模拟后台调度完全停顿。
            repeat(257) { wire.event(it) }
            session.close()
            val event = byType("RPC_QUEUE").single { JsonFields.string(it, "result") == "FULL" }
            assertEquals("INCOMING", JsonFields.string(event, "reason"))
            assertEquals(42L, JsonFields.long(event, "generation"))
            assertEquals(256, JsonFields.int(event, "depth"))
            assertTrue(requireNotNull(JsonFields.long(event, "queuedBytes")) > 0)
            assertTrue(requireNotNull(JsonFields.long(event, "sequence")) > 0)
            assertEquals(1, byType("RPC_END").size)
            assertFalse(records.any { it.contains("private-") })
        } finally {
            GatewayLog.sink = previous
        }
    }

    @Test fun 慢订阅者超量明确失败而健康订阅和查询仍正常() = runTest {
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, data -> if (tag == "OaiConnection") records += data }
        val wire = EventWire()
        val session = RemoteRpcSession(scope, emptySet(), wire, backgroundScope)
        val resume = CompletableDeferred<Unit>()
        val received = mutableListOf<JsonValue>()
        val fast = backgroundScope.launch { session.events.collect { received += it.data } }
        val slow = backgroundScope.async { runCatching { session.events.collect { resume.await() } } }
        try {
            testScheduler.runCurrent()
            // 每次调度都允许健康订阅和响应处理继续。
            repeat(280) {
                wire.event(it, "message-$it")
                testScheduler.runCurrent()
            }
            val full = byType("RPC_QUEUE").single { JsonFields.string(it, "result") == "FULL" }
            assertEquals("SUBSCRIBER", JsonFields.string(full, "reason"))
            assertEquals(256, JsonFields.int(full, "depth"))
            assertTrue(byType("RPC_END").isEmpty())
            assertEquals(List(280) { JsonValue.JString("message-$it") }, received)
            assertEquals(obj("ok" to true), session.invoke("probe", obj()))
            resume.complete(Unit)
            val error = slow.await().exceptionOrNull() as RemoteRpcException
            assertEquals("EVENT_DELIVERY_FAILED", error.code)
            assertFalse(records.any { it.contains("private-") })
        } finally {
            fast.cancel()
            slow.cancel()
            session.close()
            GatewayLog.sink = previous
        }
    }

    @Test fun 一次回调突发覆盖现场最大一批并有余量接收实时事件() = runTest {
        val wire = EventWire()
        val closed = mutableListOf<String>()
        val session = RemoteRpcSession(scope, emptySet(), wire, backgroundScope, onClosed = closed::add)
        val received = mutableListOf<JsonValue>()
        val listening = backgroundScope.launch { session.events.collect { received += it.data } }
        testScheduler.runCurrent()
        repeat(221) { wire.event(it, "message-$it") }
        testScheduler.runCurrent()
        assertTrue(closed.isEmpty())
        assertEquals(List(221) { JsonValue.JString("message-$it") }, received)
        listening.cancel()
        session.close()
    }

    @Test fun 接收大帧累计字节超过预算时受控终止并可归因() = runTest {
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, data -> if (tag == "OaiConnection") records += data }
        val wire = EventWire()
        val closed = mutableListOf<String>()
        val session = RemoteRpcSession(scope, emptySet(), wire, backgroundScope, onClosed = closed::add)
        try {
            val body = "b".repeat(512 * 1024)
            repeat(15) { wire.event(it, body) }
            assertTrue(closed.isEmpty())
            wire.event(15, body)
            assertEquals(listOf("TRANSPORT_CLOSED"), closed)
            val full = byType("RPC_QUEUE").single { JsonFields.string(it, "result") == "BYTE_LIMIT" }
            assertEquals(15, JsonFields.int(full, "depth"))
            assertTrue(requireNotNull(JsonFields.long(full, "queuedBytes")) <= 8L * 1024 * 1024)
        } finally {
            session.close()
            GatewayLog.sink = previous
        }
    }

    private fun byType(type: String) = records.map { Json.parse(it) as JsonValue.JObject }
        .filter { JsonFields.string(it, "type") == type }

    private class EventWire : RemoteMessageTransport {
        private var receive: ((ByteArray) -> Unit)? = null
        private var onClosed: ((String) -> Unit)? = null
        override fun onMessage(handler: (ByteArray) -> Unit): AutoCloseable {
            receive = handler
            return AutoCloseable { receive = null }
        }

        override fun onClose(handler: (String) -> Unit): AutoCloseable {
            onClosed = handler
            return AutoCloseable { onClosed = null }
        }

        override suspend fun close() { onClosed?.invoke("private-close") }
        override suspend fun send(bytes: ByteArray) {
            val request = Json.parse(bytes.decodeToString()) as JsonValue.JObject
            check(JsonFields.string(JsonFields.obj(JsonFields.field(request, "payload")), "method") == "probe")
            val payload = obj("requestId" to JsonFields.string(request, "id"), "result" to obj("ok" to true))
            val reply = obj("v" to 1, "type" to "rpc.response", "timestamp" to 1, "payload" to payload)
            receive?.invoke(Json.canonical(reply).encodeToByteArray())
        }

        fun event(seq: Int, data: String = "private-content") {
            val payload = obj("event" to "private-event", "data" to data, "seq" to seq)
            val frame = obj("v" to 1, "id" to "private-id", "timestamp" to 1, "type" to "event", "payload" to payload)
            receive?.invoke(Json.canonical(frame).encodeToByteArray())
        }
    }
}
