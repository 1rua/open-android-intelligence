package com.openandroidintelligence.mobile

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowShortcutManager
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 32, 33, 34, 35, 36], application = Application::class)
class ReplyNotificationsTest {
    private lateinit var context: Application
    private val posts = mutableListOf<Pair<ReplyNotificationTarget, String>>()
    private var clock = Instant.parse("2026-10-17T02:00:00Z").toEpochMilli()
    private var eventNumber = 0

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("completion-test", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("agent-reply-alert-settings", Context.MODE_PRIVATE).edit().clear().commit()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    @Test fun progressAndCompletedBodyWaitForSuccessfulGenerationThenReplayDoesNotAlertAgain() {
        val observer = observer()
        observer.accept(message("conversation.message.delta"))
        observer.accept(message("conversation.message.completed", id = "progress"))
        observer.accept(status("delivered"))
        assertTrue(posts.isEmpty())
        val finalReply = message("conversation.message.completed", id = "final")
        observer.accept(finalReply)
        assertTrue(posts.isEmpty())
        val success = status("completed")
        observer.accept(success)
        assertEquals(listOf(ReplyNotificationTarget("profile-a", "account-a", "conv-a") to "gen-a"), posts)

        // Neither an SSE replay nor a different event ID for the same generation
        // may revive a notification the user already dismissed.
        val restarted = observer()
        restarted.accept(finalReply)
        restarted.accept(success)
        restarted.accept(status("completed"))
        assertEquals(1, posts.size)
    }

    @Test fun finalStatusBeforeBodyWaitsAndPendingBodySurvivesProcessRecreation() {
        observer().accept(status("completed"))
        assertTrue(posts.isEmpty())
        observer().accept(message("conversation.message.completed"))
        assertEquals(1, posts.size)
    }

    @Test fun legacyRoundWaitsForTerminalStatusAndNextQueuedTaskCannotReuseItsReply() {
        val observer = observer()
        observer.accept(status("delivered", generation = null))
        observer.accept(message("conversation.message.completed", generation = null, id = "progress"))
        assertTrue(posts.isEmpty())
        observer.accept(message("conversation.message.completed", generation = null, id = "final"))
        observer.accept(status("completed", generation = null))
        assertEquals(1, posts.size)
        assertEquals("conv-a", posts.single().first.conversationId)
        assertTrue(posts.single().second.startsWith("legacy:"))
        observer.accept(status("queued", generation = null, userId = "next-user"))
        observer.accept(status("completed", generation = null, userId = "next-user"))
        assertEquals("New task must receive its own reply", 1, posts.size)
        val restarted = observer()
        restarted.accept(status("queued", generation = null))
        restarted.accept(message("conversation.message.completed", generation = null))
        restarted.accept(status("completed", generation = null))
        assertEquals("Legacy replay cannot revive an old completion", 1, posts.size)
    }

    @Test fun legacyNewUserResetsRoundAndUnobservedOrMixedGenerationDoesNotBorrowReply() {
        val observer = observer()
        observer.accept(message("conversation.message.completed", generation = null))
        observer.accept(status("completed", generation = null))
        assertTrue(posts.isEmpty())
        observer.accept(status("queued", generation = null, userId = "two"))
        observer.accept(message("conversation.message.completed", generation = null))
        observer.accept(status("queued", generation = null, userId = "three"))
        observer.accept(status("completed", generation = null, userId = "two"))
        observer.accept(status("completed", generation = null, userId = "three"))
        assertTrue(posts.isEmpty())
        observer.accept(status("queued", generation = null, userId = "four"))
        observer.accept(message("conversation.message.completed", generation = "strong"))
        observer.accept(status("completed", generation = null, userId = "four"))
        assertTrue(posts.isEmpty())
        observer.accept(status("completed", generation = "strong"))
        assertEquals(1, posts.size)
    }

    @Test fun failedOrCancelledLegacyRoundCannotLeakItsBodyIntoNextTask() {
        val observer = observer()
        observer.accept(status("delivered", generation = null, userId = "failed"))
        observer.accept(message("conversation.message.completed", generation = null))
        observer.accept(status("failed", generation = null, userId = "failed"))
        observer.accept(status("completed", generation = null, userId = "failed"))
        observer.accept(status("queued", generation = null, userId = "cancelled"))
        observer.accept(message("conversation.message.completed", generation = null))
        observer.accept(event("conversation.generation.cancelled", """{"conversationId":"conv-a"}"""))
        observer.accept(status("completed", generation = null, userId = "cancelled"))
        observer.accept(status("queued", generation = null, userId = "next"))
        observer.accept(status("completed", generation = null, userId = "next"))
        assertTrue(posts.isEmpty())
    }

    @Test fun conversationAndGenerationMustMatchAndOtherConversationRoutesCorrectly() {
        val observer = observer()
        observer.accept(message("conversation.message.completed", conversation = "conv-b"))
        observer.accept(status("completed"))
        observer.accept(status("completed", conversation = "conv-b", generation = "gen-b"))
        assertTrue(posts.isEmpty())
        observer.accept(status("completed", conversation = "conv-b"))
        assertEquals("conv-b", posts.single().first.conversationId)
    }

    @Test fun toolsErrorsCancellationMissingGenerationAndForeignAccountNeverNotify() {
        val observer = observer()
        observer.accept(message("conversation.message.completed", sender = "tool"))
        observer.accept(status("completed"))
        assertTrue(posts.isEmpty())
        observer.accept(message("conversation.message.completed", generation = "failed"))
        observer.accept(status("failed", generation = "failed"))
        observer.accept(status("completed", generation = "failed"))
        observer.accept(message("conversation.message.completed", generation = "cancelled"))
        observer.accept(event("conversation.generation.cancelled", """{"conversationId":"conv-a","generationId":"cancelled"}"""))
        observer.accept(status("completed", generation = "cancelled"))
        observer.accept(event("conversation.message.completed", """{"conversationId":"conv-a","messageId":"legacy","sender":"assistant","text":"reply"}"""))
        observer.accept(message("conversation.message.completed", generation = "foreign", account = "account-b"))
        observer.accept(status("completed", generation = "foreign"))
        assertTrue(posts.isEmpty())
    }

    @Test fun staleHistoryIsIgnoredAndPendingMetadataExpires() {
        val observer = observer()
        observer.accept(message("conversation.message.completed"))
        val originalClock = clock
        clock += 8L * 24 * 60 * 60 * 1000
        observer.accept(status("completed", generation = "new-gen"))
        assertFalse(context.getSharedPreferences("completion-test", Context.MODE_PRIVATE).all.keys.any { it.startsWith("reply.") })
        clock = originalClock - 10 * 60 * 1000
        observer.accept(message("conversation.message.completed", generation = "old"))
        observer.accept(status("completed", generation = "old"))
        assertTrue(posts.isEmpty())
    }

    @Test fun freshInstallPermissionIsAllowedBeforeTheFirstReplyCreatesAChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        assertNull(manager.getNotificationChannel(REPLY_CHANNEL_ID))
        val runtimePermissionRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        if (runtimePermissionRequired) shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val settings = ReplyNotificationSettings(context)
        assertEquals(runtimePermissionRequired, settings.postNotificationsPermissionRequired)
        assertEquals(runtimePermissionRequired, settings.shouldRequestPermission())
        assertEquals(!runtimePermissionRequired, settings.allowed.value)

        if (runtimePermissionRequired) {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.refreshPermission()
        }
        assertTrue(settings.isAllowed())
        assertTrue(settings.allowed.value)
        assertTrue(settings.enabled.value)
        assertNull(manager.getNotificationChannel(REPLY_CHANNEL_ID))
    }

    @Test fun completionMetadataPruningIsBoundedDuringLongReplyAndStillExpiresOldRounds() {
        val preferences = CountingPreferences(context.getSharedPreferences("completion-test", Context.MODE_PRIVATE))
        val observer = ReplyCompletionObserver(preferences, "profile-a", "account-a", { _, _ -> }, { clock })
        repeat(500) { index ->
            observer.accept(message("conversation.message.completed", generation = "round-$index"))
        }
        assertTrue("A reply burst must not scan all stored rounds per message", preferences.allReads <= 1)

        clock += 8L * 24 * 60 * 60 * 1000
        observer.accept(status("delivered", generation = "new-round"))
        assertFalse(preferences.contains("reply." + replyDigest("conv-a\u0000round-0")))
        assertTrue(preferences.allReads <= 2)
    }

    @Test
    @Config(shadows = [CachedShortcutManagerShadow::class])
    fun accountRemovalFindsCachedAndPinnedShortcutsAfterDynamicEvictionAndRestart() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val manager = context.getSystemService(ShortcutManager::class.java)
        val shadow = Shadow.extract<CachedShortcutManagerShadow>(manager)
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val ownTargets = listOf("dynamic", "cached", "pinned").map { ReplyNotificationTarget("profile-a", "account-a", it) }
        val otherTarget = ReplyNotificationTarget("profile-a", "other-account", "other-conversation")
        (ownTargets + otherTarget).forEach { publisher.post(it, "generation") }
        val shortcuts = manager.dynamicShortcuts.associateBy { BubbleConversationActivity.targetFromIntent(it.intent!!)!! }
        val cached = shortcuts.getValue(ownTargets[1])
        manager.removeDynamicShortcuts(listOf(cached.id))
        shadow.cachedShortcuts[cached.id] = cached
        val pinned = shortcuts.getValue(ownTargets[2])
        assertTrue(manager.requestPinShortcut(pinned, null))
        assertTrue(manager.dynamicShortcuts.none { it.id == cached.id || it.id == pinned.id })

        // System caches survive process recreation; the publisher's in-memory map does not.
        AndroidReplyNotificationPublisher(context, settings).eraseAccount("profile-a", "account-a")

        val ownIds = ownTargets.map { shortcuts.getValue(it).id }.toSet()
        assertEquals(ownIds, shadow.removedLongLivedIds.toSet())
        assertTrue(shadow.cachedShortcuts.isEmpty())
        assertEquals(listOf(shortcuts.getValue(otherTarget).id), manager.dynamicShortcuts.map { it.id })
        assertEquals(1, notificationManager.activeNotifications.size)
        assertEquals(otherTarget, ReplyNotificationTarget.from(shadowOf(notificationManager.activeNotifications.single().notification.contentIntent).savedIntent))
        assertTrue("A user-owned launcher pin must be disabled after account removal",
            runCatching { manager.createShortcutResultIntent(pinned) }.exceptionOrNull() is IllegalArgumentException)

        // Re-adding the account can publish the same conversation ID again.
        AndroidReplyNotificationPublisher(context, settings).post(ownTargets[2], "new-generation")
        assertNotNull(manager.createShortcutResultIntent(pinned))
    }

    @Test
    @Config(sdk = [33, 34, 35, 36])
    fun deniedPermissionConsumesCompletionAndDoesNotReplayAfterPermissionGranted() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val observer = observer(publisher::post)
        observer.accept(message("conversation.message.completed"))
        observer.accept(status("completed"))
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        observer(publisher::post).accept(status("completed"))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())

        observer.accept(message("conversation.message.completed", generation = "next"))
        observer.accept(status("completed", generation = "next"))
        assertEquals(1, shadowOf(manager).allNotifications.size)
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(REPLY_CHANNEL_ID, notification.channelId)
        assertNotEquals(0, notification.smallIcon.resId)
        assertTrue(notification.contentIntent.isImmutable)
        notification.contentIntent.send()
        assertEquals(ReplyNotificationTarget("profile-a", "account-a", "conv-a"), ReplyNotificationTarget.from(shadowOf(context).nextStartedActivity))
        manager.cancelAll()
        observer(publisher::post).accept(status("completed", generation = "next"))
        assertTrue("A dismissed alert stays dismissed after replay", shadowOf(manager).allNotifications.isEmpty())
    }

    @Test fun disabledPreferenceAndBlockedChannelPreventPosting() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile-a", "account-a", "conv-a")
        settings.setEnabled(false)
        publisher.post(target, "gen-a")
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        settings.setEnabled(true)
        manager.deleteNotificationChannel(REPLY_CHANNEL_ID)
        manager.createNotificationChannel(android.app.NotificationChannel(REPLY_CHANNEL_ID, "Blocked", NotificationManager.IMPORTANCE_NONE))
        publisher.post(target, "gen-b")
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertFalse(settings.isAllowed())
    }

    @Test
    @Config(sdk = [31, 32, 33, 34, 35])
    fun bubbleShortcutContainsTheRealLocalUserAlongsideTheBotAndTargetsEmbeddedActivity() {
        val publisher = AndroidReplyNotificationPublisher(context, ReplyNotificationSettings(context))
        val target = ReplyNotificationTarget("profile-a", "account-a", "conv-a")
        publisher.post(target, "generation")
        val notification = context.getSystemService(NotificationManager::class.java).activeNotifications.single().notification
        val style = android.app.Notification.Builder.recoverBuilder(context, notification).style as android.app.Notification.MessagingStyle
        val shortcut = context.getSystemService(ShortcutManager::class.java).dynamicShortcuts.single { it.id == notification.shortcutId }
        val defaultTitle = context.getString(com.openandroidintelligence.ui.resources.R.string.notif_conv_default_title)
        assertEquals(defaultTitle, shortcut.shortLabel.toString())
        assertEquals(defaultTitle, style.conversationTitle.toString())
        val participants = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Array<android.app.Person>>(shortcut, "getPersons")
        assertEquals(2, participants.size)
        assertTrue("Android excludes only-bot shortcuts from conversation/bubble eligibility", participants.any { !it.isBot && it.key == style.user.key })
        assertTrue("The assistant must remain accurately identified as a bot", participants.any { it.isBot && it.key == style.messages.single().senderPerson!!.key })
        assertFalse(style.user.isBot)
        assertEquals(MainActivity::class.java.name, requireNotNull(shortcut.activity).className)
        assertEquals(BubbleConversationActivity::class.java.name, shortcut.intent!!.component!!.className)
        assertEquals(target, BubbleConversationActivity.targetFromIntent(shortcut.intent!!))
        assertEquals(shortcut.id, notification.bubbleMetadata!!.shortcutId)
        assertNull("Shortcut bubbles use the shortcut launch intent, not an app PendingIntent", notification.bubbleMetadata!!.intent)
        assertTrue("The separate normal notification tap remains immutable", notification.contentIntent.isImmutable)
        val regularTap = shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, regularTap.component!!.className)
        assertEquals(BubbleConversationActivity.targetFromIntent(shortcut.intent!!), ReplyNotificationTarget.from(regularTap))
        assertFalse(ReplyNotificationSettings(context).liveUpdatesSupported)
        assertNull(ReplyNotificationSettings(context).liveUpdatesSettingsIntent())
    }

    @Test
    fun failingCommitOnTerminalEventsNeverThrows() {
        val preferences = FailingCommitPreferences(context.getSharedPreferences("completion-test", Context.MODE_PRIVATE))
        val throwing = ReplyCompletionObserver(preferences, "profile-a", "account-a", { _, _ -> }, { clock })

        // 终态、状态、取消三类事件都必须只是丢弃围栏，不得把异常抛进事件分发栈。
        throwing.accept(message("conversation.message.completed"))
        throwing.accept(status("completed"))
        throwing.accept(status("failed"))
        throwing.accept(event("conversation.generation.cancelled", """{"conversationId":"conv-a","generationId":"gen-a"}"""))
    }

    @Test
    fun failingCommitStillKeepsLaterEventsWorking() {
        val preferences = FailingCommitPreferences(context.getSharedPreferences("completion-test", Context.MODE_PRIVATE))
        val posts = mutableListOf<Pair<ReplyNotificationTarget, String>>()
        val observer = ReplyCompletionObserver(preferences, "profile-a", "account-a", { target, id -> posts += target to id }, { clock })

        observer.accept(status("delivered"))
        observer.accept(message("conversation.message.completed"))
        observer.accept(status("completed"))

        // 围栏没落盘时允许补发提醒，但流程必须走完且不崩溃。
        assertTrue(posts.isNotEmpty())
    }

    @Test fun `类型化完成等待同轮次正文和终态且持久围栏阻止重放`() {
        fun reply(generation: String = "generation", completed: Boolean = true) = notificationReply(clock,
            profile = "profile-a", account = "account-a", generation = generation, completed = completed)
        fun success(generation: String = "generation") = notificationStatus(clock,
            profile = "profile-a", account = "account-a", generation = generation)
        observer().accept(reply(completed = false))
        observer().accept(success())
        assertTrue(posts.isEmpty())
        observer().accept(reply("other"))
        assertTrue(posts.isEmpty())
        observer().accept(reply())
        assertEquals(1, posts.size)
        observer().accept(reply())
        observer().accept(success())
        assertEquals(1, posts.size)
        assertEquals("endpoint", posts.single().first.agentId)
        assertEquals("generation", posts.single().second)
    }

    @Test fun `类型化完成拒绝其他账号与资料身份`() {
        val observer = observer()
        observer.accept(notificationReply(clock, profile = "other-profile", account = "account-a"))
        observer.accept(notificationStatus(clock, profile = "profile-a", account = "account-a"))
        observer.accept(notificationReply(clock, profile = "profile-a", account = "other-account"))
        assertTrue(posts.isEmpty())
        observer.accept(notificationReply(clock, profile = "profile-a", account = "account-a"))
        assertEquals(1, posts.size)
    }

    @Test fun legacyAwaitingAndChangedBackendMessageIdWithSameClientIdCompleteWithoutDuplicatePosts() {
        val observer = observer()
        // 1. DELIVERED 与 COMPLETED 携带不同的服务端 messageId，但共享 clientMessageId（且均省略 generationId）
        observer.accept(status("delivered", generation = null, userId = "tmp-u1", clientId = "client-same"))
        observer.accept(message("conversation.message.completed", id = "r1", generation = null))
        assertTrue(posts.isEmpty())
        observer.accept(status("completed", generation = null, userId = "srv-u1", clientId = "client-same"))
        assertEquals(1, posts.size)

        // 2. 乱序 legacy：DELIVERED(null) -> COMPLETED(null) -> REPLY_COMPLETED(null) -> 重复重放 REPLY_COMPLETED(null)
        posts.clear()
        clock += 50
        observer.accept(status("delivered", generation = null, userId = "u2", clientId = "client-ooo"))
        observer.accept(status("completed", generation = null, userId = "u2", clientId = "client-ooo"))
        assertTrue(posts.isEmpty())
        observer.accept(message("conversation.message.completed", id = "r2", generation = null))
        assertEquals(1, posts.size)
        observer.accept(message("conversation.message.completed", id = "r2", generation = null))
        assertEquals(1, posts.size)
    }

    @Test fun preUpgradeLegacyFenceAndReplayedDeliveryDuringAwaitingAreHandledSafely() {
        val prefs = context.getSharedPreferences("completion-test", Context.MODE_PRIVATE)
        val delivered = requireNotNull(status("delivered", generation = null, userId = "u-upg", clientId = "client-upg"))
        val identity = delivered.target.identityKey()
        val oldDigest = replyDigest("legacy\u0000$identity\u0000u-upg\u0000client-upg")
        prefs.edit().putLong("done.$oldDigest", clock - 1_000L).commit()

        val observer = observer()
        // 1. 升级前已完成的旧版 legacy 摘要，重放同一轮事件绝不可重复提醒
        observer.accept(delivered)
        observer.accept(message("conversation.message.completed", id = "r-upg", generation = null))
        observer.accept(status("completed", generation = null, userId = "u-upg", clientId = "client-upg"))
        assertTrue("旧版 done 围栏升级后仍应阻止重复提醒", posts.isEmpty())

        // 2. COMPLETED 先到进入 awaiting 后，若旧 DELIVERED 重放或重复 COMPLETED 到达，仍必须保留 awaiting 等待正文触发提醒
        clock += 50
        observer.accept(status("delivered", generation = null, userId = "u-wait", clientId = "client-wait"))
        observer.accept(status("completed", generation = null, userId = "u-wait", clientId = "client-wait"))
        // 另一个已完成旧轮次 u-upg 重放 DELIVERED，绝不能误清当前 u-wait 的 awaiting 状态
        observer.accept(status("delivered", generation = null, userId = "u-upg", clientId = "client-upg"))
        // 同一等待中轮次再次收到重复 COMPLETED（如修订号更新）也必须保留 awaiting 状态
        observer.accept(status("completed", generation = null, userId = "u-wait", clientId = "client-wait"))
        observer.accept(status("delivered", generation = null, userId = "u-wait", clientId = "client-wait"))
        observer.accept(message("conversation.message.completed", id = "r-wait", generation = null))
        assertEquals(1, posts.size)
    }

    @Test
    @Config(sdk = [36], shadows = [LiveUpdateNotificationManagerShadow::class])
    fun outOfOrderPermissionSnapshotCannotOverwriteNewerCheckOrCancelLiveUpdates() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            android.app.NotificationChannel(LIVE_UPDATE_CHANNEL_ID, "Live", NotificationManager.IMPORTANCE_LOW),
        )
        manager.notify(
            "agent-live-keep",
            0,
            android.app.Notification.Builder(context, LIVE_UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_agent_reply)
                .setContentTitle("Running")
                .build(),
        )
        val settings = ReplyNotificationSettings(context)
        val staleGeneration = settings.beginPermissionCheck()
        val newerGeneration = settings.beginPermissionCheck()
        assertTrue(settings.applyPermissionSnapshot(newerGeneration, ReplyNotificationSettings.PermissionSnapshot(true, true)))
        assertFalse(settings.applyPermissionSnapshot(staleGeneration, ReplyNotificationSettings.PermissionSnapshot(false, false)))
        assertTrue(settings.allowed.value)
        assertTrue(settings.liveUpdatesAllowed.value)
        assertTrue(manager.activeNotifications.any { it.tag == "agent-live-keep" })
    }

    private fun observer(post: (ReplyNotificationTarget, String) -> Unit = { target, generation -> posts += target to generation }) = ReplyCompletionObserver(
        context.getSharedPreferences("completion-test", Context.MODE_PRIVATE), "profile-a", "account-a", post, { clock },
    )

    private fun message(type: String, id: String = "reply", sender: String = "assistant", conversation: String = "conv-a", generation: String? = "gen-a", account: String = "account-a") = event(type,
        """{"conversationId":"$conversation","messageId":"$id",${generationField(generation)}"sender":"$sender","text":"Reply","parts":[{"type":"text","text":"Reply"}],"revision":1}""", account)

    private fun status(status: String, conversation: String = "conv-a", generation: String? = "gen-a", userId: String = "user", clientId: String = "client-$userId") = event("conversation.message.status",
        """{"conversationId":"$conversation","messageId":"$userId","clientMessageId":"$clientId",${generationField(generation)}"status":"$status","revision":2,"errorCode":${if (status == "failed") "\"AGENT_UNAVAILABLE\"" else "null"}}""")

    private fun generationField(generation: String?) = generation?.let { "\"generationId\":\"$it\"," }.orEmpty()

    private fun event(type: String, payload: String, account: String = "account-a"): NativeNotificationInput? =
        notificationFact("profile-a", account, "event-${++eventNumber}", clock, type, payload)

    private class CountingPreferences(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        var allReads = 0
        override fun getAll(): Map<String, *> = delegate.all.also { allReads++ }
    }

    /** commit 恒失败的偏好：模拟终态到达时磁盘 I/O 争用。 */
    private class FailingCommitPreferences(private val delegate: SharedPreferences) : SharedPreferences by delegate {
        override fun edit(): SharedPreferences.Editor {
            val inner = delegate.edit()
            return object : SharedPreferences.Editor by inner {
                override fun commit(): Boolean = false
            }
        }
    }

    /** Robolectric 4.14 does not retain cached shortcuts or implement their removal. */
    @Implements(ShortcutManager::class)
    class CachedShortcutManagerShadow : ShadowShortcutManager() {
        val cachedShortcuts = mutableMapOf<String, ShortcutInfo>()
        val removedLongLivedIds = mutableListOf<String>()

        @Implementation(minSdk = 30)
        override fun getShortcuts(matchFlags: Int): List<ShortcutInfo> =
            (super.getShortcuts(matchFlags) + if (matchFlags and ShortcutManager.FLAG_MATCH_CACHED != 0) cachedShortcuts.values else emptyList()).distinctBy { it.id }

        @Implementation(minSdk = 30)
        override fun removeLongLivedShortcuts(shortcutIds: List<String>) {
            removedLongLivedIds.addAll(shortcutIds)
            shortcutIds.forEach(cachedShortcuts::remove)
        }
    }
}
