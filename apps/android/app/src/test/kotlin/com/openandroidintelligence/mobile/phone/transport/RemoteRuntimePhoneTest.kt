package com.openandroidintelligence.mobile.phone.transport

import android.app.Application
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.mobile.RemoteAccountConnection
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.EMPTY_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestSupport
import com.openandroidintelligence.mobile.phone.PhoneActions
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 用真实工作台交接通道，把网络出口挂起以精确观察探测取消与连接复用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimePhoneTest : RemoteRuntimeRedesignTestSupport() {
    private val generation = MutableStateFlow(1L)
    private val standby = MutableStateFlow(false)
    private val failure = MutableStateFlow<RemoteClientFailure?>(null)
    private val probes = Channel<RemoteRpcConnectionScope>(Channel.UNLIMITED)
    private val ended = Channel<RemoteRpcConnectionScope>(Channel.UNLIMITED)

    override fun phoneActions() = PhoneActions(context)
    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val standbyActive = standby
        override val clientControlGeneration = generation
        override val clientFailureSnapshot = failure
    }

    private fun watchProbes() {
        connection.phoneProbe = { channel ->
            probes.send(channel)
            try {
                awaitCancellation()
            } finally {
                ended.trySend(channel)
            }
        }
    }

    private suspend fun next() = withTimeout(TEST_TIMEOUT) { probes.receive() }
    private suspend fun stopped() = withTimeout(TEST_TIMEOUT) { ended.receive() }

    @Test fun 前后台待命和控制代际变化复用聊天通道并在撤权时停止() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        val chat = connection.channel(PRIMARY)
        assertEquals(chat.scope, next())
        standby.value = true
        runtime.onAppBackgrounded()
        generation.value++
        assertEquals(chat.scope, stopped())
        assertEquals(chat.scope, next())
        assertSame(chat, connection.channel(PRIMARY))
        assertFalse(chat.closed)
        failure.value = RemoteClientFailure(requireNotNull(connection.account.value), "DEVICE_REVOKED")
        assertEquals(chat.scope, stopped())
    }

    @Test fun 无会话时允许探测已选电脑且断线自动恢复并隔离过期事件() = runBlocking {
        watchProbes()
        runtime.restoreSessionIfAvailable().finish()
        runtime.inspectAvailableAgents(connection.host(EMPTY_HOST)).finish()
        assertTrue(connection.channel(EMPTY_HOST).closed)
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        assertNull(runtime.controller.value)
        val original = connection.channel(EMPTY_HOST)
        standby.value = true
        assertEquals(original.scope, next())
        connection.emitClosure(original)
        assertEquals(original.scope, stopped())
        val restored = next()
        assertNotEquals(original.scope, restored)
        assertEquals(EMPTY_HOST, restored.hostDeviceId)
        connection.emitClosure(original)
        standby.value = false
        assertEquals(restored, stopped())
        assertNull(runtime.controller.value)
        assertTrue(probes.tryReceive().isFailure)
    }
}
