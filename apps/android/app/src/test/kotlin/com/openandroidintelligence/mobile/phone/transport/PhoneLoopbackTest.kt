package com.openandroidintelligence.mobile.phone.transport

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.Base64
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 只替换回环对端，检查异常分片时手机停止读取且仅释放本次句柄。 */
class PhoneLoopbackTest {
    @Test fun 空尾片正常结束且无需重复关闭() = runTest {
        val host = Host { if (it == 1) chunk("{}") else chunk("", done = true) }
        assertEquals(fields(), host.claim())
        assertEquals(2, host.reads)
        assertEquals(0, host.closed)
    }

    @Test fun 空片无进度立即停止读取() = runTest {
        val host = Host { if (it == 1) chunk("") else chunk("{}", done = true) }
        host.expectFailure("PHONE_CONTROL_NO_PROGRESS")
        assertEquals(1, host.reads)
    }

    @Test fun 连续微小分片有读取次数上限() = runTest {
        val host = Host { if (it <= 1_024) chunk(" ") else chunk("{}", done = true) }
        host.expectFailure("PHONE_CONTROL_TOO_MANY_CHUNKS")
        assertEquals(1_024, host.reads)
    }

    @Test fun 总量到达上限后拒绝任何额外字节() = runTest {
        val block = chunk(" ".repeat(64 * 1024))
        val host = Host { if (it <= 16) block else chunk("{}", done = true) }
        host.expectFailure("PHONE_CONTROL_TOO_LARGE")
        assertEquals(17, host.reads)
    }

    @Test fun 每片均未超时但累计过慢也必须结束() = runTest {
        val host = Host {
            delay(15_000)
            if (it == 1) chunk("{") else chunk("}", done = true)
        }
        host.expectFailure("PHONE_CONTROL_TIMEOUT")
        assertEquals(2, host.reads)
    }

    private fun chunk(text: String, done: Boolean = false) =
        fields("data" to Base64.getEncoder().encodeToString(text.encodeToByteArray()), "done" to done)

    private class Host(private val read: suspend (Int) -> JsonValue.JObject) : RemoteRpcChannel {
        override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "test", 1)
        override val capabilities = emptySet<String>()
        override val events = emptyFlow<RemoteRpcEvent>()
        var reads = 0
        var closed = 0
        private var handle: String? = null

        suspend fun claim() = PhoneLoopback(this) { check(closed == 0) }.claim(fields())

        suspend fun expectFailure(code: String) {
            try {
                claim()
                fail("必须拒绝异常响应")
            } catch (failure: IllegalStateException) {
                assertEquals(code, failure.message)
            }
            assertEquals(1, closed)
        }

        override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
            assertEquals("loopback.call", method)
            val id = params.uuid("id")
            if (params.text("op") == "http.open") {
                handle = id
                return fields("status" to 200)
            }
            assertEquals(handle, id)
            return when (params.text("op")) {
                "http.read" -> read(++reads)
                "close" -> fields("closed" to true).also { closed++ }
                else -> error("不支持的回环操作")
            }
        }

        override suspend fun close(): Unit = error("不得关闭聊天通道")
    }
}
