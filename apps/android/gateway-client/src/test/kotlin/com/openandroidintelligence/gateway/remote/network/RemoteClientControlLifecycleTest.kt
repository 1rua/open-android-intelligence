package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityStore
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.authproduction.RemoteInstallationIdentityStore
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.protocol.RemoteProtocol
import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteClientControlLifecycleTest {
    private class Protector : RemoteIdentityProtector {
        private val keys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile var lockedScope: String? = null
        @Volatile var failingLookupScope: String? = null
        @Volatile var lookupUnavailable = false
        override fun hasKey(scopeKey: String): Boolean {
            if (lookupUnavailable || scopeKey == failingLookupScope) throw IOException("模拟密钥暂时无法读取")
            return scopeKey in keys && scopeKey != lockedScope
        }
        override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            return plaintext.copyOf().also { keys += scopeKey }
        }
        override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
    }
    internal data class Hello(val socket: WebSocket, val payload: JsonValue.JObject) {
        val role: String get() = payload.requiredText("role")
    }
    /** 只挂起第一个任务（Client 账号循环）的首次恢复，收包协程仍能处理服务端关闭。 */
    internal class HandshakeGate : CoroutineDispatcher() {
        private val worker = Dispatchers.Default.limitedParallelism(1)
        val armed = AtomicBoolean(false)
        val owner = AtomicReference<Job>()
        val resumeOwner = CompletableDeferred<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val job = context.job
            val first = owner.compareAndSet(null, job)
            val account = owner.get()
            if (armed.get() && !first && (job === account || account.children.any { it === job }) &&
                resumeOwner.complete(Runnable { worker.dispatch(context, block) })) return
            worker.dispatch(context, block)
        }
    }
    internal class Fixture(
        dispatcher: CoroutineDispatcher = Dispatchers.Default, private val beforeClientAck: () -> Unit = {},
        private val reconnectPolicy: RemoteReconnectPolicy = RemoteReconnectPolicy(),
        private val reconnectRandom: () -> Double = { 0.5 },
        private val beforePresenceResponse: (Int) -> Unit = {},
        credentialsDirectory: Path = Files.createTempDirectory("remote-control-lifecycle"),
        private val apiFactory: ((String) -> RemoteServerApi)? = null,
    ) : AutoCloseable {
        val server = MockWebServer()
        val parent = CoroutineScope(SupervisorJob() + dispatcher)
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val closedSockets = CopyOnWriteArrayList<WebSocket>()
        val registrations = CopyOnWriteArrayList<JsonValue.JObject>()
        val registrationAuthorizations = CopyOnWriteArrayList<String>()
        val registrationTokens = CopyOnWriteArrayList<Pair<String, String>>()
        val helloFrames = CopyOnWriteArrayList<Hello>()
        val acknowledgements = CopyOnWriteArrayList<String>()
        val refreshRequests = CopyOnWriteArrayList<JsonValue.JObject>()
        val accountTokenRequests = CopyOnWriteArrayList<String>()
        val directoryExtras = CopyOnWriteArrayList<JsonValue.JObject>()
        val connectRequestSockets = CopyOnWriteArrayList<WebSocket>()
        @Volatile var autoAcknowledgeClient = true
        val pongs = AtomicInteger()
        val passwordLoginCalls = AtomicInteger()
        val presenceCalls = AtomicInteger()
        val online = AtomicBoolean(true)
        val presenceDenied = AtomicBoolean(false)
        @Volatile var heartbeatIntervalMs = 50L
        @Volatile var presenceBodyDelayMs = 0L
        @Volatile var rejectClientRegistration = false
        @Volatile var registrationRejectionCode = "RATE_LIMITED"
        @Volatile var registrationRejectionStatus = 429
        @Volatile var rejectRefreshAsReused = false
        @Volatile var peerKey = ""
        private val socketRoles = java.util.concurrent.ConcurrentHashMap<WebSocket, String>()
        private val pingsByRole = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
        private val protector = Protector()
        val vault: RemoteCredentialVault
        val origin: String
        val deviceName: String
        var runtime: RemoteAccountRuntime
            private set
        private var accountScope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        init {
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/api/v1/auth/login" -> {
                        passwordLoginCalls.incrementAndGet()
                        json(obj("token" to passwordAccountToken, "account" to "owner", "expiresAt" to System.currentTimeMillis() + 600_000))
                    }
                    request.path == "/api/v1/auth/me" -> {
                        accountTokenRequests += request.getHeader("Authorization").orEmpty()
                        json(obj("account" to "owner"))
                    }
                    request.path == "/api/v1/auth/refresh" -> refresh(request)
                    request.path == "/api/v1/devices/register" -> register(request)
                    request.path?.startsWith("/api/v1/devices?") == true -> {
                        val items = directoryExtras.ifEmpty {
                            // 固定 plugin/tests/server-api.test.ts 的真实 host(0) 目录形状，刻意不含 online。
                            listOf(obj("deviceId" to "host-0", "role" to "host", "name" to "Host 0",
                                "platform" to "linux", "membershipId" to "member-0"))
                        }
                        json(obj("items" to items.distinctBy { it.requiredText("deviceId") }, "nextCursor" to null))
                    }
                    request.path.orEmpty().startsWith("/api/v1/devices/") && request.path.orEmpty().endsWith("/presence") -> {
                        val wasOnline = online.get()
                        val call = presenceCalls.incrementAndGet()
                        beforePresenceResponse(call)
                        if (presenceDenied.get()) json(obj("error" to obj("code" to "MEMBERSHIP_REQUIRED"))).setResponseCode(403)
                        else json(obj("deviceId" to request.path.orEmpty().substringAfter("/api/v1/devices/").substringBefore("/presence"),
                            "online" to wasOnline)).setBodyDelay(presenceBodyDelayMs, TimeUnit.MILLISECONDS)
                    }
                    request.path == "/api/v1/devices/host-0" -> json(obj("deviceId" to "host-0", "role" to "host",
                        "name" to "Host 0", "platform" to "linux", "membershipId" to "member-0", "identityKey" to peerKey))
                    request.path == "/ws/v1/connect" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(socket: WebSocket, text: String) {
                            val frame = RemoteControlCodec.decode(text.encodeToByteArray())
                            when (frame.type) {
                                "hello" -> {
                                    val role = frame.payload.requiredText("role")
                                    socketRoles[socket] = role
                                    sockets += socket
                                    val hello = Hello(socket, frame.payload)
                                    helloFrames += hello
                                    if (role == "client") beforeClientAck()
                                    if (role != "client" || autoAcknowledgeClient) acknowledge(hello)
                                }
                                "ping" -> {
                                    socketRoles[socket]?.let { pingsByRole.computeIfAbsent(it) { AtomicInteger() }.incrementAndGet() }
                                    socket.send(Json.canonical(obj("v" to 1, "id" to "pong", "type" to "pong", "timestamp" to 1, "payload" to frame.payload)))
                                }
                                "pong" -> {
                                    pongs.incrementAndGet()
                                }
                                "connect.request" -> connectRequestSockets.add(socket)
                            }
                        }
                        override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                            closedSockets += socket
                            socket.close(code, reason)
                        }
                        override fun onFailure(socket: WebSocket, failure: Throwable, response: Response?) {
                            closedSockets += socket
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
            origin = server.url("/").toString().removeSuffix("/")
            deviceName = RemoteInstallationIdentityStore.defaultDeviceName(RuntimeEnvironment.getApplication())
            vault = RemoteCredentialVault(credentialsDirectory.toFile(), protector)
            runtime = newRuntime()
        }
        private fun refresh(request: RecordedRequest): MockResponse {
            val body = com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson.parse(request.body.readUtf8()).objectValue()
            refreshRequests += body
            return if (rejectRefreshAsReused) json(obj("error" to obj("code" to "TOKEN_REUSED"))).setResponseCode(401)
            else json(obj("accessToken" to refreshedClientAccessToken, "accessTokenExpiresAt" to System.currentTimeMillis() + 600_000,
                "refreshToken" to "refreshed-client-refresh-token", "refreshTokenExpiresAt" to System.currentTimeMillis() + 1_200_000))
        }
        private fun register(request: RecordedRequest): MockResponse {
            val device = com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson.parse(request.body.readUtf8()).objectValue().value("device").objectValue()
            val role = device.requiredText("role")
            registrations += device
            registrationAuthorizations += request.getHeader("Authorization").orEmpty()
            check(role == "client")
            return if (rejectClientRegistration) {
                json(obj("error" to obj("code" to registrationRejectionCode))).setResponseCode(registrationRejectionStatus)
            } else {
                val accessToken = clientAccessToken
                registrationTokens += role to accessToken
                json(obj("accessToken" to accessToken, "accessTokenExpiresAt" to System.currentTimeMillis() + 600_000,
                    "refreshToken" to "refresh-$role-token-0001", "refreshTokenExpiresAt" to System.currentTimeMillis() + 1_200_000))
            }
        }
        fun acknowledge(hello: Hello) {
            val role = hello.role
            // 来自固定 server/gateway.ts 的 hello.ack 字段；短间隔只压缩反馈周期。
            hello.socket.send(Json.canonical(obj("v" to 1, "id" to "ack", "type" to "hello.ack", "timestamp" to 1,
                "payload" to obj("protocol" to 1, "serverVersion" to "self-hosted/0.1.0", "connectionSessionId" to "$role-session-${sockets.size}",
                    "heartbeatIntervalMs" to heartbeatIntervalMs, "maxControlFrameBytes" to 65536, "maxRelayFrameBytes" to 1048576,
                    "capabilities" to listOf("transport.relay")))))
            acknowledgements += role
            hello.socket.send(Json.canonical(obj("v" to 1, "id" to "ping", "type" to "ping", "timestamp" to 1,
                "payload" to obj("nonce" to "server-heartbeat"))))
        }
        fun hasPinnedHost(): Boolean {
            val scope = RemoteIdentityScope(origin, "owner", RemoteRole.CLIENT)
            return RemoteIdentityStore(vault, protector).load(scope)?.peers?.any { it.peerDeviceId.value == "host-0" } == true
        }
        private fun newRuntime() = RemoteAccountRuntime(RuntimeEnvironment.getApplication(), accountScope,
            vault = vault, protector = protector, apiFactory = apiFactory, reconnectPolicy = reconnectPolicy,
            reconnectRandom = reconnectRandom)
        suspend fun restartAccountProcess(restore: Boolean = true) {
            accountScope.coroutineContext.job.cancelAndJoin()
            accountScope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
            runtime = newRuntime()
            if (restore) runtime.restore()
        }
        fun lockClientKey(locked: Boolean) {
            val active = requireNotNull(runtime.account.value)
            protector.lockedScope = if (locked) RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT).storageKey else null
        }
        fun failClientKeyLookup(failing: Boolean) {
            val active = requireNotNull(runtime.account.value)
            protector.failingLookupScope = if (failing) RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT).storageKey else null
        }
        fun setKeyLookupUnavailable(unavailable: Boolean) {
            protector.lookupUnavailable = unavailable
        }
        val accountJobs get() = accountScope.coroutineContext.job.children
        suspend fun login(): RemoteLoginResult = runtime.login(origin, "owner", "password")
        suspend fun loginWithAccountToken(token: String): RemoteLoginResult = runtime.loginAccountToken(origin, token, vault.beginLoginAttempt())
        fun hellosFor(role: String): List<Hello> = helloFrames.filter { it.role == role }
        fun registrationFor(role: String): JsonValue.JObject = registrations.single { it.requiredText("role") == role }
        fun pingCount(role: String): Int = pingsByRole[role]?.get() ?: 0
        fun expireClientAccessToken() = expireAccessToken(RemoteRole.CLIENT)
        private fun expireAccessToken(role: RemoteRole) {
            val active = requireNotNull(runtime.account.value)
            val store = RemoteIdentityStore(vault, protector)
            val scope = RemoteIdentityScope(active.origin, active.accountId, role)
            val current = requireNotNull(store.load(scope))
            val aged = current.copy(tokens = current.tokens.copy(accessTokenExpiresAt = System.currentTimeMillis() + 1_000))
            assertNotNull("角色凭据过期时间更新失败", store.rotateTokens(scope, current, aged))
        }
        override fun close() { runBlocking { runtime.logout() }; parent.cancel(); server.shutdown() }
        private fun json(value: JsonValue) = MockResponse().setHeader("Content-Type", "application/json").setBody(Json.canonical(value))
        companion object {
            const val passwordAccountToken = "password-account-token"
            const val clientAccessToken = "client-access-token-0001"
            const val refreshedClientAccessToken = "refreshed-client-access-token-0001"
        }
    }
    @Test fun 自部署密码只注册普通客户端且不按平台过滤其他电脑(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.directoryExtras += obj("deviceId" to "android-peer-host", "role" to "host", "name" to "外部 Android Host",
                "platform" to "android", "membershipId" to "member-android")
            fixture.directoryExtras += obj("deviceId" to "linux-peer-host", "role" to "host", "name" to "外部 Linux Host",
                "platform" to "linux", "membershipId" to "member-linux")

            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.REGISTERED, result.client.state)
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.pingCount("client") > 0 &&
                    fixture.runtime.hosts.value.map { it.deviceId }.toSet() == setOf("android-peer-host", "linux-peer-host")
            }
            assertRegisteredIdentities(fixture)
        }
    }

    private fun assertRegisteredIdentities(fixture: Fixture) {
        val clientRegistration = fixture.registrationFor("client")
        assertEquals(1, fixture.passwordLoginCalls.get())
        assertEquals(1, fixture.registrations.size)
        assertTrue(fixture.hellosFor("host").isEmpty())
        assertEquals(setOf("client"), fixture.registrations.map { it.requiredText("role") }.toSet())
        assertEquals(setOf("Bearer ${Fixture.passwordAccountToken}"), fixture.registrationAuthorizations.toSet())
        fixture.registrations.forEach { device ->
            assertEquals("android", device.requiredText("platform"))
            assertEquals(fixture.deviceName, device.requiredText("name"))
            assertEquals(RemoteProtocol.REMOTE_COMPATIBILITY_VERSION, device.requiredText("clientVersion"))
        }
        assertFalse(clientRegistration.fields.any { it.first == "harnessVersion" })
        assertEquals(mapOf("client" to Fixture.clientAccessToken), fixture.registrationTokens.toMap())

        val clientHello = fixture.hellosFor("client").single()
        assertEquals(clientRegistration.requiredText("deviceId"), clientHello.payload.requiredText("deviceId"))
        assertEquals(Fixture.clientAccessToken, clientHello.payload.requiredText("accessToken"))
        assertEquals(RemoteProtocol.REMOTE_COMPATIBILITY_VERSION, clientHello.payload.requiredText("clientVersion"))
        assertEquals(setOf("client"), fixture.acknowledgements.toSet())
        assertTrue(fixture.pingCount("client") > 0)

        val visibleHosts = fixture.runtime.hosts.value.associateBy { it.deviceId }
        assertEquals("android", visibleHosts.getValue("android-peer-host").platform)
        assertEquals("linux", visibleHosts.getValue("linux-peer-host").platform)
    }
}
