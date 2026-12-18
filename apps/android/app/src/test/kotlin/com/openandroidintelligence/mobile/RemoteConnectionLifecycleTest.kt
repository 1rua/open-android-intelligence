package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistration
import com.openandroidintelligence.gateway.remote.auth.RemoteRoleRegistrationState
import com.openandroidintelligence.gateway.remote.auth.RemoteLoginResult
import com.openandroidintelligence.gateway.remote.authproduction.RemoteActiveAccount
import com.openandroidintelligence.gateway.remote.identity.RemoteRole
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
internal class RemoteConnectionLifecycleTest : RemoteConnectionFixture() {
    @Test
    fun `无已选工作区冷启动不依赖UI即恢复账号控制角色且不连接电脑`() = runBlocking {
        val cachedAccount = RemoteActiveAccount(origin, accountId, 7)
        val restoredAccount = cachedAccount.copy(epoch = 8)
        val firstRestore = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            restorableAccount = cachedAccount
            restoreResult = restoredAccount
            restoreGate = firstRestore
            state.value = RemoteAccountConnectionState.SIGNED_OUT
            hostState.value = RemoteHostConnectionState.STOPPED
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(customScope = coldScope, customAccount = coldAccount)
        try {
            eventually { coldAccount.restoreCalls == 1 && coldAccount.account.value == restoredAccount }

            // 首帧仍来自同步缓存；恢复虽已开始，但尚未选择任何 Agent、工作区或电脑。
            assertEquals(cachedAccount, coldRuntime.agentConnection.value.account)
            assertNull(coldRuntime.agentConnection.value.activeAgent)
            assertNull(coldRuntime.workspaceContext.value.activeWorkspace)
            assertNull(coldRuntime.controller.value)
            assertEquals(0, coldAccount.connectCalls)

            // 账号控制角色已恢复；释放恢复屏障后只接受更高授权代际并刷新 Host 目录。
            assertEquals(RemoteAccountConnectionState.CONNECTED, coldAccount.state.value)
            assertEquals(RemoteHostConnectionState.ONLINE, coldAccount.hostState.value)
            firstRestore.complete(Unit)
            eventually { coldRuntime.agentConnection.value.account == restoredAccount && coldRuntime.state.value.hosts.isNotEmpty() }
            assertNull(coldRuntime.agentConnection.value.activeAgent)
            assertNull(coldRuntime.workspaceContext.value.activeWorkspace)
            assertNull(coldRuntime.controller.value)
            assertEquals(0, coldAccount.connectCalls)
            assertTrue(coldRuntime.state.value.hosts.isNotEmpty())
            assertEquals(1, coldAccount.restoreCalls)
        } finally {
            firstRestore.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `后台待命初始化不触发通用恢复而UI准备后仍同步启动首帧恢复`() = runBlocking {
        val cachedAccount = RemoteActiveAccount(origin, accountId, 7)
        val restoredAccount = cachedAccount
        val releaseRestore = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            account.value = cachedAccount
            restorableAccount = cachedAccount
            restoreResult = restoredAccount
            restoreGate = releaseRestore
            state.value = RemoteAccountConnectionState.DISCONNECTED
            hostState.value = RemoteHostConnectionState.ONLINE
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Unconfined)
        val coldRuntime = buildRuntime(customScope = coldScope, customAccount = coldAccount, coldStartOnInit = false)
        try {
            assertEquals("后台只创建运行时时不能启动普通恢复", 0, coldAccount.restoreCalls)

            coldRuntime.prepareForUi()
            assertEquals("UI 读取缓存前必须同步进入普通恢复", 1, coldAccount.restoreCalls)
            coldRuntime.prepareForUi()
            coldRuntime.onAppForegrounded()
            assertEquals("UI 与生命周期重复进入必须幂等", 1, coldAccount.restoreCalls)

            releaseRestore.complete(Unit)
            eventually { coldRuntime.agentConnection.value.account == restoredAccount }
            assertNull(coldRuntime.agentConnection.value.activeAgent)
            assertEquals(0, coldAccount.connectCalls)
            assertEquals(1, coldAccount.restoreCalls)
        } finally {
            releaseRestore.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `两种登录入口均按实际注册角色决定目录访问和错误码`() = runBlocking {
        runtime.restoreSessionIfAvailable().join()
        for (external in listOf(false, true)) {
            val before = account.listCalls
            account.registration = RemoteLoginResult(accountId,
                RemoteRoleRegistration(RemoteRole.CLIENT, RemoteRoleRegistrationState.FAILED, errorCode = "RATE_LIMITED"),
                RemoteRoleRegistration(RemoteRole.HOST, RemoteRoleRegistrationState.REGISTERED))
            if (external) runtime.completeExternalLogin("account-token", "attempt") else runtime.login(origin, "test", "password").join()
            assertNotNull(runtime.agentConnection.value.account)
            assertNull(runtime.agentConnection.value.errorCode)
            assertEquals(before, account.listCalls)
            account.registration = account.registration!!.copy(host = RemoteRoleRegistration(RemoteRole.HOST,
                RemoteRoleRegistrationState.FAILED, errorCode = "REMOTE_ROLE_REGISTRATION_FAILED"))
            if (external) {
                val failure = runCatching { runtime.completeExternalLogin("account-token", "attempt") }.exceptionOrNull()
                assertEquals("RATE_LIMITED", (failure as? RemoteRpcException)?.code)
            } else {
                runtime.login(origin, "test", "password").join()
                assertEquals("RATE_LIMITED", runtime.agentConnection.value.errorCode)
            }
            assertNull(runtime.agentConnection.value.account)
        }
    }

    @Test
    fun `已连接状态下切换不同Agent跨Host和同Host跨Backend均即时生效且不清空控制器`() = runBlocking {
        runtime.restoreSessionIfAvailable().join()
        val host1Harness = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
        val host2Codex = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-2", BackendId("codex"))
        val host2Harness = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-2", BackendId("harness"))

        runtime.selectAgent(host1Harness).join()
        eventually {
            runtime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                runtime.controller.value?.state?.value?.isOnline == true
        }
        val observedNullAfterOnline = mutableListOf<Boolean>()
        val observer = scope.launch {
            runtime.controller.collect { observedNullAfterOnline += (it == null) }
        }
        try {
            // 跨 Host 切换：host-1 harness -> host-2 codex
            runtime.selectAgent(host2Codex).join()
            eventually {
                runtime.agentConnection.value.activeAgent == host2Codex &&
                    runtime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    runtime.workspaceContext.value.activeWorkspace?.hostId == "host-2" &&
                    runtime.workspaceContext.value.activeWorkspace?.backendId?.value == "codex"
            }
            assertTrue("跨 Host 切换后旧通道必须关闭", account.channels.first().closed)
            assertNull("切换过程不应被拦截报错", runtime.agentConnection.value.errorCode)

            // 同 Host 跨 Backend 切换：host-2 codex -> host-2 harness
            val channelCountBeforeBackendSwitch = account.channels.size
            runtime.selectAgent(host2Harness).join()
            eventually {
                runtime.agentConnection.value.activeAgent == host2Harness &&
                    runtime.workspaceContext.value.activeWorkspace?.backendId?.value == "harness" &&
                    runtime.controller.value?.state?.value?.isOnline == true
            }
            assertEquals("同 Host 切换 Backend 应复用健康底层通道", channelCountBeforeBackendSwitch, account.channels.size)
            assertFalse("切换到不同 Agent 期间不能先把 controller 清成 null 踢回登录页", observedNullAfterOnline.any { it })
        } finally {
            observer.cancelAndJoin()
        }
    }

    @Test
    fun `同一Agent下切换不同工作区时底层连接引用不变且不触发断连重连`() = runBlocking {
        runtime.restoreSessionIfAvailable().join()
        val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))
        runtime.selectAgent(agent).join()
        eventually {
            runtime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                runtime.workspaceContext.value.workspaces.size == 2
        }
        val initialChannel = account.channels.single()
        val initialConnectCalls = account.connectCalls
        val firstWorkspace = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "one" }
        val secondWorkspace = runtime.workspaceContext.value.workspaces.first { it.endpoint.key.workspaceId == "two" }

        runtime.selectWorkspace(firstWorkspace).join()
        val firstController = runtime.controller.value!!
        eventually { firstController.state.value.activeThreadId != null }
        firstController.editDraft("工作区一草稿")

        runtime.selectWorkspace(secondWorkspace).join()
        val secondController = runtime.controller.value!!

        assertEquals("同 Agent 切工作区严禁再次调用 connect()", initialConnectCalls, account.connectCalls)
        assertFalse("同 Agent 切工作区严禁关闭底层 RPC 通道", initialChannel.closed)
        assertSame("底层 RPC 通道对象引用必须完全不变", initialChannel, account.channels.single())
        assertEquals("two", runtime.workspaceContext.value.activeWorkspace?.workspaceId)
        assertEquals(agent, runtime.agentConnection.value.activeAgent)
        assertEquals("", secondController.state.value.draft)
        assertFalse("旧工作区控制器应已关闭", firstController.state.value.isOnline)

        // 切回工作区 one 仍复用同一条通道且草稿独立保留
        runtime.selectWorkspace(firstWorkspace).join()
        assertEquals(initialConnectCalls, account.connectCalls)
        assertFalse(initialChannel.closed)
        assertEquals("工作区一草稿", runtime.controller.value!!.state.value.draft)
    }

    @Test
    fun `打开会话菜单或切入Agent时自动拉取当前Agent全部工作区与各工作区会话无需二次点击Host`() = runBlocking {
        runtime.restoreSessionIfAvailable().join()
        val agent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-1", BackendId("harness"))

        // 不调用 discover(host)，直接切入 Agent
        runtime.selectAgent(agent).join()
        eventually {
            val ctx = runtime.workspaceContext.value
            ctx.catalogPhase == WorkspaceCatalogPhase.READY &&
                ctx.workspaces.size == 2 &&
                ctx.workspaces.all { (ctx.sessionsByWorkspace[it.endpoint.key] as? Loadable.Ready)?.value?.isNotEmpty() == true }
        }

        val ctx = runtime.workspaceContext.value
        val wsOne = ctx.workspaces.first { it.endpoint.key.workspaceId == "one" }
        val wsTwo = ctx.workspaces.first { it.endpoint.key.workspaceId == "two" }
        val sessionsOne = (ctx.sessionsByWorkspace[wsOne.endpoint.key] as Loadable.Ready).value
        val sessionsTwo = (ctx.sessionsByWorkspace[wsTwo.endpoint.key] as Loadable.Ready).value
        assertEquals(listOf("一号会话"), sessionsOne.map { it.title })
        assertEquals(listOf("二号会话"), sessionsTwo.map { it.title })

        // 模拟服务端工作区二新增会话，打开菜单触发 hydrateWorkspaces(force = true) 自动刷新
        account.extraWorkspaceTwoSessions += mapOf("sessionId" to "s3", "title" to "二号新增会话", "updatedAt" to 300)
        runtime.hydrateWorkspaces(force = true).join()
        eventually {
            val updated = (runtime.workspaceContext.value.sessionsByWorkspace[wsTwo.endpoint.key] as? Loadable.Ready)?.value.orEmpty()
            updated.any { it.title == "二号新增会话" }
        }
        val refreshedTwo = (runtime.workspaceContext.value.sessionsByWorkspace[wsTwo.endpoint.key] as Loadable.Ready).value
        assertTrue(refreshedTwo.any { it.title == "二号会话" })
        assertTrue(refreshedTwo.any { it.title == "二号新增会话" })
    }

    @Test
    fun `控制通道拒绝旧票时等续票结果并保留当前工作台`() = withConnectedRuntime { coldRuntime, coldAccount ->
        val controller = requireNotNull(coldRuntime.controller.value)
        val oldChannel = coldAccount.channels.single()

        coldAccount.closeDataConnection(oldChannel.scope, "AUTH_INVALID")
        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
        assertSame(controller, coldRuntime.controller.value)

        coldAccount.nextConnectError = RemoteRpcException("AUTH_INVALID")
        coldRuntime.reconnectInPlace().join()
        assertEquals(AgentConnectionPhase.OFFLINE, coldRuntime.agentConnection.value.phase)
        assertSame(controller, coldRuntime.controller.value)

        coldAccount.nextConnectError = null
        coldAccount.publishClientControlConnected()
        eventually { coldAccount.channels.size == 2 && controller.state.value.isOnline }
        assertSame(controller, coldRuntime.controller.value)

        coldAccount.failClient("AUTH_INVALID")
        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED }
        assertNull(coldRuntime.controller.value)
    }

    @Test
    fun `Client控制通道确认设备被替代后停止数据面重试`() = withConnectedRuntime { coldRuntime, coldAccount ->
        coldAccount.closeDataConnection(coldAccount.channels.single().scope, "CONNECTION_REPLACED")
        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
        coldAccount.nextConnectError = RemoteRpcException("CONNECTION_REPLACED")
        coldAccount.failClient("CONNECTION_REPLACED")

        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED }
        assertEquals("CONNECTION_REPLACED", coldRuntime.agentConnection.value.errorCode)
        assertNull(coldRuntime.controller.value)
        coldRuntime.onAppForegrounded()
        coldRuntime.onNetworkAvailable()
        assertEquals("控制面终态后唤醒不得再发起数据建链", 1, coldAccount.connectCalls)
    }

    @Test
    fun `凭据持久化失败关闭账号后仍能终止原工作台`() = withConnectedRuntime { coldRuntime, coldAccount ->
        coldAccount.failClient("REMOTE_CREDENTIAL_PERSISTENCE_FAILED", clearAccount = true)

        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED }
        assertEquals("REMOTE_CREDENTIAL_PERSISTENCE_FAILED", coldRuntime.agentConnection.value.errorCode)
        assertNull(coldRuntime.controller.value)
        assertEquals(1, coldAccount.connectCalls)
    }

    @Test
    fun `旧Host恢复信号不能抢占用户切换新Host`() = withConnectedRuntime { coldRuntime, coldAccount ->
        coldAccount.closeDataConnection(coldAccount.channels.single().scope)
        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
        val toAgent = AgentKey(RemoteServiceOrigin.fromCanonicalOrigin(origin), accountId, "host-2", BackendId("harness"))
        val connectGate = CompletableDeferred<Unit>()
        coldAccount.connectGate = connectGate
        val switch = coldRuntime.selectAgent(toAgent)
        try {
            eventually { coldAccount.connectCalls == 2 && coldRuntime.agentConnection.value.switchingAgent == toAgent }
            coldAccount.publishClientControlConnected()
            coldRuntime.onAppForegrounded()
            coldRuntime.onNetworkAvailable()
        } finally {
            connectGate.complete(Unit)
        }
        withTimeout(5_000) { switch.join() }
        assertEquals(toAgent, coldRuntime.agentConnection.value.activeAgent)
        assertEquals(listOf("host-1", "host-2"), coldAccount.channels.map { it.scope.hostDeviceId })
    }

    @Test
    fun `旧Host恢复信号不能抢占设置页发现新Host`() = withConnectedRuntime { coldRuntime, coldAccount ->
        coldAccount.closeDataConnection(coldAccount.channels.single().scope)
        eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
        coldAccount.hostOneOffline = true
        val connectGate = CompletableDeferred<Unit>()
        coldAccount.connectGate = connectGate
        val discover = coldRuntime.discover(coldAccount.availableHosts.first { it.deviceId == "host-2" })
        try {
            eventually { coldAccount.connectCalls == 2 }
            coldAccount.publishClientControlConnected()
            coldRuntime.onNetworkAvailable()
        } finally {
            connectGate.complete(Unit)
        }
        withTimeout(5_000) { discover.join() }
        assertTrue(coldRuntime.agentConnection.value.agents.any { it.key.hostId == "host-2" })
    }
}
