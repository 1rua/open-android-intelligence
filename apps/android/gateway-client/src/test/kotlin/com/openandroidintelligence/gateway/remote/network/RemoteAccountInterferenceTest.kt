package com.openandroidintelligence.gateway.remote.network

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkInfo
import android.net.NetworkCapabilities
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcChannel
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcHostHandler
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountRuntime
import com.openandroidintelligence.gateway.remote.runtime.RemoteDataConnectionClosure
import com.openandroidintelligence.gateway.remote.runtime.longValue
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.gateway.remote.runtime.withStandbyHistoryPrefetch
import java.net.InetAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import javax.net.SocketFactory
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteAccountInterferenceTest {
    @Test fun 关闭待命后空闲退到后台再回前台可重新连接原电脑并收发请求(): Unit = runBlocking {
        AccountAndHost().use { fixture ->
            val runtime = fixture.runtime
            val original = fixture.start()
            fixture.assertRpc(original)
            assertFalse(runtime.hostStandbyEnabled.value)
            // 工作台确认没有用户任务，释放真实信令、加密隧道和订阅。
            runtime.setClientWorkEnabled(false)
            fixture.awaitClosure()
            assertEquals(original.scope, fixture.closures.single().scope)
            withTimeout(5_000) {
                runtime.setClientWorkEnabled(true)
                runtime.refreshControlConnection()
                val restored = runtime.connect(fixture.hostId)
                assertTrue(restored.scope.generation > original.scope.generation)
                fixture.assertRpc(restored)
            }
        }
    }

    @Test fun 有会话时预缓存不占用普通客户端控制连接(): Unit = runBlocking {
        AccountAndHost().use { fixture ->
            val channel = fixture.start()
            fixture.assertRpc(channel)
            var eligibleChecks = 0
            val result = runCatching {
                fixture.runtime.withHistoryPrefetchClient(requireNotNull(fixture.runtime.account.value), fixture.hostId,
                    wifiNetwork(), { eligibleChecks++; eligibleChecks == 1 }) { _, _ -> error("活跃聊天时不应读取历史") }
            }
            if (eligibleChecks != 0) fixture.awaitClosure()
            assertEquals("预缓存必须在接管普通控制连接前退出，观察到的普通关闭为 ${fixture.closures}", 0, eligibleChecks)
            assertTrue(result.isSuccess)
            assertTrue(fixture.closures.isEmpty())
            assertFalse(fixture.runtime.hasHistoryPrefetchLease)
            fixture.assertRpc(channel)
        }
    }

    @Test fun 在线探测503保留已确认状态且不中断会话(): Unit = runBlocking {
        val failing = AtomicBoolean()
        val intercept = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!failing.get() || !chain.request().url.encodedPath.endsWith("/presence")) response
            else response.use {
                it.newBuilder().code(503).message("fixture")
                    .body("""{"error":{"code":"INTERNAL_ERROR"}}""".toResponseBody()).build()
            }
        }
        AccountAndHost(intercept).use { fixture ->
            val channel = fixture.start()
            fixture.awaitOnline()
            failing.set(true)
            assertTrue("503 后仍应保留已经确认的在线状态，普通关闭为 ${fixture.closures}",
                fixture.runtime.listHosts().single().online)
            assertTrue(fixture.runtime.hosts.value.single().online)
            assertTrue(fixture.closures.isEmpty())
            fixture.assertRpc(channel)
        }
    }

    @Test fun 目录请求暂时失败不把已确认在线的主机标成离线(): Unit = runBlocking {
        val failing = AtomicBoolean()
        val intercept = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!failing.get() || chain.request().url.encodedPath != "/api/v1/devices") response
            else response.use {
                it.newBuilder().code(503).message("fixture")
                    .body("""{"error":{"code":"INTERNAL_ERROR"}}""".toResponseBody()).build()
            }
        }
        val finished = CompletableDeferred<Long>()
        val original = GatewayLog.sink
        GatewayLog.sink = { tag, message ->
            if (tag == "OaiConnection") {
                val event = Json.parse(message).objectValue()
                if (event.requiredText("type") == "PRESENCE_REFRESH" && event.requiredText("result") == "FAILED") {
                    finished.complete(event.longValue("attempt"))
                }
            }
        }
        try {
            AccountAndHost(intercept).use { fixture ->
                val channel = fixture.start()
                fixture.awaitOnline()
                failing.set(true)
                fixture.runtime.refreshControlConnection()
                assertTrue(withTimeout(5_000) { finished.await() } > 0)
                fixture.assertRpc(channel)
                assertTrue(fixture.runtime.hosts.value.single().online)
                assertTrue(fixture.closures.isEmpty())
            }
        } finally {
            GatewayLog.sink = original
        }
    }

    @Test fun 同一控制连接同时触发的目录刷新只查询一次(): Unit = runBlocking {
        val requested = AtomicBoolean()
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val repeated = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val intercept = Interceptor { chain ->
            val request = chain.request()
            if (requested.get() && request.url.encodedPath == "/api/v1/devices") {
                if (calls.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS)) { "等待目录应答超时" }
                } else repeated.complete(Unit)
            }
            chain.proceed(request)
        }
        AccountAndHost(intercept).use { fixture ->
            val channel = fixture.start()
            fixture.awaitOnline()
            requested.set(true)
            try {
                fixture.runtime.refreshControlConnection()
                withTimeout(5_000) { entered.await() }
                repeat(16) { fixture.runtime.refreshControlConnection() }
            } finally { release.countDown() }
            withTimeoutOrNull(750) { repeated.await() }
            assertEquals("同一控制连接重复发起目录请求，关闭为 ${fixture.closures}", 1, calls.get())
            assertTrue(fixture.closures.isEmpty())
            fixture.assertRpc(channel)
        }
    }

    @Test fun 旧控制连接的在线查询晚到时不会续票或关闭新会话(): Unit = runBlocking {
        val rejectNext = AtomicBoolean()
        val renewals = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val interceptor = Interceptor { chain ->
            val path = chain.request().url.encodedPath
            if (path == "/api/v1/auth/refresh") renewals.incrementAndGet()
            val response = chain.proceed(chain.request())
            if (path != "/api/v1/devices" || !rejectNext.compareAndSet(true, false)) response
            else response.use {
                entered.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS)) { "等待旧目录应答超时" }
                it.newBuilder().code(401).message("fixture")
                    .body("""{"error":{"code":"AUTH_INVALID"}}""".toResponseBody()).build()
            }
        }
        val original = GatewayLog.sink
        GatewayLog.sink = { tag, message ->
            if (tag == "OaiConnection") {
                val event = Json.parse(message).objectValue()
                if (event.requiredText("type") == "PRESENCE_REFRESH" && event.requiredText("reason") == "EXPLICIT" &&
                    event.requiredText("result") != "STARTED") finished.complete(Unit)
            }
        }
        try {
            AccountAndHost(interceptor).use { fixture ->
                val originalChannel = fixture.start()
                fixture.awaitOnline()
                rejectNext.set(true)
                fixture.runtime.refreshControlConnection()
                withTimeout(5_000) { entered.await() }
                fixture.runtime.forceClientControlReconnect()
                fixture.awaitGeneration(2)
                val current = fixture.runtime.connect(fixture.hostId)
                fixture.assertRpc(current)
                release.countDown()
                withTimeout(5_000) { finished.await() }
                assertEquals("迟到应答触发了过期续票，观察到的关闭为 ${fixture.closures.map { it.code }}", 0, renewals.get())
                assertEquals(listOf(originalChannel.scope), fixture.closures.map { it.scope })
                fixture.assertRpc(current)
            }
        } finally {
            release.countDown()
            GatewayLog.sink = original
        }
    }

    @Test fun 聊天关闭后预缓存可借用空闲连接并归还普通客户端(): Unit = runBlocking {
        AccountAndHost().use { fixture ->
            val channel = fixture.start()
            channel.close()
            fixture.awaitClosure()
            fixture.runtime.withHistoryPrefetchClient(requireNotNull(fixture.runtime.account.value), fixture.hostId,
                wifiNetwork(), { true }) { cached, current ->
                assertTrue(current())
                assertTrue(channel.scope.connectionId != cached.scope.connectionId)
                fixture.assertRpc(cached)
            }
            fixture.awaitGeneration(2)
            fixture.assertRpc(fixture.runtime.connect(fixture.hostId))
        }
    }

    @Test fun 固定服务端的真实账号撤权仍关闭会话(): Unit = runBlocking {
        AccountAndHost().use { fixture ->
            val channel = fixture.start()
            fixture.revokeClient()
            fixture.awaitClosure()
            assertEquals(listOf(channel.scope), fixture.closures.map { it.scope })
            withTimeout(5_000) {
                while (fixture.runtime.clientFailureSnapshot.value == null) delay(1)
            }
            assertFalse(runCatching { fixture.runtime.connect(fixture.hostId) }.isSuccess)
        }
    }

    @Test fun 待命预取复用同一真实连接且任务网络变化后只停止预取() = runBlocking {
        AccountAndHost().use { fixture ->
            val channel = fixture.start()
            val runtime = fixture.runtime
            val active = requireNotNull(runtime.account.value)
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            assertEquals(active, runtime.restoreForStandby())
            val wifi = currentWifi()
            var reached = false
            runtime.withStandbyHistoryPrefetch(active, channel, wifi, { true }) { borrowed, valid ->
                reached = true
                assertEquals(channel.scope, borrowed.scope)
                fixture.assertRpc(borrowed)
                assertTrue(valid())
                val manager = requireNotNull(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
                shadowOf(manager).setLinkProperties(wifi.network, LinkProperties())
                assertFalse(valid())
                assertTrue(runCatching { fixture.assertRpc(borrowed) }.isFailure)
            }
            assertTrue(reached)
            assertTrue(fixture.closures.isEmpty())
            assertFalse(runtime.hasHistoryPrefetchLease)
            fixture.assertRpc(channel)
        }
    }

    @Suppress("DEPRECATION") // Robolectric 使用网络类型标记默认 Wi-Fi。
    private fun currentWifi(): RemotePrefetchNetwork {
        val manager = requireNotNull(RuntimeEnvironment.getApplication().getSystemService(ConnectivityManager::class.java))
        val connectivity = shadowOf(manager)
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, true)
        connectivity.setActiveNetworkInfo(info)
        val wifi = requireNotNull(manager.activeNetwork)
        connectivity.setNetworkCapabilities(wifi, ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        })
        val properties = LinkProperties()
        // Android 公共 SDK 不暴露地址构造器，测试只向模拟网络登记本次回环连接的实际地址。
        val address = ReflectionHelpers.callConstructor(LinkAddress::class.java,
            ReflectionHelpers.ClassParameter.from(InetAddress::class.java, InetAddress.getByName("127.0.0.1")),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 8))
        ReflectionHelpers.callInstanceMethod<Boolean>(properties, "addLinkAddress",
            ReflectionHelpers.ClassParameter.from(LinkAddress::class.java, address))
        connectivity.setLinkProperties(wifi, properties)
        return RemotePrefetchNetwork(manager, wifi)
    }

    private fun wifiNetwork(): RemotePrefetchNetwork {
        val context = RuntimeEnvironment.getApplication()
        val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
        val network = ShadowNetwork.newInstance(14)
        shadowOf(network).setSocketFactory(SocketFactory.getDefault())
        val capabilities = ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }
        shadowOf(manager).setNetworkCapabilities(network, capabilities)
        return RemotePrefetchNetwork(manager, network)
    }

    private class AccountAndHost(interceptor: Interceptor = Interceptor { it.proceed(it.request()) }) : AutoCloseable {
        private val server = FixedRemoteServerTest.Server()
        private val context = RuntimeEnvironment.getApplication()
        private val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val hostIdentity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
        private val api = RemoteServerApi(server.api.origin, server.api.http.newBuilder().addInterceptor(interceptor).build())
        private val protector = FixedRemoteServerTest.PlainProtector()
        private var host: RemoteSignalService? = null
        private var clientToken: String? = null
        val hostId = hostIdentity.deviceId.value
        val runtime = RemoteAccountRuntime(context, parent,
            vault = RemoteCredentialVault(Files.createTempDirectory("remote-interference").toFile(), protector),
            protector = protector, apiFactory = { api })
        val closures = ConcurrentLinkedQueue<RemoteDataConnectionClosure>()

        suspend fun start(): RemoteRpcChannel = withTimeout(10_000) {
            parent.launch(start = CoroutineStart.UNDISPATCHED) {
                runtime.dataConnectionClosures.collect { closures += it }
            }
            val login = server.login()
            val hostScope = RemoteIdentityScope(server.api.origin, login.accountId, RemoteRole.HOST)
            val credential = server.api.registerAccountRole(hostScope, hostIdentity, login.token)
            val handler = object : RemoteRpcHostHandler {
                override suspend fun invoke(scope: RemoteRpcConnectionScope, method: String, params: JsonValue.JObject) =
                    obj("capabilities" to listOf("harness.remote.v3"))
                override fun events(scope: RemoteRpcConnectionScope) = emptyFlow<RemoteRpcEvent>()
            }
            host = RemoteSignalService(context, parent, server.api, hostScope, credential, {},
                { deviceId, _ -> server.api.peer(credential.tokens.accessToken, deviceId) }, handler)
            checkNotNull(host).startHost()
            clientToken = requireNotNull(server.login(runtime).client.credential).tokens.accessToken
            runtime.connect(hostId)
        }

        suspend fun assertRpc(channel: RemoteRpcChannel) {
            assertEquals(obj("capabilities" to listOf("harness.remote.v3")),
                channel.invoke("harness.transport.describe", obj(), timeoutMs = 3_000))
        }

        suspend fun awaitClosure() = withTimeout(5_000) {
            while (closures.isEmpty()) delay(1)
        }

        suspend fun awaitOnline() = withTimeout(5_000) {
            while (runtime.hosts.value.singleOrNull()?.online != true) delay(1)
        }

        suspend fun awaitGeneration(expected: Long) = withTimeout(10_000) {
            while (runtime.clientControlGeneration.value < expected) delay(1)
        }

        suspend fun revokeClient() = server.api.revoke(checkNotNull(clientToken))

        override fun close() {
            runBlocking { runtime.logout() }
            host?.close()
            parent.cancel()
            server.close()
        }
    }
}
