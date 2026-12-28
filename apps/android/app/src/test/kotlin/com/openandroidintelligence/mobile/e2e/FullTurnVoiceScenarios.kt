package com.openandroidintelligence.mobile.e2e

import android.app.Notification
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.workbench.MessageTimeline
import com.openandroidintelligence.mobile.NativeConversationSession
import com.openandroidintelligence.mobile.NativeConversationStatus
import com.openandroidintelligence.mobile.REPLY_CHANNEL_ID
import com.openandroidintelligence.mobile.ReplyNotificationTarget
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

// 联合验证会话状态、语音发送门禁、时间线和通知。
internal class FullTurnVoiceScenarios(
    private val compose: ComposeContentTestRule,
    private val coroutineScope: CoroutineScope,
    private val notifications: FullTurnNotifications,
) {
    fun voiceCompletionRestoresMicrophone() {
        // Combo 4 (F4 + F7): 会话发送语音消息后，进入 RUNNING 发布常驻通知；
        // 收到最终回复完成 (COMPLETED)，常驻通知取消，弹出可滑动清除的完成通知，麦克风恢复就绪
        val gateway = FakeWorkbenchGateway()
        val controller = openVoiceThread(gateway)

        val target = ReplyNotificationTarget("profile_e2e", "account_e2e", "session_1")

        // 1. 发送语音后进入 RUNNING 状态：发布真实常驻进度通知，麦克风锁定
        gateway.generationId.value = "gen_turn_1"
        gateway.generationState.value = GenerationState.RUNNING
        compose.waitForIdle()
        assertFalse("任务进行中麦克风门禁处于锁定状态", controller.canSendVoiceAttachment("session_1"))

        val runningSession = NativeConversationSession(
            target = target,
            generationId = "gen_turn_1",
            title = "语音问答会话",
            status = NativeConversationStatus.RUNNING,
            latestReply = "语音识别完成，助手处理中...",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(runningSession, alert = false)

        val runningNotifs = notifications.all
        assertEquals("运行中必须仅存在一条通知", 1, runningNotifs.size)
        val ongoingNotif = runningNotifs.single()
        assertEquals(REPLY_CHANNEL_ID, ongoingNotif.channelId)
        assertTrue("运行态通知必须是常驻 ongoing 状态 (FLAG_ONGOING_EVENT)", ongoingNotif.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse("运行态通知绝不可自动清除", ongoingNotif.flags and Notification.FLAG_AUTO_CANCEL != 0)

        assertVoiceCompletionNotification(runningSession)

        // 3. 服务端进入终态：注意 generationId 残留，验证 R7 修复
        gateway.generationState.value = GenerationState.COMPLETED
        compose.waitForIdle()

        // 4. 真实断言：麦克风在终态原子复位解锁
        assertTrue("终态通知触发时麦克风原子复位解锁（R7 修复保证）", controller.canSendVoiceAttachment("session_1"))
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        controller.cancel()
    }

    private fun assertVoiceCompletionNotification(runningSession: NativeConversationSession) {
        // 2. Turn 完成转移到 COMPLETED：常驻通知取消，弹出可滑动清除的完成通知
        val completedSession = runningSession.copy(
            status = NativeConversationStatus.COMPLETED,
            latestReply = "这是给您的语音回复最终答案",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(completedSession, alert = true)

        val finishNotifs = notifications.all
        assertEquals("完成态必须保留一条终态通知", 1, finishNotifs.size)
        val finishNotif = finishNotifs.single()
        assertEquals(REPLY_CHANNEL_ID, finishNotif.channelId)
        assertEquals("终态通知绝不能标记为 ongoing", 0, finishNotif.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("终态通知必须设置 autoCancel 可滑动清除", finishNotif.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val finishTitle = notifications.title(finishNotif)
        assertEquals("完成通知必须显示真实会话标题", "语音问答会话", finishTitle)
        assertFalse("完成通知标题绝不包含编码 ID", finishTitle?.contains("session_1") == true)
    }

    fun userInterruptRestoresMicrophone() {
        // Combo 5 (F4 + F5 + F7): 思维链流式刷字中途用户主动点击打断 (CANCELLED)
        // 验证：UI 呈现中断标记、常驻进度通知取消转为非 ongoing 打断提醒，麦克风与发送锁恢复可用
        val gateway = FakeWorkbenchGateway()
        val controller = openVoiceThread(gateway)

        val target = ReplyNotificationTarget("profile_e2e", "account_e2e", "conv_interrupt_1")

        // 1. 运行态：流式输出中，麦克风锁定，发布常驻通知
        gateway.generationId.value = "gen_stream_1"
        gateway.generationState.value = GenerationState.RUNNING
        compose.waitForIdle()
        assertFalse("思维链流式刷字进行中麦克风处于锁定状态", controller.canSendVoiceAttachment("session_1"))

        val runningSession = NativeConversationSession(
            target = target,
            generationId = "gen_stream_1",
            title = "中断测试会话",
            status = NativeConversationStatus.RUNNING,
            latestReply = "推导中...",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(runningSession, alert = false)
        assertTrue(notifications.all.single().flags and Notification.FLAG_ONGOING_EVENT != 0)

        assertInterruptedThoughtVisible()

        // 3. 用户打断状态机跃迁：CANCEL_REQUESTED -> CANCELLED
        gateway.generationState.value = GenerationState.CANCEL_REQUESTED
        compose.waitForIdle()
        assertFalse("打断请求在途中麦克风保持闭合", controller.canSendVoiceAttachment("session_1"))

        gateway.generationState.value = GenerationState.CANCELLED
        compose.waitForIdle()

        assertCancelledNotification(runningSession)

        // 4. 打断终态验证：麦克风与发送锁立即恢复就绪
        assertTrue("打断后麦克风及发送锁立即复位恢复就绪", controller.canSendVoiceAttachment("session_1"))
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        controller.cancel()
    }

    private fun assertCancelledNotification(runningSession: NativeConversationSession) {
        // 打断进入终态后，更新通知并检查清除标记。
        val cancelledSession = runningSession.copy(
            status = NativeConversationStatus.CANCELLED,
            latestReply = "任务已被用户取消",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(cancelledSession, alert = true)

        val notif = notifications.all.single()
        assertEquals("打断后通知绝不能标记为 ongoing", 0, notif.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("打断后通知必须具备 autoCancel", notif.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    private fun assertInterruptedThoughtVisible() {
        // 2. 界面展示思维链打断卡片
        val reasoning = listOf(MessageReasoning("r1", "推导步骤尚未完成", 0, false))
        val entry = assistantEntry(text = "", streaming = false, reasoning = reasoning)

        compose.showTimeline(entry, GenerationState.CANCELLED)
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("思考过程").assertIsDisplayed().performClick()
        compose.onNodeWithText("思考已中断", substring = true).assertIsDisplayed()
    }

    fun voiceQueueStreamsToCompletion() {
        // Combo 8 (F5 + F7): 录音发送排队 -> 流式刷字 -> 结束恢复
        val gateway = FakeWorkbenchGateway()
        val controller = openVoiceThread(gateway)

        // 1. 排队态：麦克风处于禁用锁定状态
        gateway.generationState.value = GenerationState.QUEUED
        compose.waitForIdle()
        assertFalse("排队态麦克风必须处于禁用锁定状态", controller.canSendVoiceAttachment("session_1"))
        assertEquals(GenerationState.QUEUED, controller.state.value.generation)

        // 2. 流式态：思考与正文逐 Token 刷新，麦克风保持禁用
        gateway.generationState.value = GenerationState.RUNNING
        compose.waitForIdle()
        val streamState = mutableStateOf("正在组织语言...")
        compose.setContent {
            MaterialTheme {
                MessageTimeline(
                    entries = listOf(assistantEntry(text = streamState.value, streaming = true)),
                    generation = GenerationState.RUNNING,
                )
            }
        }
        compose.onNodeWithText("正在组织语言...").assertIsDisplayed()
        assertFalse("流式刷字进行中麦克风保持禁用锁定", controller.canSendVoiceAttachment("session_1"))

        // 3. 完成态：麦克风重置使能
        gateway.generationState.value = GenerationState.COMPLETED
        compose.waitForIdle()
        assertTrue("生成完成后麦克风门禁重置使能", controller.canSendVoiceAttachment("session_1"))
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        controller.cancel()
    }

    fun voiceConversationCompletesFullTurn() {
        // Scenario 1: 用户语音输入 -> 思考刷字 -> 工具调用 -> 回答完成 -> 通知刷新 -> 麦克风重置
        val gateway = FakeWorkbenchGateway()
        val controller = openVoiceThread(gateway)

        // 1. 发送前检查麦克风就绪
        assertTrue("会话开启初始麦克风就绪可用", controller.canSendVoiceAttachment("session_1"))

        val target = ReplyNotificationTarget("profile_e2e", "account_e2e", "conv_voice_turn_1")

        // 2. 用户发送语音，常驻通知挂起 (真实通知组件)
        gateway.generationId.value = "gen_turn_1"
        gateway.generationState.value = GenerationState.RUNNING
        compose.waitForIdle()
        assertFalse("语音发送及执行中麦克风门禁闭合锁定", controller.canSendVoiceAttachment("session_1"))

        val runningSession = NativeConversationSession(
            target = target,
            generationId = "gen_turn_1",
            title = "系统控制会话",
            status = NativeConversationStatus.RUNNING,
            latestReply = "正在处理语音指令...",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(runningSession, alert = false)

        val runningNotifs = notifications.all
        assertEquals(1, runningNotifs.size)
        val ongoingNotif = runningNotifs.single()
        assertEquals(REPLY_CHANNEL_ID, ongoingNotif.channelId)
        assertTrue("任务执行中必须保持 ongoing 常驻通知", ongoingNotif.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse(ongoingNotif.flags and Notification.FLAG_AUTO_CANCEL != 0)

        assertVoiceToolReplyVisible()

        assertFullVoiceTurnCompletionNotification(runningSession)

        // 6. 麦克风恢复：验证真实状态机门禁，即使 generationId 残留也允许下一次录音 (R7 核心断言)
        gateway.generationState.value = GenerationState.COMPLETED
        compose.waitForIdle()

        assertTrue("Turn 结束后麦克风恢复就绪，可录制并发送下一轮语音", controller.canSendVoiceAttachment("session_1"))
        assertEquals(GenerationState.COMPLETED, controller.state.value.generation)
        controller.cancel()
    }

    private fun assertVoiceToolReplyVisible() {
        // 3. 服务端返回流式思考与工具调用与最终回复
        val text = """
            <tool_call name="device_volume">
              <command>set_volume 80</command>
              <result status="success">Volume updated to 80%</result>
            </tool_call>
            音量已成功调至 80%。
        """.trimIndent()
        val reasoning = listOf(MessageReasoning("r1", "分析用户调音意图", 0, true))
        val entry = assistantEntry(text = text, streaming = false, reasoning = reasoning)

        compose.showTimeline(entry, GenerationState.COMPLETED)

        // 4. UI 验证
        compose.onNodeWithText("执行过程", substring = true).assertDoesNotExist()
        compose.onNodeWithText("1 次工具调用").assertIsDisplayed().performClick()
        compose.onNodeWithText("[device_volume]").assertIsDisplayed()
        compose.onNodeWithText("音量已成功调至 80%。").assertIsDisplayed()
        compose.onNodeWithText("此消息没有可显示的文本").assertDoesNotExist()
    }

    private fun assertFullVoiceTurnCompletionNotification(runningSession: NativeConversationSession) {
        // 5. 任务完成，常驻通知取消并弹出可滑动清除的完成通知
        val completedSession = runningSession.copy(
            status = NativeConversationStatus.COMPLETED,
            latestReply = "音量已成功调至 80%。",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(completedSession, alert = true)

        val finalNotifs = notifications.all
        assertEquals(1, finalNotifs.size)
        val finalNotif = finalNotifs.single()
        assertEquals(REPLY_CHANNEL_ID, finalNotif.channelId)
        assertEquals("任务完成时常驻通知必须被取消，不再是 ongoing", 0, finalNotif.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("任务完成通知必须具备 autoCancel 可滑动清除", finalNotif.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val notifTitle = notifications.title(finalNotif)
        assertEquals("完成通知必须显示真实会话标题", "系统控制会话", notifTitle)
        assertFalse("通知标题绝不可包含会话 ID", notifTitle?.contains("conv_voice_turn_1") == true)
    }

    fun failureAndInterruptRestoreMicrophone() {
        // Scenario 5: 语音发送或流式生成中异常断开或打断，硬件释放、发送锁解开、通知取消
        val gateway = FakeWorkbenchGateway()
        val controller = openVoiceThread(gateway)

        val target = ReplyNotificationTarget("profile_e2e", "account_e2e", "conv_err_1")

        // 1. 运行态：发送锁激活、麦克风锁定，挂起常驻通知
        gateway.generationId.value = "gen_err_1"
        gateway.generationState.value = GenerationState.RUNNING
        compose.waitForIdle()
        assertFalse("运行中麦克风处于锁定状态", controller.canSendVoiceAttachment("session_1"))

        val runningSession = NativeConversationSession(
            target = target,
            generationId = "gen_err_1",
            title = "故障恢复测试会话",
            status = NativeConversationStatus.RUNNING,
            latestReply = "任务执行中...",
            updatedAt = System.currentTimeMillis()
        )
        notifications.publisher.update(runningSession, alert = false)
        val runningNotif = notifications.all.single()
        assertTrue("运行态必须是常驻通知", runningNotif.flags and Notification.FLAG_ONGOING_EVENT != 0)

        assertVoiceFailureNotification(runningSession)

        gateway.generationState.value = GenerationState.FAILED
        compose.waitForIdle()

        // 3. 真实发送锁与麦克风断言：状态正确，麦克风门禁自动恢复就绪
        assertEquals(GenerationState.FAILED, controller.state.value.generation)
        assertTrue("异常终止后发送锁解除，麦克风门禁自动恢复就绪", controller.canSendVoiceAttachment("session_1"))

        // 4. 模拟打断恢复验证 (CANCELLED)
        gateway.generationState.value = GenerationState.CANCELLED
        compose.waitForIdle()
        assertEquals(GenerationState.CANCELLED, controller.state.value.generation)
        assertTrue("打断恢复后麦克风门禁保持可用", controller.canSendVoiceAttachment("session_1"))
        controller.cancel()
    }

    private fun assertVoiceFailureNotification(runningSession: NativeConversationSession) {
        // 2. 发生异常转为 FAILED：常驻通知取消，弹出非 ongoing、autoCancel 的失败通知
        val failedSession = runningSession.copy(
            status = NativeConversationStatus.FAILED,
            latestReply = "连接断开，任务执行失败",
            updatedAt = System.currentTimeMillis(),
        )
        notifications.publisher.update(failedSession, alert = true)

        val activeNotifs = notifications.all
        assertEquals(1, activeNotifs.size)
        val failedNotif = activeNotifs.single()
        assertEquals(REPLY_CHANNEL_ID, failedNotif.channelId)
        assertEquals("失败终态常驻通知被取消，FLAG_ONGOING_EVENT 必须为 0", 0, failedNotif.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("失败通知必须设置 autoCancel 可滑动清除", failedNotif.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val failedTitle = notifications.title(failedNotif)
        assertEquals("失败通知必须保留真实会话标题", "故障恢复测试会话", failedTitle)
    }

    private fun openVoiceThread(gateway: FakeWorkbenchGateway): WorkbenchController {
        val controller = createWorkbenchController(coroutineScope, gateway)
        controller.openThread("session_1")
        compose.waitForIdle()
        return controller
    }
}
