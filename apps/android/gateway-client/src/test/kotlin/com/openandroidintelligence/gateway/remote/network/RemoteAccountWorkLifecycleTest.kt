package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteAccountWorkLifecycleTest {
    @Test
    fun `登记手机控制后系统恢复仍需用户单独开启后台任务`() = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            fixture.restartAccountProcess(restore = false)
            val clientStarts = fixture.hellosFor("client").size

            assertNull("未开启后台任务时不能从后台启动手机受控连接", fixture.runtime.restoreForStandby()?.let { Unit })
            assertEquals(clientStarts, fixture.hellosFor("client").size)
            assertFalse(fixture.runtime.standbyActive.value)
        }
    }

    @Test
    fun `工作台空闲退后台只休眠聊天客户端随后可恢复`() = runBlocking {
        Fixture().use { fixture ->
            val runtime = fixture.runtime
            fixture.login()
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val account = requireNotNull(runtime.account.value)
            val client = fixture.hellosFor("client").single().socket
            val initialGeneration = runtime.clientControlGeneration.value

            runtime.setClientWorkEnabled(false)
            await("远端未观察到空闲 Client 关闭", { fixture.connectionEvidence() }) {
                client in fixture.closedSockets && runtime.state.value == RemoteAccountConnectionState.DISCONNECTED
            }
            repeat(3) { runtime.refreshControlConnection() }
            assertEquals(initialGeneration, runtime.clientControlGeneration.value)
            assertEquals(1, fixture.hellosFor("client").size)

            runtime.setClientWorkEnabled(true)
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                runtime.clientControlGeneration.value == initialGeneration + 1 }
            assertEquals(2, fixture.hellosFor("client").size)
            assertEquals(account, runtime.account.value)
        }
    }

    @Test
    fun 允许后台任务仅限当前账号且须由系统服务接管() = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            val runtime = fixture.runtime
            val active = requireNotNull(runtime.account.value)
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            assertFalse(runtime.hostStandbyEnabled.value)
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            assertTrue(runtime.hostStandbyEnabled.value)
            assertFalse(runtime.standbyActive.value)
            assertEquals(active, runtime.restoreForStandby())
            assertTrue(runtime.standbyActive.value)
            assertEquals(1, fixture.hellosFor("client").size)
            assertTrue(runtime.setHostStandbyEnabled(active, false))
            assertFalse(runtime.hostStandbyEnabled.value)
            assertFalse(runtime.standbyActive.value)
            assertFalse(runtime.canRestoreHostStandby())
            assertNull(runtime.restoreForStandby())
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            runtime.logout()
            fixture.login()
            assertFalse(runtime.hostStandbyEnabled.value)
            assertFalse(runtime.setHostStandbyEnabled(active, true))
            assertFalse(runtime.canRestoreHostStandby())
        }
    }

    @Test
    fun 待命服务重新接管暂遇密钥读取失败后仍能恢复同一授权() = runBlocking {
        Fixture().use { fixture ->
            val runtime = fixture.runtime
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(runtime.account.value)
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            assertEquals(active, runtime.restoreForStandby())
            runtime.stopHostStandby()

            fixture.failClientKeyLookup(true)
            val failure = try {
                runCatching { runtime.restoreForStandby() }.exceptionOrNull()
            } finally {
                fixture.failClientKeyLookup(false)
            }
            assertFalse(runtime.standbyActive.value)
            assertTrue(runtime.hostStandbyEnabled.value)
            assertTrue("暂时无法读取密钥应交给服务按失败类型重试", failure is IOException)

            assertEquals(active, runtime.restoreForStandby())
            assertTrue(runtime.standbyActive.value)
            assertEquals(1, fixture.hellosFor("client").size)
            assertTrue(runtime.setHostStandbyEnabled(active, false))
            assertNull("撤销授权后不能借重试再次激活", runtime.restoreForStandby())
            assertFalse(runtime.standbyActive.value)
        }
    }

    @Test
    fun 暂时无法读取角色终态时待命须等待原授权重新核验() = runBlocking {
        val storage = Files.createTempDirectory("standby-role-terminal")
        Fixture(credentialsDirectory = storage).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            val runtime = fixture.runtime
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(runtime.account.value)
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            // 用目录暂时挡住终态文件，让真实的凭据读入口报 IO 错误。
            val blocked = Files.createDirectory(storage.resolve("remote-role-terminal.bin"))
            val alreadyRestored = runCatching { runtime.restoreForStandby() }
            assertFalse(runtime.standbyActive.value)

            fixture.restartAccountProcess(restore = false)
            val cold = fixture.runtime
            val afterRestart = runCatching { cold.restoreForStandby() }
            val boot = runCatching { cold.canRestoreHostStandby() }
            assertFalse(cold.standbyActive.value)
            assertNull(cold.account.value)
            assertTrue("已恢复进程应将暂时读取失败交给服务重试", alreadyRestored.exceptionOrNull() is IOException)
            assertTrue("冷进程应将暂时读取失败交给服务重试", afterRestart.exceptionOrNull() is IOException)

            // 前台和系统服务争先恢复时，暂时读失败不能成为缓存的永久拒绝。
            val foreground = runCatching { cold.restore() }
            assertTrue("前台必须将读取失败交还原有重试器", foreground.exceptionOrNull() is IOException)
            assertTrue("开机预检须告知接收器暂时读失败", boot.exceptionOrNull() is IOException)
            assertNull(cold.account.value)
            assertNull(cold.clientFailureSnapshot.value)

            Files.move(blocked, storage.resolve("standby-test-read-block"))
            assertEquals(active, cold.restore())
            assertEquals(active, cold.restoreForStandby())
            assertTrue(cold.standbyActive.value)
            assertTrue(cold.setHostStandbyEnabled(active, false))
            Files.move(storage.resolve("standby-test-read-block"), blocked)
            assertNull("明确关闭授权后无须读取终态或重试", cold.restoreForStandby())
            assertFalse(cold.standbyActive.value)
        }
    }

    @Test
    fun 前台恢复后的首次握手暂时读不到角色终态仍能重试() = runBlocking {
        val storage = Files.createTempDirectory("role-terminal-before-handshake")
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock), credentialsDirectory = storage).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            pumpUntil(clock) { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            val restarting = async { fixture.restartAccountProcess(restore = false) }
            pumpUntil(clock) { restarting.isCompleted }
            restarting.await()
            val cold = fixture.runtime
            assertEquals(active, cold.restore())
            assertEquals(RemoteAccountConnectionState.READY, cold.state.value)

            // 账号准备已完成，控制循环尚未读取凭据。仅暂时阻断终态文件的 IO。
            val blocked = Files.createDirectory(storage.resolve("remote-role-terminal.bin"))
            pumpUntil(clock) { cold.state.value == RemoteAccountConnectionState.DISCONNECTED }
            assertNull("暂时读失败不可持久化为角色撤权", cold.clientFailureSnapshot.value)
            assertTrue(cold.hostStandbyEnabled.value)
            assertEquals(1, fixture.hellosFor("client").size)
            Files.move(blocked, storage.resolve("handshake-read-block"))
            cold.refreshControlConnection()
            pumpUntil(clock) { cold.state.value == RemoteAccountConnectionState.CONNECTED }
            assertEquals(2, fixture.hellosFor("client").size)
            assertEquals(active, cold.restoreForStandby())
            assertTrue(cold.standbyActive.value)
        }
    }

    @Test
    fun 角色终态文件损坏时前台恢复发布拒绝并阻止待命() = runBlocking {
        val storage = Files.createTempDirectory("damaged-role-terminal")
        Fixture(credentialsDirectory = storage).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            fixture.restartAccountProcess(restore = false)
            val cold = fixture.runtime
            val previousHellos = fixture.hellosFor("client").size
            // 让终态文件可读但版本不受支持，模拟永久校验失败。
            Files.writeString(storage.resolve("remote-role-terminal.bin"), "{\"v\":2}")

            // 前台观察到账号的同一时点就能读取终态，不能先暴露一个貌似可连接的 Client。
            val publication = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                cold.account.first { it == active }
                val failure = cold.clientFailureSnapshot.value?.code
                val state = cold.state.value
                cold.refreshControlConnection()
                failure to state
            }
            try {
                assertEquals(active, cold.restore())
                assertTrue(publication.isCompleted)
                assertEquals("REMOTE_CREDENTIAL_PERSISTENCE_FAILED" to RemoteAccountConnectionState.DISCONNECTED, publication.await())
            } finally {
                publication.cancel()
            }
            assertEquals(active, cold.clientFailureSnapshot.value?.account)
            assertEquals("REMOTE_CREDENTIAL_PERSISTENCE_FAILED", cold.clientFailureSnapshot.value?.code)
            assertEquals(RemoteAccountConnectionState.DISCONNECTED, cold.state.value)
            assertFalse(cold.canRestoreHostStandby())
            assertNull(cold.restoreForStandby())
            cold.refreshControlConnection()
            assertEquals(previousHellos, fixture.hellosFor("client").size)
        }
    }

    @Test
    fun 前台恢复发布账号后密钥暂时不可读仍保留完整待命许可() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            pumpUntil(clock) { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            val restarting = async { fixture.restartAccountProcess(restore = false) }
            pumpUntil(clock) { restarting.isCompleted }
            restarting.await()
            val cold = fixture.runtime

            // 已经暴露账号时，本次授权所需的读取应已全部完成。
            val publication = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                cold.account.first { it == active }
                fixture.setKeyLookupUnavailable(true)
                cold.state.value
            }
            try {
                val restored = try { cold.restore() } finally { fixture.setKeyLookupUnavailable(false) }
                assertTrue(publication.isCompleted)
                assertEquals(RemoteAccountConnectionState.READY, publication.await())
                assertEquals(active, restored)
                assertTrue(cold.hostStandbyEnabled.value)
                pumpUntil(clock) { cold.state.value == RemoteAccountConnectionState.CONNECTED }
                assertEquals(active, cold.restoreForStandby())
                assertTrue(cold.standbyActive.value)
            } finally {
                publication.cancel()
            }
        }
    }

    @Test
    fun 冷启动待命准备中取消后前台仍能恢复原待命授权() = runBlocking {
        var cancelRestore: (() -> Unit)? = null
        Fixture(apiFactory = { origin ->
            cancelRestore?.invoke()
            RemoteServerApi(origin)
        }).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            fixture.restartAccountProcess(restore = false)
            val cold = fixture.runtime

            // 在构造本次恢复的 API 时取消，覆盖服务退出恰好打断冷启动准备的时点。
            val restoring = async(start = CoroutineStart.LAZY) { cold.restoreForStandby() }
            cancelRestore = { restoring.cancel() }
            restoring.join()
            cancelRestore = null
            assertTrue(restoring.isCancelled)
            assertNull("取消的恢复不得先缓存活动账号", cold.account.value)
            assertEquals(RemoteAccountConnectionState.SIGNED_OUT, cold.state.value)
            assertFalse(cold.hostStandbyEnabled.value)
            assertFalse(cold.standbyActive.value)

            assertEquals(active, cold.restore())
            assertTrue(cold.hostStandbyEnabled.value)
            await { cold.state.value == RemoteAccountConnectionState.CONNECTED }
            val foregroundConnection = fixture.hellosFor("client").last().socket
            assertEquals(active, cold.restoreForStandby())
            assertTrue(cold.standbyActive.value)
            assertEquals(RemoteAccountConnectionState.CONNECTED, cold.state.value)
            assertEquals(foregroundConnection, fixture.hellosFor("client").last().socket)
        }
    }

    @Test
    fun 冷启动待命发布账号时同步刷新不得回退连接阶段() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            pumpUntil(clock) { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            val restarting = async { fixture.restartAccountProcess(restore = false) }
            pumpUntil(clock) { restarting.isCompleted }
            restarting.await()
            val cold = fixture.runtime
            fixture.autoAcknowledgeClient = false

            // 账号订阅同步重入前台刷新，握手暂不确认，保证待命返回前已经进入 CONNECTING。
            val refreshing = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                cold.account.first { it == active }
                cold.refreshControlConnection()
                runBlocking { pumpUntil(clock) { cold.state.value == RemoteAccountConnectionState.CONNECTING } }
                cold.state.value
            }
            try {
                assertEquals(active, cold.restoreForStandby())
                assertTrue("同步刷新必须在待命恢复返回前已推进状态", refreshing.isCompleted)
                assertEquals(RemoteAccountConnectionState.CONNECTING, refreshing.await())
                assertEquals(RemoteAccountConnectionState.CONNECTING, cold.state.value)
                pumpUntil(clock) { fixture.hellosFor("client").size == 2 }
                fixture.acknowledge(fixture.hellosFor("client").last())
                pumpUntil(clock) { cold.state.value == RemoteAccountConnectionState.CONNECTED }
                assertEquals(active, cold.restore())
                assertTrue(cold.standbyActive.value)
                assertEquals(2, fixture.hellosFor("client").size)
            } finally {
                refreshing.cancel()
            }
        }
    }

    @Test
    fun 冷启动发布账号时前台收到撤权不得重新激活待命() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            pumpUntil(clock) { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            val restarting = async { fixture.restartAccountProcess(restore = false) }
            pumpUntil(clock) { restarting.isCompleted }
            restarting.await()
            val cold = fixture.runtime
            fixture.autoAcknowledgeClient = false

            // 同步观察账号后发起前台刷新，真实服务端在待命发布尚未返回时拒绝该 Client。
            val refreshing = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                cold.account.first { it == active }
                cold.refreshControlConnection()
                runBlocking {
                    pumpUntil(clock) { fixture.hellosFor("client").size == 2 }
                    assertTrue(fixture.hellosFor("client").last().socket.close(4004, "revoked"))
                    pumpUntil(clock) { cold.clientFailureSnapshot.value?.code == "DEVICE_REVOKED" }
                }
            }
            try {
                val restored = cold.restoreForStandby()
                assertTrue("待命恢复返回前必须已经收到撤权", refreshing.isCompleted)
                refreshing.await()
                assertNull(restored)
                assertFalse(cold.hostStandbyEnabled.value)
                assertFalse(cold.standbyActive.value)
                assertFalse(cold.canRestoreHostStandby())
                assertEquals(RemoteAccountConnectionState.DISCONNECTED, cold.state.value)
            } finally {
                refreshing.cancel()
            }
        }
    }

    @Test
    fun 客户端退役中连续前后台切换按最终后台状态休眠() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            val runtime = fixture.runtime
            await { clock.runCurrent(); runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val first = fixture.hellosFor("client").single().socket
            runtime.setClientWorkEnabled(false)
            runtime.setClientWorkEnabled(true)
            runtime.setClientWorkEnabled(false)
            await { clock.runCurrent(); first in fixture.closedSockets }
            // 让旧代理的异步清理和凭据读取都能完成，虚拟时钟保持不动。
            withTimeoutOrNull(750) { await { clock.runCurrent(); fixture.hellosFor("client").size > 1 } }
            assertFalse(runtime.clientWorkEnabled)
            assertEquals(RemoteAccountConnectionState.DISCONNECTED, runtime.state.value)
            assertEquals(1, fixture.hellosFor("client").size)
            runtime.setClientWorkEnabled(true)
            await { clock.runCurrent(); runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            assertEquals(2, fixture.hellosFor("client").size)
        }
    }

    @Test
    fun 已到达的手机控制撤权不会被后台待命结束覆盖() = runBlocking {
        val clock = TestCoroutineScheduler()
        val previous = GatewayLog.sink
        val revoked = CompletableDeferred<Unit>()
        GatewayLog.sink = { tag, message ->
            if (tag == "OaiConnection") {
                val event = Json.parse(message).objectValue()
                if (event.requiredText("type") == "CONTROL_END" && event.requiredText("reason") == "DEVICE_REVOKED") {
                    revoked.complete(Unit)
                }
            }
        }
        try {
            Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
                val runtime = fixture.runtime
                fixture.heartbeatIntervalMs = 60_000
                fixture.login()
                await { clock.runCurrent(); runtime.state.value == RemoteAccountConnectionState.CONNECTED }
                val active = requireNotNull(runtime.account.value)
                assertTrue(runtime.setHostStandbyEnabled(active, true))
                assertEquals(active, runtime.restoreForStandby())
                clock.runCurrent()
                runtime.stopHostStandby()
                assertTrue(fixture.hellosFor("client").single().socket.close(4004, "revoked"))
                withTimeout(5_000) { revoked.await() }
                pumpUntil(clock) { runtime.clientFailureSnapshot.value != null }
                assertFalse("已撤权的客户端 不得再次获得待命资格", runtime.canRestoreHostStandby())
                assertNull(runtime.restoreForStandby())
                assertFalse(runtime.hostStandbyEnabled.value)
            }
        } finally {
            GatewayLog.sink = previous
        }
    }

    private fun Fixture.connectionEvidence() =
        "Client握手=${hellosFor("client").size} Host握手=${hellosFor("host").size} " +
            "关闭=${helloFrames.filter { it.socket in closedSockets }.map { it.role }} 当前Client=${runtime.state.value}"
}

internal suspend fun await(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(5) }

internal suspend fun await(description: String, detail: () -> String, condition: () -> Boolean) {
    try {
        await(condition)
    } catch (timeout: TimeoutCancellationException) {
        throw AssertionError("$description：${detail()}", timeout)
    }
}
