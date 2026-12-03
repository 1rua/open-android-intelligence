package com.openandroidintelligence.gateway.remote.network

import android.content.Context
import org.robolectric.RuntimeEnvironment
import com.openandroidintelligence.gateway.remote.crypto.*
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.protocol.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.remote.transport.RtcChannelIdentity
import com.openandroidintelligence.gateway.remote.transport.RtcChannelState
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelPort
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun token() = RemoteTokenPair("a".repeat(16), System.currentTimeMillis()+60_000, "r".repeat(16), System.currentTimeMillis()+600_000)
    private fun control(type: String, payload: JsonValue.JObject) = RemoteControlCodec.create(type, payload, UUID.randomUUID().toString(), System.currentTimeMillis())
    private fun text(frame: RemoteControlFrame) = RemoteControlCodec.encode(frame).toString(Charsets.UTF_8)
    private fun ack(capabilities: List<String> = listOf("transport.relay"), webRtcEnabled: Boolean = false) =
        control("hello.ack", obj("protocol" to 1, "serverVersion" to "fixture", "connectionSessionId" to "session",
            "heartbeatIntervalMs" to 25_000, "maxControlFrameBytes" to 65536, "maxRelayFrameBytes" to 1048576,
            "capabilities" to capabilities, "webrtcEnabled" to webRtcEnabled))
    private fun business(id: String, type: String, payload: JsonValue.JObject) = Json.canonical(obj("v" to 1, "id" to id, "type" to type,
        "timestamp" to 1, "payload" to payload)).encodeToByteArray()

    @Test fun Client真实WebSocket控制与Noise后双向RPC且关闭不重发() = runBlocking {
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val binding = RemoteConnectionBinding("connection", host.deviceId.value, client.deviceId.value)
        val secure = RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.HOST_RESPONDER, binding, host.privateKeyCopy(), client.publicKey))
        val requests = mutableListOf<String>(); var counter = 0L
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                when (frame.type) {
                    "hello" -> { assertEquals(client.deviceId.value, frame.payload.requiredText("deviceId"));
                        assertEquals(com.openandroidintelligence.gateway.client.BuildConfig.OAI_REMOTE_CLIENT_VERSION, frame.payload.requiredText("clientVersion")); webSocket.send(text(ack())) }
                    "connect.request" -> webSocket.send(text(control("connect.accepted", obj("connectionId" to binding.connectionId))))
                    "transport.selected" -> assertEquals("relay", frame.payload.requiredText("transport"))
                    "secure.handshake" -> {
                        secure.readHandshakeFrame(frame)
                        webSocket.send(text(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())))
                    }
                    "relay" -> {
                        val bytes = secure.decryptMessage(RemoteBase64Url.decode(frame.payload.requiredText("ciphertext"))) ?: return
                        val message = RemoteWireJson.decode(bytes).objectValue(); requests += message.value("payload").objectValue().requiredText("method")
                        for (cipher in secure.encryptMessage(business("response", "rpc.response", obj("requestId" to message.requiredText("id"), "result" to "actual-result")))) {
                            webSocket.send(text(control("relay", obj("connectionId" to binding.connectionId, "targetDeviceId" to client.deviceId.value,
                                "counter" to counter++, "ciphertext" to RemoteBase64Url.encode(cipher)))))
                        }
                    }
                }
            }
        }))
        server.start()
        val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
        val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(host.deviceId.value, "电脑", "linux", "member", true), RemoteRole.HOST, host.publicKey)
        val service = RemoteSignalService(context, parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT), RemoteRoleCredential(client, token()), {}, { _, _ -> peer })
        try {
            val channel = service.connect(peer)
            assertEquals(JsonValue.JString("actual-result"), channel.invoke("harness.transport.describe", obj(), "request", 3000))
            channel.close(); assertEquals(listOf("harness.transport.describe"), requests)
        } finally { service.close(); parent.cancel(); server.shutdown(); secure.close() }
    }

    @Test fun Client真实选路LAN_P2P_TURN均暴露对应传输类型() = runBlocking {
        for (expected in listOf(RemoteTransportType.LAN, RemoteTransportType.P2P, RemoteTransportType.TURN)) {
            assertClientInitialTransport(expected)
        }
    }

    @Test fun Client选路失败或超时回退RELAY时迟到RTC事件不会覆盖() = runBlocking {
        for (failure in listOf(TestRtcSelectionFailure.ERROR, TestRtcSelectionFailure.TIMEOUT)) {
            assertClientRelayFallback(failure)
        }
    }

    @Test fun Client建链后ICE从LAN切换P2P再切换TURN时实时同步() = runBlocking {
        val fixture = ClientRouteFixture(
            selectedPath = RemoteTransportType.LAN.wireValue,
            selectionFailure = TestRtcSelectionFailure.NONE,
            observedInitial = null,
        )
        try {
            val (channel, peer) = fixture.connect()
            assertEquals(RemoteTransportType.LAN, channel.activeTransport.value)

            peer.emit(RemoteTransportType.P2P)
            awaitTransport(channel.activeTransport, RemoteTransportType.P2P)

            peer.emit(RemoteTransportType.TURN)
            awaitTransport(channel.activeTransport, RemoteTransportType.TURN)

            // WebRTC 观察流不应把 RELAY 或未知路由写回数据隧道。
            peer.emit(RemoteTransportType.RELAY)
            assertTransportStable(channel.activeTransport, RemoteTransportType.TURN)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Client关闭后迟到RTC路由不会覆盖上次确认值() = runBlocking {
        val fixture = ClientRouteFixture(
            selectedPath = RemoteTransportType.LAN.wireValue,
            selectionFailure = TestRtcSelectionFailure.NONE,
            observedInitial = null,
        )
        try {
            val (channel, peer) = fixture.connect()
            peer.emit(RemoteTransportType.P2P)
            awaitTransport(channel.activeTransport, RemoteTransportType.P2P)

            channel.close()
            peer.emit(RemoteTransportType.TURN)

            assertTransportStable(channel.activeTransport, RemoteTransportType.P2P)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Host建链后实际路由与ICE切换同步可见() = runBlocking {
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val binding = RemoteConnectionBinding("host-transport-observer", host.deviceId.value, client.deviceId.value)
        val hostSecure = RemoteSecureChannel(NoiseIkChannel.create(
            NoiseRole.HOST_RESPONDER, binding, host.privateKeyCopy(), client.publicKey,
        ))
        val clientSecure = RemoteSecureChannel(NoiseIkChannel.create(
            NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey,
        ))
        val announced = CompletableDeferred<String>()
        val authenticated = CompletableDeferred<Unit>()
        val peerCreated = CompletableDeferred<ControllableRtcPeer>()
        val noiseReplied = CompletableDeferred<Boolean>()
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                when (frame.type) {
                    "hello" -> {
                        webSocket.send(text(ack(listOf("transport.p2p", "transport.relay"), webRtcEnabled = true)))
                        webSocket.send(text(control("connect.incoming", obj(
                            "connectionId" to binding.connectionId,
                            "clientDeviceId" to client.deviceId.value,
                            "clientIdentityKey" to RemoteBase64Url.encode(client.publicKey),
                            "authorization" to "account",
                            "preferredTransports" to listOf("p2p", "relay"),
                        ))))
                    }
                    "connect.accepted" -> {
                        webSocket.send(text(control("signal.offer", obj(
                            "connectionId" to binding.connectionId,
                            "targetDeviceId" to host.deviceId.value,
                            "sdp" to "v=0\r\n",
                        ))))
                        webSocket.send(text(control("transport.selected", obj(
                            "connectionId" to binding.connectionId,
                            "targetDeviceId" to host.deviceId.value,
                            "transport" to "p2p",
                        ))))
                        webSocket.send(text(clientSecure.writeHandshakeFrame(
                            UUID.randomUUID().toString(), System.currentTimeMillis(),
                        )))
                    }
                    "transport.selected" -> announced.complete(frame.payload.requiredText("transport"))
                    "secure.handshake" -> {
                        clientSecure.readHandshakeFrame(frame)
                        noiseReplied.complete(clientSecure.complete)
                    }
                }
            }
        }))
        server.start()
        val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val authorizedClient = RemoteAuthorizedPeer(
            RemoteHostDevice(client.deviceId.value, "客户端", "linux", "member", true),
            RemoteRole.CLIENT,
            client.publicKey,
        )
        val service = RemoteSignalService(
            context = context,
            parentScope = parent,
            api = api,
            identityScope = RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
            credential = RemoteRoleCredential(host, token()),
            requireCurrent = {},
            authorizePeer = { _, _ -> authorizedClient },
            hostHandler = object : RemoteRpcHostHandler {
                override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
                override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
            },
            onAuthenticatedPeer = { authenticated.complete(Unit) },
            iceServers = { emptyList() },
            rtcPeerFactory = { rtcBinding, generation, _, _, _ ->
                val peer = ControllableRtcPeer(
                    carrier = testRtcCarrier(rtcBinding, generation, parent),
                    selectedPath = "p2p",
                    selectionFailure = TestRtcSelectionFailure.NONE,
                    observedInitial = RemoteTransportType.P2P,
                )
                peerCreated.complete(peer)
                peer
            },
        )
        try {
            service.startHost()
            assertEquals("p2p", withTimeout(5_000) { announced.await() })
            withTimeout(5_000) { authenticated.await() }
            assertTrue("Host 必须完成客户端的 Noise 握手", withTimeout(5_000) { noiseReplied.await() })

            val activeTransport = tunnelActiveTransport(service, binding.connectionId)
            assertEquals(RemoteTransportType.P2P, activeTransport.value)
            val peer = withTimeout(5_000) { peerCreated.await() }

            peer.emit(RemoteTransportType.TURN)
            awaitTransport(activeTransport, RemoteTransportType.TURN)

            peer.emit(RemoteTransportType.LAN)
            awaitTransport(activeTransport, RemoteTransportType.LAN)
        } finally {
            runCatching { service.close() }
            parent.cancel()
            server.shutdown()
            hostSecure.close()
            clientSecure.close()
        }
    }

    private suspend fun assertClientInitialTransport(expected: RemoteTransportType) {
        val fixture = ClientRouteFixture(
            selectedPath = expected.wireValue,
            selectionFailure = TestRtcSelectionFailure.NONE,
            observedInitial = null,
        )
        try {
            val (channel, _) = fixture.connect()
            val preferred = withTimeout(5_000) { fixture.preferredOnWire.await() }
            assertTrue("首选传输缺少裸值 ${expected.wireValue}", expected.wireValue in preferred)
            assertEquals(expected, channel.activeTransport.value)
            assertEquals(expected.wireValue, withTimeout(5_000) { fixture.selectedOnWire.await() })
        } finally {
            fixture.shutdown()
        }
    }

    private suspend fun assertClientRelayFallback(failure: TestRtcSelectionFailure) {
        val fixture = ClientRouteFixture(
            selectedPath = null,
            selectionFailure = failure,
            observedInitial = null,
        )
        try {
            val (channel, peer) = fixture.connect()
            val preferred = withTimeout(5_000) { fixture.preferredOnWire.await() }
            assertTrue("首选传输缺少裸值 ${fixture.webRtcTransport}", fixture.webRtcTransport in preferred)
            assertEquals(RemoteTransportType.RELAY, channel.activeTransport.value)
            assertEquals("relay", withTimeout(5_000) { fixture.selectedOnWire.await() })
            peer.emit(RemoteTransportType.P2P)
            assertTransportStable(channel.activeTransport, RemoteTransportType.RELAY)
            peer.emit(RemoteTransportType.TURN)
            assertTransportStable(channel.activeTransport, RemoteTransportType.RELAY)
        } finally {
            fixture.shutdown()
        }
    }

    private suspend fun awaitTransport(
        activeTransport: StateFlow<RemoteTransportType?>,
        expected: RemoteTransportType,
    ) {
        assertEquals(expected, withTimeout(5_000) { activeTransport.first { it == expected } })
    }

    private suspend fun assertTransportStable(
        activeTransport: StateFlow<RemoteTransportType?>,
        expected: RemoteTransportType,
    ) {
        assertNull(withTimeoutOrNull(250) { activeTransport.first { it != expected } })
        assertEquals(expected, activeTransport.value)
    }

    private fun tunnelActiveTransport(
        service: RemoteSignalService,
        connectionId: String,
    ): StateFlow<RemoteTransportType?> {
        val tunnels = RemoteSignalService::class.java.getDeclaredField("tunnels").apply { isAccessible = true }
        val tunnel = requireNotNull((tunnels.get(service) as Map<*, *>)[connectionId]) { "测试隧道尚未创建" }
        val getter = requireNotNull(tunnel.javaClass.methods.firstOrNull {
            it.name == "getActiveTransport" && it.parameterCount == 0
        }) { "测试隧道未暴露 activeTransport" }
        @Suppress("UNCHECKED_CAST")
        return getter.invoke(tunnel) as StateFlow<RemoteTransportType?>
    }

    private fun testRtcCarrier(
        binding: RemoteConnectionBinding,
        generation: Long,
        parent: CoroutineScope,
    ): RtcDataChannelTransport {
        val identity = RtcChannelIdentity(binding, generation)
        val port = HostRtcPort(identity)
        val carrier = RtcDataChannelTransport(identity, port, parent)
        port.open()
        return carrier
    }

    private enum class TestRtcSelectionFailure { NONE, ERROR, TIMEOUT }

    private class ControllableRtcPeer(
        private val carrier: RtcDataChannelTransport,
        private val selectedPath: String?,
        private val selectionFailure: TestRtcSelectionFailure,
        observedInitial: RemoteTransportType?,
    ) : RemoteRtcPeerSession {
        private val mutableObserved = MutableStateFlow(observedInitial)
        override val observedTransport: StateFlow<RemoteTransportType?> = mutableObserved.asStateFlow()

        override suspend fun initiate(): RtcDataChannelTransport = carrier
        override suspend fun acceptOffer(sdp: String) = Unit
        override suspend fun acceptAnswer(sdp: String) = Unit
        override fun acceptIce(value: JsonValue.JObject) = Unit

        override suspend fun selectedTransport(): String = when (selectionFailure) {
            TestRtcSelectionFailure.NONE -> checkNotNull(selectedPath) { "测试夹具缺少选路结果" }
            TestRtcSelectionFailure.ERROR -> throw RemoteRpcException("RTC_SELECTED_PAIR_UNAVAILABLE")
            TestRtcSelectionFailure.TIMEOUT -> withTimeout(1) { awaitCancellation() }
        }

        override suspend fun awaitOpen(): RtcDataChannelTransport = carrier
        override fun close() { carrier.close() }
        fun emit(transport: RemoteTransportType?) { mutableObserved.value = transport }
    }

    private inner class ClientRouteFixture(
        private val selectedPath: String?,
        private val selectionFailure: TestRtcSelectionFailure,
        private val observedInitial: RemoteTransportType?,
    ) {
        private val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val binding = RemoteConnectionBinding("client-transport-observer", host.deviceId.value, client.deviceId.value)
        private val hostSecure = RemoteSecureChannel(NoiseIkChannel.create(
            NoiseRole.HOST_RESPONDER, binding, host.privateKeyCopy(), client.publicKey,
        ))
        private val peerCreated = CompletableDeferred<ControllableRtcPeer>()
        val selectedOnWire = CompletableDeferred<String>()
        val preferredOnWire = CompletableDeferred<List<String>>()
        private val server = MockWebServer()
        private val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val authorizedHost = RemoteAuthorizedPeer(
            RemoteHostDevice(host.deviceId.value, "电脑", "linux", "member", true),
            RemoteRole.HOST,
            host.publicKey,
        )
        private val service: RemoteSignalService
        val webRtcTransport = selectedPath ?: "p2p"

        init {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                    when (frame.type) {
                        "hello" -> webSocket.send(text(ack(
                            listOf("transport.$webRtcTransport", "transport.relay"),
                            webRtcEnabled = true,
                        )))
                        "connect.request" -> {
                            val preferred = (frame.payload.fields.firstOrNull { it.first == "preferredTransports" }?.second as? JsonValue.JArray)
                                ?.items?.mapNotNull { (it as? JsonValue.JString)?.value }.orEmpty()
                            preferredOnWire.complete(preferred)
                            webSocket.send(text(control("connect.accepted", obj("connectionId" to binding.connectionId))))
                        }
                        "transport.selected" -> selectedOnWire.complete(frame.payload.requiredText("transport"))
                        "secure.handshake" -> {
                            hostSecure.readHandshakeFrame(frame)
                            webSocket.send(text(hostSecure.writeHandshakeFrame(
                                UUID.randomUUID().toString(), System.currentTimeMillis(),
                            )))
                        }
                    }
                }
            }))
            server.start()
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            service = RemoteSignalService(
                context = context,
                parentScope = parent,
                api = api,
                identityScope = RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT),
                credential = RemoteRoleCredential(client, token()),
                requireCurrent = {},
                authorizePeer = { _, _ -> authorizedHost },
                iceServers = { emptyList() },
                rtcPeerFactory = { rtcBinding, generation, _, _, _ ->
                    ControllableRtcPeer(
                        carrier = testRtcCarrier(rtcBinding, generation, parent),
                        selectedPath = selectedPath,
                        selectionFailure = selectionFailure,
                        observedInitial = observedInitial,
                    ).also { peerCreated.complete(it) }
                },
            )
        }

        suspend fun connect(): Pair<RemoteRpcChannel, ControllableRtcPeer> {
            val channel = service.connect(authorizedHost)
            return channel to withTimeout(5_000) { peerCreated.await() }
        }

        fun shutdown() {
            runCatching { service.close() }
            parent.cancel()
            server.shutdown()
            hostSecure.close()
        }
    }

    @Test fun 退役取消时旧隧道不能回退创建Relay() = verifyRetiredTunnel(forceClose = true)

    @Test fun 退出控制代际后旧隧道不能回退创建Relay() = verifyRetiredTunnel(forceClose = false)

    private fun verifyRetiredTunnel(forceClose: Boolean): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val worker = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(host.deviceId.value, "电脑", "linux", "member", true), RemoteRole.HOST, host.publicKey)
        val iceRequested = CompletableDeferred<Unit>()
        val releaseIce = CompletableDeferred<Unit>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (RemoteControlCodec.decode(text.encodeToByteArray()).type) {
                        "hello" -> webSocket.send(text(control("hello.ack", obj("protocol" to 1, "serverVersion" to "fixture",
                            "connectionSessionId" to "session", "heartbeatIntervalMs" to 25_000, "maxControlFrameBytes" to 65536,
                            "maxRelayFrameBytes" to 1048576, "capabilities" to listOf("transport.p2p", "transport.relay")))))
                        "connect.request" -> webSocket.send(text(control("connect.accepted", obj("connectionId" to "retiring",
                            "relayEndpoint" to server.url("/relay").toString().replaceFirst("http", "ws"), "relayTicket" to "fixture"))))
                    }
                }
            }))
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            val service = RemoteSignalService(context, worker, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT),
                RemoteRoleCredential(client, token()), {}, { _, _ -> peer }, iceServers = {
                    iceRequested.complete(Unit)
                    releaseIce.await()
                    emptyList()
                })
            val connecting = worker.async { runCatching { service.connect(peer) } }
            try {
                withTimeout(5_000) {
                    while (!iceRequested.isCompleted) {
                        scheduler.runCurrent()
                        if (!iceRequested.isCompleted) yield()
                    }
                }
                // 保留旧隧道引用，退役后直接确认是否还分配了 Relay WS。
                val tunnels = RemoteSignalService::class.java.getDeclaredField("tunnels").apply { isAccessible = true }
                val tunnel = requireNotNull((tunnels.get(service) as Map<*, *>)["retiring"])
                val relay = tunnel.javaClass.getDeclaredField("relaySocket").apply { isAccessible = true }
                if (forceClose) service.close() else {
                    service.stopTransportCreation()
                    releaseIce.complete(Unit)
                }
                scheduler.runCurrent()
                assertNull("已终止的旧隧道不能创建 Relay WS", relay.get(tunnel))
                val failure = withTimeout(5_000) { connecting.await() }.exceptionOrNull() as RemoteRpcException
                assertEquals(if (forceClose) "CLIENT_CLOSED" else "CONNECTION_FAILED", failure.code)
            } finally {
                service.close()
                worker.cancel()
                scheduler.runCurrent()
            }
        }
    }

    @Test fun Host认证入站后先登记执行器再回应Noise并只使用可信连接主体() = runBlocking {
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val binding = RemoteConnectionBinding("connection", host.deviceId.value, client.deviceId.value)
        val secure = RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey))
        val result = CompletableDeferred<JsonValue>(); val seen = CompletableDeferred<RemoteRpcConnectionScope>(); var counter = 0L
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                when (frame.type) {
                    "hello" -> {
                        assertEquals("host", frame.payload.requiredText("role")); webSocket.send(text(ack()))
                        webSocket.send(text(control("connect.incoming", obj("connectionId" to binding.connectionId, "clientDeviceId" to client.deviceId.value,
                            "clientIdentityKey" to RemoteBase64Url.encode(client.publicKey), "authorization" to "account", "preferredTransports" to listOf("relay")))))
                    }
                    "connect.accepted" -> {
                        webSocket.send(text(control("transport.selected", obj("connectionId" to binding.connectionId, "targetDeviceId" to host.deviceId.value, "transport" to "relay"))))
                        webSocket.send(text(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())))
                    }
                    "secure.handshake" -> {
                        secure.readHandshakeFrame(frame)
                        for (cipher in secure.encryptMessage(business("incoming", "rpc.request", obj("method" to "harness.transport.describe", "params" to obj("accountId" to "spoof"))))) {
                            webSocket.send(text(control("relay", obj("connectionId" to binding.connectionId, "targetDeviceId" to host.deviceId.value,
                                "counter" to counter++, "ciphertext" to RemoteBase64Url.encode(cipher)))))
                        }
                    }
                    "relay" -> {
                        val bytes = secure.decryptMessage(RemoteBase64Url.decode(frame.payload.requiredText("ciphertext"))) ?: return
                        result.complete(RemoteWireJson.decode(bytes).objectValue().value("payload").objectValue().value("result"))
                    }
                }
            }
        }))
        server.start(); val api = RemoteServerApi(server.url("/").toString().removeSuffix("/")); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "客户端", "linux", "member", true), RemoteRole.CLIENT, client.publicKey)
        val handler = object : RemoteRpcHostHandler {
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue { seen.complete(scope); return obj("capabilities" to listOf("harness.remote.v3")) }
            override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
        }
        val service = RemoteSignalService(context, parent, api, RemoteIdentityScope(api.origin, "real-owner", RemoteRole.HOST), RemoteRoleCredential(host, token()), {}, { _, _ -> peer }, handler)
        try {
            service.startHost(); withTimeout(5000) { result.await() }
            assertEquals("real-owner", seen.await().accountId); assertEquals(binding.clientDeviceId, seen.await().clientDeviceId)
        } finally { service.close(); parent.cancel(); server.shutdown(); secure.close() }
    }
    @Test fun Host单连接关闭回调抛错仍结束该RPC且保留另一连接并完整关闭服务() = runBlocking {
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val clients = (1..2).map { RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString())) }
        val bindings = clients.mapIndexed { index, client -> RemoteConnectionBinding("connection-$index", host.deviceId.value, client.deviceId.value) }
        val secure = clients.mapIndexed { index, client -> RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, bindings[index], client.privateKeyCopy(), host.publicKey)) }
        val result = CompletableDeferred<JsonValue>(); val handshakes = mutableSetOf<Int>(); var outgoing = 0L
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                fun send(type: String, payload: JsonValue.JObject) { webSocket.send(text(control(type, payload))) }
                when (frame.type) {
                    "hello" -> {
                        webSocket.send(text(ack()))
                        bindings.forEachIndexed { index, binding -> send("connect.incoming", obj("connectionId" to binding.connectionId,
                            "clientDeviceId" to binding.clientDeviceId, "clientIdentityKey" to RemoteBase64Url.encode(clients[index].publicKey),
                            "authorization" to "account", "preferredTransports" to listOf("relay"))) }
                    }
                    "connect.accepted" -> {
                        val index = bindings.indexOfFirst { it.connectionId == frame.payload.requiredText("connectionId") }
                        val binding = bindings[index]
                        send("transport.selected", obj("connectionId" to binding.connectionId, "targetDeviceId" to binding.hostDeviceId, "transport" to "relay"))
                        webSocket.send(text(secure[index].writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())))
                    }
                    "secure.handshake" -> {
                        val index = bindings.indexOfFirst { it.connectionId == frame.payload.requiredText("connectionId") }
                        secure[index].readHandshakeFrame(frame); handshakes += index
                        if (handshakes.size == 2) {
                            val bad = secure[0].encryptMessage(business("bad", "rpc.request", obj("method" to "harness.transport.describe", "params" to obj()))).single()
                            send("relay", obj("connectionId" to bindings[0].connectionId, "targetDeviceId" to host.deviceId.value, "counter" to 1,
                                "ciphertext" to RemoteBase64Url.encode(bad)))
                            val good = secure[1].encryptMessage(business("good", "rpc.request", obj("method" to "harness.transport.describe", "params" to obj()))).single()
                            send("relay", obj("connectionId" to bindings[1].connectionId, "targetDeviceId" to host.deviceId.value, "counter" to 0,
                                "ciphertext" to RemoteBase64Url.encode(good)))
                        }
                    }
                    "relay" -> {
                        val index = bindings.indexOfFirst { it.connectionId == frame.payload.requiredText("connectionId") }
                        val value = secure[index].decryptMessage(RemoteBase64Url.decode(frame.payload.requiredText("ciphertext"))) ?: return
                        if (index == 1) result.complete(RemoteWireJson.decode(value))
                    }
                }
            }
        }))
        server.start(); val api = RemoteServerApi(server.url("/").toString().removeSuffix("/")); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val peers = clients.associate { client -> client.deviceId.value to RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "客户端", "linux", "member", true), RemoteRole.CLIENT, client.publicKey) }
        val closedHandlers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var serviceClosed = false
        val handler = object : RemoteRpcHostHandler {
            override fun connectionClosed(scope: RemoteRpcConnectionScope) { closedHandlers += scope.connectionId }
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("healthy" to true)
            override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
        }
        val service = RemoteSignalService(context, parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST), RemoteRoleCredential(host, token()), {}, { id, _ -> peers.getValue(id) }, handler,
            onPeerClosed = { _, _ -> throw java.io.IOException("模拟关闭登记失败") }, onClosed = { serviceClosed = true })
        try {
            service.startHost()
            assertEquals("good", withTimeout(3000) { result.await() }.objectValue().value("payload").objectValue().requiredText("requestId"))
            assertTrue("首个登记回调失败仍须通知真实RPC关闭", closedHandlers.contains(bindings[0].connectionId))
            val failure = runCatching { service.close() }.exceptionOrNull() as RemoteRpcException
            assertEquals("CONNECTION_CLEANUP_FAILED", failure.code)
            assertTrue(serviceClosed)
            assertEquals(bindings.map { it.connectionId }.toSet(), closedHandlers)
            withTimeout(3000) { while (parent.coroutineContext[Job]!!.children.any()) delay(1) }
        } finally { runCatching { service.close() }; parent.cancel(); server.shutdown(); secure.forEach { it.close() } }
    }

    @Test fun Host当前已认证隧道忽略重复第一握手且不重跑认证或Noise() = runBlocking {
        val rig = HostSignalRig(afterFirstHandshake = { webSocket, first -> webSocket.send(text(copyHandshake(first))) })
        try {
            rig.start()
            val result = withTimeout(3000) { rig.request(0, "after-duplicate").await() }

            assertEquals(JsonValue.JBool(true), result.objectValue().value("ok"))
            assertEquals(1, rig.authenticatedCount(0))
            assertEquals(1, rig.stepTwoReplyCount(0))
            assertFalse("重复第一握手不得关闭当前隧道", rig.closed(0).isCompleted)
            assertTrue(rig.service.connected)
        } finally { rig.shutdown() }
    }

    @Test fun Host已认证隧道忽略迟到重复transportSelected且不关闭连接() = runBlocking {
        lateinit var rig: HostSignalRig
        rig = HostSignalRig(afterFirstHandshake = { webSocket, _ ->
            webSocket.send(text(control("transport.selected", obj(
                "connectionId" to rig.bindings[0].connectionId,
                "targetDeviceId" to rig.host.deviceId.value,
                "transport" to "relay",
            ))))
        })
        try {
            rig.start()
            val result = withTimeout(3000) { rig.request(0, "after-late-transport").await() }

            assertEquals(JsonValue.JBool(true), result.objectValue().value("ok"))
            assertEquals(1, rig.authenticatedCount(0))
            assertFalse("迟到 transport.selected 不得关闭已认证隧道", rig.closed(0).isCompleted)
            assertTrue(rig.service.connected)
        } finally { rig.shutdown() }
    }

    @Test fun Host错误目标的第一握手仍关闭当前隧道() = runBlocking {
        val rig = HostSignalRig(afterFirstHandshake = { webSocket, first ->
            webSocket.send(text(copyHandshake(first, targetDeviceId = "another-host")))
        })
        try {
            rig.start()
            withTimeout(3000) { rig.closed(0).await() }

            assertEquals(1, rig.authenticatedCount(0))
            assertEquals(1, rig.stepTwoReplyCount(0))
        } finally { rig.shutdown() }
    }

    @Test fun Host乱序第二握手仍关闭当前隧道() = runBlocking {
        val rig = HostSignalRig(afterFirstHandshake = { webSocket, first ->
            webSocket.send(text(copyHandshake(first, step = 2)))
        })
        try {
            rig.start()
            withTimeout(3000) { rig.closed(0).await() }

            assertEquals(1, rig.authenticatedCount(0))
            assertEquals(1, rig.stepTwoReplyCount(0))
        } finally { rig.shutdown() }
    }

    @Test fun Host其他隧道的第一握手不复用当前认证且不替换原隧道() = runBlocking {
        val rig = HostSignalRig(clientCount = 2, afterFirstHandshake = { webSocket, first ->
            webSocket.send(text(copyHandshake(first, connectionId = "other-connection")))
        })
        try {
            rig.start()

            assertEquals(1, rig.authenticatedCount(0))
            assertEquals(0, rig.authenticatedCount(1))
            assertEquals(1, rig.stepTwoReplyCount(0))
            assertEquals(0, rig.stepTwoReplyCount(1))
            assertEquals(JsonValue.JBool(true), withTimeout(3000) { rig.request(0, "after-other-connection").await() }
                .objectValue().value("ok"))
            assertFalse("未知连接不得关闭或替换当前已认证隧道", rig.closed(0).isCompleted)
        } finally { rig.shutdown() }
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
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val binding = RemoteConnectionBinding("connection-lan", host.deviceId.value, client.deviceId.value)
        val secure = RemoteSecureChannel(NoiseIkChannel.create(
            NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey,
        ))
        val socket = CompletableDeferred<WebSocket>()
        val outgoing = Channel<RemoteControlFrame>(Channel.UNLIMITED)
        val openObserved = CompletableDeferred<() -> Unit>()
        val statsRequested = CompletableDeferred<Unit>()
        val authenticated = CompletableDeferred<AuthenticatedRemotePeer>()
        val localObservedTransport = MutableStateFlow<RemoteTransportType?>(null)
        val server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                if (frame.type == "hello") {
                    webSocket.send(text(ack(listOf("transport.lan", "transport.p2p", "transport.relay"), webRtcEnabled = true)))
                    webSocket.send(text(control("connect.incoming", obj(
                        "connectionId" to binding.connectionId,
                        "clientDeviceId" to binding.clientDeviceId,
                        "clientIdentityKey" to RemoteBase64Url.encode(client.publicKey),
                        "authorization" to "account",
                        "preferredTransports" to listOf("lan", "p2p", "relay"),
                    ))))
                } else {
                    outgoing.trySend(frame)
                }
            }
        }))
        // 信令处理和测试共用一个调度线程，心跳屏障之间可推进已投递的协程。
        val parent = CoroutineScope(coroutineContext + SupervisorJob())
        val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "桌面", "linux", "member", true), RemoteRole.CLIENT, client.publicKey)
        val service = RemoteSignalService(
            context, parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
            RemoteRoleCredential(host, token()), {}, { _, _ -> peer }, object : RemoteRpcHostHandler {
                override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
                override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
            },
            onAuthenticatedPeer = { authenticated.complete(it) },
            iceServers = { emptyList() },
            rtcPeerFactory = { rtcBinding, generation, _, _, signal ->
                val port = HostRtcPort(RtcChannelIdentity(rtcBinding, generation))
                val carrier = RtcDataChannelTransport(port.identity, port, parent)
                object : RemoteRtcPeerSession {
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
            },
        )
        suspend fun nextFrame() = withTimeout(5_000) { outgoing.receive() }
        fun toHost(vararg fields: Pair<String, Any?>) = obj(
            "connectionId" to binding.connectionId, "targetDeviceId" to binding.hostDeviceId, *fields,
        )
        try {
            service.startHost()
            val ws = withTimeout(5_000) { socket.await() }
            suspend fun expectPong(nonce: String) {
                assertTrue(ws.send(text(control("ping", obj("nonce" to nonce)))))
                val frame = nextFrame()
                assertEquals("心跳前收到了额外的 Host 帧", "pong", frame.type)
                assertEquals(nonce, frame.payload.requiredText("nonce"))
            }

            assertEquals("connect.accepted", nextFrame().type)
            assertTrue(ws.send(text(control("signal.offer", toHost("sdp" to "v=0\r\n")))))
            assertEquals("signal.answer", nextFrame().type)
            val open = checkNotNull(withTimeoutOrNull(5_000) { openObserved.await() }) {
                "Host 应在收到客户端选路前开始观察本机通道"
            }
            val activeTransport = tunnelActiveTransport(service, binding.connectionId)

            suspend fun expectAnnouncement(expected: String) {
                val announcement = nextFrame()
                assertEquals("transport.selected", announcement.type)
                assertEquals(binding.connectionId, announcement.payload.requiredText("connectionId"))
                assertEquals(binding.clientDeviceId, announcement.payload.requiredText("targetDeviceId"))
                assertEquals(expected, announcement.payload.requiredText("transport"))
            }
            if (openFirst) {
                open()
                withTimeout(5_000) { statsRequested.await() }
                if (measuredPath != null) expectAnnouncement(measuredPath) else expectPong("path-not-yet-known")
                assertFalse("只有本机选路通告时应保持未认证", authenticated.isCompleted)
            }
            assertTrue(ws.send(text(control("transport.selected", toHost("transport" to clientPath)))))
            assertTrue(ws.send(text(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis()))))
            if (!openFirst) {
                // 首次往返确认客户端帧已投递，第二次检查挂起期间的 Host 输出。
                expectPong("client-frames-received")
                expectPong("data-channel-still-connecting")
                assertFalse("通道打开前应保持未认证", authenticated.isCompleted)
                assertNull(activeTransport.value)
                open()
            }
            if (!openFirst || measuredPath == null) expectAnnouncement(measuredPath ?: clientPath)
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
            expectPong("noise-complete")
            assertEquals(RemoteTransportType.fromWireValue(measuredPath), activeTransport.value)
            if (measuredPath == null) {
                localObservedTransport.value = RemoteTransportType.LAN
                awaitTransport(activeTransport, RemoteTransportType.LAN)
            }
        } finally {
            service.close()
            parent.cancel()
            server.shutdown()
            secure.close()
        }
    }

    private class HostRtcPort(override val identity: RtcChannelIdentity) : RtcDataChannelPort {
        override val label = "dsh"
        override var state = RtcChannelState.CONNECTING
            private set
        override val bufferedAmount = 0L
        private var observer: RtcDataChannelPort.Observer? = null
        override fun observe(observer: RtcDataChannelPort.Observer?) { this.observer = observer }
        override fun sendBinary(bytes: ByteArray) = error("本用例仅读写控制信令")
        override fun close() { state = RtcChannelState.CLOSED }
        fun open() {
            state = RtcChannelState.OPEN
            observer?.onStateChanged(identity, state)
        }
    }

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
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val binding = RemoteConnectionBinding("relay-fast-connection", host.deviceId.value, client.deviceId.value)
        val secure = RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, binding, client.privateKeyCopy(), host.publicKey))
        val turnEntered = CompletableDeferred<Unit>()
        val turnRelease = CompletableDeferred<Unit>()
        val turnFinished = CompletableDeferred<Unit>()
        val factoryEntered = CompletableDeferred<Unit>()
        val factoryRelease = CountDownLatch(1)
        val latePeerClosed = CompletableDeferred<Unit>()
        val oldSignalHandled = AtomicBoolean(false)
        val offerEntered = CompletableDeferred<Unit>()
        val offerRelease = CompletableDeferred<Unit>()
        val offerRejected = CompletableDeferred<Unit>()
        val relayAttached = CompletableDeferred<Unit>()
        val handshakeReplied = CompletableDeferred<Unit>()
        val firstResponse = CompletableDeferred<JsonValue>()
        val secondResponse = CompletableDeferred<JsonValue>()
        val signalAnswerSent = AtomicBoolean(false)
        val factoryCalls = AtomicInteger(0)
        val tunnelClosed = CompletableDeferred<Unit>()
        val relayCounter = AtomicLongArray(1)
        val relayWebSocket = CompletableDeferred<WebSocket>()
        val controlWebSocket = CompletableDeferred<WebSocket>()
        val server = MockWebServer()
        lateinit var relayEndpoint: String
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                "/ws/v1/connect" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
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
                "/ws/v1/relay" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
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
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val origin = server.url("/").toString().removeSuffix("/")
        relayEndpoint = origin.replaceFirst("http://", "ws://") + "/ws/v1/relay"
        val api = RemoteServerApi(origin)
        val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "桌面", "linux", "member", true), RemoteRole.CLIENT, client.publicKey)
        val handler = object : RemoteRpcHostHandler {
            override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
            override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
        }
        val service = RemoteSignalService(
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
        fun sendEncryptedRpcOverRelay(socket: WebSocket, requestId: String) {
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
        try {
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
            val dataSocket = withTimeout(2_000) { relayWebSocket.await() }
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

    private fun copyHandshake(frame: RemoteControlFrame, connectionId: String = frame.payload.requiredText("connectionId"),
        targetDeviceId: String = frame.payload.requiredText("targetDeviceId"), step: Int = frame.payload.longValue("step").toInt()): RemoteControlFrame =
        control("secure.handshake", obj("connectionId" to connectionId, "targetDeviceId" to targetDeviceId, "step" to step,
            "data" to frame.payload.requiredText("data")))

    /** 真 WebSocket + 双端 Noise，单线程调度让“重复帧失败”与后续 RPC 的先后可重复观察。 */
    private inner class HostSignalRig(
        private val clientCount: Int = 1,
        private val handshakeClients: Set<Int> = setOf(0),
        private val afterFirstHandshake: (WebSocket, RemoteControlFrame) -> Unit,
    ) {
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val clients = (0 until clientCount).map { RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString())) }
        val bindings = clients.mapIndexed { index, client -> RemoteConnectionBinding("connection-$index", host.deviceId.value, client.deviceId.value) }
        private val secure = clients.mapIndexed { index, client ->
            RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, bindings[index], client.privateKeyCopy(), host.publicKey))
        }
        private val executor = Executors.newSingleThreadExecutor()
        private val dispatcher = executor.asCoroutineDispatcher()
        private val parent = CoroutineScope(SupervisorJob() + dispatcher)
        private val authenticated = AtomicIntegerArray(clientCount)
        private val stepTwoReplies = AtomicIntegerArray(clientCount)
        private val outgoingCounters = AtomicLongArray(clientCount)
        private val firstFrames = AtomicReferenceArray<RemoteControlFrame>(clientCount)
        private val closedByConnection = bindings.map { it.connectionId to CompletableDeferred<Unit>() }.toMap()
        private val responses = ConcurrentHashMap<String, CompletableDeferred<JsonValue>>()
        private val handshaken = CompletableDeferred<Unit>()
        private lateinit var webSocket: WebSocket
        private val server = MockWebServer()
        private val api: RemoteServerApi
        val service: RemoteSignalService

        init {
            val peers = clients.associate { client -> client.deviceId.value to
                RemoteAuthorizedPeer(RemoteHostDevice(client.deviceId.value, "客户端", "linux", "member", true), RemoteRole.CLIENT, client.publicKey) }
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { this@HostSignalRig.webSocket = webSocket }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                    when (frame.type) {
                        "hello" -> {
                            webSocket.send(text(ack()))
                            bindings.forEachIndexed { index, binding -> webSocket.send(text(control("connect.incoming", obj(
                                "connectionId" to binding.connectionId, "clientDeviceId" to binding.clientDeviceId,
                                "clientIdentityKey" to RemoteBase64Url.encode(clients[index].publicKey), "authorization" to "account",
                                "preferredTransports" to listOf("relay"))))) }
                        }
                        "connect.accepted" -> {
                            val index = indexOf(frame.payload.requiredText("connectionId"))
                            val binding = bindings[index]
                            webSocket.send(text(control("transport.selected", obj("connectionId" to binding.connectionId,
                                "targetDeviceId" to binding.hostDeviceId, "transport" to "relay"))))
                            if (index in handshakeClients) {
                                val first = secure[index].writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())
                                firstFrames.set(index, first)
                                webSocket.send(text(first))
                            }
                        }
                        "secure.handshake" -> {
                            val index = indexOf(frame.payload.requiredText("connectionId"))
                            secure[index].readHandshakeFrame(frame)
                            stepTwoReplies.incrementAndGet(index)
                            if (index == 0) {
                                afterFirstHandshake(webSocket, firstFrames.get(index))
                                handshaken.complete(Unit)
                            }
                        }
                        "relay" -> {
                            val index = indexOf(frame.payload.requiredText("connectionId"))
                            val plain = secure[index].decryptMessage(RemoteBase64Url.decode(frame.payload.requiredText("ciphertext"))) ?: return
                            val message = RemoteWireJson.decode(plain).objectValue()
                            if (message.requiredText("type") == "rpc.response") {
                                val payload = message.value("payload").objectValue()
                                responses.remove(payload.requiredText("requestId"))?.complete(payload.value("result"))
                            }
                        }
                    }
                }
            }))
            server.start()
            api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            service = RemoteSignalService(context, parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.HOST),
                RemoteRoleCredential(host, token()), {}, { id, _ -> peers.getValue(id) }, object : RemoteRpcHostHandler {
                    override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("ok" to true)
                    override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
                }, onAuthenticatedPeer = { authenticated.incrementAndGet(indexOf(it.scope.connectionId)) },
                onPeerClosed = { closedScope, _ -> closedByConnection.getValue(closedScope.connectionId).complete(Unit) })
        }

        suspend fun start() {
            service.startHost()
            withTimeout(5000) { handshaken.await() }
        }

        fun request(index: Int, requestId: String): CompletableDeferred<JsonValue> {
            val result = CompletableDeferred<JsonValue>()
            check(responses.putIfAbsent(requestId, result) == null)
            val request = business(requestId, "rpc.request", obj("method" to "harness.transport.describe", "params" to obj()))
            for (cipher in secure[index].encryptMessage(request)) {
                webSocket.send(text(control("relay", obj("connectionId" to bindings[index].connectionId,
                    "targetDeviceId" to host.deviceId.value, "counter" to outgoingCounters.getAndIncrement(index),
                    "ciphertext" to RemoteBase64Url.encode(cipher)))))
            }
            return result
        }

        fun authenticatedCount(index: Int): Int = authenticated.get(index)
        fun stepTwoReplyCount(index: Int): Int = stepTwoReplies.get(index)
        fun closed(index: Int): CompletableDeferred<Unit> = closedByConnection.getValue(bindings[index].connectionId)
        private fun indexOf(connectionId: String): Int = bindings.indexOfFirst { it.connectionId == connectionId }.also {
            check(it >= 0) { "未知测试连接：$connectionId" }
        }

        suspend fun shutdown() {
            runCatching { service.close() }
            parent.cancel()
            server.shutdown()
            secure.forEach { it.close() }
            dispatcher.close()
        }
    }

}
