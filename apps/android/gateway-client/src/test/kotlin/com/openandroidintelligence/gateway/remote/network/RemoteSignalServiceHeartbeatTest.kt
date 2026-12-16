package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.ack
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.control
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.text
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.token
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.runtime.obj
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceHeartbeatTest {
    @Test fun 信令调度迟到时先发送应用探活并接受匹配Pong(): Unit = runBlocking {
        HeartbeatLink().use { link ->
            link.start()
            repeat(120) { round ->
                val elapsedMs = 75_500L + (round * 1_301L) % 17_500L
                val roundTripMs = 44L + (round * 379L) % 2_280L
                link.tick(scheduledMs = 25_000, elapsedMs = elapsedMs)
                assertTrue("第 ${round + 1} 轮误判为 ${link.service.closeCode}", link.service.connected)
                val ping = link.sent("ping")
                link.tick(scheduledMs = roundTripMs, elapsedMs = roundTripMs)
                assertTrue(ping.socket.send(text(control("pong", ping.frame.payload))))
                link.awaitHeartbeat()
                assertTrue(link.service.connected)
            }
        }
    }

    @Test fun 正常调度下静默连接仍在原定窗口结束(): Unit = runBlocking {
        HeartbeatLink().use { link ->
            link.start()
            repeat(2) {
                link.tick(scheduledMs = 25_000, elapsedMs = 25_000)
                link.sent("ping")
                link.awaitHeartbeat()
            }
            link.tick(scheduledMs = 24_999, elapsedMs = 24_999)
            assertTrue(link.service.connected)
            link.tick(scheduledMs = 1, elapsedMs = 1)
            assertEquals("HEARTBEAT_TIMEOUT", link.awaitClose())
            assertTrue(link.frames.tryReceive().isFailure)
        }
    }

    @Test fun 传输心跳和错误应用Pong无法结束宽限期(): Unit = runBlocking {
        HeartbeatLink(transportPingMs = 100).use { link ->
            link.start()
            // 让真实 WebSocket 传输层独立运行多个 ping 周期，应用调度仍使用虚拟时间。
            delay(400)
            link.tick(scheduledMs = 25_000, elapsedMs = 92_000)
            val ping = link.sent("ping")
            val other = obj("nonce" to "different-probe")
            assertTrue(ping.socket.send(text(control("pong", other))))
            assertTrue(ping.socket.send(text(control("ping", other))))
            // 对同一连接中稍后到达的 Ping 回包，证明先前的错误 Pong 已被处理。
            assertEquals(other, link.sent("pong").frame.payload)
            link.tick(scheduledMs = 2_999, elapsedMs = 2_999)
            assertTrue(link.service.connected)
            link.tick(scheduledMs = 1, elapsedMs = 1)
            assertEquals("HEARTBEAT_TIMEOUT", link.awaitClose())
            assertTrue(link.frames.tryReceive().isFailure)
        }
    }

    @Test fun 宽限期间断开WebSocket立即结束(): Unit = runBlocking {
        HeartbeatLink().use { link ->
            link.start()
            link.tick(scheduledMs = 25_000, elapsedMs = 92_000)
            link.sent("ping")
            link.disconnectServer()
            assertEquals("TRANSPORT_CLOSED", link.awaitClose())
        }
    }

    @Test fun 宽限期间撤权立即保留服务端终态(): Unit = runBlocking {
        HeartbeatLink().use { link ->
            link.start()
            link.tick(scheduledMs = 25_000, elapsedMs = 92_000)
            assertTrue(link.sent("ping").socket.close(4004, "fixture"))
            assertEquals("DEVICE_REVOKED", link.awaitClose())
            link.tick(scheduledMs = 3_000, elapsedMs = 3_000)
            assertEquals("DEVICE_REVOKED", link.service.closeCode)
            assertTrue(link.frames.tryReceive().isFailure)
        }
    }

    private class HeartbeatLink(transportPingMs: Long = 0L) : AutoCloseable {
        private val server = MockWebServer()
        private val scheduler = TestCoroutineScheduler()
        private val parent = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        private val beats = Channel<Unit>(Channel.UNLIMITED)
        private val closed = CompletableDeferred<String>()
        val frames = Channel<SentFrame>(Channel.UNLIMITED)
        val service: RemoteSignalService

        init {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                    when (frame.type) {
                        "hello" -> webSocket.send(text(ack()))
                        "ping", "pong" -> check(frames.trySend(SentFrame(webSocket, frame)).isSuccess)
                    }
                }
            }))
            val http = OkHttpClient.Builder().pingInterval(transportPingMs, TimeUnit.MILLISECONDS).build()
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"), http)
            val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            service = RemoteSignalService(RuntimeEnvironment.getApplication(), parent, api,
                RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT), RemoteRoleCredential(identity, token()),
                {}, { _, _ -> error("用例未请求连接 Host") }, onClosed = { closed.complete(it) },
                onHeartbeat = { check(beats.trySend(Unit).isSuccess) })
        }

        suspend fun start() {
            val started = parent.async { service.startClient() }
            drainUntil { started.isCompleted }
            started.await()
        }

        suspend fun awaitHeartbeat() = drainUntil { beats.tryReceive().isSuccess }

        suspend fun awaitClose(): String = withTimeout(5_000) { closed.await() }

        fun disconnectServer() = server.shutdown()

        suspend fun sent(type: String): SentFrame {
            var sent: SentFrame? = null
            drainUntil {
                sent = frames.tryReceive().getOrNull()
                sent != null
            }
            return checkNotNull(sent).also { assertEquals(type, it.frame.type) }
        }

        private suspend fun drainUntil(done: () -> Boolean) {
            withTimeout(5_000) {
                while (!done()) {
                    scheduler.runCurrent()
                    delay(1)
                }
            }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        fun tick(scheduledMs: Long, elapsedMs: Long) {
            scheduler.advanceTimeBy(scheduledMs)
            ShadowSystemClock.advanceBy(Duration.ofMillis(elapsedMs))
            scheduler.runCurrent()
        }

        override fun close() {
            service.close()
            parent.cancel()
            scheduler.runCurrent()
            server.shutdown()
        }
    }

    private data class SentFrame(
        val socket: WebSocket,
        val frame: RemoteControlFrame,
    )
}
