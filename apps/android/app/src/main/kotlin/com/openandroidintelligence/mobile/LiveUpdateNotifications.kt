package com.openandroidintelligence.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.openandroidintelligence.ui.resources.R as UiR

internal const val LIVE_UPDATE_CHANNEL_ID = "agent-live-task-updates"
// Public opt-in extra added in SDK 36.1. Keep compiling against the 36.0 SDK.
internal const val REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

/** The primary ongoing task surface on devices that support promoted notifications. */
internal class LiveUpdateNotifications(
    private val context: Context,
    private val settings: ReplyNotificationSettings,
) {
    fun update(session: NativeConversationSession): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LIVE_UPDATE_CHANNEL_ID, context.getString(UiR.string.notif_channel_live_update_name), NotificationManager.IMPORTANCE_LOW).apply {
            description = context.getString(UiR.string.notif_channel_live_update_desc)
            setShowBadge(false)
            setSound(null, null)
        })
        // A disconnected stream cannot attest that a remote task is still running.
        val active = session.status.showsLiveUpdate
        if (!active || !settings.enabled.value || !settings.canPostLiveUpdates()) {
            cancel(session.target)
            return false
        }
        try {
            val notification = Api36.build(context, session)
            if (!notification.hasPromotableCharacteristics()) {
                cancel(session.target)
                return false
            }
            manager.notify(liveUpdateTag(session.target), 0, notification)
            return true
        } catch (failure: SecurityException) {
            logReplyFailure("LIVE_UPDATE_DENIED", failure)
            cancel(session.target)
            settings.refreshPermission()
            return false
        }
    }

    fun cancel(target: ReplyNotificationTarget) {
        context.getSystemService(NotificationManager::class.java).cancel(liveUpdateTag(target), 0)
    }

    @RequiresApi(36)
    internal object Api36 {
        fun build(context: Context, session: NativeConversationSession): Notification {
            val queued = session.status == NativeConversationStatus.QUEUED
            val heading = if (queued) context.getString(UiR.string.notif_live_update_heading_queued) else context.getString(UiR.string.notif_live_update_heading_running)
            val preview = notificationReplyExcerpt(session.latestReply, isRunning = true)
                .ifBlank { if (queued) context.getString(UiR.string.notif_live_update_preview_waiting) else context.getString(UiR.string.notif_live_update_preview_running) }
            val pending = PendingIntent.getActivity(context, 0, session.target.intent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val conversationWindow = PendingIntent.getActivity(context, 0, session.target.bubbleIntent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val builder = Notification.Builder(context, LIVE_UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agent_reply)
                .setContentTitle(heading)
                .setContentText(preview)
                .setSubText(session.title)
                .setStyle(Notification.ProgressStyle().setProgressIndeterminate(true))
                .setShortCriticalText(if (queued) context.getString(UiR.string.notif_status_queued) else context.getString(UiR.string.notif_status_running))
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(pending)
                .addAction(Notification.Action.Builder(null, context.getString(UiR.string.notif_action_open_conversation), conversationWindow).build())
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .addExtras(Bundle().apply { putString("reply-account", replyAccountGroup(session.target.profileId, session.target.accountId)) })
            // SDK 36 omits @SdkIntFull on this runtime field even though it uses
            // the same encoding as the release constants accepted by the method.
            @SuppressLint("WrongConstant")
            val minor = Build.getMinorSdkVersion(Build.VERSION.SDK_INT_FULL)
            configurePromotion(builder, minor)
            val notification = builder.build()
            if (notification.hasPromotableCharacteristics()) return notification
            // Some OEMs backport the newer eligibility rules without changing the
            // minor SDK. Ask the real framework, never set FLAG_PROMOTED_ONGOING.
            return builder.setColorized(minor != 0).build()
        }

        // SDK 36.0 checks the colorization request, not FGS/signature colorization
        // permission; 36.1 replaces that requirement with the explicit opt-in extra.
        fun configurePromotion(builder: Notification.Builder, minorSdk: Int): Notification.Builder = builder
            .setColorized(minorSdk == 0)
            .addExtras(Bundle().apply { putBoolean(REQUEST_PROMOTED_ONGOING, true) })
    }
}

internal fun liveUpdateTag(target: ReplyNotificationTarget) =
    "agent-live-" + replyDigest(listOfNotNull(target.profileId, target.accountId, target.conversationId, target.agentId)
        .joinToString("\u0000"))

internal fun cancelLiveUpdateNotifications(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.activeNotifications.filter { it.notification.channelId == LIVE_UPDATE_CHANNEL_ID }.forEach { manager.cancel(it.tag, it.id) }
}

/** 通知故障只记录处理阶段和异常类型，避免记录账号、正文或跳转地址。 */
internal fun logReplyFailure(stage: String, failure: Throwable) {
    android.util.Log.w("ReplyNotifications", "$stage ${failure.javaClass.simpleName}")
}

internal val NativeConversationStatus.showsLiveUpdate: Boolean
    get() = this == NativeConversationStatus.QUEUED || this == NativeConversationStatus.RUNNING
