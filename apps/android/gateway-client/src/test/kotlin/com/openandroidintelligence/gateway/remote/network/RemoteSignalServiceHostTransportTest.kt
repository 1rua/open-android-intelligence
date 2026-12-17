package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.crypto.NoiseIkChannel
import com.openandroidintelligence.gateway.remote.crypto.NoiseRole
import com.openandroidintelligence.gateway.remote.crypto.RemoteSecureChannel
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.ack
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.control
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.text
import com.openandroidintelligence.gateway.remote.network.RemoteSignalTestFrames.token
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.runtime.value
import com.openandroidintelligence.gateway.remote.transport.RtcChannelIdentity
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceHostTransportTest {
    @Test fun Host建链后实际路由与ICE切换同步可见() = runBlocking {
        val fixture = HostRouteFixture()
        try {
            fixture.start()
            assertEquals("p2p", withTimeout(5_000) { fixture.announced.await() })
            withTimeout(5_000) { fixture.authenticated.await() }
            assertTrue("Host 必须完成客户端的 Noise 握手", withTimeout(5_000) { fixture.noiseReplied.await() })

            val activeTransport = fixture.activeTransport()
            assertEquals(RemoteTransportType.P2P, activeTransport.value)
            val peer = withTimeout(5_000) { fixture.peerCreated.await() }

            peer.emit(RemoteTransportType.TURN)
            awaitTransport(activeTransport, RemoteTransportType.TURN)

            peer.emit(RemoteTransportType.LAN)
            awaitTransport(activeTransport, RemoteTransportType.LAN)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host等待本机DataChannel打开后仅通告一次LAN再回复Noise() = runBlocking {
        assertHostRtcAnnouncement(openFirst = false, measuredPath = "lan", clientPath = "lan")
    }

    @Test fun Host在发起方选路前通告本机实际路径() = runBlocking {
        assertHostRtcAnnouncement(openFirst = true, measuredPath = "p2p", clientPath = "lan")
    }

    @Test fun Host本机路径未知时等待发起方选路() = runBlocking {
        assertHostRtcAnnouncement(openFirst = true, measuredPath = null, clientPath = "p2p")
    }

    @Test fun Host先收到发起方LAN选路且本机路径未知时仍按LAN应答() = runBlocking {
        assertHostRtcAnnouncement(openFirst = false, measuredPath = null, clientPath = "lan")
    }

    private suspend fun assertHostRtcAnnouncement(openFirst: Boolean, measuredPath: String?, clientPath: String) = coroutineScope {
        val fixture = HostRtcAnnouncementFixture(this, measuredPath)
        try {
            val open = fixture.start()
            val activeTransport = fixture.activeTransport()
            if (openFirst) {
                open()
                fixture.assertWaitingForClientChoice()
            }
            fixture.sendClientChoiceAndNoise(clientPath)
            if (!openFirst) {
                fixture.assertWaitingForLocalChannel(activeTransport)
                open()
            }
            if (!openFirst || measuredPath == null) fixture.expectAnnouncement(measuredPath ?: clientPath)

            fixture.assertNoiseHandshakeAndAuthentication()
            fixture.expectPong("noise-complete")
            assertEquals(RemoteTransportType.fromWireValue(measuredPath), activeTransport.value)
            if (measuredPath == null) {
                fixture.emitObservedTransport(RemoteTransportType.LAN)
                awaitTransport(activeTransport, RemoteTransportType.LAN)
            }
        } finally {
            fixture.shutdown()
        }
    }
}

private val hostHandler = object : RemoteRpcHostHandler {
    override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
    override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
}

private fun RemoteConnectionBinding.incoming(clientPublicKey: ByteArray, preferredTransports: List<String>) =
    control("connect.incoming", obj(
        "connectionId" to connectionId,
        "clientDeviceId" to clientDeviceId,
        "clientIdentityKey" to RemoteBase64Url.encode(clientPublicKey),
        "authorization" to "account",
        "preferredTransports" to preferredTransports,
    ))

private fun RemoteConnectionBinding.toHost(vararg fields: Pair<String, Any?>) = obj(
    "connectionId" to connectionId, "targetDeviceId" to hostDeviceId, *fields,
)

private class HostRouteFixture {
    private val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val binding = RemoteConnectionBinding("host-transport-observer", host.deviceId.value, client.deviceId.value)
    private val clientSecure = RemoteSecureChannel(NoiseIkChannel.create(
        NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey,
    ))
    val announced = CompletableDeferred<String>()
    val authenticated = CompletableDeferred<Unit>()
    val peerCreated = CompletableDeferred<ControllableRtcPeer>()
    val noiseReplied = CompletableDeferred<Boolean>()
    private val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer().apply {
        enqueue(controlUpgrade())
        start()
    }
    private val service = createService()

    private fun controlUpgrade() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = RemoteControlCodec.decode(text.encodeToByteArray())
            when (frame.type) {
                "hello" -> {
                    webSocket.send(text(ack(listOf("transport.p2p", "transport.relay"), webRtcEnabled = true)))
                    webSocket.send(text(binding.incoming(client.publicKey, listOf("p2p", "relay"))))
                }
                "connect.accepted" -> sendClientRtcFrames(webSocket)
                "transport.selected" -> announced.complete(frame.payload.requiredText("transport"))
                "secure.handshake" -> {
                    clientSecure.readHandshakeFrame(frame)
                    noiseReplied.complete(clientSecure.complete)
                }
            }
        }
    })

    private fun sendClientRtcFrames(webSocket: WebSocket) {
        webSocket.send(text(control("signal.offer", binding.toHost("sdp" to "v=0\r\n"))))
        webSocket.send(text(control("transport.selected", binding.toHost("transport" to "p2p"))))
        webSocket.send(text(clientSecure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())))
    }

    private fun createService(): RemoteSignalService {
        val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
        val authorizedClient = RemoteAuthorizedPeer(
            RemoteHostDevice(client.deviceId.value, "客户端", "linux", "member", true),
            RemoteRole.CLIENT,
            client.publicKey,
        )
        return RemoteSignalService(
            context = RuntimeEnvironment.getApplication(),
            parentScope = parent,
            api = api,
            identityScope = RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
            credential = RemoteRoleCredential(host, token()),
            requireCurrent = {},
            authorizePeer = { _, _ -> authorizedClient },
            hostHandler = hostHandler,
            onAuthenticatedPeer = { authenticated.complete(Unit) },
            iceServers = { emptyList() },
            rtcPeerFactory = { rtcBinding, generation, _, _, _ ->
                ControllableRtcPeer(
                    carrier = testRtcCarrier(rtcBinding, generation, parent),
                    selectedPath = "p2p",
                    observedInitial = RemoteTransportType.P2P,
                ).also { peerCreated.complete(it) }
            },
        )
    }

    suspend fun start() = service.startHost()

    fun activeTransport() = requireNotNull(service.activeTransport(binding.connectionId))

    fun shutdown() {
        try {
            service.close()
        } finally {
            parent.cancel()
            server.shutdown()
            clientSecure.close()
        }
    }
}

internal class HostRtcAnnouncementFixture(
    scope: CoroutineScope,
    private val measuredPath: String?,
    private val handler: RemoteRpcHostHandler = hostHandler,
    private val register: (RemoteRpcConnectionScope) -> Unit = {},
    private val unregister: (RemoteRpcConnectionScope) -> Unit = {},
) {
    private val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val binding = RemoteConnectionBinding("connection-lan", host.deviceId.value, client.deviceId.value)
    private val secure = RemoteSecureChannel(NoiseIkChannel.create(
        NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey,
    ))
    private val socket = CompletableDeferred<WebSocket>()
    private val outgoing = Channel<RemoteControlFrame>(Channel.UNLIMITED)
    private val openObserved = CompletableDeferred<() -> Unit>()
    private val statsRequested = CompletableDeferred<Unit>()
    private val authenticated = CompletableDeferred<AuthenticatedRemotePeer>()
    private val candidateClosed = CompletableDeferred<String>()
    var firstCloseCode: String? = null
        private set
    private val localObservedTransport = MutableStateFlow<RemoteTransportType?>(null)
    // 信令处理和测试共用一个调度线程，心跳屏障之间可推进已投递的协程。
    private val parent = CoroutineScope(scope.coroutineContext + SupervisorJob())
    private val server = MockWebServer().apply { enqueue(controlUpgrade()) }
    private val service = createService()
    private lateinit var webSocket: WebSocket

    private fun controlUpgrade() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = RemoteControlCodec.decode(text.encodeToByteArray())
            if (frame.type == "hello") {
                val capabilities = listOf("transport.lan", "transport.p2p", "transport.turn", "transport.relay")
                webSocket.send(text(ack(capabilities, webRtcEnabled = true)))
                webSocket.send(text(binding.incoming(client.publicKey, listOf("lan", "p2p", "relay"))))
            } else {
                outgoing.trySend(frame)
            }
        }
    })

    private fun createService(): RemoteSignalService {
        val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
        val peer = RemoteAuthorizedPeer(
            RemoteHostDevice(client.deviceId.value, "桌面", "linux", "member", true), RemoteRole.CLIENT, client.publicKey,
        )
        return RemoteSignalService(
            context = RuntimeEnvironment.getApplication(),
            parentScope = parent,
            api = api,
            identityScope = RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
            credential = RemoteRoleCredential(host, token()),
            requireCurrent = {},
            authorizePeer = { _, _ -> peer },
            hostHandler = handler,
            onAuthenticatedPeer = { register(it.scope); authenticated.complete(it) },
            onPeerClosed = { scope, code ->
                if (scope.connectionId == binding.connectionId) firstCloseCode = code else candidateClosed.complete(code)
                unregister(scope)
            },
            iceServers = { emptyList() },
            rtcPeerFactory = { rtcBinding, generation, _, _, signal ->
                createPeer(RtcChannelIdentity(rtcBinding, generation), signal)
            },
        )
    }

    private fun createPeer(identity: RtcChannelIdentity, signal: (String, JsonValue.JObject) -> Unit): RemoteRtcPeerSession {
        val port = ControllableRtcPort(identity)
        val carrier = RtcDataChannelTransport(identity, port, parent)
        return object : RemoteRtcPeerSession {
            override val observedTransport = localObservedTransport.asStateFlow()
            override suspend fun initiate() = error("Host 应响应客户端的 WebRTC 提议")
            override suspend fun acceptOffer(sdp: String) { signal("signal.answer", obj("sdp" to "v=0\r\n")) }
            override suspend fun acceptAnswer(sdp: String) = error("Host 正在等待本机通道打开")
            override fun acceptIce(value: JsonValue.JObject) = Unit
            override suspend fun selectedTransport(): String {
                statsRequested.complete(Unit)
                return measuredPath ?: throw RemoteRpcException("RTC_SELECTED_PAIR_UNAVAILABLE")
            }
            override suspend fun awaitOpen(): RtcDataChannelTransport {
                openObserved.complete(port::open)
                carrier.awaitOpen()
                return carrier
            }
            override fun close() { carrier.close() }
        }
    }

    private suspend fun startControl() {
        service.startHost()
        webSocket = withTimeout(5_000) { socket.await() }
        assertEquals("connect.accepted", nextFrame().type)
    }

    suspend fun startRelay() {
        startControl()
        sendClientChoiceAndNoise("relay")
        assertNoiseHandshakeAndAuthentication()
    }

    suspend fun start(): () -> Unit {
        startControl()
        send(control("signal.offer", binding.toHost("sdp" to "v=0\r\n")))
        assertEquals("signal.answer", nextFrame().type)
        return checkNotNull(withTimeoutOrNull(5_000) { openObserved.await() }) {
            "Host 应在收到客户端选路前开始观察本机通道"
        }
    }

    fun activeTransport() = requireNotNull(service.activeTransport(binding.connectionId))

    fun hasTunnel(candidate: RemoteConnectionBinding) = service.activeTransport(candidate.connectionId) != null

    fun rejectCandidate(owner: RemoteConnectionBinding, code: String = "CONNECTION_FAILED") {
        send(control("error", obj("connectionId" to owner.connectionId, "code" to code,
            "message" to code, "retryable" to (code == "CONNECTION_FAILED"))))
    }

    suspend fun turnCandidate(id: String = "connection-turn", expected: String = "connect.accepted"): RemoteConnectionBinding {
        val turn = binding.copy(connectionId = id)
        send(turn.incoming(client.publicKey, listOf("turn", "relay")))
        val frame = nextFrame()
        assertEquals(expected, frame.type)
        assertEquals(turn.connectionId, frame.payload.requiredText("connectionId"))
        return turn
    }

    suspend fun authenticateOverRelay(reconnect: RemoteConnectionBinding, expectFailure: Boolean = false) {
        send(control("transport.selected", reconnect.toHost("transport" to "relay")))
        val noise = NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, reconnect, client.privateKeyCopy(), host.publicKey)
        RemoteSecureChannel(noise).use { channel ->
            send(channel.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis()))
            if (expectFailure) {
                withTimeout(5_000) { candidateClosed.await() }
                expectPong("candidate-failed")
                assertFalse("登记失败的连接须清理", hasTunnel(reconnect))
                return
            }
            channel.readHandshakeFrame(nextFrame())
            assertTrue("同一设备新连接须独立完成握手", channel.complete)
            // 固定上游在新通道提交后按旧连接号发送替换通知。
            send(control("error", obj("connectionId" to binding.connectionId, "code" to "CONNECTION_REPLACED",
                "message" to "CONNECTION_REPLACED", "retryable" to true)))
            expectPong("old-replaced")
            sendRequest(reconnect, channel)
            assertResponse(reconnect, channel)
        }
    }

    fun sendRequest(owner: RemoteConnectionBinding = binding, channel: RemoteSecureChannel = secure) {
        val request = obj("v" to 1, "id" to "first", "type" to "rpc.request", "timestamp" to 1,
            "payload" to obj("method" to "harness.transport.describe", "params" to obj()))
        val ciphertext = channel.encryptMessage(Json.canonical(request).encodeToByteArray()).single()
        send(control("relay", owner.toHost("counter" to 0L, "ciphertext" to RemoteBase64Url.encode(ciphertext))))
    }

    suspend fun assertResponse(owner: RemoteConnectionBinding = binding, channel: RemoteSecureChannel = secure) {
        val reply = nextFrame()
        assertEquals("relay", reply.type)
        assertEquals(owner.connectionId, reply.payload.requiredText("connectionId"))
        val cipher = RemoteBase64Url.decode(reply.payload.requiredText("ciphertext"))
        val plain = RemoteWireJson.decode(requireNotNull(channel.decryptMessage(cipher))).objectValue()
        assertEquals("rpc.response", plain.requiredText("type"))
        val payload = plain.value("payload").objectValue()
        assertEquals("first", payload.requiredText("requestId"))
        assertEquals(JsonValue.JBool(true), payload.value("result").objectValue().value("ok"))
    }

    suspend fun assertWaitingForClientChoice() {
        withTimeout(5_000) { statsRequested.await() }
        if (measuredPath != null) expectAnnouncement(measuredPath) else expectPong("path-not-yet-known")
        assertFalse("只有本机选路通告时应保持未认证", authenticated.isCompleted)
    }

    fun sendClientChoiceAndNoise(clientPath: String) {
        send(control("transport.selected", binding.toHost("transport" to clientPath)))
        send(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis()))
    }

    suspend fun assertWaitingForLocalChannel(activeTransport: StateFlow<RemoteTransportType?>) {
        // 首次往返确认客户端帧已投递，第二次检查挂起期间的 Host 输出。
        expectPong("client-frames-received")
        expectPong("data-channel-still-connecting")
        assertFalse("通道打开前应保持未认证", authenticated.isCompleted)
        assertNull(activeTransport.value)
    }

    suspend fun expectPong(nonce: String) {
        send(control("ping", obj("nonce" to nonce)))
        val frame = nextFrame()
        assertEquals("心跳前收到了额外的 Host 帧", "pong", frame.type)
        assertEquals(nonce, frame.payload.requiredText("nonce"))
    }

    suspend fun expectAnnouncement(expected: String) {
        val announcement = nextFrame()
        assertEquals("transport.selected", announcement.type)
        assertEquals(binding.connectionId, announcement.payload.requiredText("connectionId"))
        assertEquals(binding.clientDeviceId, announcement.payload.requiredText("targetDeviceId"))
        assertEquals(expected, announcement.payload.requiredText("transport"))
    }

    suspend fun assertNoiseHandshakeAndAuthentication() {
        val reply = nextFrame()
        assertEquals("secure.handshake", reply.type)
        // 客户端只用连接及双方设备 ID 和静态公钥验证 Noise。
        secure.readHandshakeFrame(reply)
        assertTrue("客户端应验证并完成 Noise 握手", secure.complete)
        val identity = withTimeout(5_000) { authenticated.await() }
        assertEquals(RemoteRole.HOST, identity.role)
        assertEquals("owner", identity.scope.accountId)
        assertEquals(binding, RemoteConnectionBinding(
            identity.scope.connectionId, identity.scope.hostDeviceId, identity.scope.clientDeviceId,
        ))
    }

    fun emitObservedTransport(transport: RemoteTransportType) {
        localObservedTransport.value = transport
    }

    fun shutdown() {
        try {
            service.close()
        } finally {
            parent.cancel()
            server.shutdown()
            secure.close()
        }
    }

    private suspend fun nextFrame() = withTimeout(5_000) { outgoing.receive() }

    private fun send(frame: RemoteControlFrame) {
        assertTrue(webSocket.send(text(frame)))
    }
}
