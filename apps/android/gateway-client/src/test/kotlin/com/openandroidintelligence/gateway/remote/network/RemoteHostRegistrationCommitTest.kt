package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.identity.*
import com.openandroidintelligence.gateway.remote.runtime.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openandroidintelligence.gateway.remote.network.RemoteHostRegistrationRecoveryTest.Fixture

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteHostRegistrationCommitTest {
    @Test fun 登录单侧Host暂态失败后前台自动补注册且不重复启动Host() = runBlocking {
        Fixture().use { fixture ->
            fixture.rejectHostRegistration = true
            fixture.rejectOwnedRole = false
            val login = fixture.runtime.login(fixture.origin, "owner", "password")
            assertEquals(RemoteRoleRegistrationState.REGISTERED, login.client.state)
            assertEquals(RemoteRoleRegistrationState.FAILED, login.host.state)
            assertEquals("CONNECTION_FAILED", login.host.errorCode)
            await { fixture.hostCredential() != null && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertEquals(1, fixture.helloRoles.count { it == "host" })
            assertEquals(1, fixture.ownedRequests.size)
            assertNull(fixture.vault.roleFailures(fixture.vault.activeAccount()!!).hostRegistration)
        }
    }

    @Test fun 旧Host记录遇到注册暂态标记时直接持久终止且后续网络不再重试() = runBlocking {
        Fixture().use { fixture ->
            val oldPinPeer = RemoteStaticIdentityFactory.generate(RemoteDeviceId("00000000-0000-4000-8000-000000000013"))
            val oldHostTokens = RemoteTokenPair("legacy-host-access-0001", 4_000_000_000_000,
                "legacy-host-refresh-0001", 4_000_000_000_000)
            val oldPin = RemotePeerPin(RemoteRole.CLIENT, oldPinPeer.deviceId, oldPinPeer.publicKey)
            fixture.store.save(RemoteIdentityScope(fixture.origin, "owner", RemoteRole.HOST),
                RemoteRoleCredential(fixture.ownedHostIdentity, oldHostTokens, listOf(oldPin)))

            assertEquals(fixture.active, fixture.runtime.restore())
            val failure = requireNotNull(fixture.runtime.hostFailure.value)
            assertEquals(RemoteHostFailureStage.REGISTRATION, failure.stage)
            assertEquals("REMOTE_HOST_REGISTRATION_CONFLICT", failure.code)
            assertFalse("host" in fixture.helloRoles)
            assertEquals("REMOTE_HOST_REGISTRATION_CONFLICT",
                fixture.vault.roleFailures(fixture.active).hostStop?.code)
            assertTrue("旧 Host 凭据与 pin 必须保留", fixture.hostCredential()!!.peers.single().matches(oldPinPeer.publicKey))

            fixture.runtime.refreshControlConnection()
            delay(250)
            assertTrue(fixture.ownedRequests.isEmpty())
            assertFalse("host" in fixture.helloRoles)

            // 重启后仍维持持久终态错误码，不降级也不误发起补注册。
            fixture.restart(restore = false)
            fixture.rejectOwnedRole = false
            assertEquals(fixture.active, fixture.runtime.restore())
            assertEquals("REMOTE_HOST_REGISTRATION_CONFLICT", fixture.runtime.hostFailure.value?.code)
            fixture.runtime.refreshControlConnection()
            delay(200)
            assertTrue(fixture.ownedRequests.isEmpty())
            assertFalse("host" in fixture.helloRoles)
        }
    }

    @Test fun registerOwnedHost返回未收录4xx码时仅持久停止Host且重启后Client继续可用() = runBlocking {
        Fixture().use { fixture ->
            fixture.ownedRoleErrorStatus = 404
            fixture.ownedRoleErrorCode = "METHOD_NOT_FOUND"

            assertEquals(fixture.active, fixture.runtime.restore())
            await { fixture.runtime.hostFailure.value?.code == "CONTROL_CONNECTION_FAILED" }
            val inProcessFailures = fixture.vault.roleFailures(fixture.active)
            assertEquals(RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, "CONTROL_CONNECTION_FAILED"), inProcessFailures.hostStop)
            assertNull("Host 遇到未收录 4xx 码时绝不能连带停用 Client", inProcessFailures.clientStop)
            assertNull(fixture.runtime.clientFailureSnapshot.value)
            assertTrue(fixture.runtime.listHosts().isEmpty())
            assertFalse("host" in fixture.helloRoles)

            val callsBeforeRestart = fixture.ownedRequests.size
            fixture.restart(restore = false)
            fixture.rejectOwnedRole = false
            assertEquals(fixture.active, fixture.runtime.restore())
            val afterRestartFailures = fixture.vault.roleFailures(fixture.active)
            assertEquals(RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, "CONTROL_CONNECTION_FAILED"), afterRestartFailures.hostStop)
            assertNull("重启后角色围栏读取不得误判损坏并停用 Client", afterRestartFailures.clientStop)
            assertNull(fixture.runtime.clientFailureSnapshot.value)
            assertEquals("CONTROL_CONNECTION_FAILED", fixture.runtime.hostFailure.value?.code)
            assertTrue(fixture.runtime.listHosts().isEmpty())

            fixture.runtime.refreshControlConnection()
            delay(200)
            assertEquals(callsBeforeRestart, fixture.ownedRequests.size)
            assertFalse("host" in fixture.helloRoles)
        }
    }

    @Test fun Client密钥暂锁时保留Host注册重试且同一账号解锁后成功注册上线() = runBlocking {
        Fixture().use { fixture ->
            val clientScopeKey = RemoteIdentityScope(fixture.origin, "owner", RemoteRole.CLIENT).storageKey
            fixture.protector.lock(clientScopeKey)
            fixture.rejectOwnedRole = false

            assertEquals(fixture.active, fixture.runtime.restore())
            await { fixture.runtime.hostFailure.value == RemoteHostFailure(RemoteHostFailureStage.REGISTRATION, "REMOTE_IDENTITY_LOCKED") }
            val lockedFailures = fixture.vault.roleFailures(fixture.active)
            assertNull("Client 密钥暂锁不得持久化为 Host 停止终态", lockedFailures.hostStop)
            assertNull(lockedFailures.clientStop)
            assertEquals("CONNECTION_FAILED", lockedFailures.hostRegistration)
            assertNull(fixture.hostCredential())
            assertTrue(fixture.ownedRequests.isEmpty())
            assertFalse("host" in fixture.helloRoles)

            // 仅解锁就应由同一账号已有的退避任务自动恢复。
            fixture.protector.unlock(clientScopeKey)

            await { fixture.hostCredential() != null && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE && "host" in fixture.helloRoles }
            assertEquals(fixture.active, fixture.vault.activeAccount())
            assertEquals(fixture.hostTokens, fixture.hostCredential()!!.tokens)
            assertNull(fixture.vault.roleFailures(fixture.active).hostRegistration)
            assertNull(fixture.vault.roleFailures(fixture.active).hostStop)
            assertEquals(1, fixture.ownedRequests.size)
            assertEquals(1, fixture.helloRoles.count { it == "host" })
        }
    }

    @Test fun 注册响应返回时Client暂锁则解锁后只提交原Host凭据() = runBlocking {
        assertIssuedHostCredentialSurvivesLock(lockVault = false)
    }

    @Test fun 注册响应返回时凭据库暂锁则解锁后只提交原Host凭据() = runBlocking {
        assertIssuedHostCredentialSurvivesLock(lockVault = true)
    }

    private suspend fun assertIssuedHostCredentialSurvivesLock(lockVault: Boolean) {
        Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val lockedKey = if (lockVault) "credential-vault"
                else RemoteIdentityScope(fixture.origin, "owner", RemoteRole.CLIENT).storageKey
            fixture.ownedRoleEntered = entered
            fixture.ownedRoleRelease = release
            fixture.rejectOwnedRole = false
            assertEquals(fixture.active, fixture.runtime.restore())
            try {
                assertTrue(withContext(Dispatchers.IO) { entered.await(3, TimeUnit.SECONDS) })
                fixture.protector.lock(lockedKey)
                release.countDown()
                await { fixture.runtime.hostFailure.value?.code == "REMOTE_IDENTITY_LOCKED" }
                if (!lockVault) {
                    assertNull(fixture.vault.roleFailures(fixture.active).hostStop)
                    assertNull(fixture.hostCredential())
                }
                assertFalse("暂锁期间不能启动 Host", "host" in fixture.helloRoles)
            } finally {
                release.countDown()
                fixture.protector.unlock(lockedKey)
            }
            await { fixture.hostCredential() != null && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE }
            assertEquals(fixture.active, fixture.vault.activeAccount())
            assertNull(fixture.vault.roleFailures(fixture.active).hostStop)
            assertEquals(fixture.hostTokens, fixture.hostCredential()!!.tokens)
            assertEquals(1, fixture.ownedRequests.size)
        }
    }

    @Test fun 补注册响应200读到一半断开按网络故障重试且下次恢复上线() = runBlocking {
        Fixture(hostRegistrationError = "RATE_LIMITED").use { fixture ->
            fixture.rejectOwnedRole = false
            fixture.disconnectOwnedRoleBody = true

            assertEquals(fixture.active, fixture.runtime.restore())
            await { fixture.registrationFailures.get() >= 1 && fixture.runtime.hostFailure.value?.code == "CONNECTION_FAILED" }
            val afterDisconnect = fixture.vault.roleFailures(fixture.active)
            assertNull("HTTP 200 响应体中断不得写死为 Host 停止终态", afterDisconnect.hostStop)
            assertEquals("RATE_LIMITED", afterDisconnect.hostRegistration)
            assertNull(fixture.hostCredential())
            assertFalse("host" in fixture.helloRoles)

            fixture.disconnectOwnedRoleBody = false
            fixture.runtime.refreshControlConnection()

            await { fixture.hostCredential() != null && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE && "host" in fixture.helloRoles }
            assertEquals(fixture.hostTokens, fixture.hostCredential()!!.tokens)
            assertNull(fixture.vault.roleFailures(fixture.active).hostRegistration)
            assertNull(fixture.vault.roleFailures(fixture.active).hostStop)
            assertTrue(fixture.ownedRequests.size >= 2)
            assertEquals(1, fixture.helloRoles.count { it == "host" })
        }
    }

    @Test fun 首次登录Host注册响应200读到一半断开进入补偿重试并最终上线() = runBlocking {
        Fixture().use { fixture ->
            fixture.disconnectHostRegisterBody = true
            fixture.rejectOwnedRole = false

            val login = fixture.runtime.login(fixture.origin, "owner", "password")
            assertEquals(RemoteRoleRegistrationState.REGISTERED, login.client.state)
            assertEquals(RemoteRoleRegistrationState.FAILED, login.host.state)
            assertEquals("CONNECTION_FAILED", login.host.errorCode)

            await { fixture.hostCredential() != null && fixture.runtime.hostState.value == RemoteHostConnectionState.ONLINE && "host" in fixture.helloRoles }
            val current = fixture.vault.activeAccount()!!
            assertEquals(fixture.hostTokens, fixture.hostCredential()!!.tokens)
            assertNull(fixture.vault.roleFailures(current).hostRegistration)
            assertNull(fixture.vault.roleFailures(current).hostStop)
            assertEquals(1, fixture.ownedRequests.size)
            assertEquals(1, fixture.helloRoles.count { it == "host" })
        }
    }

    private suspend fun await(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) delay(10)
        }
    }
}
