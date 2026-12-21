package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.protocol.RemoteControlCodec
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.HandshakeGate

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteClientControlRevocationTest {
    @Test fun 服务端撤销后并发发送心跳沿用首次关闭原因(): Unit = runBlocking {
        MockWebServer().use { server ->
            val peer = CompletableDeferred<WebSocket>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { peer.complete(webSocket) }
            }))
            val terminal = CompletableDeferred<String>()
            val socket = RemoteSocket(OkHttpClient(), server.url("/").toString(), onFailure = { terminal.complete(it) })
            try {
                withTimeout(5_000) { socket.awaitOpen(); peer.await().close(4004, "revoked"); terminal.await() }
                assertEquals("DEVICE_REVOKED", terminal.await())
                val ping = RemoteControlCodec.create("ping", obj("nonce" to "last-ping"), "last-ping", 1)
                val failure = runCatching { socket.send(ping) }.exceptionOrNull()
                assertEquals("DEVICE_REVOKED", (failure as? com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException)?.code)
            } finally { socket.close() }
        }
    }

    @Test fun Client握手确认后在线发布前被替代只保留首次关闭原因(): Unit = runBlocking {
        val gate = HandshakeGate()
        Fixture(dispatcher = gate, beforeClientAck = { gate.armed.set(true) }).use { fixture ->
            fixture.login()
            val resume = withTimeout(5_000) { gate.resumeOwner.await() }
            try {
                await { fixture.pongs.get() > 0 }
                assertEquals(RemoteAccountConnectionState.CONNECTING, fixture.runtime.state.value)
                assertTrue(fixture.hellosFor("client").single().socket.close(4003, "replaced"))
                // 控制循环现在拥有独立 SupervisorJob；等待实际工作子任务收敛时忽略纯监督容器。
                await { fixture.accountJobs.filterNot { it is CompletableJob }.all { it === gate.owner.get() } }
            } finally { resume.run() }
            await { fixture.runtime.clientFailureSnapshot.value?.code != null || fixture.hellosFor("client").size > 1 }
            assertEquals("握手后被接管不能再抢占 Client", 1, fixture.hellosFor("client").size)
            assertEquals("CONNECTION_REPLACED", fixture.runtime.clientFailureSnapshot.value?.code)
        }
    }

    @Test fun Client被同设备替代或撤销后停止重连且可显式登录恢复(): Unit = runBlocking {
        for ((closeCode, expectedCode) in listOf(4003 to "CONNECTION_REPLACED", 4004 to "DEVICE_REVOKED")) {
            Fixture().use { fixture ->
                fixture.login()
                await {
                    fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED
                }
                val clientHello = fixture.hellosFor("client").single()
                assertTrue(fixture.runtime.setHostStandbyEnabled(requireNotNull(fixture.runtime.account.value), true))
                assertNotNull(fixture.runtime.restoreForStandby())
                clientHello.socket.close(closeCode, "单角色终态")
                await("CLIENT 未进入 $expectedCode 终态", {
                    "state=${fixture.runtime.state.value}, failure=${fixture.runtime.clientFailureSnapshot.value?.code}, " +
                        "clientHellos=${fixture.hellosFor("client").size}"
                }) {
                    fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED &&
                        fixture.runtime.clientFailureSnapshot.value?.code == expectedCode
                }
                fixture.runtime.refreshControlConnection()
                delay(1_200)

                assertEquals("Client 终态后不能无界重连", 1, fixture.hellosFor("client").size)
                assertFalse(fixture.runtime.standbyActive.value)
                assertFalse(fixture.runtime.hostStandbyEnabled.value)
                fixture.restartAccountProcess()
                assertEquals(RemoteAccountConnectionState.DISCONNECTED, fixture.runtime.state.value)
                assertEquals(expectedCode, fixture.runtime.clientFailureSnapshot.value?.code)
                assertEquals("重启不能绕过 Client 单角色终态", 1, fixture.hellosFor("client").size)

                fixture.login()
                await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.hellosFor("client").size == 2 }
                assertNull(fixture.runtime.clientFailureSnapshot.value)
            }
        }
    }

    @Test fun Client刷新票被判定重用后停止且重启不重试(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED
            }
            fixture.rejectRefreshAsReused = true
            fixture.expireClientAccessToken()
            // 目录读取先得到续期终态，控制连接随后断开。两个调用不能再次提交同一张刷新票。
            runCatching { fixture.runtime.listHosts() }
            fixture.hellosFor("client").single().socket.close(1012, "刷新票终态")

            await("刷新 TOKEN_REUSED 未停止 Client", {
                "state=${fixture.runtime.state.value}, failure=${fixture.runtime.clientFailureSnapshot.value?.code}, " +
                    "refreshCount=${fixture.refreshRequests.size}, clientHellos=${fixture.hellosFor("client").size}"
            }) {
                fixture.runtime.state.value == RemoteAccountConnectionState.DISCONNECTED &&
                    fixture.runtime.clientFailureSnapshot.value?.code == "TOKEN_REUSED"
            }
            assertEquals(1, fixture.refreshRequests.size)
            fixture.runtime.refreshControlConnection()
            delay(1_200)
            assertEquals(1, fixture.refreshRequests.size)
            assertEquals(1, fixture.hellosFor("client").size)

            fixture.restartAccountProcess()
            assertEquals(RemoteAccountConnectionState.DISCONNECTED, fixture.runtime.state.value)
            assertEquals("TOKEN_REUSED", fixture.runtime.clientFailureSnapshot.value?.code)
            assertEquals(1, fixture.refreshRequests.size)
            assertEquals(1, fixture.hellosFor("client").size)

            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.hellosFor("client").size == 2
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
        }
    }

}
