package com.openandroidintelligence.gateway.remote.network

import android.os.SystemClock
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSocketDiagnosticsTest {
    @Test fun 服务端关闭时记录编号并省略服务端原因文本(): Unit = runBlocking {
        withDiagnostics { diagnostics ->
            MockWebServer().use { server ->
                val peer = CompletableDeferred<WebSocket>()
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        peer.complete(webSocket)
                    }
                }))
                val terminal = CompletableDeferred<String>()
                val socket = RemoteSocket(OkHttpClient(), server.url("/").toString(), controlEpoch = 14, generation = 9) {
                    terminal.complete(it)
                }
                try {
                    val closeReason = withTimeout(5_000) {
                        socket.awaitOpen()
                        peer.await().close(4004, "服务端私有关闭文本")
                        terminal.await()
                    }
                    assertEquals("DEVICE_REVOKED", closeReason)
                    val event = diagnostics.singleEvent("WS_CLOSED")
                    assertEquals(JsonValue.JNumber("4004"), event["closeCode"])
                    assertEquals(JsonValue.JString("DEVICE_REVOKED"), event["reason"])
                    assertEquals(JsonValue.JString("control"), event["channel"])
                    assertEquals(JsonValue.JNumber("14"), event["controlEpoch"])
                    assertEquals(JsonValue.JNumber("9"), event["generation"])
                    assertFalse(diagnostics.any { it.contains("服务端私有关闭文本") })
                } finally {
                    socket.close()
                }
            }
        }
    }

    @Test fun 独立Relay握手失败时只记录异常分类和响应状态(): Unit = runBlocking {
        withDiagnostics { diagnostics ->
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(403).setBody("仅服务端可见的响应正文"))
                val terminal = CompletableDeferred<String>()
                val socket = RemoteSocket(OkHttpClient(), server.url("/private-relay-ticket").toString(),
                    relayData = true, controlEpoch = 14, generation = 9) { terminal.complete(it) }
                try {
                    assertEquals("TRANSPORT_CLOSED", withTimeout(5_000) { terminal.await() })
                    val event = diagnostics.singleEvent("WS_FAILURE")
                    assertEquals(JsonValue.JString("PROTOCOL"), event["reason"])
                    assertEquals(JsonValue.JString("relay"), event["channel"])
                    assertEquals(JsonValue.JNumber("403"), event["httpStatus"])
                    assertEquals(JsonValue.JNumber("9"), event["generation"])
                    assertFalse(diagnostics.any { "private-relay-ticket" in it || "仅服务端可见的响应正文" in it })
                } finally {
                    socket.close()
                }
            }
        }
    }

    @Test fun 关闭后的重复发送只报告一次拒绝并沿用首次关闭原因(): Unit = runBlocking {
        withDiagnostics { diagnostics ->
            withOpenSocket { socket, peer, terminal ->
                assertTrue(peer.close(4004, "服务端私有关闭文本"))
                assertEquals("DEVICE_REVOKED", withTimeout(5_000) { terminal.await() })
                repeat(5) {
                    val failure = assertThrows(RemoteRpcException::class.java) { socket.send(pingFrame("private-send-marker")) }
                    assertEquals("DEVICE_REVOKED", failure.code)
                }
                val event = diagnostics.singleEvent("WS_SEND_REJECTED")
                assertEquals(JsonValue.JString("SOCKET_TERMINAL"), event["reason"])
                assertFalse(diagnostics.any { "private-send-marker" in it })
            }
        }
    }

    @Test fun 第一百二十九帧触发队列已满并保留此前帧的顺序(): Unit = runBlocking {
        withDiagnostics { diagnostics ->
            withOpenSocket { socket, peer, terminal ->
                repeat(129) { index -> sendPing(peer, "private-incoming-frame-$index") }
                assertEquals("TRANSPORT_CLOSED", withTimeout(5_000) { terminal.await() })
                val event = diagnostics.singleEvent("WS_RECEIVE_QUEUE")
                assertEquals(JsonValue.JString("QUEUE_FULL"), event["reason"])
                assertEquals(JsonValue.JNumber("128"), event["capacity"])
                assertFalse(diagnostics.any { "private-incoming-frame-" in it })
                withTimeout(5_000) {
                    repeat(128) { index -> assertEquals("private-incoming-frame-$index", socket.frames.receive().id) }
                    val drained = runCatching { socket.frames.receive() }.exceptionOrNull()
                    assertEquals("TRANSPORT_CLOSED", (drained as? RemoteRpcException)?.code)
                }
            }
        }
    }

    @Test fun 消费第一帧时用该帧的回调时间计算等待耗时(): Unit = runBlocking {
        withDiagnostics { diagnostics ->
            withOpenSocket { socket, peer, _ ->
                val firstArrival = SystemClock.elapsedRealtime()
                sendPing(peer, "first-private-ping")
                awaitArrival(socket, firstArrival)
                ShadowSystemClock.advanceBy(Duration.ofMillis(730))
                val secondArrival = SystemClock.elapsedRealtime()
                sendPing(peer, "second-private-ping")
                awaitArrival(socket, secondArrival)
                withTimeout(5_000) {
                    assertEquals("first-private-ping", socket.frames.receive().id)
                    assertEquals("second-private-ping", socket.frames.receive().id)
                }
                val event = diagnostics.singleEvent("WS_RECEIVE_QUEUE")
                assertEquals(JsonValue.JString("CONSUMER_DELAY"), event["reason"])
                assertEquals(JsonValue.JNumber("730"), event["waitMs"])
                assertFalse(diagnostics.any { "private-ping" in it })
            }
        }
    }

    private suspend fun awaitArrival(socket: RemoteSocket, expected: Long) {
        withTimeout(5_000) {
            while (socket.lastArrivalMs < expected) delay(5)
        }
    }

    private fun sendPing(peer: WebSocket, id: String) {
        val text = RemoteControlCodec.encode(pingFrame(id)).toString(Charsets.UTF_8)
        assertTrue(peer.send(text))
    }

    private suspend fun withOpenSocket(run: suspend (RemoteSocket, WebSocket, CompletableDeferred<String>) -> Unit) {
        MockWebServer().use { server ->
            val peer = CompletableDeferred<WebSocket>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    peer.complete(webSocket)
                }
            }))
            val terminal = CompletableDeferred<String>()
            val socket = RemoteSocket(OkHttpClient(), server.url("/").toString(), onFailure = { terminal.complete(it) })
            try {
                val openedPeer = withTimeout(5_000) { socket.awaitOpen(); peer.await() }
                run(socket, openedPeer, terminal)
            } finally {
                socket.close()
            }
        }
    }

    private fun pingFrame(id: String): RemoteControlFrame = RemoteControlCodec.create("ping", obj("nonce" to id), id, 1)

    private suspend fun withDiagnostics(run: suspend (Collection<String>) -> Unit) {
        val diagnostics = ConcurrentLinkedQueue<String>()
        val previous = GatewayLog.sink
        GatewayLog.sink = { tag, message -> if (tag == "OaiConnection") diagnostics += message }
        try {
            run(diagnostics)
        } finally {
            GatewayLog.sink = previous
        }
    }

    private fun Collection<String>.singleEvent(type: String): Map<String, JsonValue> =
        map { (Json.parse(it) as JsonValue.JObject).fields.toMap() }
            .single { it["type"] == JsonValue.JString(type) }
}
