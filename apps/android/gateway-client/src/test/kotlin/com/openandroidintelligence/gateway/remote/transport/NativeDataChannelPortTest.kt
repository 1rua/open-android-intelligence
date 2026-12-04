package com.openandroidintelligence.gateway.remote.transport

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class NativeDataChannelPortTest {
    @Test
    fun native接收回调内复制且不改变原Buffer位置() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        var received: ByteArray? = null
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) { }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) { received = bytes }
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) { }
        })
        val source = byteArrayOf(99, 1, 2, 3, 98)
        val buffer = ByteBuffer.wrap(source).apply { position(1); limit(4) }
        handle.listener!!.onMessage(buffer, true)
        source.fill(0)
        assertEquals(1, buffer.position())
        assertArrayEquals(byteArrayOf(1, 2, 3), received)
        port.close()
    }

    @Test
    fun close先注销再关闭释放且旧native回调被拒绝() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        var messages = 0
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) { }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) { messages++ }
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) { }
        })
        val old = handle.listener!!
        port.close(); port.close()
        old.onMessage(ByteBuffer.wrap(byteArrayOf(1)), true)
        assertEquals(0, messages)
        assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
        assertFalse(port.sendBinary(byteArrayOf(1)))
        assertEquals(RtcChannelState.CLOSED, port.state)
    }

    @Test
    fun closeObserverFailureStillReleasesNativeHandle() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) {
                // 模拟调用者收到关闭通知时抛错。
                error("模拟关闭通知失败")
            }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) = Unit
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) = Unit
        })

        port.close()

        assertEquals(RtcChannelState.CLOSED, port.state)
        assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
    }

    @Test
    fun 主动关闭等待释放后抛出通知的原取消异常() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        val cancellation = CancellationException("模拟关闭通知取消")
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) {
                throw cancellation
            }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) = Unit
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) = Unit
        })

        val failure = assertThrows(CancellationException::class.java) { port.closeAndAwaitRelease() }

        assertSame(cancellation, failure)
        assertEquals(RtcChannelState.CLOSED, port.state)
        assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
    }

    @Test
    fun disposedNativeHandleDoesNotSkipLaterReleaseSteps() {
        val handle = Handle()
        val disposed = object : NativeDataChannelHandle by handle {
            override fun observe(observer: NativeDataChannelHandle.Observer?) {
                handle.observe(observer)
                if (observer == null) error("模拟原生通道已释放")
            }
        }
        val port = NativeDataChannelPort(disposed, FakeRtcPort().identity, Executor { it.run() })
        val diagnostics = mutableListOf<String>()
        val recorded = mutableListOf<GatewayLog.RtcWarning>()
        val previousSink = GatewayLog.sink
        val previousWarnings = GatewayLog.rtcWarningSink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        GatewayLog.rtcWarningSink = { recorded += it }
        try {
            port.closeAndAwaitRelease()
            assertEquals(RtcChannelState.CLOSED, port.state)
            assertEquals(listOf("unregister", "close", "dispose"), handle.steps)
            GatewayLog.w("RtcTransport", "Authorization: Bearer 测试凭据")
            assertEquals(listOf(GatewayLog.RtcWarning.RTC_PORT_UNREGISTER_FAILED), recorded)
            assertEquals("RTC_PORT_UNREGISTER_FAILED", diagnostics.first())
        } finally {
            GatewayLog.rtcWarningSink = previousWarnings
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun rtcDiagnosticsDoesNotExposeSinkErrorAndPropagatesCancellation() {
        val previousSink = GatewayLog.sink
        val previousWarnings = GatewayLog.rtcWarningSink
        val messages = mutableListOf<String>()
        GatewayLog.sink = { _, message -> messages += message }
        try {
            GatewayLog.rtcWarningSink = { error("私有异常文本") }
            GatewayLog.rtcWarning(GatewayLog.RtcWarning.RTC_PORT_CLOSE_FAILED)
            assertEquals(listOf("RTC_PORT_CLOSE_FAILED", "RTC_DIAGNOSTIC_SINK_FAILED"), messages)

            val cancelled = CancellationException()
            GatewayLog.rtcWarningSink = { throw cancelled }
            assertSame(cancelled, assertThrows(CancellationException::class.java) {
                GatewayLog.rtcWarning(GatewayLog.RtcWarning.RTC_PORT_CLOSE_FAILED)
            })
        } finally {
            GatewayLog.rtcWarningSink = previousWarnings
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun send返回native结果且只发送binary字节() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        assertTrue(port.sendBinary(byteArrayOf(1, 2)))
        assertArrayEquals(byteArrayOf(1, 2), handle.sent)
        handle.accept = false
        assertFalse(port.sendBinary(byteArrayOf(3)))
        port.close()
    }

    @Test
    fun 出站Init固定ordered可靠且不限制重传次数或时限() {
        val init = NativeDataChannelFactory.outgoingConfiguration()
        assertTrue(init.ordered)
        assertEquals(-1, init.maxRetransmits)
        assertEquals(-1, init.maxRetransmitTimeMs)
        assertFalse(init.negotiated)
        assertEquals(-1, init.id)
    }

    @Test
    fun native关闭标记立即生效而注销释放在独立清理任务执行() {
        val queued = mutableListOf<Runnable>()
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { queued += it })
        var count = 0
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) { }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) { count++ }
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) { }
        })
        handle.listener!!.onMessage(ByteBuffer.wrap(byteArrayOf(1)), true)
        assertEquals(1, count)
        port.close()
        assertEquals(1, queued.size)
        assertEquals(listOf("observe"), handle.steps)
        handle.listener!!.onMessage(ByteBuffer.wrap(byteArrayOf(2)), true)
        assertEquals(1, count)
        queued.single().run()
        assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
    }

    @Test
    fun Peer清理要等到原生DataChannel实际释放() {
        val queued = CountDownLatch(1)
        val pending = AtomicReference<Runnable>()
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { task ->
            check(pending.compareAndSet(null, task))
            queued.countDown()
        })
        val peerCleanup = thread(isDaemon = true) { port.closeAndAwaitRelease() }
        assertTrue(queued.await(2, TimeUnit.SECONDS))
        try {
            assertEquals(RtcChannelState.CLOSED, port.state)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (peerCleanup.isAlive && peerCleanup.state != Thread.State.WAITING && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertEquals(Thread.State.WAITING, peerCleanup.state)
        } finally {
            pending.get().run()
            peerCleanup.join(2_000)
        }
        assertFalse(peerCleanup.isAlive)
        assertEquals(listOf("unregister", "close", "dispose"), handle.steps)
    }

    @Test
    fun text按上游JSstring语义验证UTF8而非法字节关闭不冒充binary() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        val received = mutableListOf<ByteArray>()
        val states = mutableListOf<RtcChannelState>()
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) { states += state }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) { received += bytes }
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) { }
        })
        // 合法文本按原字节投递，非法文本只关闭并记录固定诊断。
        val text = "文本".toByteArray()
        val observer = checkNotNull(handle.listener)
        observer.onMessage(ByteBuffer.wrap(text), false)
        assertArrayEquals(text, received.single())

        val diagnostics = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        try {
            observer.onMessage(ByteBuffer.wrap(byteArrayOf(0xc3.toByte(), 0x28)), false)
            observer.onMessage(ByteBuffer.wrap(text), false)
            assertEquals(1, received.size)
            assertEquals(RtcChannelState.CLOSED, port.state)
            assertEquals(listOf(RtcChannelState.CLOSED), states)
            assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
            assertEquals(listOf("RTC_TEXT_DECODE_FAILED"), diagnostics)
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun 非法UTF8关闭通知的取消异常不会中断原生回调() {
        val handle = Handle()
        val port = NativeDataChannelPort(handle, FakeRtcPort().identity, Executor { it.run() })
        val closeStates = mutableListOf<RtcChannelState>()
        var received = 0
        port.observe(object : RtcDataChannelPort.Observer {
            override fun onStateChanged(identity: RtcChannelIdentity, state: RtcChannelState) {
                closeStates += state
                throw CancellationException("模拟关闭通知取消")
            }
            override fun onMessage(identity: RtcChannelIdentity, bytes: ByteArray) { received++ }
            override fun onBufferedAmountChanged(identity: RtcChannelIdentity) = Unit
        })
        val observer = checkNotNull(handle.listener)
        val diagnostics = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        try {
            val failure = runCatching {
                observer.onMessage(ByteBuffer.wrap(byteArrayOf(0xc3.toByte(), 0x28)), false)
            }.exceptionOrNull()

            assertEquals(listOf("observe", "unregister", "close", "dispose"), handle.steps)
            assertEquals(RtcChannelState.CLOSED, port.state)
            assertEquals(listOf(RtcChannelState.CLOSED), closeStates)
            assertEquals(0, received)
            assertNull(failure)
            assertEquals(listOf("RTC_TEXT_DECODE_FAILED", "RTC_CLOSE_NOTIFICATION_FAILED"), diagnostics)
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    private class Handle : NativeDataChannelHandle {
        override val label = "dsh"
        override val state = RtcChannelState.OPEN
        override val bufferedAmount = 0L
        var listener: NativeDataChannelHandle.Observer? = null
        var accept = true
        var sent: ByteArray? = null
        val steps = mutableListOf<String>()
        override fun observe(observer: NativeDataChannelHandle.Observer?) {
            steps += if (observer == null) "unregister" else "observe"
            listener = observer
        }
        override fun send(data: ByteBuffer): Boolean {
            sent = ByteArray(data.remaining()).also { data.get(it) }
            return accept
        }
        override fun close() { steps += "close" }
        override fun dispose() { steps += "dispose" }
    }
}
