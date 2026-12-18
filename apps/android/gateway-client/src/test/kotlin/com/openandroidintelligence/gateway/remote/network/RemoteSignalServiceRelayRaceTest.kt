package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.crypto.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.control
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.text
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.token
import com.openandroidintelligence.gateway.remote.protocol.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceRelayRaceTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private fun business(id: String, type: String, payload: JsonValue.JObject) = Json.canonical(obj("v" to 1, "id" to id, "type" to type,
        "timestamp" to 1, "payload" to payload)).encodeToByteArray()

    @Test fun Host挂起TURN凭据请求时Relay仍可完成握手和RPC() = runBlocking {
        assertRelayWinsRtcRace(RtcStallPoint.TURN)
    }

    @Test fun Host原生连接构造迟到时Relay先就绪并销毁旧连接() = runBlocking {
        assertRelayWinsRtcRace(RtcStallPoint.PEER_CREATION)
    }

    @Test fun Host迟到的RTC协商失败不关闭已经接管的Relay() = runBlocking {
        assertRelayWinsRtcRace(RtcStallPoint.OFFER)
    }

    private enum class RtcStallPoint { TURN, PEER_CREATION, OFFER }
    private suspend fun assertRelayWinsRtcRace(stall: RtcStallPoint) {
        RelayRace(stall).verify()
    }

    private inner class RelayRace(private val stall: RtcStallPoint) {
        private val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val binding = RemoteConnectionBinding("relay-fast-connection", host.deviceId.value, client.deviceId.value)
        private val secure = RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey))
        private val turnEntered = CompletableDeferred<Unit>()
        private val turnRelease = CompletableDeferred<Unit>()
        private val turnFinished = CompletableDeferred<Unit>()
        private val factoryEntered = CompletableDeferred<Unit>()
        private val factoryRelease = CountDownLatch(1)
        private val latePeerClosed = CompletableDeferred<Unit>()
        private val oldSignalHandled = AtomicBoolean(false)
        private val offerEntered = CompletableDeferred<Unit>()
        private val offerRelease = CompletableDeferred<Unit>()
        private val offerRejected = CompletableDeferred<Unit>()
        private val relayAttached = CompletableDeferred<Unit>()
        private val handshakeReplied = CompletableDeferred<Unit>()
        private val firstResponse = CompletableDeferred<JsonValue>()
        private val secondResponse = CompletableDeferred<JsonValue>()
        private val signalAnswerSent = AtomicBoolean(false)
        private val factoryCalls = AtomicInteger(0)
        private val tunnelClosed = CompletableDeferred<Unit>()
        private val relayCounter = AtomicLongArray(1)
        private val relayWebSocket = CompletableDeferred<WebSocket>()
        private val controlWebSocket = CompletableDeferred<WebSocket>()
        private val server = MockWebServer()
        private lateinit var relayEndpoint: String

        private fun controlSocket() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { controlWebSocket.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                when (frame.type) {
                    "hello" -> {
                        webSocket.send(text(control("hello.ack", obj(
                            "protocol" to 1, "serverVersion" to "fixture", "connectionSessionId" to "session-turn",
                            "heartbeatIntervalMs" to 25_000, "maxControlFrameBytes" to 65_536, "maxRelayFrameBytes" to 1_048_576,
                            "capabilities" to listOf("transport.p2p", "transport.turn", "transport.relay", "transport.relay.attach"),
                            "webrtcEnabled" to true,
                        ))))
                        webSocket.send(text(control("connect.incoming", obj(
                            "connectionId" to binding.connectionId,
                            "clientDeviceId" to client.deviceId.value,
                            "clientIdentityKey" to RemoteBase64Url.encode(client.publicKey),
                            "authorization" to "account",
                            "preferredTransports" to listOf("p2p", "turn", "relay"),
                            "relayEndpoint" to relayEndpoint,
                            "relayTicket" to "relay-ticket-01",
                            "relayEpoch" to 1,
                        ))))
                    }
                    "connect.accepted" -> {
                        webSocket.send(text(control("signal.offer", obj(
                            "connectionId" to binding.connectionId,
                            "targetDeviceId" to host.deviceId.value,
                            "sdp" to "v=0\r\n",
                        ))))
                        webSocket.send(text(control("signal.ice", obj(
                            "connectionId" to binding.connectionId,
                            "targetDeviceId" to host.deviceId.value,
                            "candidate" to obj("candidate" to "candidate:1 1 UDP 2122252543 127.0.0.1 12345 typ host",
                                "sdpMid" to "0", "sdpMLineIndex" to 0),
                        ))))
                    }
                    "signal.answer" -> signalAnswerSent.set(true)
                    "secure.handshake" -> {
                        secure.readHandshakeFrame(frame)
                        handshakeReplied.complete(Unit)
                    }
                }
            }
        })

        private fun relaySocket() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { relayWebSocket.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decodeRelayData(text.encodeToByteArray())
                when (frame.type) {
                    "relay.attach" -> {
                        assertEquals(binding.connectionId, frame.payload.requiredText("connectionId"))
                        assertEquals("relay-ticket-01", frame.payload.requiredText("ticket"))
                        webSocket.send(Json.canonical(obj(
                            "v" to 1, "id" to UUID.randomUUID().toString(), "type" to "relay.ready",
                            "timestamp" to System.currentTimeMillis(),
                            "payload" to obj("connectionId" to binding.connectionId, "epoch" to 1),
                        )))
                        relayAttached.complete(Unit)
                    }
                    "relay" -> {
                        val plain = secure.decryptMessage(RemoteBase64Url.decode(frame.payload.requiredText("ciphertext"))) ?: return
                        val message = RemoteWireJson.decode(plain).objectValue()
                        val payload = message.value("payload").objectValue()
                        when (payload.requiredText("requestId")) {
                            "first-over-relay" -> firstResponse.complete(payload.value("result"))
                            "second-over-relay" -> secondResponse.complete(payload.value("result"))
                        }
                    }
                }
            }
        })

        private fun openServer(): RemoteServerApi {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/ws/v1/connect" -> controlSocket()
                    "/ws/v1/relay" -> relaySocket()
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            val origin = server.url("/").toString().removeSuffix("/")
            relayEndpoint = origin.replaceFirst("http://", "ws://") + "/ws/v1/relay"
            return RemoteServerApi(origin)
        }

        private fun openHost(api: RemoteServerApi, parent: CoroutineScope): RemoteSignalService {
            val peer = RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "桌面", "linux", "member", true), RemoteRole.CLIENT, client.publicKey)
            val handler = object : RemoteRpcHostHandler {
                override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
                override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
            }
            return RemoteSignalService(
                context, parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
                RemoteRoleCredential(host, token()), {}, { _, _ -> peer }, handler,
                onPeerClosed = { _, _ -> tunnelClosed.complete(Unit) },
                iceServers = {
                    if (stall == RtcStallPoint.TURN) withContext(NonCancellable) {
                        turnEntered.complete(Unit)
                        turnRelease.await()
                        turnFinished.complete(Unit)
                    }
                    listOf(RemoteIceServer(listOf("turn:turn.example:3478"), "u", "p"))
                },
                rtcPeerFactory = { _, _, _, _, _ ->
                    factoryCalls.incrementAndGet()
                    factoryEntered.complete(Unit)
                    if (stall == RtcStallPoint.PEER_CREATION) {
                        check(factoryRelease.await(5, TimeUnit.SECONDS)) { "等待放行 PeerConnection 工厂超时" }
                    }
                    object : RemoteRtcPeerSession {
                        override suspend fun initiate() = error("Host 不应发起 WebRTC 协商")
                        override suspend fun acceptOffer(sdp: String) {
                            if (stall == RtcStallPoint.OFFER) {
                                withContext(NonCancellable) {
                                    offerEntered.complete(Unit)
                                    offerRelease.await()
                                    offerRejected.complete(Unit)
                                }
                                throw RemoteRpcException("RTC_SDP_FAILED")
                            }
                            oldSignalHandled.set(true)
                        }
                        override suspend fun acceptAnswer(sdp: String) { oldSignalHandled.set(true) }
                        override fun acceptIce(value: JsonValue.JObject) { oldSignalHandled.set(true) }
                        override suspend fun selectedTransport() = "p2p"
                        override suspend fun awaitOpen() = error("已切 Relay 时不应等待 WebRTC")
                        override fun close() { latePeerClosed.complete(Unit) }
                    }
                },
            )
        }

        private fun sendEncryptedRpcOverRelay(socket: WebSocket, requestId: String) {
            val requestBytes = business(requestId, "rpc.request", obj("method" to "harness.transport.describe", "params" to obj()))
            for (cipher in secure.encryptMessage(requestBytes)) {
                socket.send(Json.canonical(obj(
                    "v" to 1, "id" to UUID.randomUUID().toString(), "type" to "relay",
                    "timestamp" to System.currentTimeMillis(),
                    "payload" to obj(
                        "connectionId" to binding.connectionId,
                        "targetDeviceId" to host.deviceId.value,
                        "counter" to relayCounter.getAndIncrement(0),
                        "ciphertext" to RemoteBase64Url.encode(cipher),
                    ),
                )))
            }
        }
        suspend fun verify() {
            val api = openServer()
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = openHost(api, parent)
            try {
                val dataSocket = connectRelay(service)
                sendEncryptedRpcOverRelay(dataSocket, "first-over-relay")
                assertEquals(JsonValue.JBool(true), withTimeout(2_000) { firstResponse.await() }.objectValue().value("ok"))

                turnRelease.complete(Unit)
                factoryRelease.countDown()
                offerRelease.complete(Unit)
                withTimeout(2_000) {
                    when (stall) {
                        RtcStallPoint.TURN -> turnFinished.await()
                        RtcStallPoint.PEER_CREATION -> latePeerClosed.await()
                        RtcStallPoint.OFFER -> { latePeerClosed.await(); offerRejected.await() }
                    }
                }

                sendEncryptedRpcOverRelay(dataSocket, "second-over-relay")
                assertEquals(JsonValue.JBool(true), withTimeout(2_000) { secondResponse.await() }.objectValue().value("ok"))
                assertEquals("迟到的 TURN 不应构造 PeerConnection", if (stall == RtcStallPoint.TURN) 0 else 1, factoryCalls.get())
                if (stall != RtcStallPoint.OFFER) assertFalse("迟到的 PeerConnection 不得处理旧信令", oldSignalHandled.get())
                assertFalse("中继接管后不应发送旧应答", signalAnswerSent.get())
                assertFalse("释放旧协商不得关闭当前 Relay 隧道", tunnelClosed.isCompleted)
                assertTrue(service.connected)
            } finally {
                turnRelease.complete(Unit)
                factoryRelease.countDown()
                offerRelease.complete(Unit)
                service.close(); parent.cancel(); server.shutdown(); secure.close()
            }
        }

        private suspend fun connectRelay(service: RemoteSignalService): WebSocket {
            service.startHost()
            val rtcStalled = when (stall) {
                RtcStallPoint.TURN -> turnEntered
                RtcStallPoint.PEER_CREATION -> factoryEntered
                RtcStallPoint.OFFER -> offerEntered
            }
            withTimeout(3_000) { rtcStalled.await() }
            // 旧协商持续挂起期间，桌面切到 Relay 并立刻发送 Noise 首帧。
            val ws = withTimeout(3_000) { controlWebSocket.await() }
            ws.send(text(control("transport.selected", obj(
                "connectionId" to binding.connectionId,
                "targetDeviceId" to host.deviceId.value,
                "transport" to "relay",
            ))))
            ws.send(text(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())))

            withTimeout(2_000) { relayAttached.await() }
            withTimeout(2_000) { handshakeReplied.await() }
            return withTimeout(2_000) { relayWebSocket.await() }
        }
    }
}
