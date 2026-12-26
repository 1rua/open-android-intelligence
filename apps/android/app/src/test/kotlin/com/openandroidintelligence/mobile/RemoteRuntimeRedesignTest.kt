package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.data.remote.RemoteWorkspace
import com.openandroidintelligence.conversation.data.remote.reserveDraftCreation
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.ports.OutgoingMessage
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.text
import com.openandroidintelligence.conversation.model.RemoteTransportRoute
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.rpc.RemoteTransportType
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.CODEX_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.EMPTY_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.HARNESS
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.MAIN_SESSION
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PI_HOST
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TARGET
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.local
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.obj
import com.openandroidintelligence.mobile.conversations.EncryptedConversationMirror
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteRuntimeRedesignTest : RemoteRuntimeRedesignTestSupport() {
    @Test fun `热切换仓储同步转交草稿预选且原页创建优先应用点击时快照`() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        connection.chatReply = { method, _ ->
            when (method) {
                "session/create" -> obj("sessionId" to "captured")
                "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        awaitQuick { it.snapshot.permission?.options?.isNotEmpty() == true }
        val repo = requireNotNull(runtime.hotRepository)
        val metadata = requireNotNull(runtime.repository).metadata
        val scope = requireNotNull(runtime.controller.value).localConversationScope
        metadata.selectDraftPermission("workspace-write")
        assertEquals("workspace-write", metadata.draftPermission?.currentPreset)
        repo.captureDraftCreationSettings("waiting")
        assertNull(metadata.draftPermission?.currentPreset)
        metadata.selectDraftPermission("danger-full-access")
        val id = repo.createConversation(scope, "waiting").id.value
        repo.submitMessage(id, OutgoingMessage(ClientMessageId("sent"), "sent"))
        withTimeout(TEST_TIMEOUT) { sent.await() }
        val commands = connection.channel(PRIMARY).calls.filter { it.endpoint == "commands/execute" }
        assertEquals("/permission workspace-write", commands.single().args.text("line"))
        assertEquals("danger-full-access", metadata.draftPermission?.currentPreset)
    }

    @Test fun `Harness 离页后明确拒绝创建仅给原号重试恢复只读限制`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Unit>()
        connection.harnessPermissionProjection = { current ->
            obj("currentValue" to current, "options" to listOf(obj("value" to "read-only", "name" to "Read")))
        }
        connection.chatReply = { method, _ ->
            when {
                method == "session/create" && started.complete(Unit) -> {
                    release.await()
                    throw RemoteRpcException("CREATE_REJECTED", RemoteDeliveryOutcome.REJECTED)
                }
                method == "session/create" -> obj("sessionId" to "retried")
                method == "session/prompt" -> obj("accepted" to true).also { sent.complete(Unit) }
                else -> null
            }
        }
        openPrimary()
        awaitQuick { it.snapshot.permission?.options?.any { option -> option.value == "read-only" } == true }
        val repo = requireNotNull(runtime.repository)
        val scope = requireNotNull(runtime.controller.value).localConversationScope
        repo.metadata.selectDraftPermission("read-only")
        val first = repo.reserveDraftCreation(stillOwnsDraft = { false })
        val result = async { runCatching { first.createConversation(scope, "original") {} } }
        try {
            withTimeout(TEST_TIMEOUT) { started.await() }
            repo.metadata.enterDraft(discardPrevious = true)
            release.complete(Unit)
            assertEquals("CREATE_REJECTED", (result.await().exceptionOrNull() as RemoteRpcException).code)
            assertNull(repo.metadata.draftPermission?.currentPreset)
            val id = requireNotNull(runtime.hotRepository).createIsolatedConversation(scope, "original").id.value
            repo.submitMessage(id, OutgoingMessage(ClientMessageId("retry"), "retry"))
            withTimeout(TEST_TIMEOUT) { sent.await() }
            val writes = connection.channel(PRIMARY).calls.filter { it.endpoint in setOf("commands/execute", "session/prompt") }
            assertEquals(listOf("commands/execute", "session/prompt"), writes.map { it.endpoint })
            assertEquals("retried", writes.first().args.text("agentId"))
            assertEquals("/permission read-only", writes.first().args.text("line"))
        } finally {
            release.complete(Unit)
        }
    }

    @Test fun `工作台热切换仓储在当前草稿创建时仍把独立请求转交给在线会话`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.chatReply = { method, _ ->
            when {
                method != "session/create" -> null
                started.complete(Unit) -> {
                    release.await()
                    obj("sessionId" to "active")
                }
                else -> obj("sessionId" to "isolated")
            }
        }
        openPrimary()
        val repo = requireNotNull(runtime.hotRepository)
        val scope = requireNotNull(runtime.controller.value).localConversationScope
        val active = async { repo.createConversation(scope, "active-request") }
        try {
            withTimeout(TEST_TIMEOUT) { started.await() }
            val isolated = withTimeout(TEST_TIMEOUT) { repo.createIsolatedConversation(scope, "late-attachment") }
            assertEquals(local("isolated"), isolated.id.value)
            release.complete(Unit)
            assertEquals(local("active"), withTimeout(TEST_TIMEOUT) { active.await() }.id.value)
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun 通知不得从其他端点借用同名会话标题() = runBlocking {
        openPrimary()
        val controller = requireNotNull(runtime.controller.value)
        withTimeout(TEST_TIMEOUT) { controller.state.first { it.threads is Loadable.Ready } }
        val scope = controller.localConversationScope
        val original = ReplyNotificationTarget(scope.profileId, scope.accountId, local(MAIN_SESSION), scope.gatewayId)
        assertEquals(MAIN_SESSION, runtime.notificationTitle(original))
        val other = original.copy(agentId = "other-endpoint")
        assertNull(runtime.notificationTitle(other))
        runtime.switchHost(TARGET).finish()
        assertNull(runtime.notificationTitle(original))
    }

    @Test
    fun 清理异常只记录固定事件与类型且保留取消语义() {
        val cleanup = RemoteWorkspaceCleanup()
        cleanup.close { throw java.io.IOException("内部路径和会话内容") }
        cleanup.logFailureOrThrowCancellation("WORKSPACE_SELECTION_SAVE_FAILED")
        val entry = ShadowLog.getLogsForTag("RemoteRuntime").last()
        assertNull(entry.throwable)
        assertEquals("WORKSPACE_SELECTION_SAVE_FAILED:IOException", entry.msg)
        val cancellation = CancellationException("取消")
        val cancelled = RemoteWorkspaceCleanup()
        cancelled.close { throw cancellation }
        val failure = org.junit.Assert.assertThrows(CancellationException::class.java) {
            cancelled.logFailureOrThrowCancellation("WORKSPACE_SELECTION_SAVE_FAILED")
        }
        assertSame(cancellation, failure)
    }

    @Test
    fun `主通道路由持续同步且临时发现和迟到事件不会污染当前连接`(): Unit = runBlocking {
        openPrimary()
        val observed = CopyOnWriteArrayList<RemoteTransportRoute?>()
        val routeObserver = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            runtime.agentConnection.collect { observed += it.activeTransport }
        }
        try {
            val first = connection.channel(PRIMARY)
            awaitAgent { it.activeTransport == RemoteTransportRoute.LAN }
            first.activeTransport.value = RemoteTransportType.P2P
            awaitAgent { it.activeTransport == RemoteTransportRoute.P2P }
            first.activeTransport.value = RemoteTransportType.TURN
            awaitAgent { it.activeTransport == RemoteTransportRoute.TURN }

            verifyTemporaryDiscoveryRoute(observed)

            val current = connection.channel(PRIMARY)
            val temporary = connection.channel(TARGET)
            assertTrue(temporary.closed)
            temporary.activeTransport.value = RemoteTransportType.TURN
            connection.emitClosure(temporary)
            current.activeTransport.value = RemoteTransportType.RELAY
            awaitAgent { it.activeTransport == RemoteTransportRoute.RELAY }
            assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)

            connection.emitClosure(current)
            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE && it.activeTransport == null }
            current.activeTransport.value = RemoteTransportType.TURN
            assertNull(runtime.agentConnection.value.activeTransport)
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
        } finally {
            routeObserver.cancelAndJoin()
        }
    }

    @Test
    fun 同一工作区抢先恢复后不再保留失联横幅() = runBlocking {
        openPrimary()
        val old = connection.channel(PRIMARY)
        val sessionId = awaitQuick { it.conversationId != null }.conversationId
        val destination = runtime.workspaceContext.value.activeWorkspace
        // 在已收到断网通知、后台清理尚未执行时立即浏览另一台电脑，随后返回原工作区。
        val discovery = launch(Dispatchers.Unconfined) {
            runtime.agentConnection.first { it.dataLossStartedAtMs != null && it.activeTransport == null }
            runtime.discover(connection.host(TARGET)).finish()
        }
        runtime.onNetworkLost()
        discovery.finish()
        assertTrue(old.closed)
        assertActive(PRIMARY, "harness")
        assertEquals(destination, runtime.workspaceContext.value.activeWorkspace)
        assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
        val restored = runtime.agentConnection.value
        assertNull("重挂原工作区后应清除失联时间", restored.dataLossStartedAtMs)
        assertNull(restored.dataLossReason)
        assertFalse(rememberWorkbenchBannerState(restored, runtime.workspaceContext.value, Loadable.Idle, false, false).offlineBannerVisible)
        // 网络回调退场时不得再次清掉新连接已经挂回的会话控制。
        assertEquals(RemoteTransportRoute.LAN, restored.activeTransport)
        assertEquals(sessionId, runtime.quickControlState.value.conversationId)
    }

    @Test
    fun `切宿主优先匹配当前后端并保留目标宿主其他后端`(): Unit = runBlocking {
        openPrimary()
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "harness")
        runtime.switchHost(PRIMARY).finish()
        openPrimary(backend = "codex", session = CODEX_SESSION)

        runtime.switchHost(connection.host(TARGET)).finish()
        assertActive(TARGET, "codex")
        assertEquals(setOf("harness", "codex"), backends(TARGET))
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        awaitAgent { it.activeTransport == RemoteTransportRoute.RELAY }
    }

    @Test
    fun `没有同后端时优先恢复目标宿主记忆 无记忆时选第一个可用后端`(): Unit = runBlocking {
        openPrimary()
        runtime.switchHost(PI_HOST).finish()
        assertActive(PI_HOST, "pi")
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "harness")
        runtime.selectAgent(agent(TARGET, "codex"), initialThreadId = local(CODEX_SESSION)).finish()
        assertActive(TARGET, "codex")
        runtime.switchHost(PI_HOST).finish()
        assertActive(PI_HOST, "pi")

        restartRuntime()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeAgent == agent(PI_HOST, "pi") }
        assertTrue("冷启动恢复后目标宿主必须位于目录中", runtime.agentConnection.value.hosts.any { it.deviceId == TARGET })
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "codex")
    }

    @Test
    fun `目标宿主无法连接或没有后端时原工作台与连接继续可用`(): Unit = runBlocking {
        openPrimary()
        awaitAgent { it.activeTransport == RemoteTransportRoute.LAN }
        val oldController = requireNotNull(runtime.controller.value)
        val oldChannel = connection.channel(PRIMARY)
        val oldAccount = runtime.agentConnection.value.account
        val oldWorkspace = runtime.workspaceContext.value.activeWorkspace
        oldController.editDraft("当前会话的未发送草稿")

        val connectionEntered = CompletableDeferred<Unit>()
        val rejectConnection = CompletableDeferred<Unit>()
        connection.connectHook = { hostId ->
            if (hostId == TARGET) {
                connectionEntered.complete(Unit)
                rejectConnection.await()
                throw RemoteRpcException("HOST_UNREACHABLE")
            }
        }
        val switch = runtime.switchHost(TARGET)
        try {
            withTimeout(TEST_TIMEOUT) { connectionEntered.await() }
            assertEquals(TARGET, runtime.agentConnection.value.switchingHostId)
            assertTrue(runtime.agentConnection.value.busy)
            assertNull(runtime.agentConnection.value.errorCode)
            assertSame(oldController, runtime.controller.value)
        } finally {
            rejectConnection.complete(Unit)
        }
        switch.finish()
        assertEquals("HOST_UNREACHABLE", runtime.agentConnection.value.errorCode)
        runtime.switchHost(connection.host(EMPTY_HOST)).finish()
        assertEquals("REMOTE_BACKEND_UNAVAILABLE", runtime.agentConnection.value.errorCode)

        assertActive(PRIMARY, "harness")
        assertSame(oldController, runtime.controller.value)
        assertEquals(oldWorkspace, runtime.workspaceContext.value.activeWorkspace)
        assertEquals(oldAccount, runtime.agentConnection.value.account)
        assertEquals(local(MAIN_SESSION), oldController.state.value.activeThreadId)
        assertEquals("当前会话的未发送草稿", oldController.state.value.draft)
        assertTrue(oldController.state.value.isOnline)
        assertFalse(oldChannel.closed)
        assertEquals(RemoteTransportRoute.LAN, runtime.agentConnection.value.activeTransport)
        oldChannel.activeTransport.value = RemoteTransportType.P2P
        awaitAgent { it.activeTransport == RemoteTransportRoute.P2P }
        assertTrue(runtime.switchHost("missing-host").isCompleted)
    }

    @Test
    fun `切宿主时工作区流提前结束会保留原工作台`(): Unit = runBlocking {
        openPrimary()
        val previous = requireNotNull(runtime.controller.value)
        connection.workspaceEndsBeforeBaselineForHost = TARGET

        runtime.switchHost(TARGET).finish()

        assertActive(PRIMARY, "harness")
        assertEquals("REMOTE_CONNECTION_FAILED", runtime.agentConnection.value.errorCode)
        assertSame(previous, runtime.controller.value)
        assertTrue(previous.state.value.isOnline)
        assertTrue(connection.channel(TARGET).closed)
    }

    @Test
    fun `切宿主遇到协程取消时保留原工作台且不发布连接错误`(): Unit = runBlocking {
        openPrimary()
        val previous = requireNotNull(runtime.controller.value)
        connection.connectHook = { if (it == TARGET) throw CancellationException() }

        val switching = runtime.switchHost(TARGET)
        switching.finish()

        assertTrue(switching.isCancelled)
        assertActive(PRIMARY, "harness")
        assertNull(runtime.agentConnection.value.errorCode)
        assertSame(previous, runtime.controller.value)
        assertTrue(previous.state.value.isOnline)
    }

    @Test
    fun `清理资源时继续释放其余句柄并优先传播取消`() {
        val cleanup = RemoteWorkspaceCleanup()
        val storageFailure = java.io.IOException("LOCAL_CLOSE_FAILED")
        val cancellation = CancellationException()
        var lastHandleClosed = false

        cleanup.close { throw storageFailure }
        cleanup.close { throw cancellation }
        cleanup.close { lastHandleClosed = true }

        val failure = org.junit.Assert.assertThrows(CancellationException::class.java, cleanup::throwIfFailed)
        assertTrue(lastHandleClosed)
        assertSame(cancellation, failure)
        assertEquals(listOf(storageFailure), failure.suppressed.toList())
    }

    @Test
    fun `切宿主时密钥提供方失败会发布错误并关闭候选通道`(): Unit = runBlocking {
        openPrimary()
        val previous = requireNotNull(runtime.controller.value)
        connection.workspaceHook = { host ->
            if (host == TARGET) keyCreationHook = { throw java.security.ProviderException("KEYSTORE_UNAVAILABLE") }
        }
        try {
            runtime.switchHost(TARGET).finish()
            assertActive(PRIMARY, "harness")
            assertEquals("KEYSTORE_UNAVAILABLE", runtime.agentConnection.value.errorCode)
            assertSame(previous, runtime.controller.value)
            assertTrue(previous.state.value.isOnline)
            assertTrue(connection.channel(TARGET).closed)
        } finally {
            keyCreationHook = {}
        }
    }

    @Test
    fun `冷启动补齐握手新增后端且同宿主切 Agent 保留完整目录`(): Unit = runBlocking {
        connection.primaryCapabilities = setOf(HARNESS)
        openPrimary()
        assertEquals(setOf("harness"), backends(PRIMARY))
        runtime.discover(connection.host(TARGET)).finish()
        assertEquals(setOf("harness", "codex"), backends(TARGET))

        restartRuntime()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeAgent == agent(PRIMARY, "harness") }
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(TARGET))
        val mainChannel = connection.channel(PRIMARY)
        runtime.selectAgent(agent(PRIMARY, "codex"), initialThreadId = local(CODEX_SESSION)).finish()
        assertActive(PRIMARY, "codex")
        assertSame(mainChannel, connection.channel(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(PRIMARY))
        assertEquals(setOf("harness", "codex"), backends(TARGET))
    }

    @Test
    fun `重排其他工作区保留未拖拽会话且离线首帧使用最新顺序`(): Unit = runBlocking {
        openPrimary()
        val first = workspace("one")
        val second = workspace("two")
        runtime.selectWorkspace(second, initialThreadId = local("s2")).finish()
        val secondController = requireNotNull(runtime.controller.value)
        val secondScope = secondController.localConversationScope
        withTimeout(TEST_TIMEOUT) {
            secondController.state.first { state -> (state.threads as? Loadable.Ready)?.value?.size == 3 }
        }
        val initialOrder = listOf("s4", "s3", "s2").map(::local)
        runtime.reorderWorkspaceThreads(second, initialOrder).finish()
        val baseline = runtime.readLocalOrganization(secondScope)
        assertEquals(initialOrder, baseline.customOrder)
        assertEquals(baseline, runtime.workspaceContext.value.organizationsByWorkspace[second.endpoint.key])

        runtime.selectWorkspace(first, initialThreadId = local(MAIN_SESSION)).finish()
        val firstController = requireNotNull(runtime.controller.value)
        val firstOrganization = runtime.readLocalOrganization(firstController.localConversationScope)
        val mirror = EncryptedConversationMirror(context, secondScope, key)
        try {
            assertEquals(baseline, requireNotNull(mirror.load()).organization)
            runtime.reorderWorkspaceThreads(runtime.endpointId(second.endpoint.key), listOf(local("s3"), local("s3"))).finish()
            val moved = runtime.readLocalOrganization(secondScope)
            assertEquals(baseline.revision + 1, moved.revision)
            assertEquals(ConversationSortMode.CUSTOM, moved.sortMode)
            assertEquals(listOf("s3", "s4", "s2").map(::local), moved.customOrder)
            assertEquals(moved, runtime.workspaceContext.value.organizationsByWorkspace[second.endpoint.key])
            assertEquals(moved, requireNotNull(mirror.load()).organization)
            assertSame(firstController, runtime.controller.value)
            assertEquals(firstOrganization, runtime.readLocalOrganization(firstController.localConversationScope))

            connection.connectHook = { throw RemoteRpcException("NETWORK_UNREACHABLE") }
            runtime.onNetworkLost()
            awaitAgent { it.phase == AgentConnectionPhase.OFFLINE && it.activeTransport == null }
            val firstOfflineOrganization = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                val offline = withTimeout(TEST_TIMEOUT) { runtime.controller.first { it?.localConversationScope == secondScope } }
                requireNotNull(offline).state.value.organization
            }
            runtime.selectWorkspace(second).finish()
            assertEquals(moved, firstOfflineOrganization.await())
            assertEquals(second.endpoint.key, runtime.workspaceContext.value.activeWorkspace)
            assertFalse(requireNotNull(runtime.controller.value).state.value.isOnline)
        } finally {
            mirror.closeStore()
        }
    }

    private suspend fun verifyTemporaryDiscoveryRoute(observed: List<RemoteTransportRoute?>) {
        val discoveryEntered = CompletableDeferred<Unit>()
        val completeDiscovery = CompletableDeferred<Unit>()
        connection.workspaceHook = { hostId ->
            if (hostId == TARGET) {
                discoveryEntered.complete(Unit)
                completeDiscovery.await()
            }
        }
        val discovery = runtime.discover(connection.host(TARGET))
        try {
            withTimeout(TEST_TIMEOUT) { discoveryEntered.await() }
            assertEquals(RemoteTransportType.RELAY, connection.channel(TARGET).activeTransport.value)
            assertFalse(RemoteTransportRoute.RELAY in observed)
        } finally {
            completeDiscovery.complete(Unit)
        }
        discovery.finish()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED && it.activeTransport != null }
        assertFalse("临时发现使用的中继路由不能出现在主连接上", RemoteTransportRoute.RELAY in observed)
    }

    private fun backends(hostId: String): Set<String> = runtime.agentConnection.value.agents
        .filter { it.key.hostId == hostId }.map { it.key.backendId.value }.toSet()

    private fun workspace(id: String): RemoteWorkspace = runtime.workspaceContext.value.workspaces.single { it.endpoint.key.workspaceId == id }
}
