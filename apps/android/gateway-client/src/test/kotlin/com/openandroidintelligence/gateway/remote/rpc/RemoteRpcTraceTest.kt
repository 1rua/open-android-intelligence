package com.openandroidintelligence.gateway.remote.rpc

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.awaitCancellation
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
            repeat(129) { wire.event(it) }
            session.close()
            val event = byType("RPC_QUEUE").single { JsonFields.string(it, "result") == "FULL" }
            assertEquals("INCOMING", JsonFields.string(event, "reason"))
            assertEquals(42L, JsonFields.long(event, "generation"))
            assertEquals(128, JsonFields.int(event, "depth"))
            assertTrue(requireNotNull(JsonFields.long(event, "queuedBytes")) > 0)
            assertTrue(requireNotNull(JsonFields.long(event, "sequence")) > 0)
            assertEquals(1, byType("RPC_END").size)
            assertFalse(records.any { it.contains("private-") })
        } finally {
            GatewayLog.sink = previous
        }
    }

    @Test fun 慢订阅者阻塞能与收包积压区分并保留首次断因() = runTest {
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, data -> if (tag == "OaiConnection") records += data }
        try {
            val wire = EventWire()
            val session = RemoteRpcSession(scope, emptySet(), wire, backgroundScope)
            val blocked = backgroundScope.launch { session.events.collect { awaitCancellation() } }
            testScheduler.runCurrent()
            // 首帧交给订阅者后暂停它，收包协程继续逐帧解析。
            repeat(130) {
                wire.event(it)
                testScheduler.runCurrent()
            }
            blocked.cancel()
            session.close()
            val full = byType("RPC_QUEUE").single { JsonFields.string(it, "result") == "FULL" }
            assertEquals("SUBSCRIBER", JsonFields.string(full, "reason"))
            assertEquals(128, JsonFields.int(full, "depth"))
            val end = byType("RPC_END").single()
            assertEquals("EVENT_DELIVERY_FAILED", JsonFields.string(end, "reason"))
            assertTrue(requireNotNull(JsonFields.long(full, "sequence")) < requireNotNull(JsonFields.long(end, "sequence")))
            assertFalse(records.any { it.contains("private-") })
        } finally {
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
        override suspend fun send(bytes: ByteArray): Unit = error("本用例只接收事件")

        fun event(seq: Int) {
            val payload = obj("event" to "private-event", "data" to "private-content", "seq" to seq)
            val frame = obj("v" to 1, "id" to "private-id", "timestamp" to 1, "type" to "event", "payload" to payload)
            receive?.invoke(Json.canonical(frame).encodeToByteArray())
        }
    }
}
