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
import com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlFrame
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.remote.transport.RtcChannelIdentity
import com.openandroidintelligence.gateway.remote.transport.RtcDataChannelTransport
import com.openandroidintelligence.gateway.schema.JsonValue
import java.util.UUID
import java.time.Duration
import org.robolectric.shadows.ShadowSystemClock
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteControlLeaseInteropTest {
    @Test fun 两端确认后仅断控制连接仍能在原加密通道双向收发() = runBlocking {
        LeasePair().use { pair ->
            val channel = pair.open()
            pair.checkRpc(channel)
            pair.dropBoth()
            pair.checkRpc(channel)
            assertEquals(RemoteTransportType.LAN, channel.activeTransport.value)
            assertEquals(1, pair.connections)
            assertEquals(2, pair.handshakes)
        }
    }
    @Test fun 信令重新握手后只以原连接续租且未知写入不重放() = runBlocking {
        LeasePair().use { pair ->
            val channel = pair.open()
            pair.loseWriteResponse(channel)
            pair.dropClientAndResume()
            pair.checkRpc(channel)
            assertEquals(1, pair.writes)
            assertEquals(1, pair.connections)
            assertEquals(2, pair.handshakes)
        }
    }

    @Test fun 已确认租约遇撤权与换网关立即关闭() = runBlocking {
        listOf(4004 to "revoked", 4003 to "replaced", 1013 to "rediscover gateway", 4010 to "unknown").forEach { (code, reason) ->
            LeasePair().use { pair ->
                pair.open()
                pair.closeAndExpectTerminal(code, reason)
            }
        }
    }

    @Test fun 旧授权查询阻塞期间先撤销租约再断线仍立即失效() = runBlocking {
        LeasePair().use { pair ->
            pair.open()
            pair.pauseNextAuthorization()
            pair.revokeBeforeDisconnect()
        }
    }

    @Test fun 授权阻塞期间无连接编号的角色撤权先于断网生效() = runBlocking {
        LeasePair().use { pair ->
            pair.open()
            pair.pauseNextAuthorization()
            pair.revokeRole()
        }
    }

    @Test fun 旧控制连接的授权结果不能借用新连接接纳候选() = runBlocking {
        LeasePair().use { pair ->
            val channel = pair.open()
            pair.pauseNextAuthorization()
            pair.resumeHostThenRelease()
            pair.checkRpc(channel)
        }
    }

    @Test fun 控制面无有效确认不允许脱离() = runBlocking {
        LeasePair(accept = false).use { pair ->
            pair.open()
            pair.closeAndExpectTerminal(1001, "lost")
        }
    }

    @Test fun 手机被控的本机确认跨过租约后无需新收包即可拒绝旧授权() = runBlocking {
        LeasePair().use { pair ->
            pair.open()
            val peer = pair.authorizedHostPeer()
            pair.dropBoth()
            ShadowSystemClock.advanceBy(Duration.ofMillis(299_999))
            assertEquals(peer, pair.authorizedHostPeer())
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            val failure = runCatching { pair.authorizedHostPeer() }.exceptionOrNull()
            assertEquals("CONNECTION_BINDING_MISMATCH", (failure as? RemoteRpcException)?.code)
        }
    }

    @Test fun 设备休眠五分钟后首笔收发先失效不等定时器() = runBlocking {
        LeasePair().use { pair ->
            val channel = pair.open()
            pair.dropBoth()
            ShadowSystemClock.advanceBy(Duration.ofMillis(299_999))
            pair.checkRpc(channel)
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            val error = runCatching { channel.invoke("write", obj(), timeoutMs = 2_000) }.exceptionOrNull()
            assertTrue(error is RemoteRpcException)
            assertEquals(0, pair.writes)
        }
    }

}

/** 两端运行真实信令、Noise 和 RPC，控制服务器只做帧转发，原生 RTC 端口用有序回环。 */
private class LeasePair(private val accept: Boolean = true) : AutoCloseable {
    private val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val server = MockWebServer()
    private val connection = UUID.randomUUID().toString()
    private val hostKey = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val clientKey = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
    private val frames = CopyOnWriteArrayList<String>()
    private val host = Side(RemoteRole.HOST)
    private val client = Side(RemoteRole.CLIENT)
    val connections get() = frames.count { it == "connect.request" }
    val handshakes get() = frames.count { it == "secure.handshake" }
    @Volatile var writes = 0
    private val pendingConnection = UUID.randomUUID().toString()
    private val oldReadDone = CompletableDeferred<Unit>()
    private val authorizing = CompletableDeferred<Unit>()
    private val resumeAuthorization = CompletableDeferred<Unit>()
    private val releaseResponse = CompletableDeferred<Unit>()
    private val handler = object : RemoteRpcHostHandler {
        override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject): JsonValue.JObject {
            if (method == "write") {
                writes++
                // 挂起业务应答，保持可靠 RTC 字节序列和 Noise 计数连续。
                releaseResponse.await()
            }
            return obj("connection" to scope.connectionId)
        }
        override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
    }

    fun authorizedHostPeer() = host.peers.requireCurrent(connection)

    private inner class Side(val role: RemoteRole) : WebSocketListener() {
        val peers = AuthenticatedRemotePeers()
        val ready = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<String>()
        val resumed = CompletableDeferred<Boolean>()
        @Volatile lateinit var controlSocket: WebSocket
        lateinit var service: RemoteSignalService
        lateinit var port: ControllableRtcPort
        val key = if (role == RemoteRole.CLIENT) clientKey else hostKey
        val other: Side get() = if (role == RemoteRole.CLIENT) host else client
        fun peer() = RemoteAuthorizedPeer(RemoteHostDevice(other.key.deviceId.value, "回环", "android", "member", true),
            other.role, other.key.publicKey)

        fun start() {
            val api = RemoteServerApi(server.url("/").toString().removeSuffix("/"))
            service = RemoteSignalService(
                RuntimeEnvironment.getApplication(), parent, api, RemoteIdentityScope(api.origin, "one", role),
                RemoteRoleCredential(key, token()), {}, { _, _ ->
                    if (ready.isCompleted) {
                        currentCoroutineContext().job.invokeOnCompletion { oldReadDone.complete(Unit) }
                        authorizing.complete(Unit)
                        resumeAuthorization.await()
                    }
                    peer()
                }, hostHandler = handler.takeIf { role == RemoteRole.HOST },
                onAuthenticatedPeer = peers::register, onPeerClosed = { scope, _ -> peers.remove(scope) },
                onClosed = { ended.complete(it) },
                iceServers = { emptyList() }, rtcPeerFactory = { binding, generation, _, _, _ ->
                    port = ControllableRtcPort(RtcChannelIdentity(binding, generation)) { packet ->
                        other.port.receive(packet)
                        true
                    }
                    val carrier = RtcDataChannelTransport(port.identity, port, parent)
                    port.open()
                    ControllableRtcPeer(carrier, "lan", observedInitial = RemoteTransportType.LAN)
                },
            )
        }

        fun send(type: String, payload: JsonValue.JObject) = controlSocket.send(text(control(type, payload)))

        override fun onMessage(webSocket: WebSocket, text: String) {
            controlSocket = webSocket
            val frame = RemoteControlCodec.decode(text.encodeToByteArray())
            frames += frame.type
            when (frame.type) {
                "hello" -> hello(frame)
                "connect.request" -> incoming()
                "connect.accepted" -> if (frame.payload.requiredText("connectionId") == connection) accepted()
                "secure.handshake", "transport.selected" -> other.controlSocket.send(text)
                "connection.lease.request" -> confirm(frame)
                "pong" -> if (ready.isCompleted) resumed.complete(true) else ready.complete(Unit)
                "ping" -> send("pong", frame.payload)
            }
        }

        private fun hello(frame: RemoteControlFrame) {
            val caps = listOf("transport.lan", "transport.relay", "transport.webrtc.resume.v1")
            val selected = caps.filter { text(frame).contains(it) }
            controlSocket.send(text(ack(selected, webRtcEnabled = true)))
        }

        private fun incoming() {
            host.send("connect.incoming", obj("connectionId" to connection, "recoveryTicket" to "host-initial",
                "clientDeviceId" to clientKey.deviceId.value, "clientIdentityKey" to RemoteBase64Url.encode(clientKey.publicKey),
                "authorization" to "account", "preferredTransports" to listOf("lan", "relay")))
        }

        private fun accepted() {
            host.send("signal.offer", obj("connectionId" to connection, "targetDeviceId" to hostKey.deviceId.value, "sdp" to "v=0"))
            client.send("connect.accepted", obj("connectionId" to connection, "recoveryTicket" to "client-initial"))
        }

        private fun confirm(frame: RemoteControlFrame) {
            if (ready.isCompleted) {
                check(connection == frame.payload.requiredText("connectionId"))
                check(frame.payload.requiredText("ticket") == "next-${role.name}")
            }
            if (accept) send("connection.lease.ack", obj("connectionId" to connection, "ticket" to "next-${role.name}",
                "requestId" to frame.payload.requiredText("requestId"), "leaseMs" to 300_000))
            send("ping", obj("nonce" to "ack-barrier"))
        }
    }

    suspend fun open(): RemoteRpcChannel = withTimeout(5_000L) {
        server.enqueue(MockResponse().withWebSocketUpgrade(host))
        server.enqueue(MockResponse().withWebSocketUpgrade(client))
        server.start()
        host.start()
        client.start()
        host.service.startHost()
        client.service.connect(client.peer()).also {
            host.ready.await()
            client.ready.await()
        }
    }

    suspend fun pauseNextAuthorization() {
        host.send("connect.incoming", obj("connectionId" to pendingConnection,
            "clientDeviceId" to clientKey.deviceId.value, "clientIdentityKey" to RemoteBase64Url.encode(clientKey.publicKey),
            "authorization" to "account", "preferredTransports" to listOf("lan", "relay")))
        withTimeout(2_000) { authorizing.await() }
    }

    suspend fun resumeHostThenRelease() {
        server.enqueue(MockResponse().withWebSocketUpgrade(host))
        assertTrue(host.controlSocket.close(1001, "control"))
        assertTrue(withTimeout(20_000) { host.resumed.await() })
        resumeAuthorization.complete(Unit)
        withTimeout(2_000) { oldReadDone.await() }
        assertEquals(null, host.service.activeTransport(pendingConnection))
        assertEquals(1, frames.count { it == "connect.accepted" })
    }

    suspend fun revokeRole() {
        assertTrue(host.send("error", obj("code" to "PERMISSION_DENIED", "message" to "private-role")))
        host.controlSocket.close(1001, "control")
        assertEquals("PERMISSION_DENIED", withTimeout(2_000) { host.ended.await() })
        assertEquals(null, host.service.activeTransport(connection))
    }

    suspend fun revokeBeforeDisconnect() {
        assertTrue(host.send("connection.lease.close", obj("connectionId" to connection)))
        assertTrue(host.controlSocket.close(1001, "control"))
        withTimeout(2_000) {
            while (host.service.controlReady) kotlinx.coroutines.delay(2)
        }
        assertEquals(null, host.service.activeTransport(connection))
    }

    suspend fun dropBoth() {
        assertTrue(client.controlSocket.close(1001, "control"))
        assertTrue(host.controlSocket.close(1001, "control"))
        withTimeout(5_000) {
            while (client.service.controlReady || host.service.controlReady) kotlinx.coroutines.delay(2)
        }
    }

    suspend fun loseWriteResponse(channel: RemoteRpcChannel) {
        val error = runCatching { channel.invoke("write", obj(), timeoutMs = 500L) }.exceptionOrNull()
        assertEquals(RemoteDeliveryOutcome.UNKNOWN, (error as RemoteRpcException).deliveryOutcome)
        assertEquals(1, writes)
    }

    suspend fun dropClientAndResume() {
        server.enqueue(MockResponse().withWebSocketUpgrade(client))
        assertTrue(client.controlSocket.close(1001, "control"))
        assertTrue(withTimeout(20_000L) { client.resumed.await() })
        assertEquals(2L, client.service.controlAttempt)
        releaseResponse.complete(Unit)
    }

    suspend fun closeAndExpectTerminal(code: Int, reason: String) {
        assertTrue(client.controlSocket.close(code, reason))
        val closed = withTimeout(2_000) { client.ended.await() }
        if (code == 4004) assertEquals("DEVICE_REVOKED", closed)
        if (code == 4003) assertEquals("CONNECTION_REPLACED", closed)
        assertEquals(1L, client.service.controlAttempt)
    }

    suspend fun checkRpc(channel: RemoteRpcChannel) {
        assertEquals(obj("connection" to connection), channel.invoke("echo", obj(), timeoutMs = 2_000L))
    }

    override fun close() {
        client.service.close()
        host.service.close()
        parent.cancel()
        server.shutdown()
    }
}
