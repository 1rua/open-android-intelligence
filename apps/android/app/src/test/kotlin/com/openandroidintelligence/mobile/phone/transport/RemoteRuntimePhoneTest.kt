package com.openandroidintelligence.mobile.phone.transport

import android.app.Application
import android.net.ConnectivityManager
import android.os.SystemClock
import com.openandroidintelligence.gateway.remote.auth.RemoteIdentityProtector
import com.openandroidintelligence.gateway.remote.authproduction.RemoteAccountRecords
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.authproduction.RemoteCredentialVault
import com.openandroidintelligence.gateway.remote.protocol.RemoteWireJson
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcConnectionScope
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcFailureOrigin
import com.openandroidintelligence.gateway.remote.runtime.RemoteClientFailure
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.RemoteAccountConnection
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.EMPTY_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TARGET
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.setPhoneStandby
import com.openandroidintelligence.mobile.allowsHistoryPrefetch
import com.openandroidintelligence.mobile.standbyPrefetchChannel
import com.openandroidintelligence.mobile.RemotePrefetchTarget
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestSupport
import com.openandroidintelligence.mobile.phone.PhoneActions
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowSystemClock

/** 用真实工作台交接通道，把网络出口挂起以精确观察探测取消与连接复用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteRuntimePhoneTest : RemoteRuntimeRedesignTestSupport() {
    private val generation = MutableStateFlow(1L)
    private val standby = MutableStateFlow(false)
    private val failure = MutableStateFlow<RemoteClientFailure?>(null)
    private val clientEnabled = MutableStateFlow(true)
    private val probes = Channel<RemoteRpcConnectionScope>(Channel.UNLIMITED)
    private val ended = Channel<RemoteRpcConnectionScope>(Channel.UNLIMITED)

    private val vault by lazy {
        val keys = mutableSetOf<String>()
        val protector = object : RemoteIdentityProtector {
            override fun hasKey(scopeKey: String) = scopeKey in keys
            override fun seal(scopeKey: String, plaintext: ByteArray, associatedData: ByteArray) =
                plaintext.copyOf().also { keys.add(scopeKey) }
            override fun open(scopeKey: String, ciphertext: ByteArray, associatedData: ByteArray) = ciphertext.copyOf()
        }
        RemoteCredentialVault(Files.createTempDirectory("test-remote-phone").toFile(), protector).apply {
            val active = connection.restorableAccount
            check(activate(active.origin, active.accountId, revokeActive()) == active)
        }
    }
    private var singleHost = false
    private var trusted = true

    override fun phoneActions() = PhoneActions(context)
    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val clientWorkEnabled get() = clientEnabled.value
        override fun setClientWorkEnabled(enabled: Boolean) {
            clientEnabled.value = enabled
        }
        override val standbyActive = standby
        override val hostStandbyEnabled = standby
        override fun accountRecords(namespace: String) = RemoteAccountRecords(vault, namespace)
        override fun hasTrustedHost(active: RemoteActiveAccount, hostId: String) = trusted && active == account.value
        override suspend fun setHostStandbyEnabled(account: RemoteActiveAccount, enabled: Boolean): Boolean {
            if (account != connection.account.value) return false
            standby.value = enabled
            return true
        }
        override suspend fun listHosts() =
            if (singleHost) listOf(connection.host(EMPTY_HOST)) else connection.listHosts()
        override val clientControlGeneration = generation
        override val clientFailureSnapshot = failure
    }

    private fun watchProbes() {
        connection.phoneProbe = { channel, _ ->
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

    @Test fun 手机空闲探测声明支持设备发现且不提前发送设备名称() = runBlocking {
        val hello = CompletableDeferred<JsonValue.JObject>()
        connection.phoneProbe = { channel, params ->
            check(channel.hostDeviceId == EMPTY_HOST)
            check(params.text("path") == "/oai/claim")
            val bytes = Base64.getDecoder().decode(params.text("body"))
            hello.complete(requireNotNull(JsonFields.obj(RemoteWireJson.decode(bytes))))
            awaitCancellation()
        }
        runtime.onAppForegrounded()
        runtime.restoreSessionIfAvailable().finish()
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        val request = withTimeout(TEST_TIMEOUT) { hello.await() }
        assertEquals(connection.clientDeviceId, request.text("deviceId"))
        assertEquals(true, JsonFields.bool(request, "discovery"))
        assertNull(JsonFields.field(request, "deviceName"))
        assertFalse(requireNotNull(runtime.remotePhone).hasActiveRequest)
    }

    @Test fun 未启用待命时退后台仍向原电脑交付回执随后停止探测() = runBlocking {
        PhoneScriptInteropTest.Script().use { script ->
            connection.clientDeviceId = java.util.UUID.randomUUID().toString()
            val delivering = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val start = script.command(fields("op" to "start", "action" to "phone.status", "deviceId" to connection.clientDeviceId))
            assertEquals(true, JsonFields.bool(start, "ready"))
            connection.phoneProbe = { channel, params ->
                check(channel.hostDeviceId == EMPTY_HOST)
                if (JsonFields.string(params, "path") == "/oai/result") {
                    delivering.complete(Unit)
                    finish.await()
                }
                script.loopback(channel, params)
            }
            runtime.onAppForegrounded()
            runtime.restoreSessionIfAvailable().finish()
            runtime.discover(connection.host(EMPTY_HOST)).finish()
            withTimeout(TEST_TIMEOUT) { delivering.await() }
            runtime.onAppBackgrounded()
            assertFalse(standby.value)
            assertTrue(clientEnabled.value)
            runtime.onNetworkAvailable(routeChanged = true)
            finish.complete(Unit)
            withTimeout(TEST_TIMEOUT) { clientEnabled.first { !it } }
            val result = script.command(fields("op" to "finish"))
            assertEquals(if (BuildConfig.ALLOW_PHONE_CONTROL) "completed" else "denied", result.text("state"))
            withTimeout(TEST_TIMEOUT) { requireNotNull(runtime.remotePhone).connected.first { it == null } }
            assertNull(runtime.controller.value)
        }
    }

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

    @Test fun 断线后手动恢复聊天时无需再等网络回调就能接收电脑请求() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        val before = next()
        standby.value = true
        runtime.onNetworkLost()
        assertEquals(before, stopped())
        // 同一无线网已经恢复通信能力，系统尚未补发网络可用事件。
        runtime.reconnectInPlace().finish()
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
        runtime.onAppBackgrounded()
        val after = next()
        assertNotEquals(before, after)
        assertEquals(connection.channel(PRIMARY).scope, after)
    }

    @Test fun 无工作区时漫游仍能通信则保持待命且真实断开后按原电脑恢复() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        runtime.restoreSessionIfAvailable().finish()
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        val original = next()
        standby.value = true
        runtime.onAppBackgrounded()
        runtime.monitorDefaultNetwork().start()
        val callback = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
        val first = ShadowNetwork.newInstance(201)
        callback.onAvailable(first)
        callback.onLost(first)
        callback.onAvailable(ShadowNetwork.newInstance(202))
        assertEquals(original, connection.channel(EMPTY_HOST).scope)
        assertFalse(connection.channel(EMPTY_HOST).closed)
        assertTrue(ended.tryReceive().isFailure)
        runtime.onNetworkLost()
        assertEquals(original, stopped())
        runtime.onNetworkAvailable()
        val restored = next()
        assertNotEquals(original, restored)
        assertEquals(EMPTY_HOST, restored.hostDeviceId)
        assertNull(runtime.controller.value)
    }

    @Test fun 后台控制握手成功时即使网络回调遗漏也恢复已选电脑待命() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        runtime.restoreSessionIfAvailable().finish()
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        val before = next()
        standby.value = true
        runtime.onAppBackgrounded()
        runtime.onNetworkLost()
        assertEquals(before, stopped())

        // 已完成新一轮认证握手，系统没有再发送默认网络变更。
        generation.value++
        val restored = next()
        assertNotEquals(before, restored)
        assertEquals(before.hostDeviceId, restored.hostDeviceId)
        assertNull(runtime.controller.value)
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
        assertTrue("恢复探测前旧通道应已关闭", original.closed)
        assertEquals(connection.channel(EMPTY_HOST).scope, restored)
        assertEquals(EMPTY_HOST, restored.hostDeviceId)
        connection.emitClosure(original)
        standby.value = false
        assertEquals(restored, stopped())
        assertNull(runtime.controller.value)
        assertTrue(probes.tryReceive().isFailure)
    }

    @Test fun 手机领取失败时只读确认耗时计入工作台静默期() = runBlocking {
        val fail = CompletableDeferred<Unit>()
        val timeout = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        connection.phoneProbe = { _, _ -> fail.await(); throw timeout }
        runtime.onAppForegrounded()
        openPrimary()
        val original = connection.channel(PRIMARY)
        original.describeFailure = timeout
        original.onDescribe = { ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(it)) }
        val start = SystemClock.elapsedRealtime()
        fail.complete(Unit)
        val offline = awaitAgent { it.dataLossStartedAtMs != null }
        assertEquals(start, offline.dataLossStartedAtMs)
    }

    @Test fun 锁屏时请求与独立探测都超时且未收到关闭事件也能恢复待命(): Unit = runBlocking {
        runtime.restoreSessionIfAvailable().finish()
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        val original = connection.channel(EMPTY_HOST)
        val timeout = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        original.describeFailure = timeout
        connection.phoneProbe = { channel, _ ->
            // 旧通道表面仍在，新连接应当恢复向原电脑领取请求。
            if (channel == original.scope) throw timeout
            probes.send(channel)
            awaitCancellation()
        }
        standby.value = true
        val restored = next()
        assertTrue(original.closed)
        assertEquals(EMPTY_HOST, restored.hostDeviceId)
        assertEquals(original.scope.generation + 1, restored.generation)
        assertNull(runtime.controller.value)
    }

    @Test fun 恢复中新通道已在交付状态时聊天挂载失败仍需返回原回执() = runBlocking {
        PhoneScriptInteropTest.Script().use { script ->
            connection.clientDeviceId = java.util.UUID.randomUUID().toString()
            watchProbes()
            runtime.onAppForegrounded()
            openPrimary()
            assertEquals(connection.channel(PRIMARY).scope, next())
            standby.value = true
            runtime.onAppBackgrounded()
            val delivering = CompletableDeferred<RemoteRpcConnectionScope>()
            val release = CompletableDeferred<Unit>()
            val acknowledged = CompletableDeferred<Unit>()
            val start = script.command(fields("op" to "start", "action" to "phone.status", "deviceId" to connection.clientDeviceId))
            assertEquals(true, JsonFields.bool(start, "ready"))
            connection.phoneProbe = { channel, params ->
                if (JsonFields.string(params, "path") == "/oai/result") {
                    delivering.complete(channel)
                    release.await()
                }
                // 脚本通过单个输入流串行处理命令，等回执响应完整读完再向脚本取最终结果。
                script.loopback(channel, params).also { response ->
                    if (release.isCompleted && JsonFields.bool(response, "done") == true) acknowledged.complete(Unit)
                }
            }
            // 新通道已认证并领取了任务，工作区尚未挂载本地附件。
            connection.workspaceHook = { withTimeout(TEST_TIMEOUT) { delivering.await() } }
            keyCreationHook = { throw java.security.ProviderException("LOCAL_ATTACHMENT_KEY_FAILED") }
            try {
                runtime.reconnectInPlace().finish()
                val shared = connection.channel(PRIMARY)
                assertEquals(withTimeout(TEST_TIMEOUT) { delivering.await() }, shared.scope)
                assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
                assertFalse("聊天挂载失败不能中断同一通道的回执", shared.closed)
            } finally {
                keyCreationHook = {}
                connection.workspaceHook = {}
                release.complete(Unit)
            }
            withTimeout(TEST_TIMEOUT) { acknowledged.await() }
            val result = script.command(fields("op" to "finish"))
            assertEquals(if (BuildConfig.ALLOW_PHONE_CONTROL) "completed" else "denied", result.text("state"))
        }
    }

    @Test fun 手动重试时待命通道两次只读超时须换线恢复聊天() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        val old = connection.channel(PRIMARY)
        assertEquals(old.scope, next())
        standby.value = true
        runtime.onAppBackgrounded()
        connection.emitClosure(old)
        assertEquals(old.scope, stopped())
        val idle = next()
        val halfOpen = connection.channel(PRIMARY)
        assertEquals(idle, halfOpen.scope)
        val budgets = mutableListOf<Long>()
        halfOpen.onDescribe = { budgets += it }
        // 请求已交给传输层，但未收到任何响应和关闭事件。
        halfOpen.describeFailure = RemoteRpcException("RPC_TIMEOUT", RemoteDeliveryOutcome.UNKNOWN, RemoteRpcFailureOrigin.LOCAL_TRANSPORT)
        runtime.reconnectInPlace().finish()
        assertTrue("两次超时的待命通道不能再用于恢复聊天", halfOpen.closed)
        assertEquals(listOf(750L, 750L), budgets)
        assertEquals(idle, stopped())
        assertEquals(connection.channel(PRIMARY).scope, next())
        assertNotEquals(idle, connection.channel(PRIMARY).scope)
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
    }

    @Test fun 聊天挂载失败不能拆掉已在领取请求的待命通道(): Unit = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        val old = connection.channel(PRIMARY)
        assertEquals(old.scope, next())
        standby.value = true
        runtime.onAppBackgrounded()
        connection.emitClosure(old)
        assertEquals(old.scope, stopped())
        val standbyChannel = next()
        assertNotEquals(old.scope, standbyChannel)
        val borrowed = connection.channel(PRIMARY)
        keyCreationHook = { throw java.security.ProviderException("LOCAL_ATTACHMENT_KEY_FAILED") }
        try {
            runtime.reconnectInPlace().finish()
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
            assertFalse("聊天故障不能取消手机请求", borrowed.closed)
            assertTrue(ended.tryReceive().isFailure)
            // 已有离线工作台时，切换系统默认网络也必须先核实待命通道。
            runtime.monitorDefaultNetwork().start()
            val callback = shadowOf(context.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single()
            val first = ShadowNetwork.newInstance(311)
            callback.onAvailable(first)
            runtime.activeOperationJob?.finish()
            callback.onLost(first)
            assertFalse("工作台未挂回时仍需保留健康待命", borrowed.closed)
            callback.onAvailable(ShadowNetwork.newInstance(312))
            // 等本次网络回调触发的恢复失败后，再解除故障并手动重试。
            runtime.activeOperationJob?.finish()
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
            assertTrue(ended.tryReceive().isFailure)
        } finally {
            keyCreationHook = {}
        }
        runtime.reconnectInPlace().finish()
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
        assertEquals(standbyChannel, connection.channel(PRIMARY).scope)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun 通道先就绪且目标选择紧随其后时只启动一次探测() = runTest {
        watchProbes()
        runtime.restoreSessionIfAvailable().finish()
        runtime.discover(connection.host(EMPTY_HOST)).finish()
        val active = requireNotNull(connection.account.value)
        val original = connection.channel(EMPTY_HOST)
        // 禁止自动恢复已保存的选择，先观察通道，再模拟用户明确选中同一台电脑。
        trusted = false
        val phone = RemotePhoneRuntime(runtime, PhoneActions(context))
        phone.visibilityChanged(true)
        phone.start(backgroundScope)
        runCurrent()
        assertTrue(probes.tryReceive().isFailure)

        phone.channelChanged(original)
        launch { phone.select(active, EMPTY_HOST) }
        runCurrent()

        assertEquals(original.scope, probes.tryReceive().getOrThrow())
        assertNull("关闭前不能在同一通道重复探测", probes.tryReceive().getOrNull())
        assertNull("目标的延迟通知不能中断已经开始的同一轮探测", ended.tryReceive().getOrNull())
        phone.channelChanged(null)
        runCurrent()
        assertEquals(original.scope, ended.tryReceive().getOrThrow())
    }

    @Test fun 空闲待命允许已确认会话预取但不借给其他账号和主机() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        assertEquals(PRIMARY, next().hostDeviceId)
        standby.value = true
        val active = requireNotNull(connection.account.value)
        val agent = requireNotNull(runtime.agentConnection.value.activeAgent)
        val target = RemotePrefetchTarget("version", agent, active.epoch)
        assertFalse(runtime.allowsHistoryPrefetch(target))
        runtime.onAppBackgrounded()
        assertTrue(runtime.allowsHistoryPrefetch(target))
        assertSame(connection.channel(PRIMARY), runtime.standbyPrefetchChannel(target))
        assertFalse(runtime.allowsHistoryPrefetch(target.copy(accountEpoch = active.epoch + 1)))
        assertFalse(runtime.allowsHistoryPrefetch(target.copy(agent = agent.copy(hostId = TARGET))))
        runtime.onAppForegrounded()
        assertFalse(runtime.allowsHistoryPrefetch(target))
    }

    @Test fun 仅自动浏览不授权且用户开启待命后才采用唯一可信电脑() = runBlocking {
        watchProbes()
        singleHost = true
        runtime.onAppForegrounded()
        runtime.restoreSessionIfAvailable().finish()
        runtime.inspectAvailableAgents(connection.host(EMPTY_HOST)).finish()
        assertTrue(connection.channel(EMPTY_HOST).closed)
        assertTrue(probes.tryReceive().isFailure)
        val active = requireNotNull(connection.account.value)
        trusted = false
        assertTrue(runtime.setPhoneStandby(active, true))
        assertNull(runtime.remotePhone?.connected?.value)
        assertTrue(runtime.setPhoneStandby(active, false))
        trusted = true
        assertTrue(runtime.setPhoneStandby(active, true))
        assertEquals(EMPTY_HOST, next().hostDeviceId)
        assertNull(runtime.controller.value)
    }

    @Test fun 浏览另一台电脑仍探测当前聊天电脑且选中工作区才切换() = runBlocking {
        watchProbes()
        runtime.onAppForegrounded()
        openPrimary()
        assertEquals(PRIMARY, next().hostDeviceId)
        runtime.discover(connection.host(TARGET)).finish()
        assertEquals(PRIMARY, stopped().hostDeviceId)
        assertEquals(TARGET, runtime.agentConnection.value.browsedHostId)
        assertEquals(PRIMARY, next().hostDeviceId)
        assertEquals(PRIMARY, runtime.remotePhone?.connected?.value?.hostId)
        runtime.switchHost(TARGET).finish()
        assertEquals(TARGET, next().hostDeviceId)
        assertEquals(TARGET, runtime.remotePhone?.connected?.value?.hostId)
        assertActive(TARGET, "harness")
    }
}
