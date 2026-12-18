package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.RemotePushClientCredentialStore
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.protocol.*
import com.openandroidintelligence.gateway.remote.crypto.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FixedRemoteServerTest {
    private val context get() = RuntimeEnvironment.getApplication()
    internal class Server : AutoCloseable {
        private val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }.first { File(it, "tools/remote-server/fixed-server.mjs").isFile }
        private val node = System.getenv("OAI_NODE") ?: "node"
        private val process = ProcessBuilder(node, "--experimental-vm-modules", "tools/remote-server/fixed-server.mjs").directory(root).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        private val output = process.inputStream.bufferedReader().readLine().let { RemoteWireJson.parse(it).objectValue() }
        val api = RemoteServerApi(output.requiredText("origin"))
        suspend fun login() = api.login(output.requiredText("account"), output.requiredText("password"))
        suspend fun login(runtime: RemoteAccountRuntime) =
            runtime.login(api.origin, output.requiredText("account"), output.requiredText("password"))
        override fun close() { process.outputStream.close(); if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroy() }
    }
    private fun handler() = object : RemoteRpcHostHandler {
        override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) = obj("capabilities" to listOf("harness.remote.v3"))
        override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
    }
    internal class PlainProtector : RemoteIdentityProtector {
        private val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        override fun hasKey(scopeKey: String) = scopeKey in keys
        override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray) = plaintext.copyOf().also { keys += scopeKey }
        override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
    }

    @Test fun 现有手机Host登记独立推送Client并在工作台连接期间跨Host读取() = runBlocking {
        Server().use { server ->
            val login = server.login()
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val vaultDir = File(context.noBackupFilesDir, "push-${UUID.randomUUID()}")
            val protector = PlainProtector()
            val vault = RemoteCredentialVault(vaultDir, protector)
            val active = vault.activate(server.api.origin, login.accountId, vault.authorizationEpoch())
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val ownedHost = server.api.registerAccountRole(hostScope, newPushTestIdentity(), login.token)
            RemoteIdentityStore(vault, protector).save(hostScope, ownedHost)
            val desktopA = openPushTestHost(server, parent, hostScope, login.token)
            val desktopB = openPushTestHost(server, parent, hostScope, login.token)
            val workbench = openPushTestWorkbench(server, parent, hostScope, login.token)
            val runtime = RemoteAccountRuntime(context, parent, vault = vault, protector = protector, apiFactory = { server.api })
            try {
                val activeChat = workbench.connect(desktopA.peer)
                val clientIds = listOf(desktopB, desktopA).map { desktop ->
                    runtime.withPushHost(active, desktop.peer.device.deviceId) { lease ->
                        assertEquals(desktop.peer.device.deviceId, lease.peer.scope.hostDeviceId)
                        assertTrue("harness.remote.v3" in lease.channel.capabilities)
                        assertWorkbenchChannel(activeChat)
                        lease.peer.scope.clientDeviceId
                    }
                }
                assertNotEquals(activeChat.scope.clientDeviceId, clientIds.first())
                assertEquals(clientIds.first(), clientIds.last())
                assertWorkbenchChannel(activeChat)
                runtime.logout()
                assertNull(vault.read(RemotePushClientCredentialStore.credentialKey(active)))
                assertTrue(runCatching { runtime.withPushHost(active, desktopA.peer.device.deviceId) { Unit } }.isFailure)
            } finally {
                workbench.close()
                desktopA.signal.close()
                desktopB.signal.close()
                parent.cancel()
            }
        }
    }

    private data class PushTestHost(val signal: RemoteSignalService, val peer: RemoteAuthorizedPeer)

    private suspend fun openPushTestHost(
        server: Server, parent: CoroutineScope, scope: RemoteIdentityScope, token: RemoteAccountAuthorizationToken,
    ): PushTestHost {
        val identity = newPushTestIdentity()
        val credential = server.api.registerAccountRole(scope, identity, token)
        val signal = RemoteSignalService(context, parent, server.api, scope, credential, {},
            { id, _ -> server.api.peer(credential.tokens.accessToken, id) }, handler())
        signal.startHost()
        val device = RemoteHostDevice(identity.deviceId.value, "Desktop", "linux", "member", true)
        return PushTestHost(signal, RemoteAuthorizedPeer(device, RemoteRole.HOST, identity.publicKey))
    }

    private suspend fun openPushTestWorkbench(
        server: Server, parent: CoroutineScope, hostScope: RemoteIdentityScope, token: RemoteAccountAuthorizationToken,
    ): RemoteSignalService {
        val scope = hostScope.copy(role = RemoteRole.CLIENT)
        val credential = server.api.registerAccountRole(scope, newPushTestIdentity(), token)
        return RemoteSignalService(context, parent, server.api, scope, credential, {},
            { id, _ -> server.api.peer(credential.tokens.accessToken, id) })
    }

    private suspend fun assertWorkbenchChannel(activeChat: RemoteRpcChannel) {
        assertTrue(activeChat.invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
    }

    private fun newPushTestIdentity() = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))

    @Test fun 主机详情缺省在线字段时用在线端点建立推送通道且失败后继续复用身份() = runBlocking {
        Server().use { server ->
            val login = server.login()
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val protector = PlainProtector()
            val vault = RemoteCredentialVault(File(context.noBackupFilesDir, "push-${UUID.randomUUID()}"), protector)
            val active = vault.activate(server.api.origin, login.accountId, vault.authorizationEpoch())
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val phone = server.api.registerAccountRole(hostScope, newPushTestIdentity(), login.token)
            RemoteIdentityStore(vault, protector).save(hostScope, phone)
            val desktop = openPushTestHost(server, parent, hostScope, login.token)
            val workbench = openPushTestWorkbench(server, parent, hostScope, login.token)
            val hostId = desktop.peer.device.deviceId
            val api = withoutPeerOnline(server.api, hostId)
            val runtime = RemoteAccountRuntime(context, parent, vault = vault, protector = protector, apiFactory = { api })
            try {
                val activeChat = workbench.connect(desktop.peer)
                val firstLease = runtime.withPushHost(active, hostId) { lease ->
                    assertTrue(lease.isCurrent())
                    assertWorkbenchChannel(activeChat)
                    lease
                }
                assertFalse(firstLease.isCurrent())
                val failure = runCatching {
                    runtime.withPushHost(active, hostId) { throw RemoteRpcException("TEST_READ_FAILED") }
                }.exceptionOrNull()
                assertEquals("TEST_READ_FAILED", (failure as? RemoteRpcException)?.code)
                runtime.withPushHost(active, hostId) { lease ->
                    assertEquals(firstLease.peer.scope.clientDeviceId, lease.peer.scope.clientDeviceId)
                    assertNotEquals(activeChat.scope.clientDeviceId, lease.peer.scope.clientDeviceId)
                    assertNotEquals(firstLease.peer.scope.connectionId, lease.peer.scope.connectionId)
                    assertEquals(firstLease.peer.peerFingerprint, lease.peer.peerFingerprint)
                    assertWorkbenchChannel(lease.channel)
                    assertWorkbenchChannel(activeChat)
                }
            } finally {
                workbench.close()
                desktop.signal.close()
                parent.cancel()
            }
        }
    }

    /** 仅省略详情中的可选在线字段，在线端点和 Noise 握手仍走固定服务端。 */
    private fun withoutPeerOnline(api: RemoteServerApi, hostId: String): RemoteServerApi {
        val http = api.http.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (!response.isSuccessful || request.url.encodedPath != "/api/v1/devices/$hostId") return@addInterceptor response
            val body = response.body ?: return@addInterceptor response
            val descriptor = body.use { Json.parse(it.string()).objectValue() }
            val withoutOnline = JsonValue.JObject(descriptor.fields.filterNot { it.first == "online" })
            response.newBuilder().body(Json.canonical(withoutOnline).toResponseBody(body.contentType())).build()
        }.build()
        return RemoteServerApi(api.origin, http)
    }

    @Test fun 固定真实服务端转发OAIHost的Relay选择并保留两个不同Client() = runBlocking {
        Server().use { server ->
            val login = server.login(); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val hostCredential = server.api.registerAccountRole(hostScope, host, login.token)
            val device = RemoteHostDevice(host.deviceId.value, "手机", "android", "member", true)
            val hostPeer = RemoteAuthorizedPeer(device, RemoteRole.HOST, host.publicKey)
            val hostService = RemoteSignalService(context, parent, server.api, hostScope, hostCredential, {},
                { id, _ -> server.api.peer(hostCredential.tokens.accessToken, id) }, handler())
            val clients = mutableListOf<RemoteSignalService>()
            try {
                hostService.startHost()
                val channels = (1..2).map {
                    val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
                    val scope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.CLIENT)
                    val credential = server.api.registerAccountRole(scope, identity, login.token)
                    RemoteSignalService(context, parent, server.api, scope, credential, {}, { _, _ -> hostPeer }).also(clients::add).connect(hostPeer)
                }
                for (channel in channels) assertTrue(channel.invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
                channels.first().close()
                assertTrue("关闭工作区隧道必须保留账号控制连接", clients.first().connected)
                val replacement = clients.first().connect(hostPeer)
                assertNotEquals(channels.first().scope.connectionId, replacement.scope.connectionId)
                assertTrue(replacement.invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
                assertTrue("切换隧道不能被上游旧connectionId的CONNECTION_REPLACED误伤", clients.first().connected)
                assertTrue(channels.last().invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
            } finally { clients.forEach { it.close() }; hostService.close(); parent.cancel() }
        }
    }

    private class SwitchGates(private val hosts: List<RemoteStaticIdentity>) {
        val oldCleanupEntered = CountDownLatch(1)
        val releaseOldCleanup = CountDownLatch(1)
        val newAuthenticated = CountDownLatch(1)
        val releaseNewAuthentication = CountDownLatch(1)
        val pauseOld = java.util.concurrent.atomic.AtomicBoolean(true)
        fun authenticated(peer: AuthenticatedRemotePeer) {
            if (peer.scope.hostDeviceId == hosts[1].deviceId.value) {
                newAuthenticated.countDown()
                check(releaseNewAuthentication.await(5, TimeUnit.SECONDS)) { "等待释放新Host认证屏障超时" }
            }
        }

        fun closed(connection: RemoteRpcConnectionScope) {
            if (connection.hostDeviceId == hosts[0].deviceId.value && pauseOld.compareAndSet(true, false)) {
                oldCleanupEntered.countDown()
                check(releaseOldCleanup.await(5, TimeUnit.SECONDS)) { "等待释放旧Host清理屏障超时" }
            }
        }
    }

    @Test fun 旧隧道清理暂停后新Host完成握手不能误领旧连接异常() = runBlocking {
        Server().use { server ->
            val login = server.login()
            val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val hosts = (1..2).map { RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString())) }
            val hostPeers = hosts.map { identity -> RemoteAuthorizedPeer(
                RemoteHostDevice(identity.deviceId.value, "测试电脑", "linux", "member", true), RemoteRole.HOST, identity.publicKey) }
            val hostServices = hosts.map { identity ->
                val credential = server.api.registerAccountRole(hostScope, identity, login.token)
                RemoteSignalService(context, parent, server.api, hostScope, credential, {},
                    { id, _ -> server.api.peer(credential.tokens.accessToken, id) }, handler())
            }
            val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            val clientScope = hostScope.copy(role = RemoteRole.CLIENT)
            val credential = server.api.registerAccountRole(clientScope, identity, login.token)
            val gates = SwitchGates(hosts)
            val client = RemoteSignalService(context, parent, server.api, clientScope, credential, {},
                { id, _ -> hostPeers.single { it.device.deviceId == id } },
                onAuthenticatedPeer = gates::authenticated,
                onPeerClosed = { connection, _ -> gates.closed(connection) })
            var closing: Deferred<Unit>? = null
            var opening: Deferred<RemoteRpcChannel>? = null
            try {
                hostServices.forEach { it.startHost() }
                val old = client.connect(hostPeers[0])
                assertTrue(old.invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
                closing = async(Dispatchers.IO) { old.close() }
                assertTrue(gates.oldCleanupEntered.await(5, TimeUnit.SECONDS))
                opening = async(Dispatchers.Default) { client.connect(hostPeers[1]) }
                assertTrue(gates.newAuthenticated.await(5, TimeUnit.SECONDS))
                gates.releaseOldCleanup.countDown()
                withTimeout(5000) { closing!!.await() }
                gates.releaseNewAuthentication.countDown()
                val next = withTimeout(5000) { opening!!.await() }
                assertEquals(hosts[1].deviceId.value, next.scope.hostDeviceId)
                assertTrue(next.invoke("harness.transport.describe", obj(), timeoutMs = 3000) is JsonValue.JObject)
                assertTrue("旧隧道退休不能关闭共享控制连接", client.connected)
            } finally {
                gates.releaseOldCleanup.countDown(); gates.releaseNewAuthentication.countDown()
                closing?.cancel(); opening?.cancel()
                client.close(); hostServices.forEach { it.close() }; parent.cancel()
            }
        }
    }

    private inner class RawClient(private val api: RemoteServerApi, private val identity: RemoteStaticIdentity,
        private val credential: RemoteRoleCredential, private val host: RemoteStaticIdentity) : AutoCloseable {
        private val frames = Channel<RemoteControlFrame>(64)
        private val socket = api.http.newWebSocket(Request.Builder().url(api.origin.replace("http:", "ws:")+"/ws/v1/connect").build(), object : WebSocketListener() {
            override fun onOpen(openedSocket: WebSocket, response: Response) { openedSocket.send(RemoteControlCodec.encode(RemoteControlCodec.create("hello", obj("role" to "client", "deviceId" to identity.deviceId.value,
                "accessToken" to credential.tokens.accessToken, "protocols" to listOf(1), "capabilities" to listOf("transport.p2p", "transport.relay"),
                "clientVersion" to com.openandroidintelligence.gateway.client.BuildConfig.OAI_REMOTE_CLIENT_VERSION), UUID.randomUUID().toString(), System.currentTimeMillis())).toString(Charsets.UTF_8)) }
            override fun onMessage(socket: WebSocket, text: String) { frames.trySend(RemoteControlCodec.decode(text.encodeToByteArray())) }
            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) { frames.close(t) }
        })
        private lateinit var secure: RemoteSecureChannel
        private lateinit var connectionId: String
        private var outgoing = 0L
        private suspend fun next(type: String): RemoteControlFrame = withTimeout(5000) {
            while (true) { val frame = frames.receive(); if (frame.type == type) return@withTimeout frame }
            error("不可达")
        }
        private fun send(type: String, payload: JsonValue.JObject) { socket.send(RemoteControlCodec.encode(RemoteControlCodec.create(type, payload,
            UUID.randomUUID().toString(), System.currentTimeMillis())).toString(Charsets.UTF_8)) }
        suspend fun open(beforeRelay: suspend (String) -> Unit = {}) {
            next("hello.ack"); send("connect.request", obj("hostDeviceId" to host.deviceId.value, "preferredTransports" to listOf("p2p", "relay")))
            connectionId = next("connect.accepted").payload.requiredText("connectionId")
            beforeRelay(connectionId)
            send("transport.selected", obj("connectionId" to connectionId, "targetDeviceId" to host.deviceId.value, "transport" to "relay"))
            secure = RemoteSecureChannel(NoiseIkChannel.create(NoiseRole.CLIENT_INITIATOR, RemoteConnectionBinding(connectionId, host.deviceId.value, identity.deviceId.value),
                identity.privateKeyCopy(), host.publicKey))
            socket.send(RemoteControlCodec.encode(secure.writeHandshakeFrame(UUID.randomUUID().toString(), System.currentTimeMillis())).toString(Charsets.UTF_8))
            secure.readHandshakeFrame(next("secure.handshake"))
        }
        fun offer() { send("signal.offer", obj("connectionId" to connectionId, "targetDeviceId" to host.deviceId.value, "sdp" to "v=0\r\n")) }
        suspend fun call(id: String, counter: Long = outgoing++): JsonValue {
            val request = Json.canonical(obj("v" to 1, "id" to id, "type" to "rpc.request", "timestamp" to System.currentTimeMillis(),
                "payload" to obj("method" to "harness.transport.describe", "params" to obj()))).encodeToByteArray()
            for (cipher in secure.encryptMessage(request)) send("relay", obj("connectionId" to connectionId, "targetDeviceId" to host.deviceId.value,
                "counter" to counter, "ciphertext" to RemoteBase64Url.encode(cipher)))
            val incoming = next("relay"); val bytes = secure.decryptMessage(RemoteBase64Url.decode(incoming.payload.requiredText("ciphertext")))!!
            return RemoteWireJson.decode(bytes).objectValue().value("payload").objectValue().value("result")
        }
        suspend fun sendBadCounter() {
            val request = Json.canonical(obj("v" to 1, "id" to "bad", "type" to "rpc.request", "timestamp" to System.currentTimeMillis(),
                "payload" to obj("method" to "harness.transport.describe", "params" to obj()))).encodeToByteArray()
            for (cipher in secure.encryptMessage(request)) send("relay", obj("connectionId" to connectionId, "targetDeviceId" to host.deviceId.value,
                "counter" to 1, "ciphertext" to RemoteBase64Url.encode(cipher)))
        }
        override fun close() { socket.cancel(); if (::secure.isInitialized) secure.close() }
    }
    @Test fun 固定Server转发的跳号Relay只终止坏Client且健康Client继续RPC() = runBlocking {
        Server().use { server ->
            val login = server.login(); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val hostCredential = server.api.registerAccountRole(hostScope, host, login.token)
            val hostService = RemoteSignalService(context, parent, server.api, hostScope, hostCredential, {},
                { id, _ -> server.api.peer(hostCredential.tokens.accessToken, id) }, handler())
            val clients = mutableListOf<RawClient>()
            try {
                hostService.startHost()
                for (number in 1..2) {
                    val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
                    val credential = server.api.registerAccountRole(RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.CLIENT), identity, login.token)
                    clients += RawClient(server.api, identity, credential, host).also { it.open() }
                }
                clients[0].sendBadCounter()
                assertTrue(withTimeout(3000) { clients[1].call("healthy") } is JsonValue.JObject)
            } finally { clients.forEach { it.close() }; hostService.close(); parent.cancel() }
        }
    }

    @Test fun 固定Server转发Offer后Host原生RTC不可用仍可选择Relay并完成RPC() = runBlocking {
        Server().use { server ->
            val login = server.login(); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val host = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val hostCredential = server.api.registerAccountRole(hostScope, host, login.token)
            val clientCredential = server.api.registerAccountRole(RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.CLIENT), client, login.token)
            val hostService = RemoteSignalService(context, parent, server.api, hostScope, hostCredential, {},
                { id, _ -> server.api.peer(hostCredential.tokens.accessToken, id) }, handler())
            val raw = RawClient(server.api, client, clientCredential, host)
            try {
                hostService.startHost()
                raw.open { id ->
                    raw.offer()
                    // 只读查看本地候选状态作为同步屏障，不改变生产状态，也不伪造signal.error。
                    withTimeout(5000) {
                        val field = RemoteSignalService::class.java.getDeclaredField("tunnels").apply { isAccessible = true }
                        while (true) {
                            val tunnel = (field.get(hostService) as Map<*, *>)[id] ?: throw AssertionError("Host在Relay选择前丢失隧道")
                            val disabled = tunnel.javaClass.getDeclaredField("rtcDisabled").apply { isAccessible = true }.getBoolean(tunnel)
                            if (disabled) break
                            yield(); delay(1)
                        }
                    }
                }
                assertTrue(raw.call("after-fallback") is JsonValue.JObject)
            } finally { raw.close(); hostService.close(); parent.cancel() }
        }
    }


    @Test fun 切换后旧授权结果迟到不能再打开同设备ControlWebSocket() = runBlocking {
        val firstPeerStarted = CompletableDeferred<Unit>(); val releaseFirst = CompletableDeferred<Unit>()
        val client = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val first = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val second = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        val helloTargets = Channel<String>(Channel.UNLIMITED)
        val server = MockWebServer()
        val tokens = obj("accessToken" to "a".repeat(16), "accessTokenExpiresAt" to System.currentTimeMillis()+600_000,
            "refreshToken" to "r".repeat(16), "refreshTokenExpiresAt" to System.currentTimeMillis()+1200000)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/v1/auth/login") return MockResponse().setBody(Json.canonical(obj("token" to "l".repeat(16), "account" to "owner", "expiresAt" to System.currentTimeMillis()+600_000)))
                if (request.path == "/api/v1/devices/register") return MockResponse().setBody(Json.canonical(tokens))
                if (request.path?.startsWith("/api/v1/devices/") == true) {
                    val identity = if (request.path!!.endsWith(first.deviceId.value)) first else second
                    if (identity === first) { firstPeerStarted.complete(Unit); runBlocking { releaseFirst.await() } }
                    return MockResponse().setBody(Json.canonical(obj("deviceId" to identity.deviceId.value, "name" to "电脑", "platform" to "linux", "role" to "host",
                        "membershipId" to "member", "identityKey" to RemoteBase64Url.encode(identity.publicKey), "online" to true)))
                }
                if (request.path == "/ws/v1/connect") return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(socket: WebSocket, text: String) {
                        val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                        if (frame.type == "hello") socket.send(Json.canonical(obj("v" to 1, "id" to "ack", "type" to "hello.ack", "timestamp" to 1,
                            "payload" to obj("protocol" to 1, "serverVersion" to "fixture", "connectionSessionId" to UUID.randomUUID().toString(),
                                "heartbeatIntervalMs" to 25000, "maxControlFrameBytes" to 65536, "maxRelayFrameBytes" to 1048576,
                                "capabilities" to listOf("transport.relay")))))
                        if (frame.type == "connect.request") helloTargets.trySend(frame.payload.requiredText("hostDeviceId"))
                    }
                })
                return MockResponse().setResponseCode(404)
            }
        }
        server.start(); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val directory = java.nio.file.Files.createTempDirectory("remote-switch").toFile(); val protector = PlainProtector()
        val runtime = RemoteAccountRuntime(context, parent, vault = RemoteCredentialVault(directory, protector), protector = protector)
        try {
            runtime.login(server.url("/").toString().removeSuffix("/"), "owner", "password")
            val old = async { runCatching { runtime.connect(first.deviceId.value) } }
            withTimeout(3000) { firstPeerStarted.await() }
            val next = async { runCatching { runtime.connect(second.deviceId.value) } }
            assertEquals(second.deviceId.value, withTimeout(3000) { helloTargets.receive() })
            releaseFirst.complete(Unit)
            val late = withTimeoutOrNull(1000) { helloTargets.receive() }
            assertNull("旧选择授权返回后不得再发送connect.request", late)
            old.cancelAndJoin(); next.cancelAndJoin()
        } finally { releaseFirst.complete(Unit); runtime.logout(); parent.cancel(); server.shutdown() }
    }
    @Test fun 旧控制连接迟到关闭不能覆盖重新登录后的账号状态() = runBlocking {
        val server = MockWebServer()
        val hello = Channel<Unit>(8)
        val tokens = obj("accessToken" to "a".repeat(16), "accessTokenExpiresAt" to System.currentTimeMillis()+600_000,
            "refreshToken" to "r".repeat(16), "refreshTokenExpiresAt" to System.currentTimeMillis()+1200000)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path == "/api/v1/auth/login" -> MockResponse().setBody(Json.canonical(obj("token" to "l".repeat(16), "account" to "owner", "expiresAt" to System.currentTimeMillis()+600_000)))
                request.path == "/api/v1/devices/register" -> MockResponse().setBody(Json.canonical(tokens))
                request.path?.startsWith("/api/v1/devices?") == true -> MockResponse().setBody(Json.canonical(obj("items" to emptyList<String>(), "nextCursor" to null)))
                else -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(socket: WebSocket, text: String) {
                        val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                        if (frame.type == "hello") {
                            socket.send(Json.canonical(obj("v" to 1, "id" to "ack", "type" to "hello.ack", "timestamp" to 1,
                                "payload" to obj("protocol" to 1, "serverVersion" to "fixture", "connectionSessionId" to UUID.randomUUID().toString(), "heartbeatIntervalMs" to 25000,
                                    "maxControlFrameBytes" to 65536, "maxRelayFrameBytes" to 1048576, "capabilities" to listOf("transport.relay")))))
                            hello.trySend(Unit)
                        }
                    }
                })
            }
        }
        server.start(); val parent = CoroutineScope(SupervisorJob()+Dispatchers.Default); val protector = PlainProtector()
        val runtime = RemoteAccountRuntime(context, parent, vault = RemoteCredentialVault(java.nio.file.Files.createTempDirectory("remote-state-race").toFile(), protector), protector = protector)
        try {
            val origin = server.url("/").toString().removeSuffix("/")
            runtime.login(origin, "owner", "password")
            withTimeout(3000) { hello.receive(); while (runtime.state.value != RemoteAccountConnectionState.CONNECTED) delay(1) }
            val clientField = RemoteAccountRuntime::class.java.getDeclaredField("client").apply { isAccessible = true }
            val oldService = clientField.get(runtime) as RemoteSignalService
            val oldAccount = runtime.account.value
            runtime.logout()
            runtime.login(origin, "owner", "password")
            withTimeout(3000) { hello.receive(); while (runtime.state.value != RemoteAccountConnectionState.CONNECTED) delay(1) }
            oldService.close()
            assertNotEquals(oldAccount, runtime.account.value)
            assertEquals(RemoteAccountConnectionState.CONNECTED, runtime.state.value)
        } finally { runtime.logout(); parent.cancel(); server.shutdown() }
    }

}
