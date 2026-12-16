package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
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
import com.openandroidintelligence.gateway.remote.protocol.RemoteConnectionBinding
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcSendGuard
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.runtime.value
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.schema.JsonFields
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteSignalServiceClientTransportTest {
    // 先挡住前一条 RPC 的真实密文写入，让后一条 RPC 停在同一隧道的发送锁上。
    @Test fun 排队的过期停止不出线且后续RPC可正常解密() = runBlocking {
        Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { dispatcher ->
            val wire = BlockingRtcWrite()
            val fixture = ClientRouteFixture("lan", dispatcher = dispatcher, onRtcPacket = wire::send)
            try {
                val (channel, _) = fixture.connect()
                withTimeout(5_000) { assertStaleStopDoesNotWrite(channel, fixture, wire, dispatcher) }
            } finally {
                fixture.shutdown()
            }
        }
    }

    private suspend fun assertStaleStopDoesNotWrite(
        channel: RemoteRpcChannel, fixture: ClientRouteFixture, wire: BlockingRtcWrite, dispatcher: CoroutineDispatcher,
    ) = coroutineScope {
        val first = launch { channel.invoke("first", obj()) }
        try {
            wire.entered.await()
            val targetLock = Any()
            var current = true
            val stop = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    withContext(RemoteRpcSendGuard(targetLock) { current }) {
                        channel.invoke("harness.remote.call", obj("endpoint" to "session/cancel"), timeoutMs = 1_000)
                    }
                }
            }
            // 前一条占用一个线程，另一个线程处理完已排队的停止任务后才能越过此处。
            withContext(dispatcher) { assertTrue(stop.isActive) }
            synchronized(targetLock) { current = false }
            wire.release.countDown()
            val failure = stop.await().exceptionOrNull() as RemoteRpcException
            assertEquals("STALE_GENERATION", failure.code)
            assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)

            val next = launch { channel.invoke("next", obj()) }
            try {
                assertEquals("first", fixture.decryptRpcMethod(wire.packets.receive()))
                assertEquals("next", fixture.decryptRpcMethod(wire.packets.receive()))
            } finally {
                next.cancelAndJoin()
            }
        } finally {
            wire.release.countDown()
            first.cancelAndJoin()
        }
    }

    private class BlockingRtcWrite {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val packets = Channel<ByteArray>(Channel.UNLIMITED)

        fun send(bytes: ByteArray): Boolean {
            if (entered.complete(Unit)) check(release.await(5, TimeUnit.SECONDS))
            return packets.trySend(bytes.copyOf()).isSuccess
        }
    }

    @Test fun 控制握手后发现Host已失去推送资格时阻止连接请求() = runBlocking {
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val peer = RemoteAuthorizedPeer(RemoteHostDevice(host.deviceId.value, "电脑", "linux", "member", true), RemoteRole.HOST, host.publicKey)
        val frames = java.util.concurrent.CopyOnWriteArrayList<String>()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val type = RemoteControlCodec.decode(text.encodeToByteArray()).type
                    frames += type
                    if (type == "hello") webSocket.send(text(ack()))
                }
            }))
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = RemoteSignalService(RuntimeEnvironment.getApplication(), parent, api, RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT),
                RemoteRoleCredential(client, token()), {}, { _, _ -> peer })
            try {
                val failure = runCatching {
                    service.connect(peer) {
                        assertEquals(listOf("hello"), frames)
                        throw RemoteRpcException("REMOTE_PUSH_HOST_UNAVAILABLE")
                    }
                }.exceptionOrNull() as RemoteRpcException
                assertEquals("REMOTE_PUSH_HOST_UNAVAILABLE", failure.code)
                assertEquals(listOf("hello"), frames)
            } finally {
                service.close()
                parent.cancel()
            }
        }
    }

    @Test fun 仅断控制连接时日志可关联到仍在线的局域网隧道并保留最初关闭方() = runBlocking {
        val previous = GatewayLog.sink
        val records = CopyOnWriteArrayList<String>()
        val fixture = ClientRouteFixture(selectedPath = "lan")
        GatewayLog.sink = { tag, data -> if (tag == "OaiConnection") records += data }
        try {
            val (channel, _) = fixture.connect()
            fixture.assertRpcUsesRtc(channel)
            fixture.dropControl()
            val failure = runCatching { withTimeout(5000) { channel.events.first() } }.exceptionOrNull()
            assertTrue(failure is RemoteRpcException)
            val parsed = records.map { Json.parse(it).objectValue() }
            fun entry(name: String) = parsed.single { it.requiredText("type") == name }
            val control = entry("CONTROL_END")
            val end = entry("TUNNEL_END")
            // 固定测试连接在主机日志会显示前八、后四字符及中间省略号。
            assertEquals("c236df8b16bd6cf9cecf13e7", JsonFields.string(end, "linkDigest"))
            assertEquals(JsonFields.string(end, "linkDigest"), JsonFields.string(entry("TUNNEL_READY"), "linkDigest"))
            assertEquals("CONTROL", end.requiredText("source"))
            assertEquals("LAN", end.requiredText("route"))
            assertEquals("CLIENT", end.requiredText("role"))
            assertEquals(channel.scope.generation, JsonFields.long(end, "generation"))
            assertEquals(JsonFields.long(control, "controlEpoch"), JsonFields.long(end, "controlEpoch"))
            assertTrue(requireNotNull(JsonFields.long(control, "sequence")) < requireNotNull(JsonFields.long(end, "sequence")))
            assertTrue(records.none { it.contains(channel.scope.connectionId) || it.contains("private-close") })
        } finally {
            fixture.shutdown()
            GatewayLog.sink = previous
        }
    }

    @Test fun Client真实选路LAN_P2P_TURN均暴露对应传输类型() = runBlocking {
        for (expected in listOf(RemoteTransportType.LAN, RemoteTransportType.P2P, RemoteTransportType.TURN)) {
            assertClientInitialTransport(expected)
        }
    }

    @Test fun Client通道打开失败或超时回退RELAY时迟到RTC事件不会覆盖() = runBlocking {
        for (failure in TestRtcFailure.entries) {
            assertClientRelayFallback(failure)
        }
    }

    @Test fun Client通道已打开但首轮候选对缺失时保留RTC() = runBlocking {
        assertClientUnknownInitialTransport(TestRtcFailure.ERROR, relayNegotiated = true)
        assertClientUnknownInitialTransport(TestRtcFailure.ERROR, relayNegotiated = false)
    }

    @Test fun Client通道已打开但首轮统计超时时保留RTC() = runBlocking {
        assertClientUnknownInitialTransport(TestRtcFailure.TIMEOUT, relayNegotiated = true)
        assertClientUnknownInitialTransport(TestRtcFailure.TIMEOUT, relayNegotiated = false)
    }

    @Test fun Client仅协商P2P时LAN实测走兼容选路但仍公布LAN() = runBlocking {
        val fixture = ClientRouteFixture(selectedPath = "lan", webRtcTransport = "p2p")
        try {
            val (channel, _) = fixture.connect()
            assertEquals("p2p", withTimeout(5_000) { fixture.selectedOnWire.await() })
            assertEquals(RemoteTransportType.LAN, channel.activeTransport.value)
        } finally {
            fixture.shutdown()
        }
    }

    @Test fun Client建链后ICE从LAN切换P2P再切换TURN时实时同步() = runBlocking {
        val fixture = ClientRouteFixture(selectedPath = RemoteTransportType.LAN.wireValue)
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
        val fixture = ClientRouteFixture(selectedPath = RemoteTransportType.LAN.wireValue)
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

    private suspend fun assertClientInitialTransport(expected: RemoteTransportType) {
        val fixture = ClientRouteFixture(selectedPath = expected.wireValue)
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

    private suspend fun assertClientUnknownInitialTransport(failure: TestRtcFailure, relayNegotiated: Boolean) {
        val fixture = ClientRouteFixture(statsFailure = failure, webRtcTransport = "turn", relayNegotiated = relayNegotiated)
        try {
            val (channel, peer) = fixture.connect()
            val preferred = withTimeout(5_000) { fixture.preferredOnWire.await() }
            assertEquals(if (relayNegotiated) listOf("turn", "relay") else listOf("turn"), preferred)
            assertEquals("turn", withTimeout(5_000) { fixture.selectedOnWire.await() })
            assertNull(channel.activeTransport.value)
            fixture.assertRpcUsesRtc(channel)

            peer.emit(RemoteTransportType.TURN)
            awaitTransport(channel.activeTransport, RemoteTransportType.TURN)
            peer.emit(RemoteTransportType.P2P)
            awaitTransport(channel.activeTransport, RemoteTransportType.P2P)
        } finally {
            fixture.shutdown()
        }
    }

    private suspend fun assertClientRelayFallback(failure: TestRtcFailure) {
        val fixture = ClientRouteFixture(openFailure = failure)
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

    private suspend fun assertTransportStable(
        activeTransport: StateFlow<RemoteTransportType?>,
        expected: RemoteTransportType,
    ) {
        assertNull(withTimeoutOrNull(250) { activeTransport.first { it != expected } })
        assertEquals(expected, activeTransport.value)
    }

    private class ClientRouteFixture(
        private val selectedPath: String? = null,
        private val statsFailure: TestRtcFailure? = null,
        private val openFailure: TestRtcFailure? = null,
        val webRtcTransport: String = selectedPath ?: "p2p",
        private val relayNegotiated: Boolean = true,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        private val onRtcPacket: ((ByteArray) -> Boolean)? = null,
    ) {
        private val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val binding = RemoteConnectionBinding("client-transport-observer", host.deviceId.value, client.deviceId.value)
        private val hostSecure = RemoteSecureChannel(NoiseIkChannel.create(
            NoiseRole.HOST_RESPONDER, binding, host.privateKeyCopy(), client.publicKey,
        ))
        private val peerCreated = CompletableDeferred<ControllableRtcPeer>()
        private val rtcPacket = CompletableDeferred<ByteArray>()
        val selectedOnWire = CompletableDeferred<String>()
        val preferredOnWire = CompletableDeferred<List<String>>()
        private val controlSocket = CompletableDeferred<WebSocket>()
        private val server = MockWebServer()
        private val parent = CoroutineScope(SupervisorJob() + dispatcher)
        private val authorizedHost = RemoteAuthorizedPeer(
            RemoteHostDevice(host.deviceId.value, "电脑", "linux", "member", true),
            RemoteRole.HOST,
            host.publicKey,
        )
        private val service: RemoteSignalService
        init {
            server.enqueue(clientControlUpgrade())
            server.start()
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            service = RemoteSignalService(
                context = RuntimeEnvironment.getApplication(),
                parentScope = parent,
                api = api,
                identityScope = RemoteIdentityScope(api.origin, "owner", RemoteRole.CLIENT),
                credential = RemoteRoleCredential(client, token()),
                requireCurrent = {},
                authorizePeer = { _, _ -> authorizedHost },
                iceServers = { emptyList() },
                rtcPeerFactory = { rtcBinding, generation, _, _, _ ->
                    ControllableRtcPeer(
                        carrier = testRtcCarrier(rtcBinding, generation, parent, opened = openFailure == null,
                            onBinary = onRtcPacket ?: { rtcPacket.complete(it.copyOf()) }),
                        selectedPath = selectedPath,
                        statsFailure = statsFailure,
                        openFailure = openFailure,
                    ).also { peerCreated.complete(it) }
                },
            )
        }


        suspend fun dropControl() {
            assertTrue(controlSocket.await().close(1001, "private-close"))
        }

        private fun clientControlUpgrade() = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                controlSocket.complete(webSocket)
                val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                when (frame.type) {
                    "hello" -> webSocket.send(text(ack(
                        listOfNotNull("transport.$webRtcTransport", "transport.relay".takeIf { relayNegotiated }),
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
        })

        suspend fun connect(): Pair<RemoteRpcChannel, ControllableRtcPeer> {
            val channel = service.connect(authorizedHost)
            assertSame(channel.activeTransport, service.activeTransport(channel.scope.connectionId))
            return channel to withTimeout(5_000) { peerCreated.await() }
        }

        suspend fun assertRpcUsesRtc(channel: RemoteRpcChannel) = coroutineScope {
            val method = "harness.describe"
            val request = launch { channel.invoke(method, obj()) }
            try {
                assertEquals(method, decryptRpcMethod(withTimeout(5_000) { rtcPacket.await() }))
            } finally {
                request.cancelAndJoin()
            }
        }

        fun decryptRpcMethod(packet: ByteArray): String {
            val plain = checkNotNull(hostSecure.decryptMessage(packet))
            val rpc = Json.parse(plain.decodeToString()).objectValue()
            assertEquals("rpc.request", rpc.requiredText("type"))
            return rpc.value("payload").objectValue().requiredText("method")
        }

        fun shutdown() {
            try {
                service.close()
            } finally {
                parent.cancel()
                server.shutdown()
                hostSecure.close()
            }
        }
    }
}
