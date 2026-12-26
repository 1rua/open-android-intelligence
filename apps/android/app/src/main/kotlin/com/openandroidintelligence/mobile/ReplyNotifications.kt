package com.openandroidintelligence.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.pm.PackageManager
import android.content.LocusId
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import com.openandroidintelligence.ui.resources.R as UiR

/** 会话回复提醒单独管理自身的系统通知设置。 */
class ReplyNotificationSettings(
    private val context: Context,
    private val preferences: SharedPreferences = context.getSharedPreferences("agent-reply-alert-settings", Context.MODE_PRIVATE),
) {
    private val permissionStateLock = Any()
    private val permissionCheckSequence = AtomicLong(0L)
    private val _enabled = MutableStateFlow(preferences.getBoolean("enabled", true))
    val enabled = _enabled.asStateFlow()
    private val _allowed = MutableStateFlow(isAllowed())
    val allowed = _allowed.asStateFlow()
    private val _liveUpdatesAllowed = MutableStateFlow(canPostLiveUpdates())
    val liveUpdatesAllowed = _liveUpdatesAllowed.asStateFlow()
    val liveUpdatesSupported: Boolean get() = Build.VERSION.SDK_INT >= 36
    val postNotificationsPermissionRequired: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val permissionRequested: Boolean get() = preferences.getBoolean("permission-requested", false)

    fun shouldRequestPermission(): Boolean = postNotificationsPermissionRequired && !permissionRequested &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    /** 偏好持久化成功后再更新界面状态。 */
    fun setEnabled(enabled: Boolean): Boolean {
        if (!preferences.edit().putBoolean("enabled", enabled).commitOrLog(TAG)) return false
        _enabled.value = enabled
        if (!enabled) context.getSystemService(NotificationManager::class.java).let { manager ->
            manager.activeNotifications.filter { it.notification.channelId in setOf(REPLY_CHANNEL_ID, LIVE_UPDATE_CHANNEL_ID) }.forEach { manager.cancel(it.tag, it.id) }
        }
        return true
    }

    fun markPermissionRequested() {
        preferences.edit().putBoolean("permission-requested", true).commitOrLog(TAG)
    }

    internal data class PermissionSnapshot(val allowed: Boolean, val liveUpdatesAllowed: Boolean)

    /** 分配递增的权限检查代次，用于丢弃晚到的旧结果。 */
    internal fun beginPermissionCheck(): Long = permissionCheckSequence.incrementAndGet()

    /** 仅读取当前系统权限快照，不直接修改状态或清理通知。 */
    internal fun readPermissionSnapshot(): PermissionSnapshot =
        PermissionSnapshot(allowed = isAllowed(), liveUpdatesAllowed = canPostLiveUpdates())

    /** 仅在代次仍为最新且调用方仍有效时提交状态并按需清理实时更新通知。 */
    internal fun applyPermissionSnapshot(
        generation: Long,
        snapshot: PermissionSnapshot,
        shouldApply: () -> Boolean = { true },
    ): Boolean = synchronized(permissionStateLock) {
        if (!isCurrentPermissionCheck(generation, shouldApply)) return@synchronized false
        _allowed.value = snapshot.allowed
        _liveUpdatesAllowed.value = snapshot.liveUpdatesAllowed
        val shouldCancel = !enabled.value || !snapshot.liveUpdatesAllowed
        if (shouldCancel && isCurrentPermissionCheck(generation, shouldApply)) {
            cancelLiveUpdateNotifications(context)
        }
        true
    }

    private fun isCurrentPermissionCheck(generation: Long, shouldApply: () -> Boolean): Boolean =
        generation == permissionCheckSequence.get() && shouldApply()

    fun refreshPermission() {
        val generation = beginPermissionCheck()
        applyPermissionSnapshot(generation, readPermissionSnapshot())
    }

    fun canPostLiveUpdates(): Boolean {
        if (Build.VERSION.SDK_INT < 36 || !isAllowed()) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel(LIVE_UPDATE_CHANNEL_ID)
        return (channel == null || channel.importance > NotificationManager.IMPORTANCE_MIN) && manager.canPostPromotedNotifications()
    }

    fun liveUpdatesSettingsIntent(): Intent? = if (Build.VERSION.SDK_INT >= 36) {
        Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else null

    fun isAllowed(): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        // A missing channel on a fresh install has not been blocked by the user.
        val channel = manager.getNotificationChannel(REPLY_CHANNEL_ID)
        val runtimePermissionGranted = !postNotificationsPermissionRequired ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return runtimePermissionGranted &&
            manager.areNotificationsEnabled() && (channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE)
    }
}

internal const val REPLY_CHANNEL_ID = "agent-task-replies"
private const val REPLY_ACTION = "com.openandroidintelligence.mobile.OPEN_AGENT_REPLY"
private const val TAG = "ReplyNotifications"

/**
 * 一条回复提醒指向的账号、Agent 与会话。
 *
 * [agentId] 只有原生 `/agents` 会话才有：同一个账号下不同 Agent 的会话 ID 各自
 * 独立，不带上 Agent 就会把两个 Agent 的同名会话当成同一个通知身份。平台旧帧
 * 没有 Agent 概念，保持为 null，路由和摘要算法都与历史版本一致。
 */
internal data class ReplyNotificationTarget(
    val profileId: String,
    val accountId: String,
    val conversationId: String,
    val agentId: String? = null,
) {
    fun bubbleIntent(context: Context): Intent = BubbleConversationActivity.intent(context, this)
    fun intent(context: Context): Intent = Intent(context, MainActivity::class.java)
        .setAction(REPLY_ACTION)
        .setData(Uri.Builder().scheme("oai-reply").authority("conversation")
            .appendPath(profileId).appendPath(accountId).appendPath(conversationId)
            .also { builder -> agentId?.let(builder::appendPath) }.build())
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    /**
     * 会话在账号内的唯一身份。
     *
     * 平台旧链路没有 Agent 维度，保持纯会话 ID，历史围栏的摘要才不变；原生会话
     * 加上 Agent，避免同一个会话 ID 在另一个 Agent 下命中别人的去重记录。
     */
    internal fun identityKey(): String = if (agentId == null) conversationId else "$conversationId\u0000$agentId"

    companion object {
        fun from(intent: Intent): ReplyNotificationTarget? {
            val uri = intent.data ?: return null
            if (intent.action != REPLY_ACTION || uri.scheme != "oai-reply" || uri.host != "conversation") return null
            val parts = uri.pathSegments
            // 3 段是平台旧链路，4 段是原生 Agent 会话；其它形状一律不认。
            if (parts.size !in 3..4 || parts.any { it.isBlank() }) return null
            return ReplyNotificationTarget(parts[0], parts[1], parts[2], parts.getOrNull(3))
        }
    }
}

internal class AndroidReplyNotificationPublisher(
    private val context: Context,
    private val settings: ReplyNotificationSettings,
    /**
     * 会话是否正被系统助理界面展示。
     *
     * 助理界面已经把这轮回复放在用户眼前时，再弹通知或气泡只是重复打扰；
     * 这里只抑制通知，不改变任何订阅或投递状态——界面离开后下一帧会重新发布。
     */
    private val suppress: (ReplyNotificationTarget) -> Boolean = { false },
) {
    private val publishedShortcuts = mutableMapOf<String, String>()
    private val liveUpdates = LiveUpdateNotifications(context, settings)
    fun post(target: ReplyNotificationTarget, generationId: String) {
        update(NativeConversationSession(target, generationId, status = NativeConversationStatus.COMPLETED, updatedAt = System.currentTimeMillis()), true)
    }

    fun cancel(target: ReplyNotificationTarget) {
        context.getSystemService(NotificationManager::class.java).cancel(notificationTag(target), 0)
        liveUpdates.cancel(target)
    }

    fun forget(target: ReplyNotificationTarget) {
        cancel(target)
        val shortcutId = "agent-conversation-${notificationTag(target)}"
        val shortcuts = context.getSystemService(ShortcutManager::class.java)
        // 固定到桌面的快捷方式由用户管理，遗忘会话时一起禁用。
        shortcutOperation {
            shortcuts.disableShortcuts(listOf(shortcutId))
            shortcuts.removeDynamicShortcuts(listOf(shortcutId))
            shortcuts.removeLongLivedShortcuts(listOf(shortcutId))
        }
        publishedShortcuts.remove(shortcutId)
    }

    fun update(session: NativeConversationSession, alert: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(REPLY_CHANNEL_ID, context.getString(UiR.string.notif_channel_reply_name), NotificationManager.IMPORTANCE_DEFAULT)
            .apply { description = context.getString(UiR.string.notif_channel_reply_desc); setAllowBubbles(true) })
        // 助理界面已展示这条会话：撤回已发布的通知，也不再以气泡重复打扰用户。
        if (suppress(session.target)) {
            cancel(session.target)
            return
        }
        val activeForLiveUpdate = session.status.showsLiveUpdate
        if (!activeForLiveUpdate) {
            // 终态或断连时先彻底退出常驻 Live Update 进度通知，再决定是否发布普通回复通知。
            liveUpdates.cancel(session.target)
        }
        val hasLiveUpdate = if (activeForLiveUpdate) liveUpdates.update(session) else false
        if (!settings.enabled.value || !settings.isAllowed()) return
        val tag = notificationTag(session.target)
        if (!alert && session.status == NativeConversationStatus.COMPLETED && session.latestReply.isBlank()) {
            // 终态早于正文到达时先撤下 Live Update 且不闪现空占位通知，等待正文补齐后统一提醒。
            manager.cancel(tag, 0)
            return
        }
        publishReply(manager, ReplyNotice(session, tag), activeForLiveUpdate, hasLiveUpdate, alert)
    }

    private fun publishReply(
        manager: NotificationManager, reply: ReplyNotice, activeForLiveUpdate: Boolean, hasLiveUpdate: Boolean, alert: Boolean,
    ) {
        val tag = reply.tag
        val keepBubble = hasLiveUpdate && userSelectedBubble(manager, reply.shortcutId, tag)
        val bubble = reply.bubble(keepBubble)
        if (hasLiveUpdate && (!keepBubble || bubble == null)) {
            manager.cancel(tag, 0)
            return
        }
        val notification = reply.build(activeForLiveUpdate, hasLiveUpdate || !alert, bubble)
        // 发送前系统可能刚刚撤销通知权限。
        try {
            manager.notify(tag, 0, notification)
        } catch (failure: SecurityException) {
            logReplyFailure("REPLY_NOTIFICATION_DENIED", failure)
            settings.refreshPermission()
        }
    }

    private inner class ReplyNotice(val session: NativeConversationSession, val tag: String) {
        val target = session.target
        // 底层保留空标题，系统快捷方式和通知展示必须使用非空的本地化名称。
        val title = ContextInjectionFilter.sanitizeSummaryText(session.title)
            .ifBlank { context.getString(UiR.string.notif_conv_default_title) }
        val shortcutId = "agent-conversation-$tag"
        val icon = Icon.createWithResource(context, R.drawable.ic_agent_bubble)
        val participantKey = replyDigest("${target.profileId}\u0000${target.accountId}")
        val localUser = Person.Builder().setName(context.getString(UiR.string.notif_person_local_user)).setKey("user-$participantKey").setBot(false).build()
        val agent = Person.Builder().setName("Agent").setKey("agent-$participantKey")
            .setBot(true).setIcon(icon).build()
        val bubbleIntent = target.bubbleIntent(context)
        val shortcutManager = context.getSystemService(ShortcutManager::class.java)
        val accountGroup = replyAccountGroup(target.profileId, target.accountId)
        val shortcut = ShortcutInfo.Builder(context, shortcutId).setShortLabel(title)
            .setActivity(android.content.ComponentName(context, MainActivity::class.java))
            .setCategories(setOf("android.shortcut.conversation"))
            .setLongLived(true).setPersons(arrayOf(localUser, agent)).setIcon(icon)
            .setExtras(android.os.PersistableBundle().apply { putString("reply-account", accountGroup) })
            .setLocusId(LocusId(shortcutId)).setIntent(bubbleIntent).build()

        fun bubble(keepBubble: Boolean): Notification.BubbleMetadata? = shortcutOperation {
                if (publishedShortcuts[shortcutId] != title) {
                    shortcutManager.enableShortcuts(listOf(shortcutId))
                    shortcutManager.pushDynamicShortcut(shortcut)
                    publishedShortcuts[shortcutId] = title
                }
                Notification.BubbleMetadata.Builder(shortcutId).setDesiredHeight(640)
                    .setSuppressNotification(keepBubble).build()
        }

        fun build(activeForLiveUpdate: Boolean, silent: Boolean, bubbleMetadata: Notification.BubbleMetadata?): Notification {
            val pendingIntent = PendingIntent.getActivity(context, 0, target.intent(context), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val heading = heading(session)
            val preview = preview(session)
            val style = Notification.MessagingStyle(localUser)
                .setConversationTitle(title).addMessage(preview, session.updatedAt, agent)
            val contentTitle = if (session.isRunning) heading else title
            return Notification.Builder(context, REPLY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agent_reply)
                .setContentTitle(contentTitle)
                .setContentText(preview)
                .setSubText(heading)
                .setStyle(style)
                .setShortcutId(shortcutId)
                .setLocusId(LocusId(shortcutId))
                .setBubbleMetadata(bubbleMetadata)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .addExtras(android.os.Bundle().apply { putString("reply-account", accountGroup) })
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOngoing(activeForLiveUpdate)
                .setAutoCancel(!activeForLiveUpdate)
                .setOnlyAlertOnce(silent)
                .apply {
                    if (silent) {
                        setGroup("silent-$tag")
                        setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
                    }
                }
                .setContentIntent(pendingIntent)
                .addAction(Notification.Action.Builder(null, context.getString(UiR.string.notif_action_open_conversation),
                    PendingIntent.getActivity(context, 0, bubbleIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build())
                .build()
        }
    }

    private fun heading(session: NativeConversationSession): String {
        if (!session.isRunning || session.lastOutcome == null) return statusHeading(session.status)
        return when (session.lastOutcome) {
            NativeConversationStatus.COMPLETED -> context.getString(UiR.string.notif_reply_heading_replied_running)
            NativeConversationStatus.FAILED -> context.getString(UiR.string.notif_reply_heading_partial_failed)
            NativeConversationStatus.CANCELLED -> context.getString(UiR.string.notif_reply_heading_partial_cancelled)
            else -> context.getString(UiR.string.notif_reply_heading_processing)
        }
    }

    private fun statusHeading(status: NativeConversationStatus) = when (status) {
        NativeConversationStatus.QUEUED -> context.getString(UiR.string.notif_reply_heading_queued)
        NativeConversationStatus.RUNNING -> context.getString(UiR.string.notif_reply_heading_running)
        NativeConversationStatus.COMPLETED -> context.getString(UiR.string.notif_reply_heading_completed)
        NativeConversationStatus.FAILED -> context.getString(UiR.string.notif_reply_heading_failed)
        NativeConversationStatus.CANCELLED -> context.getString(UiR.string.notif_reply_heading_cancelled)
        NativeConversationStatus.ENDED -> context.getString(UiR.string.notif_reply_heading_ended)
        NativeConversationStatus.DISCONNECTED -> context.getString(UiR.string.notif_reply_heading_disconnected)
    }

    private fun preview(session: NativeConversationSession) = notificationReplyExcerpt(session.latestReply, session.isRunning, context.getString(UiR.string.notif_reply_excerpt_full_hint)).ifBlank { when (session.status) {
            NativeConversationStatus.QUEUED -> context.getString(UiR.string.notif_reply_preview_waiting_start)
            NativeConversationStatus.RUNNING -> context.getString(UiR.string.notif_reply_preview_waiting_reply)
            NativeConversationStatus.COMPLETED -> context.getString(UiR.string.notif_reply_preview_received)
            NativeConversationStatus.FAILED -> context.getString(UiR.string.notif_reply_preview_error)
            NativeConversationStatus.CANCELLED -> context.getString(UiR.string.notif_reply_preview_cancelled)
            NativeConversationStatus.ENDED -> context.getString(UiR.string.notif_reply_preview_ended)
            NativeConversationStatus.DISCONNECTED -> context.getString(UiR.string.notif_reply_preview_reconnecting)
        } }

    fun eraseAccount(profileId: String, accountId: String) {
        replyCompletionPreferences(context, profileId, accountId).edit().clear().commitOrLog(TAG)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.notification.extras.getString("reply-account") == replyAccountGroup(profileId, accountId) }
            .forEach { manager.cancel(it.tag, it.id) }
        val shortcuts = context.getSystemService(ShortcutManager::class.java)
        // 即便进程重建，也检查保留在系统缓存和桌面中的旧会话。
        val ids = shortcuts.getShortcuts(ShortcutManager.FLAG_MATCH_DYNAMIC or ShortcutManager.FLAG_MATCH_CACHED or ShortcutManager.FLAG_MATCH_PINNED)
            .filter { it.extras?.getString("reply-account") == replyAccountGroup(profileId, accountId) }.map { it.id }.distinct()
        if (ids.isNotEmpty()) {
            // 用户固定的入口只能禁用。
            shortcuts.disableShortcuts(ids)
            shortcuts.removeDynamicShortcuts(ids)
            shortcuts.removeLongLivedShortcuts(ids)
        }
        ids.forEach(publishedShortcuts::remove)
    }

    private fun notificationTag(target: ReplyNotificationTarget) =
        replyDigest(listOfNotNull(target.profileId, target.accountId, target.conversationId, target.agentId).joinToString("\u0000"))

    private fun userSelectedBubble(manager: NotificationManager, shortcutId: String, tag: String): Boolean {
        when (manager.bubblePreference) {
            NotificationManager.BUBBLE_PREFERENCE_NONE -> return false
            NotificationManager.BUBBLE_PREFERENCE_ALL -> return true
        }
        val channel = manager.getNotificationChannel(REPLY_CHANNEL_ID, shortcutId)
        if (channel?.conversationId == shortcutId && channel.canBubble()) return true
        // 系统根据用户选择设置气泡标记。
        return manager.activeNotifications.any { it.tag == tag && it.notification.flags and Notification.FLAG_BUBBLE != 0 }
    }
}

/** 系统不支持快捷方式时仍保留正常通知。 */
private inline fun <T> shortcutOperation(block: () -> T): T? = try {
    block()
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (failure: SecurityException) {
    logReplyFailure("SHORTCUT_DENIED", failure)
    null
} catch (failure: IllegalStateException) {
    logReplyFailure("SHORTCUT_UNAVAILABLE", failure)
    null
} catch (failure: IllegalArgumentException) {
    logReplyFailure("SHORTCUT_INVALID", failure)
    null
} catch (failure: UnsupportedOperationException) {
    logReplyFailure("SHORTCUT_UNSUPPORTED", failure)
    null
}

/**
 * 通知链路上的偏好写入不能把进程带走：commit 失败只意味着这次围栏没有落盘，
 * 下一次事件仍然可以重新判定，因此只记录日志并返回失败。
 */
internal fun SharedPreferences.Editor.commitOrLog(tag: String): Boolean {
    val committed = runCatching { commit() }.getOrElse { failure ->
        android.util.Log.w(tag, "SharedPreferences commit threw", failure)
        false
    }
    if (!committed) android.util.Log.w(tag, "SharedPreferences commit returned false")
    return committed
}

internal fun replyDigest(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun replyCompletionPreferences(context: Context, profileId: String, accountId: String): SharedPreferences =
    context.getSharedPreferences("agent-reply-completions-" + replyDigest("$profileId\u0000$accountId"), Context.MODE_PRIVATE)

internal fun replyAccountGroup(profileId: String, accountId: String) = "agent-replies." + replyDigest("$profileId\u0000$accountId")
