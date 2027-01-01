package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.data.remote.RemoteSessionException
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class RemoteColdStartTest : RemoteConnectionFixture() {
    @Test
    fun `冷启动命中本地缓存时首帧直达会话页展示缓存且宽限期内不弹离线横幅`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(cachedText = "冷启动本地缓存回复")
        val firstConnectGate = CompletableDeferred<Unit>()
        val graceDelayGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            connectGate = firstConnectGate
            connectFailuresBeforeSuccess = 1
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val offlineConfirmedObserved = CopyOnWriteArrayList<Boolean>()
        val coldRuntime = runtimeWaitingForGrace(coldAccount, coldScope, graceDelayGate)
        val observer = scope.launch {
            coldRuntime.agentConnection.collect { offlineConfirmedObserved += it.offlineConfirmed }
        }
        try {
            // 第 0 帧立即直达会话页，不经过登录页，且尚未确认离线
            val firstController = coldRuntime.controller.value
            assertNotNull("命中缓存冷启动首帧必须立即挂载会话控制器", firstController)
            assertEquals(AgentConnectionPhase.CONNECTING, coldRuntime.agentConnection.value.phase)
            assertFalse("宽限期内严禁过早确认离线", coldRuntime.agentConnection.value.offlineConfirmed)

            val firstThreads = (firstController!!.state.value.threads as? Loadable.Ready)?.value.orEmpty()
            assertTrue("首帧应立即展示本地缓存会话列表", firstThreads.any { it.title == "一号会话" })
            val firstMessages = (firstController.state.value.timeline as? Loadable.Ready)?.value.orEmpty()
            assertTrue(
                "首帧应立即展示本地缓存消息历史",
                firstMessages.any { msg -> msg.text == "冷启动本地缓存回复" },
            )

            // 放行首次建链（失败一次）并卡在宽限重试等待中：仍不弹离线横幅
            firstConnectGate.complete(Unit)
            eventually { coldAccount.connectCalls >= 1 }
            coldAccount.connectGate = null
            assertFalse("宽限期内首连失败不应弹出离线横幅", coldRuntime.agentConnection.value.offlineConfirmed)
            assertEquals(AgentConnectionPhase.CONNECTING, coldRuntime.agentConnection.value.phase)
            assertFalse("整个宽限期尚未耗尽前从未出现过 offlineConfirmed=true", offlineConfirmedObserved.any { it })
            graceDelayGate.complete(Unit)
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED }
        } finally {
            firstConnectGate.complete(Unit)
            graceDelayGate.complete(Unit)
            observer.cancelAndJoin()
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `冷启动瞬时网络抖动在宽限期内重试成功时原地升级在线且不重建控制器`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(cachedText = "首帧已有缓存回复")
        val coldAccount = FakeAccountConnection().apply {
            connectFailuresBeforeSuccess = 1
            initialHistoryText = "首帧已有缓存回复"
            incrementalReplyText = "在线恢复同步的新增消息"
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val offlineConfirmedObserved = CopyOnWriteArrayList<Boolean>()
        val coldRuntime = buildRuntime(
            policy = ConnectionRecoveryPolicy(
                offlineGracePeriodMillis = 2_000L,
                graceRetryAttempts = 2,
                graceRetryDelayMillis = 15L,
            ),
            customScope = coldScope,
            customAccount = coldAccount,
        )
        val initialController = coldRuntime.controller.value!!
        val controllerInstances = CopyOnWriteArrayList<WorkbenchController?>()
        val observer = scope.launch {
            launch { coldRuntime.agentConnection.collect { offlineConfirmedObserved += it.offlineConfirmed } }
            launch { coldRuntime.controller.collect { controllerInstances += it } }
        }
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    initialController.state.value.isOnline
            }
            assertSame("在线升级必须原地复用同一个 WorkbenchController", initialController, coldRuntime.controller.value)
            assertTrue("全程不应销毁或清空 controller", controllerInstances.all { it === initialController })
            assertFalse("宽限期内恢复成功全程不应弹出离线横幅", offlineConfirmedObserved.any { it })
            assertFalse("瞬时抖动后不应置位 offlineConfirmed", coldRuntime.agentConnection.value.offlineConfirmed)
            eventually {
                val timeline = (initialController.state.value.timeline as? Loadable.Ready)?.value.orEmpty()
                timeline.any { msg -> msg.text == "在线恢复同步的新增消息" }
            }
        } finally {
            observer.cancelAndJoin()
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `冷启动宽限期耗尽降级离线后由后台静默重连恢复并原地热升级`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = ConnectionRecoveryPolicy(
                offlineGracePeriodMillis = 200L,
                graceRetryAttempts = 1,
                graceRetryDelayMillis = 10L,
                backgroundReconnectInitialDelayMillis = 40L,
                backgroundReconnectMaxDelayMillis = 80L,
            ),
            delayFn = { ms ->
                if (ms >= 40L) backgroundReconnectGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )
        val initialController = coldRuntime.controller.value!!
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                    coldRuntime.agentConnection.value.offlineConfirmed
            }
            assertSame("降级离线时不得销毁控制器", initialController, coldRuntime.controller.value)
            assertFalse(initialController.state.value.isOnline)

            // 远端恢复可达，放行后台静默重连轮次
            coldAccount.nextConnectError = null
            backgroundReconnectGate.complete(Unit)
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    !coldRuntime.agentConnection.value.offlineConfirmed &&
                    initialController.state.value.isOnline
            }
            assertSame("后台重连成功必须原地升级同一个控制器", initialController, coldRuntime.controller.value)
        } finally {
            backgroundReconnectGate.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `冷启动CONNECTING宽限期内收到onNetworkAvailable不得打断宽限期重试或提前暴露errorCode`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(cachedText = "冷启动本地缓存回复")
        val firstConnectGate = CompletableDeferred<Unit>()
        val graceDelayGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            connectGate = firstConnectGate
            connectFailuresBeforeSuccess = 1
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val observedErrorCodes = CopyOnWriteArrayList<String?>()
        val observedPhases = CopyOnWriteArrayList<AgentConnectionPhase>()
        val coldRuntime = runtimeWaitingForGrace(coldAccount, coldScope, graceDelayGate)
        val observer = scope.launch {
            coldRuntime.agentConnection.collect {
                observedErrorCodes += it.errorCode
                observedPhases += it.phase
            }
        }
        try {
            assertEquals(AgentConnectionPhase.CONNECTING, coldRuntime.agentConnection.value.phase)
            assertNull(coldRuntime.agentConnection.value.errorCode)

            // 模拟 Android ConnectivityManager 在冷启动注册默认网络回调时立刻触发的 onAvailable()
            coldRuntime.onNetworkAvailable()
            firstConnectGate.complete(Unit)
            eventually { coldAccount.connectCalls >= 1 }
            coldAccount.connectGate = null
            delay(30)

            assertGracePeriod(coldRuntime, observedErrorCodes, observedPhases)

            graceDelayGate.complete(Unit)
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    coldRuntime.controller.value?.state?.value?.isOnline == true
            }
            assertNull(coldRuntime.agentConnection.value.errorCode)
        } finally {
            firstConnectGate.complete(Unit)
            graceDelayGate.complete(Unit)
            observer.cancelAndJoin()
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `冷启动与打开新会话期间模型目录读取失败不得污染agentConnection的errorCode`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(cachedText = "冷启动本地缓存回复")
        val coldAccount = FakeAccountConnection().apply {
            modelsError = RemoteSessionException("METHOD_NOT_FOUND")
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val observedErrors = CopyOnWriteArrayList<String?>()
        val coldRuntime = buildRuntime(
            customScope = coldScope,
            customAccount = coldAccount,
        )
        val observer = scope.launch {
            coldRuntime.agentConnection.collect { observedErrors += it.errorCode }
        }
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    coldRuntime.controller.value?.state?.value?.isOnline == true
            }
            // 给冷启动成功后的异步 refreshModels 留出执行时间
            delay(50)
            assertNull(
                "冷启动成功建链后后台刷新模型失败不得误报连接错误: ${coldRuntime.agentConnection.value.errorCode}",
                coldRuntime.agentConnection.value.errorCode,
            )

            // 打开/新建会话时同样触发 onActiveThreadChanged -> refreshModels，不得污染 errorCode
            val controller = requireNotNull(coldRuntime.controller.value)
            val beforeThread = controller.state.value.activeThreadId
            sendFromLocalDraft(coldRuntime, controller)
            eventually {
                val st = controller.state.value
                !st.isDraftSession && st.activeThreadId != null && st.activeThreadId != beforeThread
            }
            delay(50)
            assertEquals(AgentConnectionPhase.CONNECTED, coldRuntime.agentConnection.value.phase)
            assertNull(
                "打开新会话后不得误报无法连接 Remote: ${coldRuntime.agentConnection.value.errorCode}",
                coldRuntime.agentConnection.value.errorCode,
            )
            assertTrue("全程不应暴露模型刷新导致的连接错误: $observedErrors", observedErrors.all { it == null })
        } finally {
            observer.cancelAndJoin()
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    private suspend fun sendFromLocalDraft(runtime: RemoteRuntime, controller: WorkbenchController) {
        controller.createThread()
        // 新建操作进入工作台队列后，在紧接着的界面操作里核对草稿和错误，再发送。
        withContext(workbenchDispatcher) {
            assertTrue(controller.state.value.isDraftSession)
            assertNull(controller.state.value.activeThreadId)
            assertNull("进入草稿应立即清除旧错误", runtime.agentConnection.value.errorCode)
            controller.editDraft("first")
            controller.sendDraft()
        }
    }

    @Test
    fun `工作区就绪重选会话切换与断网重连进入时及时清空滞留的errorCode`() = runBlocking {
        val failKeyInit = java.util.concurrent.atomic.AtomicBoolean(false)
        val flakyKeyProvider = object : AesGcmKeyProvider {
            override fun getOrCreate() = if (failKeyInit.get()) error("KEYSTORE_UNAVAILABLE") else key.getOrCreate()
            override fun delete() = key.delete()
        }
        val testRoot = SupervisorJob()
        val testScope = CoroutineScope(testRoot + Dispatchers.Default)
        val testRuntime = buildRuntime(customScope = testScope, customKeyProvider = flakyKeyProvider)
        try {
            testRuntime.restoreSessionIfAvailable().join()
            val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
            testRuntime.selectAgent(agent).join()
            eventually {
                testRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    testRuntime.workspaceContext.value.workspaces.size == 2
            }
            val wsOne = testRuntime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "one" }
            val wsTwo = testRuntime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "two" }
            testRuntime.selectWorkspace(wsOne).join()
            val controller = requireNotNull(testRuntime.controller.value)
            eventually { controller.state.value.activeThreadId != null }

            // 1) 切工作区失败产生非空 errorCode，随后在当前工作区打开新会话时必须立即清空滞留 errorCode
            failKeyInit.set(true)
            testRuntime.selectWorkspace(wsTwo).join()
            assertEquals("KEYSTORE_UNAVAILABLE", testRuntime.agentConnection.value.errorCode)
            failKeyInit.set(false)

            sendFromLocalDraft(testRuntime, controller)
            eventually {
                !controller.state.value.creatingThread &&
                    controller.state.value.activeThreadId == RemoteLocalIds.encode("s-created-1")
            }
            assertNull("打开新会话后滞留 errorCode 必须被清空", testRuntime.agentConnection.value.errorCode)

            // 2) 再次留下 errorCode 后重新选择已在线当前工作区，也必须及时清空
            failKeyInit.set(true)
            testRuntime.selectWorkspace(wsTwo).join()
            assertEquals("KEYSTORE_UNAVAILABLE", testRuntime.agentConnection.value.errorCode)
            failKeyInit.set(false)

            testRuntime.selectWorkspace(wsOne).join()
            assertNull("工作区已在线就绪时重选必须清空 errorCode", testRuntime.agentConnection.value.errorCode)

            // 3) 再次留下 errorCode 后触发断网进入宽限期 RECONNECTING，不得携带旧 errorCode 进入重连期
            failKeyInit.set(true)
            testRuntime.selectWorkspace(wsTwo).join()
            assertEquals("KEYSTORE_UNAVAILABLE", testRuntime.agentConnection.value.errorCode)
            failKeyInit.set(false)

            testRuntime.onNetworkLost()
            eventually { testRuntime.agentConnection.value.phase == AgentConnectionPhase.RECONNECTING }
            assertNull("断网进入宽限期 RECONNECTING 时必须清空旧 errorCode", testRuntime.agentConnection.value.errorCode)
        } finally {
            failKeyInit.set(false)
            testRuntime.logout().join()
            testRoot.cancelAndJoin()
        }
    }

    private fun runtimeWaitingForGrace(coldAccount: FakeAccountConnection, coldScope: CoroutineScope, graceDelayGate: CompletableDeferred<Unit>) =
        buildRuntime(
            policy = ConnectionRecoveryPolicy(
                offlineGracePeriodMillis = 2_000L,
                graceRetryAttempts = 2,
                graceRetryDelayMillis = 30L,
            ),
            delayFn = { ms ->
                if (ms == 30L) graceDelayGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )

    private fun assertGracePeriod(coldRuntime: RemoteRuntime, observedErrorCodes: List<String?>, observedPhases: List<AgentConnectionPhase>) {
        assertEquals(
            "冷启动宽限期内收到系统 onAvailable 不得劫持为 RECONNECTING/OFFLINE",
            AgentConnectionPhase.CONNECTING,
            coldRuntime.agentConnection.value.phase,
        )
        assertFalse(coldRuntime.agentConnection.value.offlineConfirmed)
        assertNull(
            "初始握手与宽限期完成前严禁向 UI 暴露瞬态 errorCode",
            coldRuntime.agentConnection.value.errorCode,
        )
        assertTrue("宽限期内从未出现过非空 errorCode: $observedErrorCodes", observedErrorCodes.all { it == null })
        assertFalse("宽限期内不应提前进入 OFFLINE: $observedPhases", AgentConnectionPhase.OFFLINE in observedPhases)
    }
}
