package com.openandroidintelligence.mobile.e2e

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.openandroidintelligence.mobile.AndroidReplyNotificationPublisher
import com.openandroidintelligence.mobile.NativeConversationSession
import com.openandroidintelligence.mobile.NativeConversationStatus
import com.openandroidintelligence.mobile.ReplyNotificationSettings
import com.openandroidintelligence.mobile.ReplyNotificationTarget
import com.openandroidintelligence.mobile.replyCompletionPreferences
import com.openandroidintelligence.ui.resources.R as UiR
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf

// 清理本轮测试使用的通知和设置，再通过真实通知发布器观测状态。
internal class FullTurnNotifications(private val context: Context) {
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val all: List<Notification> get() = shadowOf(manager).allNotifications
    val publisher: AndroidReplyNotificationPublisher

    init {
        replyCompletionPreferences(context, "profile_e2e", "account_e2e").edit().clear().commit()
        context.getSharedPreferences("agent-reply-alert-settings", 0).edit().clear().commit()
        if (Build.VERSION.SDK_INT >= 33) {
            shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        manager.cancelAll()
        publisher = AndroidReplyNotificationPublisher(context, ReplyNotificationSettings(context))
    }

    fun title(notification: Notification): String? {
        val style = Notification.Builder.recoverBuilder(context, notification).style as? Notification.MessagingStyle
        return style?.conversationTitle?.toString() ?: notification.extras.getString(Notification.EXTRA_TITLE)
    }

    fun assertTitleFallbackAndUpdate() {
        val target = ReplyNotificationTarget("profile_e2e", "account_e2e", "conv_opaque_b64_987654321")
        val defaultLocalizedTitle = context.getString(UiR.string.notif_conv_default_title)

        // 场景 A: 标题未就绪 (title 为空)，必须回退为本地化默认标题，绝不泄露编码 ID 或截断 Base64
        val sessionWithoutTitle = NativeConversationSession(
            target = target,
            generationId = "gen_c7_1",
            title = "",
            status = NativeConversationStatus.RUNNING,
            latestReply = "处理中...",
            updatedAt = System.currentTimeMillis()
        )
        publisher.update(sessionWithoutTitle, alert = false)

        val notifA = all.single()
        val titleA = title(notifA)
        assertEquals("未提供标题时回退到默认本地化标题", defaultLocalizedTitle, titleA)
        assertFalse("回退标题绝不可包含会话编码 ID", titleA?.contains("987654321") == true)
        assertFalse("回退标题绝不可使用旧版截断前缀'会话 '", titleA?.startsWith("会话 ") == true)

        // 场景 B: 收到真实标题更新（"修复多模态图片发送"）并转为终态 COMPLETED
        val realUpdatedTitle = "修复多模态图片发送"
        val sessionWithUpdatedTitle = sessionWithoutTitle.copy(
            title = realUpdatedTitle,
            status = NativeConversationStatus.COMPLETED,
            latestReply = "任务处理完毕",
            updatedAt = System.currentTimeMillis()
        )
        publisher.update(sessionWithUpdatedTitle, alert = true)

        val notifB = all.single()
        assertEquals("终态常驻标记必须清除", 0, notifB.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue("终态必须支持滑动清除", notifB.flags and Notification.FLAG_AUTO_CANCEL != 0)
        val titleB = title(notifB)
        assertEquals("更新后通知必须展示真实会话标题", realUpdatedTitle, titleB)
        assertFalse("真实标题绝不可包含编码 ID", titleB?.contains("987654321") == true)
        assertFalse("真实标题绝不以旧版'会话 '开头", titleB?.startsWith("会话 ") == true)
    }
}
