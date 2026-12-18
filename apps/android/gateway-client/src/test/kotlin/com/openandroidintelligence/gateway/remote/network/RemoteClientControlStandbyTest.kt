package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteClientControlStandbyTest {
    @Test fun 仅Host注册成功时前后台及进程恢复均不使用Client目录(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { f ->
            f.rejectClientRegistration = true
            assertEquals(RemoteRoleRegistrationState.REGISTERED, f.login().host.state)
            repeat(2) { round ->
                if (round == 1) f.restartAccountProcess()
                await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
                assertNotNull(f.runtime.account.value)
                assertEquals(RemoteAccountConnectionState.DISCONNECTED, f.runtime.state.value)
                assertEquals(f.runtime.account.value, requireNotNull(f.runtime.clientFailureSnapshot.value).account)
                f.runtime.refreshControlConnection()
                assertTrue(f.runtime.listHosts().isEmpty())
                assertEquals(0, f.presenceCalls.get())
                assertTrue(f.hellosFor("client").isEmpty())
            }
        }
    }

    @Test fun 冷启动时已登记Client的密钥解锁后恢复握手(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            fixture.lockClientKey(true)
            fixture.restartAccountProcess()
            await { fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertEquals(1, fixture.hellosFor("client").size)
            fixture.lockClientKey(false)
            fixture.runtime.refreshControlConnection()
            fixture.runtime.restore()
            await("Client 解锁后未恢复握手", { "clientFailure=${fixture.runtime.clientFailureSnapshot.value?.code}" }) {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.hellosFor("client").size == 2
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
            assertEquals(2, fixture.hellosFor("host").size)
            assertEquals(2, fixture.registrations.size)
            assertTrue(fixture.refreshRequests.isEmpty())
        }
    }

    @Test fun 单角色密文损坏时仍恢复另一侧的已登记身份(): Unit = runBlocking {
        for (bad in RemoteRole.entries) Fixture(EmptyHostHandler()).use { f ->
            f.login()
            await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE && f.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            f.corrupt(bad)
            f.restartAccountProcess()
            if (bad == RemoteRole.CLIENT) {
                await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
                assertEquals("REMOTE_IDENTITY_CORRUPTED", f.runtime.clientFailureSnapshot.value?.code)
            } else {
                await { f.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
                assertTrue(f.runtime.listHosts().isNotEmpty())
                assertEquals("REMOTE_IDENTITY_CORRUPTED", f.runtime.hostFailure.value?.code)
            }
        }
    }

    @Test fun 在线Host核验来访设备时按被拒旧票续期且公钥变更单独拒绝(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { f ->
            f.login()
            await { f.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            f.peerKey = f.registrationFor("client").requiredText("identityKey")
            f.expirePeerToken = true
            f.incoming("connection-1")
            await { f.peerReplies.isNotEmpty() }
            assertEquals("connect.accepted" to null, f.peerReplies.single())
            assertEquals(listOf("Bearer ${Fixture.hostAccessToken}", "Bearer ${Fixture.refreshedHostAccessToken}"), f.peerAuthorizations)
            f.peerKey = f.registrationFor("host").requiredText("identityKey")
            f.incoming("connection-2")
            await { f.peerReplies.size == 2 }
            assertEquals("connect.rejected" to "PEER_IDENTITY_MISMATCH", f.peerReplies.last())
            assertEquals(1, f.refreshRequests.size)
            assertEquals(1, f.hellosFor("host").size)
        }
    }

    @Test fun 本地未过期但Host首包被TOKEN_EXPIRED拒绝后刷新HOST票再上线(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.rejectNextHostHelloWithTokenExpired.set(true)
            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.REGISTERED, result.host.state)
            await("TOKEN_EXPIRED 后未完成刷新重连", {
                val hostHellos = fixture.hellosFor("host")
                "hostState=${fixture.runtime.hostState.value}, hostFailure=${fixture.runtime.hostFailure.value}, " +
                    "hostHelloCount=${hostHellos.size}, " +
                    "refreshCount=${fixture.refreshRequests.size}, hostPongs=${fixture.pongCount("host")}"
            }) {
                val hostHellos = fixture.hellosFor("host")
                hostHellos.size == 2 && fixture.refreshRequests.size == 1 &&
                    fixture.pingCount(hostHellos.last().socket) > 0 &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE
            }

            val hostHellos = fixture.hellosFor("host")
            assertEquals(Fixture.hostAccessToken, hostHellos[0].payload.requiredText("accessToken"))
            assertEquals(Fixture.refreshedHostAccessToken, hostHellos[1].payload.requiredText("accessToken"))
            assertEquals(fixture.registrationFor("host").requiredText("deviceId"), fixture.refreshRequests.single().requiredText("deviceId"))
            assertEquals(listOf("host"), fixture.acknowledgements.filter { it == "host" })
            assertNull(fixture.runtime.hostFailure.value)
        }
    }

    @Test fun Host注册限额按固定上游返回RATE_LIMITED且不建立Host控制连接(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.rejectHostRegistration = true
            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.REGISTERED, result.client.state)
            assertEquals(RemoteRoleRegistrationState.FAILED, result.host.state)
            assertEquals("RATE_LIMITED", result.host.errorCode)
            await { fixture.runtime.hostState.value == RemoteHostConnectionState.FAILED && fixture.runtime.hostFailure.value != null }
            val failure = requireNotNull(fixture.runtime.hostFailure.value)
            assertEquals(RemoteHostFailureStage.REGISTRATION, failure.stage)
            assertEquals("RATE_LIMITED", failure.code)
            assertEquals(listOf("host"), fixture.rejectedRegistrationRoles)
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.hellosFor("client").size == 1 }
            assertTrue(fixture.hellosFor("host").isEmpty())
        }
    }

    @Test fun 待命恢复仅有Client凭据时不得新增Client握手(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.rejectHostRegistration = true
            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.REGISTERED, result.client.state)
            assertEquals(RemoteRoleRegistrationState.FAILED, result.host.state)
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.hellosFor("client").size == 1
            }
            assertTrue(fixture.hellosFor("host").isEmpty())

            fixture.restartAccountProcess(restore = false)
            val clientHellosBefore = fixture.hellosFor("client").size
            fixture.runtime.restoreForStandby()
            withTimeoutOrNull(1_000) {
                while (fixture.hellosFor("client").size == clientHellosBefore) delay(10)
            }
            assertEquals("Host 未授权时，待命检查不得新增 Client 握手", clientHellosBefore,
                fixture.hellosFor("client").size)
            assertFalse(fixture.runtime.hostStandby.value)
            fixture.runtime.refreshControlConnection()
            delay(200)
            assertEquals("网络恢复刷新不能绕过 Host-only 待命门闩", clientHellosBefore,
                fixture.hellosFor("client").size)
        }
    }

    @Test fun 双角色后台待命后进入前台只补Client且不重复Host(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            assertTrue(fixture.runtime.setHostStandbyEnabled(requireNotNull(fixture.runtime.account.value), true))
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == 1 && fixture.hellosFor("host").size == 1
            }

            fixture.restartAccountProcess(restore = false)
            val clientHellosBefore = fixture.hellosFor("client").size
            val hostHellosBefore = fixture.hellosFor("host").size
            fixture.runtime.restoreForStandby()
            withTimeoutOrNull(1_000) {
                while (fixture.hellosFor("client").size == clientHellosBefore) delay(10)
            }
            assertEquals("后台待命不能启动 Client 普通恢复", clientHellosBefore,
                fixture.hellosFor("client").size)
            await {
                fixture.runtime.hostStandby.value &&
                    fixture.hellosFor("host").size == hostHellosBefore + 1
            }
            fixture.runtime.refreshControlConnection()
            delay(200)
            assertEquals("Host 已待命时网络恢复仍不能启动 Client", clientHellosBefore,
                fixture.hellosFor("client").size)

            fixture.runtime.restore()
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == clientHellosBefore + 1 &&
                    fixture.hellosFor("host").size == hostHellosBefore + 1
            }
            assertEquals(clientHellosBefore + 1, fixture.hellosFor("client").size)
            assertEquals("进入前台不能重复启动已经在线的 Host", hostHellosBefore + 1,
                fixture.hellosFor("host").size)
        }
    }

    @Test fun Host凭据暂锁时待命保持在线门闩且解锁后只重读Host(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.login()
            assertTrue(fixture.runtime.setHostStandbyEnabled(requireNotNull(fixture.runtime.account.value), true))
            await {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED &&
                    fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("client").size == 1 && fixture.hellosFor("host").size == 1
            }
            fixture.lockHostKey(true)
            fixture.restartAccountProcess(restore = false)
            val clientHellosBefore = fixture.hellosFor("client").size
            val hostHellosBefore = fixture.hellosFor("host").size

            fixture.runtime.restoreForStandby()
            await {
                fixture.runtime.hostStandby.value &&
                    fixture.runtime.hostFailure.value?.code == "REMOTE_IDENTITY_LOCKED"
            }
            assertEquals("Host 暂锁时待命不能启动 Client", clientHellosBefore,
                fixture.hellosFor("client").size)

            fixture.lockHostKey(false)
            fixture.runtime.refreshControlConnection()
            await {
                fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE &&
                    fixture.hellosFor("host").size == hostHellosBefore + 1
            }
            assertEquals("Host 解锁后应重读原凭据上线", hostHellosBefore + 1,
                fixture.hellosFor("host").size)
            assertEquals("Host 解锁重读仍不能启动 Client", clientHellosBefore,
                fixture.hellosFor("client").size)
            assertTrue(fixture.runtime.hostStandby.value)
        }
    }

    @Test fun Host注册遇到契约外错误码只发布安全回退(): Unit = runBlocking {
        Fixture(EmptyHostHandler()).use { fixture ->
            fixture.rejectHostRegistration = true
            fixture.registrationRejectionCode = "DEVICE_LIMIT_REACHED"
            fixture.registrationRejectionStatus = 409
            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.REGISTERED, result.client.state)
            assertEquals(RemoteRoleRegistrationState.FAILED, result.host.state)
            assertEquals("REMOTE_ROLE_REGISTRATION_FAILED", result.host.errorCode)
            val failure = requireNotNull(fixture.runtime.hostFailure.value)
            assertEquals(RemoteHostFailureStage.REGISTRATION, failure.stage)
            assertEquals("REMOTE_ROLE_REGISTRATION_FAILED", failure.code)
            assertTrue(fixture.hellosFor("host").isEmpty())
        }
    }
}
