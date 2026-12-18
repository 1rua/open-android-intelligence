package com.openandroidintelligence.mobile

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class NativeNotificationPublisherTest : NativeConversationNotificationFixture() {
    @Test
    fun t1_F4_01_Completed_Cancels_Live_Update_And_Posts_Reply_Notification() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile", "account", "conversation-test-f4-01")
        val manager = context.getSystemService(NotificationManager::class.java)

        // 1. 运行态：设置 FLAG_ONGOING_EVENT
        val running = NativeConversationSession(target, "gen-1", "真实会话任务", NativeConversationStatus.RUNNING, "正在执行任务...", updatedAt = clock)
        publisher.update(running, false)
        val runningNotif = manager.activeNotifications.single()
        assertTrue("运行态必须包含常驻标志", runningNotif.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)

        // 2. 完成态：收到 COMPLETED，必须清除常驻通知并弹出可滑动清除完成通知
        val completed = NativeConversationSession(target, "gen-1", "真实会话任务", NativeConversationStatus.COMPLETED, "任务顺利完成！", updatedAt = clock)
        publisher.update(completed, true)
        val completedNotif = manager.activeNotifications.single()
        assertEquals("完成通知必须投递在 REPLY_CHANNEL_ID", REPLY_CHANNEL_ID, completedNotif.notification.channelId)
        assertEquals("完成态通知绝不能标记为 ongoing", 0, completedNotif.notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("完成态通知必须设置 autoCancel（可滑动清除）", completedNotif.notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val style = Notification.Builder.recoverBuilder(context, completedNotif.notification).style as Notification.MessagingStyle
        assertEquals("真实会话任务", style.conversationTitle.toString())
    }

    @Test
    fun t1_F4_02_Error_Cancels_Live_Update_And_Posts_Reply_Notification() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile", "account", "conversation-test-f4-02")
        val manager = context.getSystemService(NotificationManager::class.java)

        val running = NativeConversationSession(target, "gen-2", "执行失败测试", NativeConversationStatus.RUNNING, "处理中...", updatedAt = clock)
        publisher.update(running, false)
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT != 0)

        // 报错态 FAILED：常驻通知取消，弹出非 ongoing 错误提醒
        val failed = NativeConversationSession(target, "gen-2", "执行失败测试", NativeConversationStatus.FAILED, "发生异常，执行中断", updatedAt = clock)
        publisher.update(failed, true)
        val failedNotif = manager.activeNotifications.single()
        assertEquals("失败通知必须投递在 REPLY_CHANNEL_ID", REPLY_CHANNEL_ID, failedNotif.notification.channelId)
        assertEquals("失败态通知绝不能标记为 ongoing", 0, failedNotif.notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("失败态通知必须设置 autoCancel", failedNotif.notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun t1_F4_03_Cancelled_Cancels_Live_Update_And_Posts_Reply_Notification() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile", "account", "conversation-test-f4-03")
        val manager = context.getSystemService(NotificationManager::class.java)

        val running = NativeConversationSession(target, "gen-3", "用户打断测试", NativeConversationStatus.RUNNING, "正在生成...", updatedAt = clock)
        publisher.update(running, false)
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT != 0)

        // 打断态 CANCELLED：常驻通知取消，弹出非 ongoing 打断提醒
        val cancelled = NativeConversationSession(target, "gen-3", "用户打断测试", NativeConversationStatus.CANCELLED, "已由用户取消", updatedAt = clock)
        publisher.update(cancelled, true)
        val cancelledNotif = manager.activeNotifications.single()
        assertEquals(REPLY_CHANNEL_ID, cancelledNotif.notification.channelId)
        assertEquals(0, cancelledNotif.notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(cancelledNotif.notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
    }

    @Test
    fun t1_F4_05_Real_Title_In_Notification() {
        val realTitle = "端到端系统架构设计方案"
        coordinator = NativeConversationNotifications(
            context = context,
            scope = scope,
            publish = { session, alert -> publications += session to alert },
            titleFor = { realTitle },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        accept(message("conversation.message.delta", "方案前缀", 1))
        val currentSession = coordinator.sessions.value.single()
        assertEquals("通知会话标题必须采用真实标题", realTitle, currentSession.title)
        assertFalse("标题绝不可包含编码ID", currentSession.title.contains("conversation"))

        accept(message("conversation.message.completed", "最终答案", 2))
        accept(status("completed", 3))
        assertEquals(realTitle, publications.last().first.title)
    }

    @Test
    fun t2_F4_01_Title_Fallback_Does_Not_Leak_Conversation_Id() {
        // 当 titleFor 返回 null 时，必须回退到本地化默认标题，绝不可截取并泄露会话 ID
        val customTargetId = "base64EncodedOpaqueId123456"
        val customInput = notificationFact(
            "profile",
            "account",
            "fact-1",
            clock,
            "conversation.message.delta",
            """{"conversationId":"$customTargetId","messageId":"msg-1","sender":"assistant","parts":[{"type":"text","text":"你好"}],"revision":1}""",
        )
        coordinator = NativeConversationNotifications(
            context = context,
            scope = scope,
            publish = { session, alert -> publications += session to alert },
            titleFor = { null },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")
        accept(customInput)

        val session = coordinator.sessions.value.single()
        assertFalse("回退标题绝不可包含会话ID的后12位", session.title.contains(customTargetId.takeLast(12)))
        assertFalse("回退标题绝不可包含会话ID", session.title.contains(customTargetId))
        val defaultTitle = context.getString(com.openandroidintelligence.ui.resources.R.string.notif_conv_default_title)
        assertEquals("未获取到标题时应回退为本地化默认标题", defaultTitle, session.title)
    }

    @Test
    fun t2_F4_02_Title_With_Special_Characters_And_Emoji() {
        val specialTitle = "🔥 架构设计 & PR #42 [v2.0] / (Release) 🎯"
        coordinator = NativeConversationNotifications(
            context = context,
            scope = scope,
            publish = { session, alert -> publications += session to alert },
            titleFor = { specialTitle },
            now = { clock },
            throttleMillis = 0,
        )
        coordinator.bind("profile", "account")

        accept(message("conversation.message.completed", "完成", 1))
        accept(status("completed", 2))
        assertEquals(specialTitle, coordinator.sessions.value.single().title)
    }

    @Test
    fun t2_F4_03_Consecutive_Generations_Transition_Lifecycle() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile", "account", "multi-turn-target")
        val manager = context.getSystemService(NotificationManager::class.java)

        // Turn 1: RUNNING -> COMPLETED
        publisher.update(NativeConversationSession(target, "turn-1", "第一轮", NativeConversationStatus.RUNNING, "思考中", updatedAt = clock), false)
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        publisher.update(NativeConversationSession(target, "turn-1", "第一轮", NativeConversationStatus.COMPLETED, "回答1", updatedAt = clock), true)
        assertEquals(0, manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT)

        // Turn 2: RUNNING -> FAILED
        publisher.update(NativeConversationSession(target, "turn-2", "第二轮", NativeConversationStatus.RUNNING, "再次生成", updatedAt = clock + 1), false)
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        publisher.update(NativeConversationSession(target, "turn-2", "第二轮", NativeConversationStatus.FAILED, "执行失败", updatedAt = clock + 2), true)
        assertEquals(0, manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT)

        // Turn 3: RUNNING -> CANCELLED
        publisher.update(NativeConversationSession(target, "turn-3", "第三轮", NativeConversationStatus.RUNNING, "第三次生成", updatedAt = clock + 3), false)
        assertTrue(manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        publisher.update(NativeConversationSession(target, "turn-3", "第三轮", NativeConversationStatus.CANCELLED, "打断", updatedAt = clock + 4), true)
        assertEquals(0, manager.activeNotifications.single().notification.flags and Notification.FLAG_ONGOING_EVENT)
    }
}
