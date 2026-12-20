package com.openandroidintelligence.mobile.phone.standby

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.openandroidintelligence.control.remote.PhoneControlActivity
import com.openandroidintelligence.control.remote.PhoneControlActivityState
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.mobile.LiveUpdateNotifications
import com.openandroidintelligence.mobile.MainActivity
import com.openandroidintelligence.mobile.R
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** 只在真实操控期间展示，独立于聊天提醒和待命服务，不在通知中暴露请求内容。 */
internal class PhoneControlNotifications(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var command: Pair<String, PendingIntent>? = null

    fun observe(scope: CoroutineScope, visibility: StateFlow<Boolean>) = scope.launch(Dispatchers.Main.immediate) {
        // 用户从系统设置返回时，重新核对通知和实况权限。
        combine(PhoneLocalControlUiRegistry.activity, visibility) { activity, _ -> activity }.collect(::update)
    }

    private fun update(activity: PhoneControlActivityState) {
        try {
            val id = activity.activityId
            if (command?.first != id) cancelCommand()
            if (id == null || activity.status == PhoneControlActivity.IDLE || !canNotify()) {
                cancelCommand()
                manager.cancel(ID)
                return
            }
            val channel = channel() ?: return
            val paused = activity.status == PhoneControlActivity.PAUSED
            if (Build.VERSION.SDK_INT >= 36 && channel.importance > NotificationManager.IMPORTANCE_MIN &&
                postLive(id, paused)) return
            manager.notify(ID, notification(id, paused).build())
        } catch (failure: SecurityException) {
            cancelCommand()
            Log.w(TAG, "PHONE_CONTROL_NOTIFICATION_DENIED " + failure.javaClass.simpleName)
        }
    }

    private fun cancelCommand() {
        command?.second?.cancel()
        command = null
    }

    private fun actionIntent(id: String, paused: Boolean): PendingIntent {
        command?.takeIf { it.first == id }?.let { return it.second }
        val intent = Intent(context, PhoneControlNotificationReceiver::class.java)
            .setAction(if (paused) RESUME else PAUSE).putExtra(ACTIVITY_ID, id)
        // 旧按钮不能通过更新参数拿到新一轮标识。只允许本轮通知持有新建的不可变操作。
        return PendingIntent.getBroadcast(context, ID, intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            .also { command = id to it }
    }

    @RequiresApi(36)
    private fun postLive(id: String, paused: Boolean): Boolean {
        return try {
            if (!manager.canPostPromotedNotifications()) return false
            val live = promoted(notification(id, paused), paused) ?: return false
            manager.notify(ID, live)
            true
        } catch (failure: SecurityException) {
            Log.w(TAG, "LIVE_UPDATE_DENIED " + failure.javaClass.simpleName)
            false
        } catch (failure: IllegalArgumentException) {
            Log.w(TAG, "LIVE_UPDATE_UNSUPPORTED " + failure.javaClass.simpleName)
            false
        }
    }

    private fun canNotify() = manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    private fun channel(): NotificationChannel? {
        val title = context.getString(UiR.string.phone_control_channel)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        })
        return manager.getNotificationChannel(CHANNEL)
    }

    private fun notification(id: String, paused: Boolean): Notification.Builder {
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val title = if (paused) UiR.string.phone_control_paused_title else UiR.string.phone_control_active_title
        val button = if (paused) UiR.string.phone_control_resume_action else UiR.string.phone_control_pause_action
        val action = Notification.Action.Builder(null, context.getString(button), actionIntent(id, paused))
            .setAuthenticationRequired(paused).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_agent_reply)
            .setContentTitle(context.getString(title))
            .setContentIntent(PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .addAction(action)
    }

    /** 兼容 Android 16 初版与后续系统的实况条件，最终是否提升由系统决定。 */
    @RequiresApi(36)
    private fun promoted(builder: Notification.Builder, paused: Boolean): Notification? {
        val chip = if (paused) UiR.string.phone_control_paused_chip else UiR.string.phone_control_active_chip
        builder.setShortCriticalText(context.getString(chip))
        if (!paused) builder.setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
        return LiveUpdateNotifications.Api36.buildPromoted(builder).takeIf { it.hasPromotableCharacteristics() }
    }

    private companion object {
        const val ID = 2403
        const val CHANNEL = "phone-control-activity"
        const val TAG = "OAI-Remote-Phone"
    }
}

private const val PAUSE = "com.openandroidintelligence.mobile.PAUSE_PHONE_CONTROL"
private const val RESUME = "com.openandroidintelligence.mobile.RESUME_PHONE_CONTROL"
private const val ACTIVITY_ID = "phoneControlActivityId"

/** 通知仅可改变当前轮次的暂停状态，迟到、重复或锁屏时的继续操作无效。 */
class PhoneControlNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(ACTIVITY_ID) ?: return
        when (intent.action) {
            PAUSE -> PhoneLocalControlUiRegistry.setPaused(true, id)
            RESUME -> if (context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false)
                PhoneLocalControlUiRegistry.setPaused(false, id)
        }
    }
}
