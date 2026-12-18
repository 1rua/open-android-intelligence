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
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.EmptyHostHandler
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

    @Test fun Host收到DEVICE_REVOKED终态后不重连且前台刷新不能复活(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await { fixture.hellosFor("host").size == 1 && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }

            val serverReason = "server-internal-revocation-detail"
            fixture.hellosFor("host").single().socket.close(4004, serverReason)
            await("DEVICE_REVOKED 未进入终态", {
                "hostState=${fixture.runtime.hostState.value}, hostFailure=${fixture.runtime.hostFailure.value}, " +
                    "hostHelloCount=${fixture.hellosFor("host").size}"
            }) {
                fixture.runtime.hostState.value == RemoteHostConnectionState.FAILED &&
                    fixture.runtime.hostFailure.value?.stage == RemoteHostFailureStage.CONTROL &&
                    fixture.runtime.hostFailure.value?.code == "DEVICE_REVOKED"
            }
            val failure = requireNotNull(fixture.runtime.hostFailure.value)
            assertEquals("DEVICE_REVOKED", failure.code)
            assertFalse(failure.code.contains(serverReason))

            val helloCount = fixture.hellosFor("host").size
            fixture.runtime.refreshControlConnection()
            delay(1_200)
            assertEquals(helloCount, fixture.hellosFor("host").size)
            assertEquals(RemoteHostConnectionState.FAILED, fixture.runtime.hostState.value)
            assertEquals("DEVICE_REVOKED", fixture.runtime.hostFailure.value?.code)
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

    @Test fun Client被同设备替代或撤销后停止重连且Host保持在线并可显式登录恢复(): Unit = runBlocking {
        for ((closeCode, expectedCode) in listOf(4003 to "CONNECTION_REPLACED", 4004 to "DEVICE_REVOKED")) {
            Fixture(EmptyHostHandler()).use { fixture ->
                fixture.login()
                await {
                    fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                        fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE
                }
                val clientHello = fixture.hellosFor("client").single()
                val hostSocket = fixture.hellosFor("host").single().socket
                val hostPingsBefore = fixture.pingCount(hostSocket)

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
                assertEquals(RemoteHostConnectionState.ONLINE, fixture.runtime.hostState.value)
                assertTrue("Client 终态不能影响仍在线 Host 的心跳", fixture.pingCount(hostSocket) > hostPingsBefore)

                fixture.restartAccountProcess()
                await("进程恢复后 Host 未独立上线", {
                    "state=${fixture.runtime.state.value}, hostState=${fixture.runtime.hostState.value}, " +
                        "clientHellos=${fixture.hellosFor("client").size}, hostHellos=${fixture.hellosFor("host").size}"
                }) {
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                        fixture.hellosFor("host").size == 2
                }
                assertEquals(RemoteAccountConnectionState.DISCONNECTED, fixture.runtime.state.value)
                assertEquals(expectedCode, fixture.runtime.clientFailureSnapshot.value?.code)
                assertEquals("重启不能绕过 Client 单角色终态", 1, fixture.hellosFor("client").size)

                fixture.login()
                await("显式重新登录未恢复 Client 与 Host", {
                    "state=${fixture.runtime.state.value}, hostState=${fixture.runtime.hostState.value}, " +
                        "clientHellos=${fixture.hellosFor("client").size}, hostHellos=${fixture.hellosFor("host").size}"
                }) {
                    fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                        fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                        fixture.hellosFor("client").size == 2 && fixture.hellosFor("host").size == 3
                }
                assertNull(fixture.runtime.clientFailureSnapshot.value)
            }
        }
    }

    @Test fun Client刷新票被判定重用后停止且重启不重试(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE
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
            assertEquals(RemoteHostConnectionState.ONLINE, fixture.runtime.hostState.value)
            fixture.runtime.refreshControlConnection()
            delay(1_200)
            assertEquals(1, fixture.refreshRequests.size)
            assertEquals(1, fixture.hellosFor("client").size)

            fixture.restartAccountProcess()
            await {
                fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("host").size == 2
            }
            assertEquals(RemoteAccountConnectionState.DISCONNECTED, fixture.runtime.state.value)
            assertEquals("TOKEN_REUSED", fixture.runtime.clientFailureSnapshot.value?.code)
            assertEquals(1, fixture.refreshRequests.size)
            assertEquals(1, fixture.hellosFor("client").size)

            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == 2 && fixture.hellosFor("host").size == 3
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
        }
    }

    @Test fun Host终态主凭据写失败时由角色围栏阻止重启且不影响Client(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE
            }
            fixture.failNextCredentialSeal()
            fixture.hellosFor("host").single().socket.close(4004, "撤销终态")
            await {
                fixture.runtime.hostState.value == RemoteHostConnectionState.FAILED &&
                    fixture.runtime.hostFailure.value?.code == "DEVICE_REVOKED"
            }
            assertEquals("确定性故障注入必须命中一次主凭据写入", 1, fixture.failedCredentialSeals())
            assertEquals(RemoteAccountConnectionState.CONNECTED, fixture.runtime.state.value)

            fixture.restartAccountProcess()
            await("主凭据写失败后 Client 未恢复在线", {
                "state=${fixture.runtime.state.value}, hostState=${fixture.runtime.hostState.value}, " +
                    "clientHellos=${fixture.hellosFor("client").size}, hostHellos=${fixture.hellosFor("host").size}"
            }) { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            delay(1_200)
            assertEquals("Host 终态围栏必须阻止重启后重连", 1, fixture.hellosFor("host").size)
            assertEquals(RemoteHostConnectionState.FAILED, fixture.runtime.hostState.value)
            assertEquals("DEVICE_REVOKED", fixture.runtime.hostFailure.value?.code)

            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == 3 && fixture.hellosFor("host").size == 2
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
        }
    }

    @Test fun Host终态角色围栏和主凭据均不可写时两角色失败关闭且重新登录可恢复(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE
            }
            val activeBeforeFailure = requireNotNull(fixture.runtime.account.value)
            fixture.failNextRoleTerminal()
            fixture.failNextCredentialSeal()
            fixture.hellosFor("host").single().socket.close(4004, "撤销终态")
            await("存储全不可用后未失败关闭账号", {
                "account=${fixture.runtime.account.value}, state=${fixture.runtime.state.value}, " +
                    "hostState=${fixture.runtime.hostState.value}, hostFailure=${fixture.runtime.hostFailure.value}"
            }) {
                fixture.runtime.account.value == null &&
                    fixture.runtime.state.value == RemoteAccountConnectionState.SIGNED_OUT &&
                    fixture.runtime.hostFailure.value?.code == "REMOTE_CREDENTIAL_PERSISTENCE_FAILED"
            }
            assertEquals(RemoteClientFailure(activeBeforeFailure, "REMOTE_CREDENTIAL_PERSISTENCE_FAILED"),
                fixture.runtime.clientFailureSnapshot.value)
            assertEquals(1, fixture.failedRoleTerminalWrites())
            assertEquals(1, fixture.failedCredentialSeals())
            delay(1_200)
            assertEquals(1, fixture.hellosFor("client").size)
            assertEquals(1, fixture.hellosFor("host").size)

            fixture.restartAccountProcess()
            delay(500)
            assertNull("全存储失败关闭不能靠重启恢复", fixture.runtime.account.value)
            assertEquals(1, fixture.hellosFor("client").size)
            assertEquals(1, fixture.hellosFor("host").size)

            fixture.login()
            await("存储恢复后显式登录未重建两个角色", {
                "account=${fixture.runtime.account.value}, state=${fixture.runtime.state.value}, hostState=${fixture.runtime.hostState.value}, " +
                    "clientHellos=${fixture.hellosFor("client").size}, hostHellos=${fixture.hellosFor("host").size}"
            }) {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == 2 && fixture.hellosFor("host").size == 2
            }
        }
    }

    @Test fun Host被其他连接替代后进程重建仍停止直到显式登录(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { f ->
            f.login()
            await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            f.hellosFor("host").single().socket.close(4003, "replaced")
            await { f.runtime.hostFailure.value?.code == "CONNECTION_REPLACED" }
            f.restartAccountProcess()
            await { f.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            assertEquals("CONNECTION_REPLACED", f.runtime.hostFailure.value?.code)
            assertEquals(1, f.hellosFor("host").size)
            f.login()
            await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE && f.hellosFor("host").size == 2 }
        }
    }

    @Test fun 刷新票被判定重用后重启仍不提交旧票(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { f ->
            f.rejectNextHostHelloWithTokenExpired.set(true)
            f.rejectRefreshAsReused = true
            f.login()
            await { f.runtime.hostFailure.value?.code == "TOKEN_REUSED" }
            f.restartAccountProcess()
            assertEquals(RemoteHostFailureStage.CREDENTIAL, f.runtime.hostFailure.value?.stage)
            assertEquals(1, f.refreshRequests.size)
            assertEquals(1, f.hellosFor("host").size)
        }
    }
}
