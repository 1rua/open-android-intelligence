package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.Messenger
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.remote.rpc.RemoteDeliveryOutcome
import com.openandroidintelligence.gateway.remote.rpc.RemoteRpcException
import com.openandroidintelligence.gateway.remote.runtime.RemoteAccountConnectionState
import com.openandroidintelligence.mobile.conversations.nativeNotificationInput
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TARGET
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.agent
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.TEST_TIMEOUT
import com.openandroidintelligence.mobile.assistant.AssistantBridgeService
import com.openandroidintelligence.mobile.assistant.AssistantScreenImportBridgeFixture.Bridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

/** 经工作台和账号边界检查主动聊天的休眠资格。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteClientWorkEligibilityTest : RemoteRuntimeRedesignTestSupport() {
    private val enabled = MutableStateFlow(true)
    private val standbyAllowed = MutableStateFlow(false)
    private val standbyRunning = MutableStateFlow(false)
    private var beforeConnect: suspend () -> Unit = {}
    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val hostStandbyEnabled = standbyAllowed
        override val standbyActive = standbyRunning
        override val clientWorkEnabled get() = enabled.value
        override fun setClientWorkEnabled(enabled: Boolean) {
            this@RemoteClientWorkEligibilityTest.enabled.value = enabled
        }

        override suspend fun connect(hostDeviceId: String) = run {
            beforeConnect()
            if (!clientWorkEnabled) throw RemoteRpcException("CLIENT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
            connection.connect(hostDeviceId)
        }
    }

    @Test
    fun 空闲后台不响应网络唤醒且回到前台立即恢复原会话() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        runtime.onAppBackgrounded()
        assertFalse("空闲聊天退到后台应允许休眠", enabled.value)
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        runtime.onNetworkAvailable(routeChanged = true)
        assertSame(old, connection.channel(PRIMARY))
        assertFalse(enabled.value)
        runtime.onAppForegrounded()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertTrue(enabled.value)
        assertSame(workbench, runtime.controller.value)
        assertTrue(workbench.state.value.isOnline)
    }

    @Test
    fun 空闲禁止后台待命时锁屏或退后台均恢复原会话并允许切换电脑与后端() = runBlocking {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        RemoteAppVisibility(context, owner.lifecycle, { visible ->
            if (visible) runtime.onAppForegrounded() else runtime.onAppBackgrounded()
        }, runtime::onAppStarting).start()
        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val thread = workbench.state.value.activeThreadId
        workbench.editDraft("恢复前输入的草稿")
        repeat(2) { cycle ->
            val old = connection.channel(PRIMARY)
            if (cycle == 0) {
                context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
                shadowOf(Looper.getMainLooper()).idle()
            } else owner.lifecycle.currentState = Lifecycle.State.CREATED
            assertFalse("未授权待命且空闲时应休眠", enabled.value)
            // 失效发生在休眠入口，前台恢复不能依赖迟到的关闭通知。
            old.close()
            if (cycle == 0) {
                context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
                shadowOf(Looper.getMainLooper()).idle()
            } else owner.lifecycle.currentState = Lifecycle.State.RESUMED

            withTimeout(5_000) {
                workbench.state.first { it.isOnline && connection.channel(PRIMARY) !== old }
                connection.channel(PRIMARY).awaitStream("session/follow")
            }
            assertSame(workbench, runtime.controller.value)
            assertEquals(thread, workbench.state.value.activeThreadId)
            assertEquals("恢复前输入的草稿", workbench.state.value.draft)
        }
        runtime.switchHost(TARGET).finish()
        assertActive(TARGET, "harness")
        val targetChannel = connection.channel(TARGET)
        runtime.selectAgent(agent(TARGET, "codex")).finish()
        assertActive(TARGET, "codex")
        assertSame(targetChannel, connection.channel(TARGET))
    }

    @Test
    fun 解锁发现旧电脑失效后用户切换优先于在途恢复() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val old = connection.channel(PRIMARY)
        runtime.onAppBackgrounded()
        old.close()
        val openingPrimary = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.connectHook = { hostId ->
            if (hostId == PRIMARY) {
                openingPrimary.complete(Unit)
                release.await()
            }
        }
        try {
            runtime.onAppForegrounded()
            openingPrimary.finish()
            runtime.switchHost(TARGET).finish()
            assertActive(TARGET, "harness")
            // 原电脑的迟到恢复和关闭通知都不得撤销新选择。
            release.complete(Unit)
            connection.emitClosure(old)
            assertActive(TARGET, "harness")
            assertTrue(requireNotNull(runtime.controller.value).state.value.isOnline)
        } finally {
            release.complete(Unit)
            connection.connectHook = {}
        }
    }

    @Test
    fun 解锁时旧通道失效且暂不能重连仍会在网络恢复后重新挂载原工作台() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val current = requireNotNull(runtime.controller.value)
        val previous = connection.channel(PRIMARY)
        current.editDraft("待恢复")
        runtime.onAppBackgrounded()
        // 模拟解锁时连接服务暂未放行，探测先发现旧数据通道已失效。
        previous.onDescribe = { enabled.value = false }
        previous.describeFailure = RemoteRpcException("TRANSPORT_CLOSED", RemoteDeliveryOutcome.NOT_SENT)
        runtime.onAppForegrounded()
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertTrue(previous.closed)
        assertFalse(current.state.value.isOnline)
        enabled.value = true
        runtime.onNetworkAvailable()
        awaitAgent { it.phase == AgentConnectionPhase.CONNECTED }
        assertSame(current, runtime.controller.value)
        assertTrue(current.state.value.isOnline)
        assertTrue(previous !== connection.channel(PRIMARY))
        assertEquals("待恢复", current.state.value.draft)
    }

    @Test
    fun 回前台确认原通道健康后原样复用() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        val described = CompletableDeferred<Unit>()
        old.onDescribe = { described.complete(Unit) }

        runtime.onAppBackgrounded()
        assertFalse(enabled.value)
        runtime.onAppForegrounded()
        described.finish()
        assertTrue(workbench.state.value.isOnline)
        assertSame(workbench, runtime.controller.value)
        assertSame(old, connection.channel(PRIMARY))
    }

    @Test
    fun 在线手动刷新退出前台后保留连接直至目录完成(): Unit = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        connection.workspaceHook = { entered.complete(Unit); release.await() }
        try {
            val job = runtime.refreshActiveConversations()
            withTimeout(TEST_TIMEOUT) { entered.await() }
            runtime.onAppBackgrounded()
            assertTrue("用户触发的刷新仍有读取在途", enabled.value)
            release.complete(Unit)
            job.finish()
            withTimeout(TEST_TIMEOUT) { enabled.first { !it } }
        } finally {
            release.complete(Unit)
            connection.workspaceHook = {}
        }
    }

    @Test
    fun 空闲客户端由两个手动入口合并唤醒并恢复原会话() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val threadId = workbench.state.value.activeThreadId
        workbench.editDraft("留在原会话的草稿")
        val old = connection.channel(PRIMARY)
        runtime.onAppBackgrounded()
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }
        assertFalse(enabled.value)
        val attempting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        beforeConnect = { attempting.complete(Unit); release.await() }
        try {
            val refresh = runtime.refreshActiveConversations()
            attempting.finish()
            assertSame(refresh, runtime.reconnectInPlace())
            release.complete(Unit)
            refresh.finish()
            assertEquals(AgentConnectionPhase.CONNECTED, runtime.agentConnection.value.phase)
            val restored = connection.channel(PRIMARY)
            assertFalse(restored === old)
            restored.awaitStream("session/follow")
            assertSame(workbench, runtime.controller.value)
            assertTrue(workbench.state.value.isOnline)
            assertEquals(threadId, workbench.state.value.activeThreadId)
            assertEquals("留在原会话的草稿", workbench.state.value.draft)
            assertFalse("手动重连结束后后台空闲仍可休眠", enabled.value)
        } finally {
            release.complete(Unit)
            beforeConnect = {}
        }
    }

    @Test
    @Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
    fun 后台唤起已鉴权助理可接回原工作区且关闭后重新休眠() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val main = requireNotNull(runtime.controller.value)
        val old = connection.channel(PRIMARY)
        runtime.onAppBackgrounded()
        old.close()
        connection.emitClosure(old)
        awaitAgent { it.phase == AgentConnectionPhase.OFFLINE }

        val intent = Intent(context, AssistantBridgeService::class.java)
        val instance = AssistantBridgeService().also { it.runtimeForTest = runtime }
        val service = ServiceController.of(instance, intent).create()
        try {
            val bridge = Bridge(Messenger(service.get().onBind(intent)), context.cacheDir, runtime::reattachAssistantSession)
            bridge.send("connect")
            val session = requireNotNull(bridge.state.sessionId)
            assertFalse(bridge.state.sessionReady)
            bridge.send("presence") {
                putString("token", "invalid")
                putBoolean("visible", true)
            }
            assertFalse("未鉴权的可见消息不能唤醒连接", enabled.value)

            bridge.send("presence") { putBoolean("visible", true) }
            assertTrue("可见助理应能在会话挂接前唤醒连接", enabled.value)
            bridge.await { bridge.state.connected && bridge.state.sessionReady }
            assertEquals(session, bridge.state.sessionId)
            assertSame(main, runtime.controller.value)
            // 会话可用后，重连任务仍可能在同步目录。等它完成再检验最后一个窗口退出后的休眠。
            bridge.send("presence") { putBoolean("visible", false) }
            bridge.await { !enabled.value }
            bridge.send("presence") { putBoolean("visible", true) }
            assertTrue(enabled.value)
            bridge.send("disconnect")
            assertFalse("最后一个助理退出后空闲连接应重新休眠", enabled.value)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun 已在进行的回复结束后无需重新进入前台便能休眠() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        val workbench = requireNotNull(runtime.controller.value)
        val local = workbench.localConversationScope
        val conversation = ConversationId(requireNotNull(workbench.state.value.activeThreadId))
        fun record(status: AgentMessageStatus, sequence: Long) {
            val fact = VerifiedConversationEvent.MessageStatus("event-$sequence", System.currentTimeMillis(),
                conversation, "user", ClientMessageId("request"), status, sequence, null, "turn")
            runtime.nativeConversationNotifications.accept(requireNotNull(nativeNotificationInput(
                local.profileId, local.accountId, local.gatewayId, fact,
            )))
        }
        record(AgentMessageStatus.DELIVERED, 1)
        assertTrue(runtime.nativeConversationNotifications.sessions.value.single().isRunning)
        runtime.onAppBackgrounded()
        assertTrue(enabled.value)
        record(AgentMessageStatus.COMPLETED, 2)
        assertFalse(runtime.nativeConversationNotifications.sessions.value.single().isRunning)
        assertFalse(enabled.value)
    }

    @Test
    fun 合法启动请求接管前短时保留在线连接且失败后释放() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        standbyAllowed.value = true
        val original = connection.channel(PRIMARY)
        runtime.clientActivity.standbyRequested { true }
        try {
            runtime.onAppBackgrounded()
            assertTrue("服务接管期间允许保留已有 Client", enabled.value)
            assertSame(original, connection.channel(PRIMARY))
            assertFalse(original.closed)
        } finally {
            runtime.clientActivity.standbyRequestFinished()
        }
        assertFalse("接管失败后空闲 Client 应释放", enabled.value)
    }

    @Test
    fun 服务接管转交正常待命资格且撤销授权后立即允许休眠() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        standbyAllowed.value = true
        runtime.clientActivity.standbyRequested { true }
        runtime.onAppBackgrounded()
        standbyRunning.value = true
        runtime.clientActivity.standbyRequestFinished()
        assertTrue(enabled.value)
        standbyAllowed.value = false
        standbyRunning.value = false
        withTimeout(TEST_TIMEOUT) { enabled.first { !it } }
        assertFalse(enabled.value)
    }

    @Test
    fun 系统豁免缺失或Client尚未上线时不能借接管窗口保持连接() = runBlocking {
        runtime.onAppForegrounded()
        openPrimary()
        standbyAllowed.value = true
        runtime.clientActivity.standbyRequested { false }
        runtime.onAppBackgrounded()
        assertFalse(enabled.value)
        runtime.clientActivity.standbyRequestFinished()

        runtime.onAppForegrounded()
        connection.state.value = RemoteAccountConnectionState.READY
        runtime.clientActivity.standbyRequested { true }
        runtime.onAppBackgrounded()
        assertFalse(enabled.value)
        runtime.clientActivity.standbyRequestFinished()
    }
}
