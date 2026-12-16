package com.openandroidintelligence.mobile

import android.app.Application
import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.mobile.conversations.nativeNotificationInput
import com.openandroidintelligence.mobile.RemoteRuntimeRedesignTestData.PRIMARY
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 经工作台和账号边界检查主动聊天的休眠资格。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RemoteClientWorkEligibilityTest : RemoteRuntimeRedesignTestSupport() {
    private val enabled = MutableStateFlow(true)
    override fun accountBoundary(): RemoteAccountConnection = object : RemoteAccountConnection by connection {
        override val clientWorkEnabled get() = enabled.value
        override fun setClientWorkEnabled(enabled: Boolean) {
            this@RemoteClientWorkEligibilityTest.enabled.value = enabled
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
}
