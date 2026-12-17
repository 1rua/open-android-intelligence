package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.EmptyHostHandler
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.gateway.remote.runtime.obj
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.remote.runtime.objectValue
import com.openandroidintelligence.gateway.remote.runtime.requiredText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await { fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            fixture.restartAccountProcess(restore = false)
            val hostStarts = fixture.hellosFor("host").size

            assertNull("未开启后台任务时不能从后台启动手机受控连接", fixture.runtime.restoreForStandby()?.let { Unit })
            assertEquals(hostStarts, fixture.hellosFor("host").size)
            assertFalse(fixture.runtime.hostStandby.value)
        }
    }

    @Test
    fun `工作台空闲退后台只休眠聊天客户端随后可恢复`() = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            val runtime = fixture.runtime
            fixture.login()
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            val account = requireNotNull(runtime.account.value)
            val client = fixture.hellosFor("client").single().socket
            val host = fixture.hellosFor("host").single().socket
            val initialGeneration = runtime.clientControlGeneration.value

            runtime.setClientWorkEnabled(false)
            await("远端未观察到空闲 Client 关闭", { fixture.connectionEvidence() }) {
                client in fixture.closedSockets && runtime.state.value == RemoteAccountConnectionState.DISCONNECTED
            }
            repeat(3) { runtime.refreshControlConnection() }
            val currentPongs = fixture.pongCount(host)
            assertTrue(host.send(Json.canonical(obj(
                "v" to 1, "id" to "probe", "type" to "ping", "timestamp" to 1,
                "payload" to obj("nonce" to "probe"),
            ))))
            await { fixture.pongCount(host) > currentPongs }
            println("OAI_EXPERIMENT_D 空闲后台 ${fixture.connectionEvidence()}")
            assertEquals(initialGeneration, runtime.clientControlGeneration.value)
            assertEquals(1, fixture.hellosFor("client").size)
            assertFalse(host in fixture.closedSockets)

            runtime.setClientWorkEnabled(true)
            await { runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                runtime.clientControlGeneration.value == initialGeneration + 1 }
            println("OAI_EXPERIMENT_D 返回前台 ${fixture.connectionEvidence()}")
            assertEquals(2, fixture.hellosFor("client").size)
            assertSame(host, fixture.hellosFor("host").single().socket)
            assertEquals(account, runtime.account.value)
        }
    }

    @Test
    fun 允许后台任务仅限当前账号且须由系统服务接管() = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            val runtime = fixture.runtime
            val active = requireNotNull(runtime.account.value)
            await { runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertFalse(runtime.hostStandbyEnabled.value)
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            assertTrue(runtime.hostStandbyEnabled.value)
            runtime.setHostForegroundVisible(false)
            await { runtime.hostState.value == RemoteHostConnectionState.STOPPED }
            assertEquals(active, runtime.restoreForStandby())
            await { runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertEquals(2, fixture.hellosFor("host").size)
            runtime.setHostForegroundVisible(true)
            assertTrue(runtime.setHostStandbyEnabled(active, false))
            assertFalse(runtime.hostStandbyEnabled.value)
            assertFalse(runtime.canRestoreHostStandby())
            assertEquals(RemoteHostConnectionState.ONLINE, runtime.hostState.value)
            runtime.setHostForegroundVisible(false)
            await { runtime.hostState.value == RemoteHostConnectionState.STOPPED }
            assertNull(runtime.restoreForStandby())
            runtime.setHostForegroundVisible(true)
            await { runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertTrue(runtime.setHostStandbyEnabled(active, true))
            runtime.logout()
            fixture.login()
            assertFalse(runtime.hostStandbyEnabled.value)
            assertFalse(runtime.setHostStandbyEnabled(active, true))
            assertFalse(runtime.canRestoreHostStandby())
        }
    }

    @Test
    fun 客户端退役中连续前后台切换按最终后台状态休眠() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(EmptyHostHandler(), dispatcher = StandardTestDispatcher(clock)).use { fixture ->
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
            Fixture(EmptyHostHandler(), dispatcher = StandardTestDispatcher(clock)).use { fixture ->
                val runtime = fixture.runtime
                fixture.heartbeatIntervalMs = 60_000
                fixture.login()
                await { clock.runCurrent(); runtime.hostState.value == RemoteHostConnectionState.ONLINE }
                val active = requireNotNull(runtime.account.value)
                assertTrue(runtime.setHostStandbyEnabled(active, true))
                assertEquals(active, runtime.restoreForStandby())
                runtime.setHostForegroundVisible(false)
                clock.runCurrent()
                runtime.stopHostStandby()
                assertTrue(fixture.hellosFor("host").single().socket.close(4004, "revoked"))
                withTimeout(5_000) { revoked.await() }
                clock.runCurrent()
                assertFalse("已撤权的 Host 不得再次获得待命资格", runtime.canRestoreHostStandby())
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
