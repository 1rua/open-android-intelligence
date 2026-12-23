package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityLockedException
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.runtime.*
import java.nio.file.Files
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class RemoteClientControlStandbyTest {
    @Test fun 客户端登记被拒绝时不能激活账号() = runBlocking {
        Fixture().use { fixture ->
            fixture.rejectClientRegistration = true
            val result = fixture.login()
            assertEquals(RemoteRoleRegistrationState.FAILED, result.client.state)
            assertEquals("RATE_LIMITED", result.client.errorCode)
            assertNull(fixture.runtime.account.value)
            fixture.restartAccountProcess()
            assertNull(fixture.runtime.restoreForStandby())
            assertTrue(fixture.helloFrames.isEmpty())
        }
    }

    @Test fun 冷启动时已登记Client的密钥解锁后恢复握手(): Unit = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            fixture.lockClientKey(true)
            fixture.restartAccountProcess()
            assertEquals(1, fixture.hellosFor("client").size)
            assertTrue("临时锁定密钥不能丢失原待命许可", fixture.runtime.hostStandbyEnabled.value)
            assertFalse(fixture.runtime.standbyActive.value)
            assertTrue(runCatching { fixture.runtime.restoreForStandby() }.exceptionOrNull() is RemoteIdentityLockedException)
            fixture.lockClientKey(false)
            fixture.runtime.refreshControlConnection()
            fixture.runtime.restore()
            await("Client 解锁后未恢复握手", { "clientFailure=${fixture.runtime.clientFailureSnapshot.value?.code}" }) {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.hellosFor("client").size == 2
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
            assertTrue(fixture.runtime.hostStandbyEnabled.value)
            assertEquals(active, fixture.runtime.restoreForStandby())
            assertTrue(fixture.runtime.standbyActive.value)
            assertEquals(2, fixture.hellosFor("client").size)
            assertTrue(fixture.hellosFor("host").isEmpty())
            assertEquals(1, fixture.registrations.size)
            assertTrue(fixture.refreshRequests.isEmpty())
        }
    }

    @Test fun 旧版残留凭据伴随登记拒绝时不得绕过终态检查() = runBlocking {
        val storage = Files.createTempDirectory("legacy-role-registration-failure")
        Fixture(credentialsDirectory = storage).use { fixture ->
            fixture.heartbeatIntervalMs = 60_000
            fixture.login()
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            val active = requireNotNull(fixture.runtime.account.value)
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            val scope = RemoteIdentityScope(active.origin, active.accountId, RemoteRole.CLIENT)
            val storedCredential = requireNotNull(fixture.vault.read(scope.storageKey))
            fixture.restartAccountProcess(restore = false)
            // 旧版激活时未清除登记被拒角色的旧票。通过真实持久化入口复现这类存量数据。
            val rejected = fixture.vault.activate(active.origin, active.accountId, active.epoch,
                clientRegistrationError = "DEVICE_REVOKED")
            fixture.vault.writeAtomic(scope.storageKey, storedCredential)
            val terminal = storage.resolve("remote-role-terminal.bin")
            Files.writeString(terminal, "{\"v\":2}")

            assertEquals(rejected, fixture.runtime.restore())
            assertEquals("REMOTE_CREDENTIAL_PERSISTENCE_FAILED", fixture.runtime.clientFailureSnapshot.value?.code)
            assertNull(fixture.runtime.restoreForStandby())
            assertFalse(fixture.runtime.hostStandbyEnabled.value)
            assertEquals(1, fixture.hellosFor("client").size)

            // 临时无法读取终态时也须遵守加密主信封中已经存在的明确拒绝。
            Files.move(terminal, storage.resolve("damaged-terminal"))
            Files.createDirectory(terminal)
            fixture.restartAccountProcess(restore = false)
            assertEquals(rejected, fixture.runtime.restore())
            assertEquals("DEVICE_REVOKED", fixture.runtime.clientFailureSnapshot.value?.code)
            assertNull(fixture.runtime.restoreForStandby())
            assertFalse(fixture.runtime.standbyActive.value)
            assertEquals(1, fixture.hellosFor("client").size)
        }
    }

    @Test fun 服务重建使用已有客户端且回到前台不新建连接() = runBlocking {
        Fixture().use { fixture ->
            fixture.login()
            val active = requireNotNull(fixture.runtime.account.value)
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            assertTrue(fixture.runtime.setHostStandbyEnabled(active, true))
            fixture.restartAccountProcess(restore = false)
            assertTrue(fixture.runtime.canRestoreHostStandby())
            assertEquals(active, fixture.runtime.restoreForStandby())
            await { fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED }
            assertTrue(fixture.runtime.standbyActive.value)
            assertEquals(active, fixture.runtime.restore())
            assertEquals(2, fixture.hellosFor("client").size)
            assertTrue(fixture.hellosFor("host").isEmpty())
            fixture.runtime.stopHostStandby()
            assertFalse(fixture.runtime.standbyActive.value)
            assertTrue(fixture.runtime.hostStandbyEnabled.value)
        }
    }
}
