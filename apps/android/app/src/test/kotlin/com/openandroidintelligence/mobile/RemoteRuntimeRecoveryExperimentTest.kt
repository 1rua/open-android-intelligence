package com.openandroidintelligence.mobile

import android.app.Application
import android.net.ConnectivityManager
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.remote.network.RemoteHostDevice
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimeRecoveryExperimentTest : RemoteRuntimeRedesignTestSupport() {
    private val clock = RecoveryClock()
    private val directory = MutableStateFlow<List<RemoteHostDevice>>(emptyList())
    private var directoryOffline = false
    private val forcedControlAttempts = AtomicInteger()

    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val hosts = directory
        override suspend fun listHosts(): List<RemoteHostDevice> {
            if (directoryOffline) throw java.io.IOException("private-directory-error")
            return directory.value.ifEmpty { connection.listHosts() }
        }
        override fun forceClientControlReconnect() {
            forcedControlAttempts.incrementAndGet()
        }
    }

    override fun reconnectRandomSample(): Double = 0.5

    override suspend fun awaitRuntimeDelay(millis: Long) = clock.awaitBackoff(millis)

    @Test
    fun `实验 E 记录一次意外终止后的正常恢复`() = measure("单次正常恢复") { probe ->
        listOf(recover(probe, disconnect(probe)))
    }

    @Test
    fun `实验 E 测量短暂恢复后再次关闭的重连间隔`() = measure("短暂恢复后再次关闭") { probe ->
        buildList {
            add(recover(probe, disconnect(probe)))
            for (onlineMillis in listOf(500L, 1_000L, 1_500L, 2_000L, 2_500L)) {
                clock.advanceTo(last().restoredAt + onlineMillis)
                add(recover(probe, disconnect(probe)))
            }
        }
    }

    @Test
    fun `实验 E 测量退避期间的同时唤醒`() = measure("退避期间同时唤醒") { probe ->
        listOf(recoverWithWakeups(probe, whileConnecting = false))
    }

    @Test
    fun `后台建连期间默认网络改变仍重建连接`() =
        measure("后台建连期间默认网络切换", verify = { assertEquals(2, it.connectTimes.value.size) }) { probe ->
            val callback = seedDefaultNetwork()
            val closed = disconnect(probe)
            startBackgroundConnect(probe, closed)
            callback.onAvailable(ShadowNetwork.newInstance(202))
            probe.connectTimes.awaitEntry(closed.connectIndex + 1)
            listOf(finishRecovery(probe, closed))
        }

    @Test
    fun `后台建连期间同一路由网络目录和前台同时刷新只建连一次`() =
        measure("后台建连期间同一路由同时刷新", verify = { assertEquals(1, it.connectTimes.value.size) }) { probe ->
            listOf(recoverWithWakeups(probe, whileConnecting = true, routeChanged = false))
        }

    @Test
    fun `手动强刷仍接管正在建连的后台恢复`() =
        measure("后台建连期间手动强刷", verify = { assertEquals(1, forcedControlAttempts.get()) }) { probe ->
            val closed = disconnect(probe)
            startBackgroundConnect(probe, closed)
            val forced = runtime.forceRefreshActiveConnection()
            probe.connectTimes.awaitEntry(closed.connectIndex + 1)
            listOf(finishRecovery(probe, closed)).also { forced.finish() }
        }

    @Test
    fun `失效控制通道阻止建连时手动重试重开控制并恢复当前会话`(): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        connection.connectHook = {
            if (forcedControlAttempts.get() == 0) throw RemoteRpcException("CLIENT_CLOSED")
        }
        try {
            runtime.reconnectInPlace().finish()
            assertEquals(1, forcedControlAttempts.get())
            assertSame(workbench, runtime.controller.value)
            assertTrue(workbench.state.value.isOnline)
            val restored = connection.channel(PRIMARY)
            assertNotEquals(old.scope, restored.scope)
            restored.awaitSelectedCodexStream()
        } finally {
            connection.connectHook = {}
        }
    }

    @Test
    fun `仍显示在线但通道失效时刷新列表恢复原会话`(): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY).also { it.awaitSelectedCodexStream() }
        workbench.editDraft("通道失效前的草稿")
        // 模拟屏幕唤醒后尚未收到关闭通知，旧请求已经不能送达。
        old.close()
        assertActive(PRIMARY, "codex")

        runtime.refreshActiveConversations().finish()

        val restored = connection.channel(PRIMARY)
        assertNotEquals(old.scope, restored.scope)
        assertSame(workbench, runtime.controller.value)
        assertTrue(workbench.state.value.isOnline)
        assertEquals(local(CODEX_SESSION), workbench.state.value.activeThreadId)
        assertEquals("通道失效前的草稿", workbench.state.value.draft)
        restored.awaitSelectedCodexStream()
    }

    @Test
    fun `手动重连关闭旧通道遇到可处理异常时继续恢复`(): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY).also { it.awaitSelectedCodexStream() }
        connection.closeHook = { if (it === old) throw java.io.IOException("LOCAL_CLOSE_FAILED") }
        try {
            runtime.reconnectInPlace().finish()
            assertActive(PRIMARY, "codex")
            assertSame(workbench, runtime.controller.value)
            assertTrue(workbench.state.value.isOnline)
            val restored = connection.channel(PRIMARY)
            assertNotEquals(old.scope, restored.scope)
            restored.awaitSelectedCodexStream()
        } finally {
            connection.closeHook = {}
        }
    }

    @Test
    fun `重连挂载附件失败后释放候选连接并保留原工作台供下次重试`(): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY).also { it.awaitSelectedCodexStream() }
        workbench.editDraft("待恢复的草稿")
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        keyCreationHook = {
            if (connection.channel(PRIMARY) !== old) throw java.security.ProviderException("LOCAL_ATTACHMENT_KEY_FAILED")
        }
        try {
            runtime.reconnectInPlace().finish()
            val failed = connection.channel(PRIMARY)
            assertNotEquals(old.scope, failed.scope)
            assertTrue("挂载失败的候选数据通道必须退役", failed.closed)
            assertEquals(AgentConnectionPhase.OFFLINE, runtime.agentConnection.value.phase)
            assertEquals("LOCAL_ATTACHMENT_KEY_FAILED", runtime.agentConnection.value.errorCode)
            assertTrue(!workbench.state.value.isOnline)
            assertSame(workbench, runtime.controller.value)
            assertEquals("待恢复的草稿", workbench.state.value.draft)
        } finally {
            keyCreationHook = {}
        }
        runtime.reconnectInPlace().finish()
        assertActive(PRIMARY, "codex")
        assertSame(workbench, runtime.controller.value)
        assertEquals("待恢复的草稿", workbench.state.value.draft)
        connection.channel(PRIMARY).awaitSelectedCodexStream()
    }

    @Test
    fun `手动强刷清理通道取消时不重启控制面`() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val old = connection.channel(PRIMARY).also { it.awaitSelectedCodexStream() }
        connection.closeHook = { if (it === old) throw CancellationException("通道清理被取消") }
        try {
            val forced = runtime.forceRefreshActiveConnection()
            forced.finish()
            assertTrue(forced.isCancelled)
            assertEquals(0, forcedControlAttempts.get())
        } finally {
            connection.closeHook = {}
        }
    }

    @Test
    fun 目录刷新暂时不可达时记录脱敏结果并恢复原工作区() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        val initial = requireNotNull(runtime.controller.value)
        val previous = GatewayLog.sink
        val events = java.util.concurrent.ConcurrentLinkedQueue<String>()
        GatewayLog.sink = { tag, line -> if (tag == "OaiConnection") events.add(line) }
        try {
            directoryOffline = true
            runtime.reconnectInPlace().finish()
            assertSame(initial, runtime.controller.value)
            assertTrue(initial.state.value.isOnline)
            assertTrue(events.none { it.contains("private-directory-error") })
            assertTrue(events.any { JSONObject(it).optString("type") == "WORKBENCH_DIRECTORY_REFRESH" })
        } finally {
            directoryOffline = false
            GatewayLog.sink = previous
        }
    }

    private fun measure(
        name: String,
        verify: (RecoveryProbe) -> Unit = {},
        experiment: suspend (RecoveryProbe) -> List<RecoveredCycle>,
    ): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary(backend = "codex", session = CODEX_SESSION)
        connection.channel(PRIMARY).awaitSelectedCodexStream()
        val workbench = requireNotNull(runtime.controller.value)
        clock.advanceTo(30_000)
        val probe = RecoveryProbe(clock, workbench)
        val previousSink = GatewayLog.sink
        GatewayLog.sink = probe::record
        connection.connectHook = { probe.connect() }
        try {
            val cycles = experiment(probe)
            val current = connection.channel(PRIMARY)
            clock.advanceTo(clock.now + 5_000)
            assertTrue(probe.workbench.state.value.isOnline)
            assertSame(current, connection.channel(PRIMARY))
            probe.report(name, cycles)
            verify(probe)
        } finally {
            connection.connectHook = {}
            GatewayLog.sink = previousSink
        }
    }

    private suspend fun disconnect(probe: RecoveryProbe): ClosedCycle {
        probe.holdConnections()
        val old = connection.channel(PRIMARY)
        val closureTime = clock.now
        val connectIndex = probe.connectTimes.value.size
        val waitIndex = clock.backoffs.value.size
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        val backoff = clock.backoffs.awaitEntry(waitIndex)
        return ClosedCycle(closureTime, old.scope.generation, backoff, connectIndex)
    }

    private suspend fun recover(probe: RecoveryProbe, cycle: ClosedCycle): RecoveredCycle {
        clock.advanceTo(cycle.backoff.deadline)
        return finishRecovery(probe, cycle)
    }

    private suspend fun finishRecovery(probe: RecoveryProbe, cycle: ClosedCycle): RecoveredCycle {
        val started = probe.connectTimes.awaitEntry(cycle.connectIndex)
        clock.advanceTo(started + CONNECT_MILLIS)
        probe.releaseConnections()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeTransport == RemoteTransportRoute.LAN }
        assertSame(probe.workbench, runtime.controller.value)
        withTimeout(TEST_TIMEOUT) {
            probe.workbench.state.first { it.isOnline && it.activeThreadId == local(CODEX_SESSION) }
        }
        val new = connection.channel(PRIMARY)
        assertNotEquals(cycle.generation, new.scope.generation)
        new.awaitSelectedCodexStream()
        val restored = probe.awaitRestored(new.scope.generation)
        return RecoveredCycle(cycle.closedAt, restored.at, restored.generation)
    }

    private suspend fun FakeChannel.awaitSelectedCodexStream() =
        awaitStream("codex.app") { it.args.text("threadId") == CODEX_SESSION }

    private suspend fun recoverWithWakeups(
        probe: RecoveryProbe,
        whileConnecting: Boolean,
        routeChanged: Boolean = true,
    ): RecoveredCycle {
        val callback = seedDefaultNetwork()
        runtime.onAppBackgrounded()
        publishPrimaryPresence(online = false)
        val closed = disconnect(probe)
        if (whileConnecting) {
            startBackgroundConnect(probe, closed)
        } else {
            clock.advanceTo(closed.closedAt + closed.backoff.duration / 2)
        }
        wakeTogether {
            if (routeChanged) callback.onAvailable(ShadowNetwork.newInstance(202)) else runtime.onNetworkAvailable()
        }
        return finishRecovery(probe, closed)
    }

    private suspend fun startBackgroundConnect(probe: RecoveryProbe, closed: ClosedCycle) {
        clock.advanceTo(closed.backoff.deadline)
        probe.connectTimes.awaitEntry(closed.connectIndex)
    }

    private fun seedDefaultNetwork(): ConnectivityManager.NetworkCallback =
        registerNetworkCallback().also { it.onAvailable(ShadowNetwork.newInstance(201)) }

    private fun registerNetworkCallback(): ConnectivityManager.NetworkCallback {
        GatewayNetworkMonitor(
            context = context,
            onAvailable = { runtime.onNetworkAvailable() },
            onLost = { runtime.onNetworkLost() },
            onRouteChanged = { runtime.onNetworkAvailable(routeChanged = true) },
        ).start()
        return shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
    }

    private suspend fun wakeTogether(networkRefresh: () -> Unit): Unit = coroutineScope {
        val ready = CompletableDeferred<Unit>()
        launch(Dispatchers.Default) {
            ready.await()
            networkRefresh()
        }
        launch(Dispatchers.Default) {
            ready.await()
            publishPrimaryPresence(online = true)
        }
        launch {
            ready.await()
            runtime.onAppForegrounded()
        }
        ready.complete(Unit)
    }

    private suspend fun publishPrimaryPresence(online: Boolean) {
        directory.value = connection.listHosts().map { host ->
            if (host.deviceId == PRIMARY) host.copy(online = online) else host
        }
        awaitAgent { state -> state.hosts.any { it.deviceId == PRIMARY && it.online == online } }
    }
}

private const val CONNECT_MILLIS = 100L

private data class ClosedCycle(
    val closedAt: Long,
    val generation: Long,
    val backoff: Backoff,
    val connectIndex: Int,
)

private data class RecoveredCycle(val closedAt: Long, val restoredAt: Long, val generation: Long)

private data class Backoff(val startedAt: Long, val duration: Long) {
    val deadline get() = startedAt + duration
}

/** 用公开状态等待工作台完成真实磁盘操作，只推进注入的重连时间。 */
private class RecoveryClock {
    private val time = MutableStateFlow(0L)
    val backoffs = MutableStateFlow<List<Backoff>>(emptyList())
    val now get() = time.value

    fun advanceTo(target: Long) {
        require(target >= now)
        time.value = target
    }

    suspend fun awaitBackoff(millis: Long) {
        val backoff = Backoff(now, millis)
        backoffs.update { it + backoff }
        awaitUntil(backoff.deadline)
    }

    suspend fun awaitUntil(deadline: Long) {
        time.first { it >= deadline }
    }
}

private data class RecoveryEvent(
    val at: Long,
    val sequence: Long,
    val started: Boolean,
    val attempt: Long,
    val generation: Long,
    val reason: String,
    val result: String,
)

private class RecoveryProbe(private val clock: RecoveryClock, val workbench: WorkbenchController) {
    private val events = MutableStateFlow<List<RecoveryEvent>>(emptyList())
    private val activeConnects = AtomicInteger()
    private val maxConnects = AtomicInteger()
    private val connectionReleased = MutableStateFlow(false)
    val connectTimes = MutableStateFlow<List<Long>>(emptyList())

    suspend fun connect() {
        val started = clock.now
        val active = activeConnects.incrementAndGet()
        maxConnects.updateAndGet { maxOf(it, active) }
        try {
            connectTimes.update { it + started }
            connectionReleased.first { it }
        } finally {
            activeConnects.decrementAndGet()
        }
    }

    fun holdConnections() {
        connectionReleased.value = false
    }

    fun releaseConnections() {
        connectionReleased.value = true
    }

    fun record(tag: String, body: String) {
        if (tag != "OaiConnection") return
        val json = JSONObject(body)
        val type = json.getString("type")
        if (type != "WORKBENCH_RECONNECT_TRIGGERED" && type != "WORKBENCH_RECONNECT_FINISHED") return
        val event = RecoveryEvent(
            clock.now, json.getLong("sequence"), type == "WORKBENCH_RECONNECT_TRIGGERED", json.getLong("attempt"),
            json.getLong("generation"), json.getString("reason"), json.getString("result"),
        )
        events.update { it + event }
    }

    suspend fun awaitRestored(generation: Long): RecoveryEvent = withTimeout(TEST_TIMEOUT) {
        fun restored(event: RecoveryEvent) = event.generation == generation && event.result == "RESTORED"
        events.first { it.any(::restored) }.first(::restored)
    }

    fun report(name: String, cycles: List<RecoveredCycle>) {
        val traces = events.value.sortedBy { it.sequence }
        val firstClosed = cycles.first().closedAt
        val attempts = traces.filter { it.started }
        val results = traces.filterNot { it.started }.map { it.result }
        val online = cycles.zipWithNext { current, next -> next.closedAt - current.restoredAt }
        val recovery = cycles.map { it.restoredAt - it.closedAt }
        println("OAI_EXPERIMENT_E $name 中断=${cycles.map { it.closedAt - firstClosed }} " +
            "退避请求=${clock.backoffs.value.map { it.duration }} 建连=${connectTimes.value.map { it - firstClosed }} " +
            "恢复用时=$recovery 中断前在线=$online 代际=${cycles.map { it.generation }} " +
            "尝试次数=${attempts.size} 来源=${attempts.map { it.reason }} 结果=$results " +
            "建连并发峰值=${maxConnects.get()} 恢复并发峰值=${peakAttempts(traces)}")
    }

    private fun peakAttempts(traces: List<RecoveryEvent>): Int {
        val active = mutableSetOf<Long>()
        var peak = 0
        for (event in traces) {
            if (event.started) active.add(event.attempt) else active.remove(event.attempt)
            peak = maxOf(peak, active.size)
        }
        return peak
    }
}

private suspend fun <T> StateFlow<List<T>>.awaitEntry(index: Int): T =
    withTimeout(TEST_TIMEOUT) { first { it.size > index }[index] }
