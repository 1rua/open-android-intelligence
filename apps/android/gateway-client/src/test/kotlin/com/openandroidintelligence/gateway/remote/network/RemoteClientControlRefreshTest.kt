package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
class RemoteClientControlRefreshTest {
    @Test fun OAuth登录与后台待命共用一个Client且手动刷新合并重建() = runBlocking {
        Fixture().use { fixture ->
            val login = fixture.loginWithAccountToken("oauth-account-token-0001")
            assertEquals(RemoteRoleRegistrationState.REGISTERED, login.client.state)
            assertEquals(listOf("Bearer oauth-account-token-0001"), fixture.accountTokenRequests.toList())
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            assertEquals(active, fixture.runtime.restoreForStandby())
            assertEquals(1, fixture.hellosFor("client").size)
            fixture.runtime.forceClientControlReconnect()
            fixture.runtime.forceClientControlReconnect()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.hellosFor("client").size == 2
            }
            assertTrue(fixture.runtime.standbyActive.value)
            assertTrue(fixture.hellosFor("host").isEmpty())
            assertEquals(1, fixture.registrations.size)
        }
    }

    @Test fun 手动刷新返回后数据建连只使用新控制握手(): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(scheduler)).use { fixture ->
            fixture.login()
            fixture.peerKey = com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url.encode(ByteArray(32) { 7 })
            pumpUntil(scheduler) { fixture.runtime.clientControlGeneration.value == 1L }
            fixture.autoAcknowledgeClient = false

            fixture.runtime.forceClientControlReconnect()
            assertEquals("强刷返回时旧控制面已不再可用", RemoteAccountConnectionState.CONNECTING, fixture.runtime.state.value)
            fixture.runtime.forceClientControlReconnect()
            val connection = async(start = CoroutineStart.UNDISPATCHED) { runCatching { fixture.runtime.connect("host-0") } }
            try {
                pumpUntil(scheduler) { fixture.hasPinnedHost() && fixture.hellosFor("client").size == 2 }
                assertFalse(connection.isCompleted)
                assertTrue(fixture.connectRequestSockets.isEmpty())
                assertEquals(1L, fixture.runtime.clientControlGeneration.value)

                val newHello = fixture.hellosFor("client").last()
                fixture.acknowledge(newHello)
                pumpUntil(scheduler) { fixture.connectRequestSockets.isNotEmpty() }
                assertEquals(listOf(newHello.socket), fixture.connectRequestSockets.toList())
                assertEquals(2L, fixture.runtime.clientControlGeneration.value)
            } finally {
                connection.cancel()
                scheduler.runCurrent()
            }
        }
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    @Test fun 手动刷新及时结束仍在等待旧控制握手的建连(): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(scheduler)).use { fixture ->
            fixture.autoAcknowledgeClient = false
            fixture.login()
            fixture.peerKey = com.openandroidintelligence.gateway.remote.protocol.RemoteBase64Url.encode(ByteArray(32) { 7 })
            pumpUntil(scheduler) { fixture.hellosFor("client").size == 1 }
            @Suppress("UNCHECKED_CAST")
            val oldAvailability = privateField(fixture.runtime, "clientAvailable") as CompletableDeferred<RemoteSignalService>
            val awaitingOld = CompletableDeferred<Unit>()
            setPrivateField(fixture.runtime, "clientAvailable", object : CompletableDeferred<RemoteSignalService> by oldAvailability {
                override suspend fun await(): RemoteSignalService {
                    awaitingOld.complete(Unit)
                    return oldAvailability.await()
                }
            })
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { runCatching { fixture.runtime.connect("host-0") } }
            try {
                pumpUntil(scheduler) { awaitingOld.isCompleted }
                assertFalse("旧可用性对象尚未完成", oldAvailability.isCompleted)
                assertFalse(waiting.isCompleted)
                assertTrue(fixture.connectRequestSockets.isEmpty())

                fixture.runtime.forceClientControlReconnect()
                pumpUntil(scheduler) { fixture.hellosFor("client").size == 2 }
                val failure = withTimeout(1_000) { waiting.await() }.exceptionOrNull() as RemoteRpcException
                assertEquals("CONNECTION_REPLACED", failure.code)
                assertEquals(RemoteDeliveryOutcome.NOT_SENT, failure.deliveryOutcome)
                assertEquals(0L, scheduler.currentTime)
                assertTrue(fixture.connectRequestSockets.isEmpty())
            } finally {
                waiting.cancel()
                scheduler.runCurrent()
            }
        }
    }

    @Test fun 强刷保留尚未转发的控制WebSocket真实关闭原因(): Unit = runBlocking {
        for ((closeCode, code) in listOf(4003 to "CONNECTION_REPLACED", 4004 to "DEVICE_REVOKED")) {
            val scheduler = TestCoroutineScheduler()
            Fixture(dispatcher = StandardTestDispatcher(scheduler)).use { fixture ->
                fixture.login()
                pumpUntil(scheduler) { fixture.runtime.clientControlGeneration.value == 1L }
                val active = requireNotNull(fixture.runtime.account.value)
                val service = requireNotNull(privateField(fixture.runtime, "client")) as RemoteSignalService
                val control = requireNotNull(privateField(service, "control"))
                val socket = privateField(requireNotNull(privateField(control, "current")), "socket") as RemoteSocket
                val socketRecordedTerminal = CompletableDeferred<Unit>()
                val releaseCallback = CountDownLatch(1)
                socket.frames.invokeOnClose {
                    socketRecordedTerminal.complete(Unit)
                    check(releaseCallback.await(15, TimeUnit.SECONDS)) { "测试未释放关闭回调" }
                }
                try {
                    fixture.runtime.forceClientControlReconnect()
                    assertTrue(fixture.hellosFor("client").single().socket.close(closeCode, code))
                    withTimeout(5_000) { socketRecordedTerminal.await() }
                    assertTrue("服务尚未收到 Socket 关闭通知", service.connected)
                    scheduler.runCurrent()

                    assertEquals(RemoteClientFailure(active, code), fixture.runtime.clientFailureSnapshot.value)
                    assertEquals(code, fixture.vault.roleFailures(active).clientStop)
                    fixture.runtime.refreshControlConnection()
                    scheduler.runCurrent()
                    assertEquals(RemoteAccountConnectionState.DISCONNECTED, fixture.runtime.state.value)
                    assertEquals(1L, fixture.runtime.clientControlGeneration.value)
                    assertEquals(1, fixture.hellosFor("client").size)
                } finally {
                    releaseCallback.countDown()
                }
            }
        }
    }

    @Test fun 强刷占位合并重入且退出重登等待旧控制面退役(): Unit = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val dispatcher = StandardTestDispatcher(scheduler)
        Fixture(dispatcher = dispatcher).use { fixture ->
            fixture.login()
            pumpUntil(scheduler) { fixture.runtime.clientControlGeneration.value == 1L }
            val oldAccount = fixture.runtime.account.value
            val oldService = requireNotNull(privateField(fixture.runtime, "client")) as RemoteSignalService
            val oldSupervisor = requireNotNull(privateField(fixture.runtime, "clientSupervisor")) as Job
            val retiring = CompletableDeferred<Unit>()
            val finishRetirement = CompletableDeferred<Unit>()
            // 挂住旧 supervisor 的一个清理子任务，精确控制退役完成时点。
            CoroutineScope(dispatcher + oldSupervisor).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        retiring.complete(Unit)
                        finishRetirement.await()
                    }
                }
            }
            val reentry = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                fixture.runtime.state.first { it == RemoteAccountConnectionState.CONNECTING }
                fixture.runtime.forceClientControlReconnect()
            }
            try {
                fixture.runtime.forceClientControlReconnect()
                assertTrue("状态发布应在 LAZY 重启开始前触发重入", reentry.isCompleted)
                pumpUntil(scheduler) { retiring.isCompleted && !oldService.connected }
                assertEquals(RemoteAccountConnectionState.CONNECTING, fixture.runtime.state.value)

                fixture.runtime.logout()
                fixture.login()
                scheduler.runCurrent()
                assertNotEquals(oldAccount, fixture.runtime.account.value)
                assertEquals("重登必须继续等待旧 supervisor", RemoteAccountConnectionState.READY, fixture.runtime.state.value)
                assertEquals(1, fixture.hellosFor("client").size)

                finishRetirement.complete(Unit)
                pumpUntil(scheduler) { fixture.runtime.clientControlGeneration.value == 2L }
                assertTrue(oldSupervisor.isCompleted)
                assertEquals(2, fixture.hellosFor("client").size)
                assertEquals(RemoteAccountConnectionState.CONNECTED, fixture.runtime.state.value)
            } finally {
                reentry.cancel()
                finishRetirement.complete(Unit)
                scheduler.runCurrent()
            }
        }
    }
}
