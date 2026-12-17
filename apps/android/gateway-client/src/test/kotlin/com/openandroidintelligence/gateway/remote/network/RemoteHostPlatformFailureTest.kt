package com.openandroidintelligence.gateway.remote.network

import com.openandroidintelligence.gateway.remote.identity.RemoteDeviceId
import com.openandroidintelligence.gateway.remote.identity.RemoteIdentityScope
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
import com.openandroidintelligence.gateway.remote.identity.RemoteRoleCredential
import com.openandroidintelligence.gateway.remote.identity.RemoteStaticIdentityFactory
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.EmptyHostHandler
import com.openandroidintelligence.gateway.remote.network.RemoteClientControlLifecycleTest.Fixture
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostConnectionState
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostControl
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostFailure
import com.openandroidintelligence.gateway.remote.runtime.RemoteHostFailureStage
import com.openandroidintelligence.gateway.remote.runtime.RemoteTerminalPersistence
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteHostPlatformFailureTest {
    @Test fun 系统拒绝取票和建连后按原退避恢复且明确撤权后停止() = runBlocking {
        val clock = TestCoroutineScheduler()
        Fixture(dispatcher = StandardTestDispatcher(clock)).use { fixture ->
            val probe = PlatformProbe(fixture, clock)
            val host = probe.control()
            try {
                host.start()
                clock.runCurrent()
                assertEquals(listOf(RemoteHostFailureStage.CREDENTIAL), probe.failures.map { it.stage })
                clock.advanceTimeBy(1_000)
                clock.runCurrent()
                assertEquals(RemoteHostFailureStage.CONTROL, probe.failures.last().stage)
                clock.advanceTimeBy(1_999)
                clock.runCurrent()
                assertEquals(listOf(0L, 1_000L), probe.attempts)
                assertEquals(List(2) { "CONTROL_CONNECTION_FAILED" }, probe.failures.map { it.code })
                clock.advanceTimeBy(1)
                await { clock.runCurrent(); probe.online }
                assertEquals(listOf(0L, 1_000L, 3_000L), probe.attempts)
                fixture.hellosFor("host").single().socket.close(4004, "revoked")
                await { clock.runCurrent(); probe.terminal != null }
                assertEquals("DEVICE_REVOKED", probe.terminal?.code)
                clock.advanceTimeBy(60_000)
                clock.runCurrent()
                assertEquals(3, probe.attempts.size)
            } finally {
                host.stop()
                clock.runCurrent()
            }
        }
    }

    private class PlatformProbe(private val fixture: Fixture, private val clock: TestCoroutineScheduler) {
        val attempts = mutableListOf<Long>()
        val failures = mutableListOf<RemoteHostFailure>()
        var online = false
        var terminal: RemoteHostFailure? = null

        fun control() = RemoteHostControl(
            fixture.parent,
            credential = {
                attempts += clock.currentTime
                if (attempts.size == 1) throw SecurityException("private-credential")
                val identity = RemoteStaticIdentityFactory.generate(RemoteDeviceId(UUID.randomUUID().toString()))
                RemoteRoleCredential(identity, RemoteSignalTestFrames.token())
            },
            connect = { credential, closed ->
                if (attempts.size == 2) throw SecurityException("private-platform")
                RemoteSignalService(
                    RuntimeEnvironment.getApplication(), fixture.parent, RemoteServerApi(fixture.origin),
                    RemoteIdentityScope(fixture.origin, "owner", RemoteRole.HOST), credential,
                    {}, { _, _ -> error("不应出现入站候选") }, EmptyHostHandler(), onClosed = closed,
                )
            },
            onTerminal = { failure, _ -> terminal = failure; RemoteTerminalPersistence.PERSISTED },
            publish = { state, failure ->
                online = state == RemoteHostConnectionState.ONLINE
                if (failure != null) failures += failure
            },
            reconnectRandom = { 0.5 },
        )
    }
}
