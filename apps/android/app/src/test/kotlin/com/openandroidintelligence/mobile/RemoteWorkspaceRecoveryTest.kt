package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.encrypted.store.AesGcmKeyProvider
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.kernel.*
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
internal class RemoteWorkspaceRecoveryTest : RemoteConnectionFixture() {
    @Test
    fun `离线态可切入没有缓存会话的兄弟工作区`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(workspaceId = "one")
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(),
            delayFn = { ms ->
                if (ms >= 60_000L) backgroundReconnectGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                    coldRuntime.agentConnection.value.offlineConfirmed
            }
            coldRuntime.hydrateWorkspaces().join()
            val ctx = coldRuntime.workspaceContext.value
            val wsOne = ctx.workspaces.first { it.endpoint.key.workspaceId == "one" }
            val wsTwo = ctx.workspaces.first { it.endpoint.key.workspaceId == "two" }
            assertEquals(WorkspaceCatalogPhase.READY, ctx.catalogPhase)
            assertTrue(ctx.sessionsByWorkspace[wsOne.endpoint.key] is Loadable.Ready)
            assertEquals(Loadable.Empty, ctx.sessionsByWorkspace[wsTwo.endpoint.key])

            coldAccount.nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
            coldRuntime.selectWorkspace(wsTwo).join()
            assertEquals(wsTwo.endpoint.key, coldRuntime.workspaceContext.value.activeWorkspace)
            assertFalse(requireNotNull(coldRuntime.controller.value).state.value.isOnline)
            assertEquals(0, coldAccount.createdSessionsCount.get())
        } finally {
            backgroundReconnectGate.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `同Agent切工作区初始化目标工作区失败时保留旧控制器存活不破坏在线态`() = runBlocking {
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
            val firstController = testRuntime.controller.value!!
            eventually { firstController.state.value.activeThreadId != null }
            firstController.editDraft("切工作区失败应保活旧草稿")

            failKeyInit.set(true)
            testRuntime.selectWorkspace(wsTwo).join()

            assertSame("目标工作区构造失败时必须保留原控制器引用", firstController, testRuntime.controller.value)
            assertTrue("原控制器在线态不能被提前关闭", firstController.state.value.isOnline)
            assertEquals("切工作区失败应保活旧草稿", firstController.state.value.draft)
            assertEquals(wsOne.endpoint.key, testRuntime.workspaceContext.value.activeWorkspace)
            assertEquals(AgentConnectionPhase.CONNECTED, testRuntime.agentConnection.value.phase)
            assertEquals("KEYSTORE_UNAVAILABLE", testRuntime.agentConnection.value.errorCode)
        } finally {
            failKeyInit.set(false)
            testRuntime.logout().join()
            testRoot.cancelAndJoin()
        }
    }

    @Test
    fun `跨宿主发现恢复原工作区失败自动触发后台重连并自愈`() = runBlocking {
        val reconnectDelayGate = CompletableDeferred<Unit>()
        val testRoot = SupervisorJob()
        val testScope = CoroutineScope(testRoot + Dispatchers.Default)
        val testAccount = FakeAccountConnection()
        val testRuntime = buildRuntime(
            policy = ConnectionRecoveryPolicy(
                offlineGracePeriodMillis = 100L,
                graceRetryAttempts = 0,
                graceRetryDelayMillis = 10L,
                backgroundReconnectInitialDelayMillis = 40L,
                backgroundReconnectMaxDelayMillis = 80L,
            ),
            delayFn = { ms ->
                if (ms >= 40L) reconnectDelayGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = testScope,
            customAccount = testAccount,
        )
        try {
            testRuntime.restoreSessionIfAvailable().join()
            val host1Harness = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
            testRuntime.selectAgent(host1Harness).join()
            eventually {
                testRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    testRuntime.controller.value?.state?.value?.isOnline == true
            }
            val initialController = testRuntime.controller.value!!

            // 跨宿主发现期间 host-1 掉线：发现成功后恢复原工作区失败，应自动调度后台重连
            testAccount.hostOneOffline = true
            val host2 = testAccount.availableHosts.first { it.deviceId == "host-2" }
            testRuntime.discover(host2).join()
            eventually {
                testRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                    testRuntime.agentConnection.value.offlineConfirmed
            }

            // host-1 恢复可达并放行后台重连：无需人工点击即自动恢复 CONNECTED
            testAccount.hostOneOffline = false
            reconnectDelayGate.complete(Unit)
            eventually {
                testRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    !testRuntime.agentConnection.value.offlineConfirmed &&
                    initialController.state.value.isOnline
            }
            assertSame(initialController, testRuntime.controller.value)
        } finally {
            testAccount.hostOneOffline = false
            reconnectDelayGate.complete(Unit)
            testRuntime.logout().join()
            testRoot.cancelAndJoin()
        }
    }

    @Test
    fun `水合工作区沿nextCursor翻页拉全多页会话`() = runBlocking {
        account.codexThreadPages[null] = listOf(
            mapOf("id" to "cx-thread-1", "name" to "Codex第一页会话", "cwd" to "/cx-one", "createdAt" to 1, "updatedAt" to 20),
        ) to "cursor-page-2"
        account.codexThreadPages["cursor-page-2"] = listOf(
            mapOf("id" to "cx-thread-2", "name" to "Codex第二页会话", "cwd" to "/cx-one", "createdAt" to 2, "updatedAt" to 30),
        ) to null

        runtime.restoreSessionIfAvailable().join()
        val codexAgent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("codex"))
        runtime.selectAgent(codexAgent).join()
        eventually {
            val ctx = runtime.workspaceContext.value
            val wsOne = ctx.workspaces.firstOrNull { it.endpoint.key.workspaceId == "cx-one" } ?: return@eventually false
            val titles = (ctx.sessionsByWorkspace[wsOne.endpoint.key] as? Loadable.Ready)?.value?.map { it.title }.orEmpty()
            "Codex第一页会话" in titles && "Codex第二页会话" in titles
        }
        val wsOne = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "cx-one" }
        val titles = (runtime.workspaceContext.value.sessionsByWorkspace[wsOne.endpoint.key] as Loadable.Ready).value.map { it.title }
        assertTrue(titles.containsAll(listOf("Codex第一页会话", "Codex第二页会话")))
    }

    @Test
    fun `服务端成功返回空工作区列表时清空内存与持久化缓存`() = runBlocking {
        val testRoot = SupervisorJob()
        val testScope = CoroutineScope(testRoot + Dispatchers.Unconfined)
        val testAccount = FakeAccountConnection()
        val firstRuntime = buildRuntime(customScope = testScope, customAccount = testAccount)
        try {
            firstRuntime.restoreSessionIfAvailable().join()
            val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
            firstRuntime.selectAgent(agent).join()
            eventually { firstRuntime.workspaceContext.value.workspaces.size == 2 }

            testAccount.harnessWorkspacesOverride = emptyList()
            firstRuntime.hydrateWorkspaces(force = true).join()
            eventually {
                firstRuntime.workspaceContext.value.catalogPhase == WorkspaceCatalogPhase.READY &&
                    firstRuntime.workspaceContext.value.workspaces.isEmpty()
            }
            assertTrue("状态投影中的遗留端点也必须清空", firstRuntime.state.value.endpoints.isEmpty())
            firstRuntime.closeRuntimeWithoutClearingCacheForTest()
        } finally {
            testRoot.cancelAndJoin()
        }

        val coldRoot = SupervisorJob()
        val coldRuntime = runtimeWithoutNetwork(coldRoot)
        try {
            coldRuntime.restoreSessionIfAvailable().join()
            coldRuntime.hydrateWorkspaces().join()
            assertTrue("重建后持久化缓存不应复活已删除工作区", coldRuntime.workspaceContext.value.workspaces.isEmpty())
            assertTrue("重建后兼容投影 endpoints 应为空", coldRuntime.state.value.endpoints.isEmpty())
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `旧水合挂起期间被权威空工作区发现取代时不得复活已删除工作区或卡在LOADING`() = runBlocking {
        val testRoot = SupervisorJob()
        val testScope = CoroutineScope(testRoot + Dispatchers.Default)
        val testAccount = FakeAccountConnection()
        val firstRuntime = buildRuntime(customScope = testScope, customAccount = testAccount)
        try {
            firstRuntime.restoreSessionIfAvailable().join()
            val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
            firstRuntime.selectAgent(agent).join()
            eventually {
                firstRuntime.workspaceContext.value.catalogPhase == WorkspaceCatalogPhase.READY &&
                    firstRuntime.workspaceContext.value.workspaces.size == 2
            }

            interruptHydrationWithEmptyListing(firstRuntime, testAccount)

            assertEquals(WorkspaceCatalogPhase.READY, firstRuntime.workspaceContext.value.catalogPhase)
            assertTrue(
                "旧水合不得复活已被权威清空的工作区 (workspaces=${firstRuntime.workspaceContext.value.workspaces}, failures=${firstRuntime.agentConnection.value.backendFailures}, err=${firstRuntime.agentConnection.value.errorCode})",
                firstRuntime.workspaceContext.value.workspaces.isEmpty(),
            )
            assertTrue(
                "兼容投影 endpoints 不得残留已删除 Harness 工作区",
                firstRuntime.state.value.endpoints.none { it.endpoint.key.backendId.value == "harness" },
            )
            firstRuntime.closeRuntimeWithoutClearingCacheForTest()
        } finally {
            testRoot.cancelAndJoin()
        }

        // 重建冷启动确认持久化缓存未被旧水合回写复活。
        val coldRoot = SupervisorJob()
        val coldRuntime = runtimeWithoutNetwork(coldRoot)
        try {
            coldRuntime.restoreSessionIfAvailable().join()
            coldRuntime.hydrateWorkspaces().join()
            assertTrue(coldRuntime.workspaceContext.value.workspaces.isEmpty())
            assertTrue(coldRuntime.state.value.endpoints.none { it.endpoint.key.backendId.value == "harness" })
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    private fun runtimeWithoutNetwork(coldRoot: Job): RemoteRuntime {
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val offlineAccount = FakeAccountConnection().apply {
            nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
        }
        return buildRuntime(
            policy = delayedRecoveryPolicy(),
            customScope = coldScope,
            customAccount = offlineAccount,
        )
    }

    private suspend fun interruptHydrationWithEmptyListing(firstRuntime: RemoteRuntime, testAccount: FakeAccountConnection) {
        // 拦截旧水合的 workspace/follow，使其停在远端读取前，此时权威 discover 返回空列表。
        val enteredStaleHydration = CompletableDeferred<Unit>()
        val releaseStaleHydration = CompletableDeferred<Unit>()
        val intercepted = java.util.concurrent.atomic.AtomicBoolean(false)
        testAccount.workspaceFollowHook = {
            if (intercepted.compareAndSet(false, true)) {
                enteredStaleHydration.complete(Unit)
                releaseStaleHydration.await()
            }
        }
        val staleHydration = firstRuntime.hydrateWorkspaces(force = true)
        withTimeout(5_000) { enteredStaleHydration.await() }

        // 权威 discover 返回空工作区列表并取消旧水合。
        testAccount.harnessWorkspacesOverride = emptyList()
        firstRuntime.discover(testAccount.availableHosts.first()).join()
        releaseStaleHydration.complete(Unit)
        staleHydration.join()
    }
}
