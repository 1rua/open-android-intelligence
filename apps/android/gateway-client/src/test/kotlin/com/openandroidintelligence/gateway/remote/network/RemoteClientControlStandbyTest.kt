package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.runtime.*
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
            fixture.lockClientKey(true)
            fixture.restartAccountProcess()
            assertEquals(1, fixture.hellosFor("client").size)
            fixture.lockClientKey(false)
            fixture.runtime.refreshControlConnection()
            fixture.runtime.restore()
            await("Client 解锁后未恢复握手", { "clientFailure=${fixture.runtime.clientFailureSnapshot.value?.code}" }) {
                fixture.runtime.state.value == RemoteAccountConnectionState.CONNECTED && fixture.hellosFor("client").size == 2
            }
            assertNull(fixture.runtime.clientFailureSnapshot.value)
            assertTrue(fixture.hellosFor("host").isEmpty())
            assertEquals(1, fixture.registrations.size)
            assertTrue(fixture.refreshRequests.isEmpty())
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
