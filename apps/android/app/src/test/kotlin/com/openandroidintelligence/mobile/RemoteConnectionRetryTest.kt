package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.*
import com.openandroidintelligence.conversation.state.Loadable
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.gateway.remote.network.*
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.remote.runtime.*
import com.openandroidintelligence.gateway.schema.*
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
internal class RemoteConnectionRetryTest : RemoteConnectionFixture() {
    @Test
    fun `冷恢复的连接回调与草稿操作必须在同一队列依次生效`() = withConnectedRuntime { runtime, _ ->
        val controller = requireNotNull(runtime.controller.value)
        eventually { controller.state.value.isOnline && controller.state.value.activeThreadId != null }
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val edit = scope.async(workbenchDispatcher) {
            controller.editDraft("重试时保留的原稿")
            entered.complete(Unit)
            // 暂停本次界面操作，确认连接通知不会越过尚未退出的写入。
            check(release.await(5, TimeUnit.SECONDS))
        }
        try {
            withTimeout(5_000) { entered.await() }
            controller.setRemoteConversationOnline(false)
            assertTrue("工作台队列正被占用，后台通知不能抢先改写状态", controller.state.value.isOnline)
        } finally {
            release.countDown()
            edit.await()
        }
        eventually { !controller.state.value.isOnline }
        controller.flushPendingPersistence()
        assertEquals("重试时保留的原稿", controller.state.value.draft)
    }

    @Test
    fun 离线列表刷新恢复原会话时保留选中的附件和草稿() = withConnectedRuntime { runtime, account ->
        val original = requireNotNull(runtime.controller.value)
        val sessionId = RemoteLocalIds.encode("s1")
        eventually { original.state.value.activeThreadId == sessionId && original.state.value.isOnline }
        withContext(workbenchDispatcher) {
            original.editDraft("尚未提交的草稿")
            original.addAttachment(LocalAttachmentSelection("recovery.txt", "text/plain", AttachmentContentSource {
                ByteArrayInputStream("draft".encodeToByteArray())
            }))
        }
        eventually { original.state.value.attachments.singleOrNull()?.state == AttachmentState.VERIFIED }
        val attachment = original.state.value.attachments.single().id
        account.closeDataConnection(account.channels.last().scope)
        eventually { runtime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE && !original.state.value.isOnline }
        runtime.refreshActiveConversations().join()
        assertSame(original, runtime.controller.value)
        // 重连工作结束时，在线通知已排入工作台。与用户在界面查看结果一样，在同一队列读取快照。
        val restored = withContext(workbenchDispatcher) { original.state.value }
        assertTrue(restored.isOnline)
        assertEquals(sessionId, restored.activeThreadId)
        assertEquals("尚未提交的草稿", restored.draft)
        assertEquals(attachment, restored.attachments.single().id)
        assertEquals(AttachmentState.VERIFIED, restored.attachments.single().state)
    }

    @Test
    fun 失联宽限期内明确撤权直接提示并退出原工作台() = withConnectedRuntime { runtime, account ->
        account.closeDataConnection(account.channels.last().scope)
        eventually { runtime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
        assertNotNull(runtime.agentConnection.value.dataLossStartedAtMs)
        account.failClient("DEVICE_REVOKED")
        eventually { runtime.agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED }
        val state = runtime.agentConnection.value
        assertNull(runtime.controller.value)
        assertNull(state.dataLossStartedAtMs)
        // 即使之前的静默任务尚未退出，撤权错误也必须立即可见。
        val banner = rememberWorkbenchBannerState(state, runtime.workspaceContext.value, Loadable.Idle, false, true)
        assertFalse(banner.offlineBannerVisible)
        assertEquals("DEVICE_REVOKED", banner.bannerError)
        assertTrue(banner.showConnectionStatus)
    }

    @Test
    fun `离线态点击重试全程停留在会话页不踢回登录页且防重复触发`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(grace = 100L),
            delayFn = { ms ->
                if (ms >= 60_000L) backgroundReconnectGate.await() else kotlinx.coroutines.delay(ms)
            },
            customScope = coldScope,
            customAccount = coldAccount,
        )
        val beforeController = coldRuntime.controller.value!!
        val reconnectGate = CompletableDeferred<Unit>()
        val controllerHistory = CopyOnWriteArrayList<WorkbenchController?>()
        val collector = scope.launch {
            coldRuntime.controller.collect { controllerHistory += it }
        }
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE &&
                    coldRuntime.agentConnection.value.offlineConfirmed
            }

            verifyRepeatedRetry(coldRuntime, coldAccount, reconnectGate, beforeController)

            // 2) 恢复网络并再次就地重试：成功升级在线并收起离线标志
            coldAccount.connectGate = null
            coldAccount.nextConnectError = null
            coldRuntime.reconnectInPlace().join()
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    !coldRuntime.agentConnection.value.offlineConfirmed &&
                    beforeController.state.value.isOnline
            }
            assertSame("就地重连成功不能替换控制器实例", beforeController, coldRuntime.controller.value)
            assertTrue("整个离线重连恢复过程控制器从未变为 null（严禁踢回登录页）", controllerHistory.all { it === beforeController })
        } finally {
            reconnectGate.complete(Unit)
            backgroundReconnectGate.complete(Unit)
            collector.cancelAndJoin()
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `数据隧道意外关闭后自动新建连接并恢复当前会话订阅`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline(cachedText = "重连前的本地回复")
        val coldAccount = FakeAccountConnection().apply { initialHistoryText = "重连前的本地回复" }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = ConnectionRecoveryPolicy(
                offlineGracePeriodMillis = 80L,
                graceRetryAttempts = 0,
                graceRetryDelayMillis = 10L,
                backgroundReconnectInitialDelayMillis = 20L,
                backgroundReconnectMaxDelayMillis = 60L,
            ),
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    coldRuntime.controller.value?.state?.value?.isOnline == true
            }
            val controller = requireNotNull(coldRuntime.controller.value)
            val oldChannel = coldAccount.channels.last()

            coldAccount.closeDataConnection(oldChannel.scope)

            eventually {
                coldAccount.channels.size >= 2 &&
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    controller.state.value.isOnline
            }
            val newChannel = coldAccount.channels.last()
            assertTrue("旧数据通道必须先被关闭", oldChannel.closed)
            assertNotEquals("恢复必须使用新的 connectionId", oldChannel.scope.connectionId, newChannel.scope.connectionId)
            assertSame("数据面恢复不得替换当前控制器", controller, coldRuntime.controller.value)
            assertEquals(RemoteLocalIds.encode("s1"), controller.state.value.activeThreadId)
            eventually { newChannel.sessionFollowStreams.containsKey("s1") }
            newChannel.emitAssistantMessage("s1", "新通道实时回复")
            eventually {
                (controller.state.value.timeline as? Loadable.Ready)?.value.orEmpty().any { it.text == "新通道实时回复" }
            }
            coldAccount.closeDataConnection(oldChannel.scope)
            delay(100)
            assertEquals("迟到旧连接关闭不得再次拆毁新连接", 2, coldAccount.channels.size)
            assertFalse(newChannel.closed)
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `Host Presence 从离线到在线立即打断长退避并重建当前数据面`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(),
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually {
                coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    coldRuntime.controller.value?.state?.value?.isOnline == true
            }
            val controller = requireNotNull(coldRuntime.controller.value)
            val oldChannel = coldAccount.channels.last()
            coldAccount.publishHosts(coldAccount.availableHosts.map { if (it.deviceId == "host-1") it.copy(online = false) else it })
            coldAccount.hostOneOffline = true
            coldAccount.closeDataConnection(oldChannel.scope)
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }
            assertEquals("Host 离线且退避等待时不得提前重连", 1, coldAccount.channels.size)

            coldAccount.hostOneOffline = false
            coldAccount.publishHosts(coldAccount.availableHosts.map { if (it.deviceId == "host-1") it.copy(online = true) else it })

            eventually {
                coldAccount.channels.size == 2 &&
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED &&
                    controller.state.value.isOnline
            }
            assertSame(controller, coldRuntime.controller.value)
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `Client控制代际恢复会唤醒失效的数据面`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(),
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED }
            val oldChannel = coldAccount.channels.last()
            coldAccount.closeDataConnection(oldChannel.scope)
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }

            coldAccount.hostOneOffline = false
            coldAccount.publishClientControlConnected()

            eventually {
                coldAccount.channels.size == 2 &&
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED
            }
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `前台恢复立即打断长退避并合并重复唤醒`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(),
            customScope = coldScope,
            customAccount = coldAccount,
        )
        try {
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED }
            val oldChannel = coldAccount.channels.last()
            coldAccount.closeDataConnection(oldChannel.scope)
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.OFFLINE }

            repeat(5) { coldRuntime.onAppForegrounded() }

            eventually {
                coldAccount.channels.size == 2 &&
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED
            }
            delay(100)
            assertEquals("重复前台唤醒不得并发重复建连", 2, coldAccount.channels.size)
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `手动刷新强制重建Client控制面和当前数据面`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val coldAccount = FakeAccountConnection()
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(customScope = coldScope, customAccount = coldAccount)
        try {
            eventually { coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED }
            val controller = requireNotNull(coldRuntime.controller.value)
            val oldChannel = coldAccount.channels.last()

            val connectGate = CompletableDeferred<Unit>()
            coldAccount.connectGate = connectGate
            val firstRefresh = coldRuntime.forceRefreshActiveConnection()
            try {
                eventually { coldAccount.connectCalls == 2 }
                assertEquals(1, coldAccount.forceClientControlReconnectCalls.get())
                assertSame("整链路强刷进行中应合并重复刷新", firstRefresh, coldRuntime.forceRefreshActiveConnection())
            } finally {
                connectGate.complete(Unit)
            }
            withTimeout(5_000) { firstRefresh.join() }

            eventually {
                coldAccount.channels.size == 2 &&
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.CONNECTED
            }
            assertEquals(1, coldAccount.forceClientControlReconnectCalls.get())
            assertTrue(oldChannel.closed)
            assertNotEquals(oldChannel.scope.connectionId, coldAccount.channels.last().scope.connectionId)
            assertSame(controller, coldRuntime.controller.value)
        } finally {
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    @Test
    fun `离线重连仅当服务端明确返回凭据撤销时才退出到登录态并保留错误码`() = runBlocking {
        seedSavedWorkspaceWithCachedTimeline()
        val backgroundReconnectGate = CompletableDeferred<Unit>()
        val coldAccount = FakeAccountConnection().apply {
            nextConnectError = RemoteRpcException("NETWORK_UNREACHABLE")
        }
        val coldRoot = SupervisorJob()
        val coldScope = CoroutineScope(coldRoot + Dispatchers.Default)
        val coldRuntime = buildRuntime(
            policy = delayedRecoveryPolicy(grace = 100L),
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

            coldAccount.nextConnectError = RemoteRpcException("DEVICE_REVOKED")
            coldRuntime.reconnectInPlace().join()
            try {
                eventually {
                    coldRuntime.agentConnection.value.phase == AgentConnectionPhase.AUTH_REVOKED &&
                        coldRuntime.controller.value == null
                }
            } catch (timeout: TimeoutCancellationException) {
                throw AssertionError(
                    "离线凭据撤销未退出到登录态：phase=${coldRuntime.agentConnection.value.phase}, " +
                        "error=${coldRuntime.agentConnection.value.errorCode}, " +
                        "reconnecting=${coldRuntime.agentConnection.value.reconnectingInPlace}, " +
                        "controller=${coldRuntime.controller.value}, connectCalls=${coldAccount.connectCalls}, " +
                        "channelCount=${coldAccount.channels.size}",
                    timeout,
                )
            }
            assertEquals("DEVICE_REVOKED", coldRuntime.agentConnection.value.errorCode)
        } finally {
            backgroundReconnectGate.complete(Unit)
            coldRuntime.logout().join()
            coldRoot.cancelAndJoin()
        }
    }

    private suspend fun verifyRepeatedRetry(coldRuntime: RemoteRuntime, coldAccount: FakeAccountConnection,
        reconnectGate: CompletableDeferred<Unit>, beforeController: WorkbenchController) {
        // 1) 重连进行中：展示 reconnectingInPlace 且防重复点击
        coldAccount.connectGate = reconnectGate
        val callsBeforeRetry = coldAccount.connectCalls
        val firstRetryJob = coldRuntime.reconnectInPlace()
        assertTrue("重连进行中应置位 reconnectingInPlace", coldRuntime.agentConnection.value.reconnectingInPlace)
        assertEquals(AgentConnectionPhase.RECONNECTING, coldRuntime.agentConnection.value.phase)
        eventually { coldAccount.connectCalls == callsBeforeRetry + 1 }

        val secondRetryJob = coldRuntime.reconnectInPlace()
        assertSame("防重入应复用同一重连任务而不重复发起", firstRetryJob, secondRetryJob)

        // 放行但依然失败：停留在会话页，不回登录页
        reconnectGate.complete(Unit)
        firstRetryJob.join()
        assertEquals("单次重连失败仅应发起 1 次建链请求", callsBeforeRetry + 1, coldAccount.connectCalls)
        assertEquals(AgentConnectionPhase.OFFLINE, coldRuntime.agentConnection.value.phase)
        assertTrue(coldRuntime.agentConnection.value.offlineConfirmed)
        assertFalse(coldRuntime.agentConnection.value.reconnectingInPlace)
        assertSame("重连失败后必须保留原工作台控制器", beforeController, coldRuntime.controller.value)
    }
}
