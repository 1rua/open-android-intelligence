package com.openandroidintelligence.mobile

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.pm.ShortcutManager
import com.openandroidintelligence.conversation.model.ConversationId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class NativeNotificationDeliveryTest : NativeConversationNotificationFixture() {
    @Test fun longReplyBatchesMetadataAndBoundsFullScansWhileKeepingTerminalReplayFence() {
        val delegate = replyCompletionPreferences(context, "profile", "account")
        val preferences = RealtimeCountingPreferences(delegate)
        coordinator = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert },
            now = { clock }, throttleMillis = 60_000, metadataFlushMillis = 60_000,
            preferencesFor = { _, _ -> preferences })
        coordinator.bind("profile", "account")
        repeat(1_000) { revision -> accept(message("conversation.message.delta", "Snapshot $revision", revision.toLong())) }
        assertEquals("Snapshot 999", coordinator.sessions.value.single().latestReply)
        assertEquals("One initial native cleanup scan, not one scan per delta", 1, preferences.allReads)
        assertEquals("No per-token preference writes", 0, preferences.applies)

        accept(message("conversation.message.completed", "Final snapshot", 1_000))
        accept(status("completed", 1))
        assertTrue("Native and observer maintenance must both be bounded", preferences.allReads <= 2)
        assertTrue("Streaming writes must be batched before terminal durability", preferences.applies <= 2)
        assertEquals(1, publications.count { it.second })
        val count = publications.size
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        accept(message("conversation.message.delta", "Old replay", 1_000))
        accept(status("completed", 2))
        assertEquals("A new process must honor the durable terminal fence", count, publications.size)
    }

    @Test fun periodicMaintenanceExpiresOldEventAndRevisionMetadata() {
        val preferences = RealtimeCountingPreferences(replyCompletionPreferences(context, "profile", "account"))
        val expiredAt = clock - 8L * 24 * 60 * 60 * 1_000
        preferences.edit().putLong("realtime.event.expired", expiredAt)
            .putLong("realtime.revisionTime.expired", expiredAt).putLong("realtime.revision.expired", 5).commit()
        coordinator = NativeConversationNotifications(context, scope, { _, _ -> }, now = { clock }, preferencesFor = { _, _ -> preferences })
        coordinator.bind("profile", "account")
        accept(message("conversation.message.delta", "Current", 1))
        assertFalse(preferences.contains("realtime.event.expired"))
        assertFalse(preferences.contains("realtime.revision.expired"))
        assertEquals(1, preferences.allReads)
        repeat(100) { index -> accept(message("conversation.message.delta", "Current $index", index + 2L)) }
        assertEquals(1, preferences.allReads)
        clock += 31L * 60 * 1_000
        accept(message("conversation.message.delta", "Later", 200))
        assertEquals(2, preferences.allReads)
    }

    @Test fun failureAndCancellationPersistBufferedGuardsBeforeTerminalPublishCanCrash() {
        listOf(NativeConversationStatus.FAILED, NativeConversationStatus.CANCELLED).forEach { outcome ->
            val preferences = replyCompletionPreferences(context, "profile", "account")
            preferences.edit().clear().commit()
            val originalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val crash = IllegalStateException("Simulated process death after terminal publication")
            val terminalSnapshots = mutableListOf<Map<String, *>>()
            val delta = message("conversation.message.delta", "Before terminal", 1)
            val terminal = if (outcome == NativeConversationStatus.FAILED) status("failed", 1)
                else event("conversation.generation.cancelled", """{"conversationId":"conversation","generationId":"generation"}""")
            val original = NativeConversationNotifications(context, originalScope, { session, _ ->
                if (session.status == outcome) {
                    terminalSnapshots += preferences.all
                    throw crash
                }
            }, now = { clock }, throttleMillis = 60_000, metadataFlushMillis = 60_000)
            try {
                original.bind("profile", "account")
                original.accept(requireNotNull(delta))
                assertFalse("The delta must still be buffered before the terminal", preferences.contains("realtime.event." + replyDigest(requireNotNull(delta).eventId)))
                try {
                    original.accept(requireNotNull(terminal))
                    fail("Terminal publication must simulate process death before accept's trailing metadata flush")
                } catch (failure: IllegalStateException) {
                    assertSame(crash, failure)
                }
            } finally {
                // Pending jobs from the old process must not repair its disk state.
                originalScope.cancel()
            }

            val snapshotAtPublication = terminalSnapshots.single()
            assertTrue(snapshotAtPublication.containsKey("realtime.event." + replyDigest(requireNotNull(delta).eventId)))
            assertTrue(snapshotAtPublication.containsKey("realtime.event." + replyDigest(requireNotNull(terminal).eventId)))
            assertEquals(1L, snapshotAtPublication["realtime.revision." + replyDigest("body\u0000conversation\u0000reply")])
            assertTrue(snapshotAtPublication.containsKey("realtime.terminal." + replyDigest("conversation\u0000generation")))

            val replayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val replayPublications = mutableListOf<NativeConversationSession>()
            val restarted = NativeConversationNotifications(context, replayScope, { session, _ -> replayPublications += session },
                now = { clock }, throttleMillis = 60_000, metadataFlushMillis = 60_000)
            try {
                restarted.bind("profile", "account")
                restarted.accept(requireNotNull(delta))
                restarted.accept(requireNotNull(terminal))
                assertTrue("A completed terminal must not replay a running notification after a crash", replayPublications.none { it.isRunning })
                assertTrue(restarted.sessions.value.none { it.isRunning })
            } finally {
                replayScope.cancel()
            }
        }
    }

    @Test fun statusRevisionsAreMonotonicAndAccountSwitchCancelsPendingPublications() = runBlocking {
        accept(status("delivered", 5))
        accept(message("conversation.message.delta", "Latest", 1))
        accept(status("completed", 2))
        assertTrue("Stale terminal status must not close a running task", coordinator.sessions.value.single().isRunning)
        coordinator.bind("other-profile", "other-account")
        val count = publications.size
        accept(message("conversation.message.delta", "Old account late frame", 2))
        delay(100)
        assertEquals(count, publications.size)
        assertTrue(coordinator.sessions.value.isEmpty())
    }

    @Test @Config(sdk = [34]) fun nativePublisherUpdatesStableConversationNotificationAndPublishesBubbleShortcut() {
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        val target = ReplyNotificationTarget("profile", "account", "conversation")
        val running = NativeConversationSession(target, "first", "Visible conversation", NativeConversationStatus.RUNNING, "Intermediate reply", updatedAt = clock)
        publisher.update(running, false)
        val manager = context.getSystemService(NotificationManager::class.java)
        val first = manager.activeNotifications.single()
        assertTrue(first.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(first.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        val firstStyle = Notification.Builder.recoverBuilder(context, first.notification).style as Notification.MessagingStyle
        assertEquals("Intermediate reply", firstStyle.messages.single().text.toString())
        assertNotNull(first.notification.bubbleMetadata)
        val shortcutId = first.notification.shortcutId
        assertEquals(shortcutId, requireNotNull(first.notification.bubbleMetadata).shortcutId)
        val shortcut = context.getSystemService(ShortcutManager::class.java).dynamicShortcuts.single { it.id == shortcutId }
        assertEquals("Visible conversation", shortcut.shortLabel.toString())
        assertEquals(target, BubbleConversationActivity.targetFromIntent(shortcut.intent!!))
        assertTrue(org.robolectric.util.ReflectionHelpers.callInstanceMethod<Boolean>(shortcut, "isLongLived"))
        val persons = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Array<android.app.Person>>(shortcut, "getPersons")
        assertEquals(2, persons.size)
        assertEquals("Agent", persons.single { it.isBot }.name.toString())
        val localUser = persons.single { !it.isBot }
        assertEquals("我", localUser.name.toString())
        assertEquals(firstStyle.user.key, localUser.key)
        assertEquals(setOf("android.shortcut.conversation"), shortcut.categories)
        assertEquals("Agent", firstStyle.messages.single().senderPerson!!.name.toString())

        publisher.update(running.copy(status = NativeConversationStatus.COMPLETED, latestReply = "Final reply"), true)
        val final = manager.activeNotifications.single()
        assertEquals(first.tag, final.tag)
        assertEquals(first.id, final.id)
        assertFalse(final.notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("Final reply", (Notification.Builder.recoverBuilder(context, final.notification).style as Notification.MessagingStyle).messages.single().text.toString())
        publisher.update(running.copy(generationId = "second"), false)
        assertEquals(1, manager.activeNotifications.size)

        settings.setEnabled(false)
        assertTrue(manager.activeNotifications.isEmpty())
        publisher.update(running, false)
        assertTrue(manager.activeNotifications.isEmpty())
        settings.setEnabled(true)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            publisher.update(running, false)
            assertTrue(manager.activeNotifications.isEmpty())
        } else {
            publisher.update(running, false)
            assertEquals(1, manager.activeNotifications.size)
        }
    }

    @Test fun legacyConversationPublisherShowsAdvancingLongTailsAndAReadableFinalExcerpt() {
        val publisher = AndroidReplyNotificationPublisher(context, ReplyNotificationSettings(context))
        val target = ReplyNotificationTarget("profile", "account", "conversation")
        val prefix = "A".repeat(6_000)
        val running = NativeConversationSession(target, "generation", "Conversation", NativeConversationStatus.RUNNING,
            prefix + "First stream ending", updatedAt = clock)
        val manager = context.getSystemService(NotificationManager::class.java)
        fun text(): String = (Notification.Builder.recoverBuilder(context, manager.activeNotifications.single().notification).style as Notification.MessagingStyle)
            .messages.single().text.toString()
        publisher.update(running, false)
        val first = text()
        publisher.update(running.copy(latestReply = prefix + "Later stream ending"), false)
        assertNotEquals(first, text())
        assertTrue(text().endsWith("Later stream ending"))
        publisher.update(running.copy(status = NativeConversationStatus.COMPLETED, latestReply = "Opening line. " + prefix + "Final complete ending"), true)
        assertTrue(text().startsWith("Opening line. "))
        val hint = context.getString(com.openandroidintelligence.ui.resources.R.string.notif_reply_excerpt_full_hint)
        assertTrue("Final excerpt tail: ${text().takeLast(120)}", text().contains("Final complete ending\n\n$hint"))
        assertEquals(TERMINAL_REPLY_EXCERPT_CODE_POINTS, text().codePointCount(0, text().length))
    }

    @Test fun permissionAndPreferenceRecoveryRepublishOnlyStillActiveWork() = runBlocking {
        val runtimePermissionRequired = android.os.Build.VERSION.SDK_INT >= 33
        if (runtimePermissionRequired) shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val settings = ReplyNotificationSettings(context)
        val publisher = AndroidReplyNotificationPublisher(context, settings)
        coordinator = NativeConversationNotifications(context, scope, publisher::update, now = { clock }, throttleMillis = 40)
        coordinator.bind("profile", "account")
        accept(status("queued", 1))
        val manager = context.getSystemService(NotificationManager::class.java)
        if (runtimePermissionRequired) {
            assertTrue(manager.activeNotifications.isEmpty())
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            settings.refreshPermission()
            coordinator.refreshActive()
        }
        assertEquals(1, manager.activeNotifications.size)
        settings.setEnabled(false)
        assertTrue(manager.activeNotifications.isEmpty())
        settings.setEnabled(true)
        coordinator.refreshActive()
        assertEquals(1, manager.activeNotifications.size)
        accept(status("completed", 2))
        settings.setEnabled(false)
        settings.setEnabled(true)
        coordinator.refreshActive()
        delay(100)
        assertTrue("Permission/preference recovery must not replay old terminal notifications", manager.activeNotifications.isEmpty())
    }

    /**
     * 修订围栏必须带 Agent。
     *
     * 两个 Agent 的同名会话完全可能用同一个消息 ID；只按会话比较会让后一家
     * 更高的修订被前一家判成过期，正文与终态都被丢掉，提醒永远不来。
     */
    @Test fun anEqualOrHigherRevisionUnderAnotherAgentIsNotStale() = runBlocking {
        accept(agentMessage("hermes", "reply-1", "Hermes 回答", 5))
        accept(agentStatus("hermes", "user-1", "completed", 5))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)

        // Codex 用同一个会话与消息 ID，但修订从 1 开始：不能被 hermes 的 5 判成过期。
        accept(agentMessage("codex", "reply-1", "Codex 回答", 1))
        val codex = coordinator.sessions.value.first { it.target.agentId == "codex" }
        assertEquals("Codex 回答", codex.latestReply)
        accept(agentStatus("codex", "user-1", "completed", 1))
        val finished = coordinator.sessions.value.first { it.target.agentId == "codex" }
        assertEquals(NativeConversationStatus.COMPLETED, finished.status)
        assertEquals("Codex 回答", finished.latestReply)
    }

    @Test fun `类型化输入隔离同名端点和重放事件并保留附件提醒`() {
        val time = clock
        val first = notificationReply(time, endpoint = "host-a", eventId = "same-body")
        val second = notificationReply(time, endpoint = "host-b", eventId = "same-body",
            parts = listOf(com.openandroidintelligence.conversation.model.MessagePart.Attachment(
                com.openandroidintelligence.conversation.model.AttachmentDraftId("attachment"), "报告.pdf", "application/pdf", 12, null)))
        coordinator.accept(first)
        coordinator.accept(notificationStatus(time, endpoint = "host-a", eventId = "same-status"))
        coordinator.accept(second)
        coordinator.accept(notificationStatus(time, endpoint = "host-b", eventId = "same-status"))
        assertEquals(2, publications.count { it.second })
        assertEquals(setOf("host-a", "host-b"), publications.filter { it.second }.map { it.first.target.agentId }.toSet())
        assertEquals(context.getString(com.openandroidintelligence.ui.resources.R.string.notif_reply_attachment_placeholder),
            coordinator.sessions.value.single { it.target.agentId == "host-b" }.latestReply)
        val beforeReplay = publications.size
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        coordinator.accept(first)
        coordinator.accept(second)
        coordinator.accept(notificationStatus(time, endpoint = "host-a"))
        coordinator.accept(notificationStatus(time, endpoint = "host-b"))
        assertEquals(beforeReplay, publications.size)
    }

    @Test fun `类型化输入不借用其他账号端点和轮次的正文并遵守删除围栏`() {
        val time = clock
        coordinator.accept(notificationReply(time, account = "other-account"))
        coordinator.accept(notificationReply(time, profile = "other-profile"))
        assertTrue(coordinator.sessions.value.isEmpty())
        coordinator.accept(notificationReply(time, generation = "old"))
        coordinator.accept(notificationStatus(time + 2, generation = "new"))
        assertTrue(publications.none { it.second })
        coordinator.accept(notificationReply(time + 1, generation = "new"))
        assertEquals(1, publications.count { it.second })
        val delete = com.openandroidintelligence.mobile.conversations.nativeNotificationInput("profile", "account", "endpoint",
            com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ConversationsChanged("delete", time + 3,
                ConversationId("conversation"), deleted = true))!!
        coordinator.accept(delete)
        assertTrue(coordinator.sessions.value.isEmpty())
        val count = publications.size
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        coordinator.accept(notificationReply(time + 4, generation = "later"))
        coordinator.accept(notificationStatus(time + 5, generation = "later"))
        assertEquals(count, publications.size)
        assertTrue(coordinator.sessions.value.isEmpty())
    }

    @Test fun `领域快照补正文只确认结束不能冒充成功提醒`() {
        coordinator.accept(notificationStatus(clock, status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED))
        coordinator.requestReconciliation()
        val request = coordinator.reconciliationRequests().single()
        val body = (notificationReply(clock, text = "快照最终正文").event as
            com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.TimelineUpsert).message
        assertTrue(coordinator.reconcile(request, null, listOf(body)))
        assertEquals("快照最终正文", coordinator.sessions.value.single().latestReply)
        assertEquals(NativeConversationStatus.ENDED, coordinator.sessions.value.single().status)
        assertTrue("读取历史终稿不能补发成功通知", publications.none { it.second })
    }

    @Test fun `领域附件快照沿用占位与读取期间的代次围栏`() {
        coordinator.accept(notificationStatus(clock, status = com.openandroidintelligence.conversation.ports.AgentMessageStatus.DELIVERED))
        coordinator.requestReconciliation()
        val oldRequest = coordinator.reconciliationRequests().single()
        coordinator.accept(notificationReply(clock + 1, text = "更新的实时正文", completed = false))
        val attachment = (notificationReply(clock, parts = listOf(
            com.openandroidintelligence.conversation.model.MessagePart.Attachment(
                com.openandroidintelligence.conversation.model.AttachmentDraftId("snapshot-file"), "报告.pdf", "application/pdf", 5, null)
        )).event as com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.TimelineUpsert).message
        assertFalse("读取期间的事件更新使旧快照失效", coordinator.reconcile(oldRequest, null, listOf(attachment)))
        assertEquals("更新的实时正文", coordinator.sessions.value.single().latestReply)
        coordinator.requestReconciliation()
        assertTrue(coordinator.reconcile(coordinator.reconciliationRequests().single(), null,
            listOf(attachment.copy(timestamp = clock + 2, contentRevision = 2))))
        assertEquals(context.getString(com.openandroidintelligence.ui.resources.R.string.notif_reply_attachment_placeholder),
            coordinator.sessions.value.single().latestReply)
        assertTrue(publications.none { it.second })
    }
}
