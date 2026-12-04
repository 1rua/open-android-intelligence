package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import java.io.IOException
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RemoteRtcFailureHandlingTest {
    private val immediate = Executor { it.run() }

    @Test fun 普通信令失败关闭一次且观察回调失败保持连接() {
        val cleanup = ArrayDeque<Runnable>()
        var closed = 0
        var disposed = 0
        val boundary = RemoteRtcCallbackBoundary({ disposed++ }, { closed++ }, Executor { cleanup.addLast(it) })

        assertTrue(boundary.dispatchCallback(immediate, closeOnFailure = false) { throw IOException("stats") })
        assertFalse(boundary.isClosed)
        assertTrue(cleanup.isEmpty())

        assertTrue(boundary.callback { throw RemoteRpcException("TRANSPORT_CLOSED") })
        assertTrue(boundary.isClosed)
        assertEquals(1, closed)
        assertEquals(1, cleanup.size)
        cleanup.single().run()
        assertEquals(1, disposed)
    }

    @Test fun 原生观察失败原样抛出且不关闭连接() {
        val boundary = RemoteRtcCallbackBoundary({}, {}, immediate)
        val failure = IllegalStateException("stats")

        val caught = assertThrows(IllegalStateException::class.java) {
            boundary.native(closeOnFailure = false) { throw failure }
        }

        assertSame(failure, caught)
        assertFalse(boundary.isClosed)
        assertTrue(boundary.native { true })
    }

    @Test fun 后台统计的普通取消终止刷新并保留最后一次路由() = runTest {
        val boundary = RemoteRtcCallbackBoundary({}, {}, immediate)
        var calls = 0
        val observer = RtcTransportObserver(backgroundScope, boundary, immediate) {
            when (++calls) {
                1 -> "lan"
                2 -> throw CancellationException("stats cancelled")
                else -> "turn"
            }
        }
        assertEquals("lan", observer.selectedTransport())

        observer.requestRefresh()
        runCurrent()
        assertEquals(2, calls)
        observer.requestRefresh()
        runCurrent()

        assertEquals(2, calls)
        assertEquals(RemoteTransportType.LAN, observer.observedTransport.value)
        assertFalse(boundary.isClosed)
    }
}
