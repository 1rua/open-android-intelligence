package com.openandroidintelligence.gateway.remote.transport

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RtcDataChannelTransportTest {
    @Test fun 数据通道关闭先记录载体结束再通知上层且不记录密文() = runTest {
        val previous = GatewayLog.sink
        val events = mutableListOf<String>()
        GatewayLog.sink = { tag, message -> if (tag == "OaiConnection") events += message }
        try {
            val port = FakeRtcPort(RtcChannelState.OPEN)
            val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
            carrier.onClose { events += "notified" }
            port.receive("private-frame".encodeToByteArray())
            port.changeState(RtcChannelState.CLOSING)
            carrier.close()
            assertEquals(2, events.size)
            assertTrue(events.first().contains("RTC_CHANNEL_END"))
            assertFalse(events.first().contains("private-frame"))
            assertEquals("notified", events.last())
        } finally {
            GatewayLog.sink = previous
        }
    }

    @Test
    fun 真实状态打开后多片密文一次投递且统计不伪造确认() = runTest {
        val port = FakeRtcPort()
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val opened = async { carrier.awaitOpen() }
        runCurrent()
        assertFalse(opened.isCompleted)
        port.changeState(RtcChannelState.OPEN)
        opened.await()
        val messages = mutableListOf<ByteArray>()
        carrier.onMessage { messages += it }
        val data = ByteArray(128 * 1024) { (it % 251).toByte() }
        carrier.sendCiphertext(data)
        assertEquals(16, port.sent.size)
        port.sent.forEach { port.receive(it) }
        assertEquals(1, messages.size)
        assertArrayEquals(data, messages.single())
        assertEquals(data.size.toLong(), carrier.stats().bytesSent)
        assertTrue(carrier.stats().wireBytesReceived > data.size)
        carrier.close()
    }

    @Test
    fun 错误连接或旧代际回调不能打开接收或关闭当前载体() = runTest {
        val port = FakeRtcPort()
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val observer = port.listener!!
        val other = port.identity.copy(generation = 1)
        observer.onStateChanged(other, RtcChannelState.OPEN)
        assertFalse(carrier.stats().connected)
        port.changeState(RtcChannelState.OPEN)
        val received = mutableListOf<ByteArray>()
        carrier.onMessage { received += it }
        observer.onMessage(other, byteArrayOf(1))
        observer.onStateChanged(other, RtcChannelState.CLOSED)
        assertTrue(carrier.stats().connected)
        assertTrue(received.isEmpty())
        carrier.close()
    }

    @Test
    fun close移除监听且旧回调不能复活或再投递() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN)
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val stale = port.listener!!
        var messages = 0
        var closes = 0
        carrier.onMessage { messages++ }
        carrier.onClose { closes++ }
        carrier.close(); carrier.close()
        stale.onStateChanged(port.identity, RtcChannelState.OPEN)
        stale.onMessage(port.identity, byteArrayOf(1))
        assertFalse(carrier.stats().connected)
        assertEquals(0, messages)
        assertEquals(1, closes)
        assertEquals(1, port.closeCount)
        assertNull(port.listener)
        assertTrue(runCatching { carrier.sendCiphertext(byteArrayOf(1)) }.exceptionOrNull() is RtcTransportException)
    }

    @Test
    fun closeReportsAndIsolatesCleanupFailures() = runTest {
        val nativePort = FakeRtcPort(RtcChannelState.OPEN)
        val port = object : RtcDataChannelPort by nativePort {
            override fun observe(observer: RtcDataChannelPort.Observer?) {
                // 保留旧监听，验证即使注销失败，迟到的回调也不会重新打开载体。
                if (observer == null) throw IOException("模拟注销失败")
                nativePort.observe(observer)
            }

            override fun close() {
                nativePort.close()
                throw IOException("模拟端口关闭失败")
            }
        }
        val closeCodes = mutableListOf<String>()
        val diagnostics = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        try {
            val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
            carrier.onClose { error("模拟关闭回调失败") }
            carrier.onClose { closeCodes += it }
            carrier.close()
            carrier.close()
            nativePort.changeState(RtcChannelState.OPEN)

            assertFalse(carrier.stats().connected)
            assertEquals(1, nativePort.closeCount)
            assertEquals(listOf("RTC_CLOSED"), closeCodes)
            assertEquals(
                listOf("RTC_PORT_UNREGISTER_FAILED", "RTC_PORT_CLOSE_FAILED", "RTC_CLOSE_CALLBACK_FAILED"),
                diagnostics,
            )
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun callbackCancellationPropagatesAfterRemainingCloseCallbacks() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN)
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val closed = mutableListOf<String>()
        val cancellation = CancellationException("模拟关闭回调取消")
        carrier.onClose { throw cancellation }
        carrier.onClose { closed += it }

        assertSame(cancellation, assertThrows(CancellationException::class.java) { carrier.close() })
        assertEquals(listOf("RTC_CLOSED"), closed)
        assertEquals(1, port.closeCount)
        assertFalse(carrier.stats().connected)
    }

    @Test
    fun 主动关闭完成后续清理再抛出注销取消异常() = runTest {
        val cancellation = CancellationException("模拟端口注销失败")
        val port = FakeRtcPort(RtcChannelState.OPEN).apply { unregisterFailure = cancellation }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { closeCodes += it }

        assertSame(cancellation, assertThrows(CancellationException::class.java) { carrier.close() })
        assertEquals(listOf("RTC_CLOSED"), closeCodes)
        assertNull(port.listener)
        assertEquals(1, port.closeCount)
        assertFalse(carrier.stats().connected)
    }

    @Test
    fun ownerCancellationClosesThePortAndEndsAnOpenWaiter() = runTest {
        val owner = Job(backgroundScope.coroutineContext[Job])
        val port = FakeRtcPort()
        val scope = CoroutineScope(backgroundScope.coroutineContext + owner)
        val carrier = RtcDataChannelTransport(port.identity, port, scope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { closeCodes += it }
        val stale = checkNotNull(port.listener)
        val waiting = async { runCatching { carrier.awaitOpen() }.exceptionOrNull() }
        runCurrent()
        assertFalse(waiting.isCompleted)

        owner.cancelAndJoin()
        stale.onStateChanged(port.identity, RtcChannelState.OPEN)

        assertEquals("RTC_OWNER_CANCELLED", (waiting.await() as RtcTransportException).code)
        assertEquals(listOf("RTC_OWNER_CANCELLED"), closeCodes)
        assertEquals(1, port.closeCount)
        assertNull(port.listener)
        assertFalse(carrier.stats().connected)
    }

    @Test
    fun rejectedSendKeepsItsErrorWhenCloseObserverThrowsCancellation() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply { acceptSend = false }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { throw CancellationException("close observer cancelled") }
        carrier.onClose { closeCodes += it }
        val diagnostics = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        try {
            val failure = runCatching { carrier.sendCiphertext(byteArrayOf(1)) }.exceptionOrNull()

            assertEquals(RtcTransportException::class.java, failure?.javaClass)
            assertEquals("RTC_SEND_REJECTED", (failure as RtcTransportException).code)
            assertEquals(listOf("RTC_SEND_FAILED"), closeCodes)
            assertEquals(listOf("RTC_CLOSE_CALLBACK_FAILED"), diagnostics)
            assertEquals(1, port.closeCount)
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun 注销监听抛取消异常时发送方仍收到发送拒绝() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply {
            acceptSend = false
            unregisterFailure = CancellationException("模拟端口注销失败")
        }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { closeCodes += it }
        val diagnostics = mutableListOf<String>()
        val previousSink = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "RtcTransport") diagnostics += message }
        try {
            val failure = runCatching { carrier.sendCiphertext(byteArrayOf(1)) }.exceptionOrNull()

            assertEquals(1, port.closeCount)
            assertNull(port.listener)
            assertFalse(carrier.stats().connected)
            assertEquals(listOf("RTC_SEND_FAILED"), closeCodes)
            assertEquals(RtcTransportException::class.java, failure?.javaClass)
            assertEquals("RTC_SEND_REJECTED", (failure as RtcTransportException).code)
            assertEquals(listOf("RTC_PORT_UNREGISTER_FAILED"), diagnostics)
        } finally {
            GatewayLog.sink = previousSink
        }
    }

    @Test
    fun ownerCancellationKeepsItsCauseWhenCleanupThrowsCancellation() = runTest {
        val owner = Job()
        val port = FakeRtcPort(RtcChannelState.OPEN).apply {
            unregisterFailure = CancellationException("模拟端口注销失败")
        }
        val scope = CoroutineScope(backgroundScope.coroutineContext + owner)
        val carrier = RtcDataChannelTransport(port.identity, port, scope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { throw CancellationException("close observer cancelled") }
        carrier.onClose { closeCodes += it }
        val cancellation = CancellationException("owner cancelled")
        var completionCause: Throwable? = null
        owner.invokeOnCompletion { completionCause = it }

        owner.cancel(cancellation)
        owner.join()

        assertSame(cancellation, completionCause)
        assertEquals(listOf("RTC_OWNER_CANCELLED"), closeCodes)
        assertEquals(1, port.closeCount)
    }

    @Test
    fun callerCancellationKeepsItsCauseWhenCleanupThrowsCancellation() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply {
            unregisterFailure = CancellationException("模拟端口注销失败")
        }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val closeCodes = mutableListOf<String>()
        carrier.onClose { throw CancellationException("close observer cancelled") }
        carrier.onClose { closeCodes += it }
        val cancellation = CancellationException("send caller cancelled")
        var sendFailure: CancellationException? = null
        val sender = launch(start = CoroutineStart.LAZY) {
            try {
                carrier.sendCiphertext(byteArrayOf(1))
            } catch (failure: CancellationException) {
                sendFailure = failure
                throw failure
            }
        }
        port.duringSend = { sender.cancel(cancellation) }

        sender.start()
        sender.join()

        assertSame(cancellation, sendFailure)
        assertTrue(sender.isCancelled)
        assertEquals(listOf("RTC_SEND_CANCELLED"), closeCodes)
        assertEquals(1, port.closeCount)
    }

    @Test
    fun 畸形RTCH立即关闭且不投递剩余片段() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN)
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        var delivered = 0
        carrier.onMessage { delivered++ }
        val chunks = RtcChunkCodec().encode(ByteArray(16 * 1024))
        val stale = port.listener!!
        port.receive(chunks[1])
        stale.onMessage(port.identity, chunks[0])
        assertEquals(0, delivered)
        assertFalse(carrier.stats().connected)
        assertEquals(1, port.closeCount)
    }

    @Test
    fun send返回false按未知失败关闭且不发送后续密文() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply { acceptSend = false }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val failure = runCatching { carrier.sendCiphertext(ByteArray(50_000)) }.exceptionOrNull()
        assertEquals("RTC_SEND_REJECTED", (failure as RtcTransportException).code)
        assertFalse(carrier.stats().connected)
        assertEquals(0, port.sent.size)
    }

    @Test
    fun RTC默认不设停滞时限只有显式启用才按实际缓冲监测() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply { buffered = 100 }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        carrier.sendCiphertext(byteArrayOf(1))
        advanceTimeBy(60_000); runCurrent()
        assertTrue(carrier.stats().connected)
        carrier.close()
        val watched = FakeRtcPort(RtcChannelState.OPEN).apply { buffered = 100 }
        val guarded = RtcDataChannelTransport(watched.identity, watched, backgroundScope, sendTimeoutMillis = 100)
        guarded.sendCiphertext(byteArrayOf(2))
        runCurrent()
        advanceTimeBy(100); runCurrent()
        assertFalse(guarded.stats().connected)
        assertEquals(1, watched.closeCount)
    }

    @Test
    fun 缓冲持续减少可继续等待并在归零后停止监测() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN).apply { buffered = 100 }
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope, sendTimeoutMillis = 100)
        carrier.sendCiphertext(byteArrayOf(1)); runCurrent()
        port.buffered = 50
        advanceTimeBy(100); runCurrent()
        assertTrue(carrier.stats().connected)
        port.buffered = 0
        advanceTimeBy(100); runCurrent()
        assertTrue(carrier.stats().connected)
        port.buffered = 100
        advanceTimeBy(1000); runCurrent()
        assertTrue(carrier.stats().connected)
        carrier.close()
    }

    @Test
    fun 错误binding构造拒绝且取消await不伪造OPEN() = runTest {
        val wrong = FakeRtcPort()
        assertThrows(RtcTransportException::class.java) {
            RtcDataChannelTransport(wrong.identity.copy(generation = 2), wrong, backgroundScope)
        }
        assertEquals(1, wrong.closeCount)
        val port = FakeRtcPort()
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        val waiter = launch { carrier.awaitOpen() }
        runCurrent(); waiter.cancelAndJoin()
        assertFalse(carrier.stats().connected)
        port.changeState(RtcChannelState.OPEN)
        carrier.awaitOpen()
        assertTrue(carrier.stats().connected)
        carrier.close()
    }

    @Test
    fun 消息监听失败会关闭且一个关闭监听异常不阻止其他清理() = runTest {
        val port = FakeRtcPort(RtcChannelState.OPEN)
        val carrier = RtcDataChannelTransport(port.identity, port, backgroundScope)
        var released = false
        carrier.onMessage { error("不把业务异常带入native回调") }
        carrier.onClose { error("清理失败不能阻止cipher清理") }
        carrier.onClose { released = true }
        port.receive(byteArrayOf(1))
        assertFalse(carrier.stats().connected)
        assertTrue(released)
        assertEquals(1, port.closeCount)
    }
}

internal class FakeRtcPort(initialState: RtcChannelState = RtcChannelState.CONNECTING) : RtcDataChannelPort {
    override val identity = RtcChannelIdentity(RemoteConnectionBinding("connection", "host", "client"), 0)
    override val label = "dsh"
    override var state = initialState
    var buffered = 0L
    override val bufferedAmount: Long get() = buffered
    var listener: RtcDataChannelPort.Observer? = null
    val sent = mutableListOf<ByteArray>()
    var closeCount = 0
    var acceptSend = true
    var duringSend: (() -> Unit)? = null
    var unregisterFailure: CancellationException? = null
    override fun observe(observer: RtcDataChannelPort.Observer?) {
        listener = observer
        if (observer == null) unregisterFailure?.let { throw it }
    }
    override fun sendBinary(bytes: ByteArray): Boolean {
        duringSend?.invoke()
        if (!acceptSend || state != RtcChannelState.OPEN) return false
        sent += bytes.copyOf()
        return true
    }
    fun changeState(value: RtcChannelState) { state = value; listener?.onStateChanged(identity, value) }
    fun receive(bytes: ByteArray) { listener?.onMessage(identity, bytes) }
    override fun close() {
        closeCount++
        state = RtcChannelState.CLOSED
        listener?.onStateChanged(identity, state)
    }
}
