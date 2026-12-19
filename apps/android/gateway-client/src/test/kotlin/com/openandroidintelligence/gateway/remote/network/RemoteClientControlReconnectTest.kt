package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.runtime.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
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
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteClientControlReconnectTest {
    @Test fun Client控制断开后旧服务关闭清理抛错仍继续下一次握手(): Unit = runBlocking {
        lateinit var fixture: Fixture
        val failureInjected = AtomicBoolean(false)
        fixture = Fixture(beforeClientAck = {
            if (failureInjected.compareAndSet(false, true)) {
                val service = requireNotNull(privateField(fixture.runtime, "client")) as RemoteSignalService
                // 当前生产构造没有可失败的信号服务工厂/关闭 seam；这里只在本测试内让第一次
                // 握手失败后的真实 service.close() 抛出清理异常，后续尝试不再注入。
                setPrivateField(service, "onClosed", { _: String ->
                    throw IOException("模拟旧 Client 信号服务关闭清理失败")
                })
                @Suppress("UNCHECKED_CAST")
                val ready = privateField(service, "ready") as CompletableDeferred<Unit>
                ready.completeExceptionally(IOException("模拟首次握手失败"))
            }
        })
        fixture.use {
            fixture.login()
            await("旧服务关闭清理抛错后 Client 未继续握手", {
                "state=${fixture.runtime.state.value}, clientFailure=${fixture.runtime.clientFailureSnapshot.value?.code}, " +
                    "clientHellos=${fixture.hellosFor("client").size}, injected=${failureInjected.get()}"
            }) {
                fixture.hellosFor("client").size == 2 &&
                    fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED
            }
            assertEquals("关闭清理异常不能终止后续重连", 2, fixture.hellosFor("client").size)
        }
    }

    @Test fun 退避等待期间重复刷新控制连接只触发一次即时重连(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                fixture.hellosFor("client").size == 1 }
            fixture.hellosFor("client").single().socket.close(1012, "服务重启")
            await { fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED &&
                fixture.hellosFor("client").size == 1 }

            repeat(5) { fixture.runtime.refreshControlConnection() }
            try {
                withTimeout(750) {
                    await { fixture.hellosFor("client").size == 2 &&
                        fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
                }
            } catch (timeout: TimeoutCancellationException) {
                fail("刷新控制连接未打断 1 秒退避：${timeout.javaClass.simpleName} state=${fixture.runtime.state.value}, " +
                    "clientHellos=${fixture.hellosFor("client").size}")
            }
            delay(1_200)
            assertEquals("重复刷新必须合并为一次新连接", 2, fixture.hellosFor("client").size)
            assertEquals("重复刷新不能创建额外 WebSocket", 2, fixture.sockets.size)
        }
    }

    @Test fun 旧控制连接发起的目录查询不能跨新握手发布() = verifyPresenceAcrossReconnect(explicit = false)

    @Test fun 显式刷新目录不返回旧控制代际的在线状态() = verifyPresenceAcrossReconnect(explicit = true)

    private fun verifyPresenceAcrossReconnect(explicit: Boolean): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val releaseOld = CountDownLatch(1)
        val releaseNew = CountDownLatch(1)
        val oldCall = if (explicit) 2 else 1
        Fixture(dispatcher = StandardTestDispatcher(scheduler), beforePresenceResponse = { call ->
            awaitPresenceGate(call, oldCall, releaseOld, releaseNew)
        }).use { fixture ->
            try {
                fixture.heartbeatIntervalMs = 60_000
                fixture.online.set(!explicit)
                fixture.login()
                val explicitRefresh = if (explicit) {
                    pumpUntil(scheduler) { fixture.runtime.hosts.value.singleOrNull()?.online == false }
                    fixture.online.set(true)
                    fixture.parent.async { fixture.runtime.listHosts() }
                } else null
                pumpUntil(scheduler) { fixture.presenceCalls.get() == oldCall }
                assertEquals(1L, fixture.runtime.clientControlGeneration.value)
                val old = fixture.hellosFor("client").single()
                fixture.online.set(false)
                assertTrue(old.socket.close(1012, "服务重启"))
                pumpUntil(scheduler) { fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED }
                scheduler.advanceTimeBy(1_000)
                pumpUntil(scheduler) { fixture.runtime.clientControlGeneration.value == 2L }

                releaseOld.countDown()
                pumpUntil(scheduler) { fixture.presenceCalls.get() == oldCall + 1 }
                assertTrue("迟到的旧查询不能先发布在线", fixture.runtime.hosts.value.none { it.online })
                if (explicitRefresh != null) assertFalse("显式查询不能返回旧结果", explicitRefresh.isCompleted)
                releaseNew.countDown()
                pumpUntil(scheduler) { fixture.runtime.hosts.value.isNotEmpty() && explicitRefresh?.isCompleted != false }
                assertFalse(fixture.runtime.hosts.value.single().online)
                if (explicitRefresh != null) assertFalse(explicitRefresh.await().single().online)
            } finally {
                releaseOld.countDown()
                releaseNew.countDown()
            }
        }
    }

    @Test fun 控制面成功重连后刷新Host在线状态(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                fixture.runtime.hosts.value.singleOrNull()?.online == true }

            val presenceBefore = fixture.presenceCalls.get()
            fixture.presenceBodyDelayMs = 1_500
            fixture.runtime.refreshControlConnection()
            await { fixture.presenceCalls.get() == presenceBefore + 1 }
            fixture.online.set(false)

            fixture.hellosFor("client").single().socket.close(1012, "服务重启")
            await { fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED }
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                fixture.hellosFor("client").size == 2 }
            await("控制面重连后未刷新 Host 在线状态", {
                "presenceCalls=${fixture.presenceCalls.get()}, before=$presenceBefore, " +
                    "hosts=${fixture.runtime.hosts.value}, state=${fixture.runtime.state.value}"
            }) {
                fixture.presenceCalls.get() > presenceBefore + 1 &&
                    fixture.runtime.hosts.value.singleOrNull()?.online == false
            }
        }
    }

    @Test fun 登录不选Host也立即注册Client并维持服务器心跳和在线刷新(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.runtime.hosts.value.singleOrNull()?.online == true && fixture.pongs.get() > 0 }
            assertTrue(fixture.connectRequestSockets.isEmpty())
            assertEquals(1, fixture.sockets.size)
            fixture.online.set(false)
            await { fixture.runtime.hosts.value.singleOrNull()?.online == false }
            fixture.presenceDenied.set(true)
            val before = fixture.presenceCalls.get()
            await { fixture.presenceCalls.get() > before }
            assertNotNull(fixture.runtime.account.value)
            assertEquals(RemoteAccountConnectionState.CONNECTED, fixture.runtime.state.value)
            fixture.presenceDenied.set(false); fixture.online.set(true)
            await { fixture.runtime.hosts.value.singleOrNull()?.online == true }
            fixture.sockets.last().close(1012, "服务重启")
            await { fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED }
            assertNotNull(fixture.runtime.account.value)
            await { fixture.sockets.size == 2 && fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            fixture.runtime.logout()
            assertNull(fixture.runtime.account.value)
            assertEquals(RemoteAccountConnectionState.SIGNED_OUT, fixture.runtime.state.value)
            await { fixture.accountJobs.none() }
            assertEquals(2, fixture.sockets.size)
        }
    }

    @Test fun 真实账号退出再登录复用安装的客户端身份但建立新的控制连接(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val first = fixture.registrations.take(1)
            fixture.runtime.logout()
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.sockets.size == 2 }
            val second = fixture.registrations.drop(1)
            assertEquals(first.map { it.requiredText("deviceId") }, second.map { it.requiredText("deviceId") })
            assertEquals(first.map { it.requiredText("identityKey") }, second.map { it.requiredText("identityKey") })
            assertEquals(listOf("client", "client"), fixture.registrations.map { it.requiredText("role") })
        }
    }

    private fun awaitPresenceGate(call: Int, oldCall: Int, releaseOld: CountDownLatch, releaseNew: CountDownLatch) {
        val gate = when {
            call < oldCall -> null
            call == oldCall -> releaseOld
            else -> releaseNew
        }
        check(gate == null || gate.await(15, TimeUnit.SECONDS)) { "测试未释放在线状态应答" }
    }
}
