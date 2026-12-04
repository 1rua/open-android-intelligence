package com.openandroidintelligence.mobile.diagnostics

import com.openandroidintelligence.gateway.remote.network.RemoteServerApi
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RuntimeConnectionDiagnosticsTest {
    @get:Rule val directory = TemporaryFolder()

    @Test fun `建链内部超时在传播同一异常前已持久化`() = runTest {
        val store = newStore()
        val trace = CancellationTrace()
        val failure = runCatching {
            trace.connect(RuntimeDiagnostics(store)) { withTimeout(100) { awaitCancellation() } }
        }.exceptionOrNull()

        assertEquals(TimeoutCancellationException::class.java, failure?.javaClass)
        trace.assertPreserved()
        val saved = newStore().snapshot().records
        assertEquals(listOf(RuntimeLogEvent.CONNECTION_ATTEMPT, RuntimeLogEvent.CONNECTION_FAILED), saved.map { it.event })
        assertEquals(RuntimeLogLevel.ERROR, saved.last().level)
        assertEquals(RuntimeLogCode.TIMEOUT, saved.last().code)
    }

    @Test fun `身份查询的 HTTP 超时在返回后可读到错误日志`() = runTest {
        val client = OkHttpClient.Builder().addInterceptor { throw SocketTimeoutException("fixture-private-http-failure") }.build()
        val api = RemoteServerApi("https://timeout.example", client)
        var original: RemoteRpcException? = null
        val failure = runCatching {
            RuntimeDiagnostics(newStore()).connect {
                try {
                    api.peer("a".repeat(32), "fixture-private-host")
                    error("测试请求应当超时")
                } catch (cause: RemoteRpcException) {
                    original = cause
                    throw cause
                }
            }
        }.exceptionOrNull()

        assertNotNull(original)
        assertSame(original, failure)
        assertEquals("CONNECTION_FAILED", original?.code)
        val error = newStore().snapshot().records.single { it.event == RuntimeLogEvent.CONNECTION_FAILED }
        assertEquals(RuntimeLogLevel.ERROR, error.level)
        assertEquals(RuntimeLogCode.TIMEOUT, error.code)
        assertFalse(directory.root.resolve("runtime-log-v1.jsonl").readText().contains("fixture-private"))
    }

    @Test fun `主动取消保留同一异常且按取消记录`() = runTest {
        val store = newStore()
        val trace = CancellationTrace()
        val connection = launch(start = CoroutineStart.UNDISPATCHED) {
            trace.connect(RuntimeDiagnostics(store)) { awaitCancellation() }
        }
        connection.cancel(CancellationException("test-private-cancellation"))
        connection.join()

        trace.assertPreserved()
        assertCancellationLogged(store)
        assertFalse(directory.root.resolve("runtime-log-v1.jsonl").readText().contains("test-private-cancellation"))
    }

    @Test fun `上层请求截止时按取消记录`() = runTest {
        val store = newStore()
        val trace = CancellationTrace()
        val failure = runCatching {
            withTimeout(100) { trace.connect(RuntimeDiagnostics(store)) { awaitCancellation() } }
        }.exceptionOrNull()

        assertEquals(TimeoutCancellationException::class.java, failure?.javaClass)
        trace.assertPreserved()
        assertCancellationLogged(store)
    }

    private fun assertCancellationLogged(store: RuntimeLogStore) {
        // 同步标记提交前面的普通记录，让断言不依赖后台批量写入的时机。
        store.record(RuntimeLogLevel.ERROR, RuntimeLogEvent.RTC_DIAGNOSTIC, RuntimeLogCode.RTC_TEXT_DECODE_FAILED)
        val failure = newStore().snapshot().records.single { it.event == RuntimeLogEvent.CONNECTION_FAILED }
        assertEquals(RuntimeLogLevel.WARN, failure.level)
        assertEquals(RuntimeLogCode.CANCELLED, failure.code)
    }

    private fun newStore() = RuntimeLogStore(directory.root, RuntimeLogProcess.MAIN)

    private class CancellationTrace {
        private var original: CancellationException? = null
        private var observed: CancellationException? = null

        suspend fun connect(diagnostics: RuntimeDiagnostics, open: suspend () -> Nothing) {
            try {
                diagnostics.connect { traceOpen(open) }
            } catch (failure: CancellationException) {
                observed = failure
                throw failure
            }
        }

        private suspend fun traceOpen(open: suspend () -> Nothing): Nothing = try {
            open()
        } catch (failure: CancellationException) {
            original = failure
            throw failure
        }

        fun assertPreserved() {
            assertNotNull(original)
            assertSame(original, observed)
        }
    }
}
