package com.openandroidintelligence.mobile

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.SystemClock
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.model.StreamHealth
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteNetworkContinuityTest : RemoteRuntimeRedesignTestSupport() {
    private val now = MutableStateFlow(0L)

    override suspend fun awaitRuntimeDelay(millis: Long) {
        val deadline = now.value + millis
        now.first { it >= deadline }
    }

    private suspend fun connected(): ConnectivityManager.NetworkCallback {
        runtime.onAppForegrounded()
        openPrimary("codex", CODEX_SESSION)
        runtime.monitorDefaultNetwork().start()
        return shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
    }

    @Test
    fun 漫游期间原会话仍可回应时保持连接和订阅() = runBlocking {
        val callback = connected()
        val workbench = runtime.controller.value
        val start = connection.channel(PRIMARY)
        var wifi = ShadowNetwork.newInstance(100)
        callback.onAvailable(wifi)
        val batches = listOf(15L, 70L, 100L, 200L, 350L, 500L, 750L, 990L)
        var replacements = 0
        batches.forEachIndexed { i, gap ->
            val old = connection.channel(PRIMARY)
            callback.onLost(wifi)
            now.value += gap
            wifi = ShadowNetwork.newInstance(101 + i)
            callback.onAvailable(wifi)
            now.value += 2_000L
            awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
            if (old.closed) replacements++
        }
        assertEquals("漫游 ${batches.size} 次误拆数", 0, replacements)
        assertSame(workbench, runtime.controller.value)
        assertSame(start, connection.channel(PRIMARY))
        assertFalse(start.closed)
        assertEquals(RemoteTransportRoute.LAN, runtime.agentConnection.value.activeTransport)
    }

    @Test
    fun 同电脑切换工作区交接时路由变化先检查共享连接() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        runtime.monitorDefaultNetwork().start()
        val callback = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(344)
        callback.onAvailable(wifi)
        val shared = connection.channel(PRIMARY)
        val destination = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == "two" }
        // 旧会话观察结束、新会话尚未发布的瞬间，系统切走默认网络。
        var observed = false
        var scheduledLoss = false
        requireNotNull(runtime.workObserver).invokeOnCompletion {
            observed = true
            callback.onLost(wifi)
            scheduledLoss = runtime.hasPendingNetworkLoss()
            now.value += 1_200
        }
        runtime.selectWorkspace(destination).finish()
        now.value += 1_200
        assertTrue(observed)
        assertFalse("交接时应先确认连接，不能立即给共享连接排队断网清理", scheduledLoss)
        assertFalse("本机网络变化不应拆掉仍能应答的原通道", shared.closed)
        assertSame(shared, connection.channel(PRIMARY))
        assertEquals(destination.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
    }

    @Test
    fun 确认断网期间同一电脑更换工作区时仍须退役失效通道() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        runtime.monitorDefaultNetwork().start()
        val callback = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(345)
        callback.onAvailable(wifi)
        val shared = connection.channel(PRIMARY)
        val destination = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == "two" }
        callback.onLost(wifi)
        runtime.selectWorkspace(destination).finish()
        assertSame(shared, connection.channel(PRIMARY))
        assertEquals(destination.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
        shared.close()
        now.value += 1_100
        assertFalse("新工作区复用的已断通道不能保持在线", requireNotNull(runtime.controller.value).state.value.isOnline)
        callback.onAvailable(ShadowNetwork.newInstance(346))
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertNotSame(shared, connection.channel(PRIMARY))
        assertEquals(destination.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
    }

    @Test
    fun 确认断网期间先收到通道关闭时不得继续按有网重试() = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(347)
        callback.onAvailable(wifi)
        val original = connection.channel(PRIMARY)
        callback.onLost(wifi)
        connection.emitClosure(original)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertTrue(original.closed)
        now.value += 1_000
        runtime.onAppForegrounded()
        assertSame("默认网络仍丢失时，退回前台不能误唤起建连", original, connection.channel(PRIMARY))
        callback.onAvailable(ShadowNetwork.newInstance(348))
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertNotSame(original, connection.channel(PRIMARY))
    }

    @Test
    fun 确认窗内已换成新通道时丢弃旧连接的探测失败() = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(349)
        callback.onAvailable(wifi)
        val old = connection.channel(PRIMARY)
        callback.onLost(wifi)
        runtime.reconnectInPlace().finish()
        val fresh = connection.channel(PRIMARY)
        assertNotSame(old, fresh)
        now.value += 1_100
        assertFalse(fresh.closed)
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
        assertActive(PRIMARY, "codex")
    }

    @Test
    fun 已确认离线后系统再次报断网时保留当前错误和失联起点() = runBlocking {
        connected()
        val old = connection.channel(PRIMARY)
        connection.emitClosure(old)
        val offline = awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertEquals("TRANSPORT_CLOSED", offline.errorCode)
        runtime.onNetworkLost()
        // 已排队的后台重试也要尊重断网状态。
        now.value += 30_000
        assertSame(old, connection.channel(PRIMARY))
        val after = runtime.agentConnection.value
        assertEquals(AgentConnectionPhase.OFFLINE, after.phase)
        assertEquals(offline.errorCode, after.errorCode)
        assertEquals(offline.dataLossStartedAtMs, after.dataLossStartedAtMs)
    }

    @Test
    fun 默认路由变更且原连接失效只需恢复一次() = runBlocking {
        val callback = connected()
        val first = ShadowNetwork.newInstance(100)
        val next = ShadowNetwork.newInstance(101)
        val workbench = runtime.controller.value
        val old = connection.channel(PRIMARY)
        callback.onAvailable(first)
        old.close()
        callback.onAvailable(next)
        callback.onLost(first)
        now.value += 5_000L
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        val fresh = connection.channel(PRIMARY)
        assertNotSame(old, fresh)
        assertEquals(old.scope.generation + 1, fresh.scope.generation)
        assertSame(workbench, runtime.controller.value)
        assertTrue(requireNotNull(workbench).state.value.isOnline)
    }

    @Test
    fun 聊天通知服务到期时仍在前台的会话保持原连接() = runBlocking {
        connected()
        val old = connection.channel(PRIMARY)
        val workbench = requireNotNull(runtime.controller.value)
        runtime.onBackgroundSessionStopped()
        runtime.onAppForegrounded()
        assertTrue(workbench.state.value.isOnline)
        assertFalse(old.closed)
        assertSame(old, connection.channel(PRIMARY))
        assertActive(PRIMARY, "codex")
    }

    @Test
    fun 默认网络丢失超过一秒但原局域网仍应答时保留会话() = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(119)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        callback.onAvailable(wifi)
        callback.onLost(wifi)
        now.value += 1_100L
        assertFalse("局域网仍然可达，不能按默认网络超时拆线", old.closed)
        assertTrue(workbench.state.value.isOnline)
        assertFalse(workbench.state.value.localSendRecoveryActive)
        assertSame(old, connection.channel(PRIMARY))
        assertActive(PRIMARY, "codex")
    }

    @Test
    fun 手动刷新确认失效时五秒从首次只读探测开始() = runBlocking {
        connected()
        val channel = connection.channel(PRIMARY)
        val start = SystemClock.elapsedRealtime()
        channel.onDescribe = { ShadowSystemClock.advanceBy(Duration.ofMillis(it)) }
        channel.describeFailure = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        connection.connectHook = { throw RemoteRpcException("HOST_OFFLINE") }
        runtime.refreshActiveConversations().finish()
        assertTrue(channel.closed)
        val offline = runtime.agentConnection.value
        assertEquals(AgentConnectionPhase.OFFLINE, offline.phase)
        assertEquals(start, offline.dataLossStartedAtMs)
        assertEquals("CONNECTION_FAILED", offline.dataLossReason)
    }

    @Test
    fun 网络确认耗时计入首次断线的五秒静默期(): Unit = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(120)
        callback.onAvailable(wifi)
        val started = SystemClock.elapsedRealtime()
        callback.onLost(wifi)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        connection.channel(PRIMARY).close()
        now.value += 1_000L
        val offline = awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertEquals(started, offline.dataLossStartedAtMs)
    }

    @Test
    fun 丢失后没有恢复则确认断网且新网络不等后台退避() = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(121)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        callback.onAvailable(wifi)
        callback.onLost(wifi)
        assertTrue(workbench.state.value.localSendRecoveryActive)
        now.value += 999
        assertFalse(old.closed)
        // 同时中断真实的数据通道，避免仅凭系统网络回调推断局域网也失效。
        old.close()
        now.value += 1
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertTrue(old.closed)
        callback.onAvailable(ShadowNetwork.newInstance(131))
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertTrue(workbench.state.value.isOnline)
        assertFalse(workbench.state.value.localSendRecoveryActive)
        assertNotSame(old, connection.channel(PRIMARY))
    }

    @Test
    fun 前台原通道意外终止进入短时恢复() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary("codex", CODEX_SESSION)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertTrue(workbench.state.value.localSendRecoveryActive)
        val state = runtime.agentConnection.value
        val workspace = runtime.workspaceContext.value
        val weak = rememberWorkbenchBannerState(state, workspace, Loadable.Idle, false, workbench.state.value.localSendRecoveryActive)
        assertFalse(weak.offlineBannerVisible)
        assertEquals(null, weak.bannerError)
        assertEquals(StreamHealth.FAILED, weak.connectionHealth)
        assertFalse(weak.showConnectionStatus)
        val elapsed = rememberWorkbenchBannerState(state, workspace, Loadable.Idle, false, false)
        assertTrue(elapsed.offlineBannerVisible)
        assertTrue(elapsed.showConnectionStatus)
        assertEquals(StreamHealth.FAILED, elapsed.connectionHealth)
        runtime.onNetworkAvailable()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertFalse(workbench.state.value.localSendRecoveryActive)
        assertTrue(workbench.state.value.isOnline)
    }

    @Test
    fun 频繁刷新无线网属性不关线也不触发新建连() = runBlocking {
        val callback = connected()
        val wifi = ShadowNetwork.newInstance(125)
        val old = connection.channel(PRIMARY)
        callback.onAvailable(wifi)
        var replacements = 0
        connection.connectHook = { replacements++ }
        repeat(100) { index ->
            callback.onLinkPropertiesChanged(wifi, LinkProperties().apply { interfaceName = "wifi-$index" })
        }
        assertEquals(0, replacements)
        assertFalse(old.closed)
        assertSame(old, connection.channel(PRIMARY))
        assertFalse(requireNotNull(runtime.controller.value).state.value.localSendRecoveryActive)
    }
}
