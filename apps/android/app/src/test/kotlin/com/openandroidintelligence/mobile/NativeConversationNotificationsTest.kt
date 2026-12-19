package com.openandroidintelligence.mobile

import android.app.Application
import android.app.NotificationManager
import android.content.pm.ShortcutManager
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
internal class NativeConversationNotificationsTest : NativeConversationNotificationFixture() {
    @Test fun cumulativeDeltasReplacePreviewAndCoalesceBeforeOneFinalAlert() = runBlocking {
        accept(status("delivered", 1))
        accept(message("conversation.message.delta", "H", 1))
        accept(message("conversation.message.delta", "Hello", 2))
        accept(message("conversation.message.delta", "Hello world", 3))
        assertEquals("Hello world", coordinator.sessions.value.single().latestReply)
        delay(100)
        assertTrue("Token bursts must not create per-token notifications", publications.size <= 2)
        assertEquals("Hello world", publications.last().first.latestReply)
        assertTrue(publications.none { it.second })

        accept(message("conversation.message.completed", "Final answer", 4))
        accept(status("completed", 2))
        delay(100)
        assertEquals(1, publications.count { it.second })
        assertEquals("Final answer", publications.last().first.latestReply)
        assertEquals(NativeConversationStatus.COMPLETED, publications.last().first.status)
        assertFalse(publications.last().first.isRunning)

        val count = publications.size
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        accept(message("conversation.message.delta", "old replay", 1))
        accept(status("completed", 2))
        delay(100)
        assertEquals("A replay cannot revive a finished/dismissed conversation notification", count, publications.size)
    }

    @Test fun olderRevisionsReplayAndPrivateOrToolMessagesCannotRegressPublicPreview() {
        val newest = message("conversation.message.delta", "Newest visible", 5)
        accept(newest)
        accept(message("conversation.message.delta", "Older", 2))
        accept(newest)
        accept(message("conversation.message.delta", "tool secret", 6, sender = "tool", messageId = "tool"))
        accept(message("conversation.message.delta", "private reasoning", 7, channel = "analysis", messageId = "analysis"))
        assertEquals("Newest visible", coordinator.sessions.value.single().latestReply)
        accept(message("conversation.message.completed", "Newest visible", 5))
        accept(status("completed", 2))
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertEquals(1, publications.count { it.second })
    }

    @Test fun equalRevisionSnapshotsAndCompletionReplaceTheLatestPreview() {
        accept(status("delivered", 1))
        accept(message("conversation.message.delta", "H", 0))
        accept(message("conversation.message.delta", "Hello", 0))
        assertEquals("Hello", coordinator.sessions.value.single().latestReply)
        accept(message("conversation.message.completed", "Final answer", 0))
        accept(status("completed", 2))
        assertEquals("Final answer", publications.last().first.latestReply)
        assertEquals(NativeConversationStatus.COMPLETED, publications.last().first.status)
        assertEquals(1, publications.count { it.second })
    }

    @Test fun anotherReaderCannotReviveAnIdenticalCompletedReplyAfterDismissal() {
        val publisher = AndroidReplyNotificationPublisher(context, ReplyNotificationSettings(context))
        coordinator = NativeConversationNotifications(context, scope, { session, alert ->
            publications += session to alert
            publisher.update(session, alert)
        }, now = { clock }, throttleMillis = 0)
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        accept(message("conversation.message.completed", "同轮最终回复", 1))
        accept(status("completed", 2))
        val manager = context.getSystemService(NotificationManager::class.java)
        val notification = manager.activeNotifications.single()
        manager.cancel(notification.tag, notification.id)
        val count = publications.size

        // 发送流和重连事件页可用不同 eventId 转发同一份已完成正文。
        accept(message("conversation.message.completed", "同轮最终回复", 1))

        assertTrue("已处理的通知不能被另一读取者的相同终稿重新发布", manager.activeNotifications.isEmpty())
        assertEquals(count, publications.size)
        assertEquals(1, publications.count { it.second })
    }

    @Test fun successfulTerminalStopsOngoingEvenWithoutBodyAndLaterBodyDoesNotReopenTask() = runBlocking {
        accept(status("delivered", 1))
        accept(status("completed", 2))
        assertFalse(coordinator.sessions.value.single().isRunning)
        assertEquals(NativeConversationStatus.COMPLETED, coordinator.sessions.value.single().status)
        assertTrue("No reply body yet means no final reply alert", publications.none { it.second })
        accept(message("conversation.message.completed", "Arrived after status", 1))
        assertEquals("Arrived after status", coordinator.sessions.value.single().latestReply)
        assertFalse(coordinator.sessions.value.single().isRunning)
        assertEquals(1, publications.count { it.second })
        delay(100)
        assertFalse(publications.last().first.isRunning)
    }

    @Test fun terminalStatusFlushesThrottledPreviewAndAnEarlierTimestampedFinalBodyStillArrives() {
        coordinator = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert },
            now = { clock }, throttleMillis = 60_000)
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        val finalBody = message("conversation.message.completed", "Final authoritative body", 2)
        accept(message("conversation.message.delta", "Buffered partial", 1))
        accept(status("completed", 2))
        assertEquals("A state-first terminal must bypass the streaming throttle", NativeConversationStatus.COMPLETED, publications.last().first.status)
        assertEquals("Buffered partial", publications.last().first.latestReply)
        assertTrue(publications.none { it.second })

        accept(finalBody)
        assertEquals("Final authoritative body", publications.last().first.latestReply)
        assertFalse(publications.last().first.isRunning)
        assertEquals(1, publications.count { it.second })
        accept(finalBody)
        assertEquals("Replayed final body must not ring again", 1, publications.count { it.second })
    }

    @Test fun oldGenerationFinalCannotReplaceTheNextGenerationsPreview() {
        accept(status("delivered", 1, generation = "old"))
        accept(message("conversation.message.delta", "Old partial", 1, generation = "old"))
        accept(status("completed", 2, generation = "old"))
        accept(status("delivered", 1, generation = "new"))
        assertEquals("A generation starts with its own empty preview", "", coordinator.sessions.value.single().latestReply)
        accept(message("conversation.message.delta", "New preview", 1, generation = "new", messageId = "new-reply"))
        accept(message("conversation.message.completed", "Old final", 2, generation = "old"))
        val current = coordinator.sessions.value.single()
        assertEquals("new", current.generationId)
        assertEquals(NativeConversationStatus.RUNNING, current.status)
        assertEquals("New preview", current.latestReply)
        assertEquals("New preview", publications.last().first.latestReply)
    }

    @Test fun conversationDeletionCancelsWorkAndFencesAStaleSnapshotAndLaterReplay() {
        val forgotten = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert },
            now = { clock }, forget = { forgotten += it })
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        coordinator.requestReconciliation()
        val request = coordinator.reconciliationRequests().single()
        accept(event("conversation.deleted", """{"conversationId":"conversation"}"""))
        assertEquals(listOf(request.session.target), forgotten)
        assertFalse(coordinator.reconcile(request, null, emptyList()))
        assertFalse(coordinator.hasPendingReconciliation())
        assertTrue(coordinator.sessions.value.isEmpty())
        val count = publications.size
        coordinator = coordinator()
        coordinator.bind("profile", "account")
        accept(status("queued", 2))
        accept(message("conversation.message.delta", "Deleted replay", 3))
        assertTrue(coordinator.sessions.value.isEmpty())
        assertEquals(count, publications.size)
    }

    @Test fun deletedFlagOnCanonicalConversationUpdateAlsoRetiresTheTarget() {
        val forgotten = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { _, _ -> }, now = { clock }, forget = { forgotten += it })
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        accept(event("conversation.updated", """{"conversationId":"conversation","deleted":true}"""))
        assertEquals(1, forgotten.size)
        assertTrue(coordinator.sessions.value.isEmpty())
        assertFalse(coordinator.hasPendingReconciliation())
    }

    @Test fun authoritativePresenceRecoveryRetiresMissingTargetsAndRejectsStaleListingResults() {
        val forgotten = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { _, _ -> }, now = { clock }, forget = { forgotten += it })
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        val stale = coordinator.capturePresenceReconciliation()
        accept(message("conversation.message.delta", "A newer event", 1))
        coordinator.retireMissingTargets(stale, presencePage())
        assertTrue("An event during the listing invalidates its absence receipt", coordinator.sessions.value.single().isRunning)
        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(), presencePage("conversation"))
        assertTrue(forgotten.isEmpty())
        coordinator.disconnect()
        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(), presencePage())
        assertEquals(1, forgotten.size)
        assertTrue(coordinator.sessions.value.isEmpty())
        assertFalse(coordinator.hasPendingReconciliation())
        accept(status("queued", 2))
        assertTrue("Missed deletion recovery also persists the replay fence", coordinator.sessions.value.isEmpty())
    }

    @Test fun cachedMissingPresenceKeepsTheShortcutAndDoesNotPersistDeletionBeforeAuthoritativeRecovery() {
        val publisher = AndroidReplyNotificationPublisher(context, ReplyNotificationSettings(context))
        fun freshCoordinator() = NativeConversationNotifications(context, scope, publisher::update,
            now = { clock }, throttleMillis = 0, cancel = publisher::cancel, forget = publisher::forget)
        coordinator = freshCoordinator()
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        val manager = context.getSystemService(NotificationManager::class.java)
        val shortcuts = context.getSystemService(ShortcutManager::class.java)
        val shortcutId = manager.activeNotifications.single().notification.shortcutId
        val preferences = replyCompletionPreferences(context, "profile", "account")
        val deletedKey = "realtime.deleted." + replyDigest("conversation")

        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(),
            presencePage("cached-other-conversation", authoritative = false))
        assertTrue(coordinator.sessions.value.single().isRunning)
        assertEquals(1, manager.activeNotifications.size)
        assertTrue("A cached absence must keep the bubble shortcut routable",
            shortcuts.dynamicShortcuts.any { it.id == shortcutId && it.isEnabled })
        assertFalse("A cached absence must not install a durable replay fence", preferences.contains(deletedKey))

        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(), presencePage("conversation"))
        coordinator.leave()
        coordinator = freshCoordinator()
        coordinator.bind("profile", "account")
        accept(status("delivered", 1, generation = "after-reconnect"))
        assertEquals("after-reconnect", coordinator.sessions.value.single().generationId)
        assertTrue(shortcuts.dynamicShortcuts.any { it.id == shortcutId && it.isEnabled })

        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(), presencePage())
        assertTrue(coordinator.sessions.value.isEmpty())
        assertTrue(manager.activeNotifications.isEmpty())
        assertTrue("Confirmed deletion must remove the bubble shortcut", shortcuts.dynamicShortcuts.none { it.id == shortcutId })
        assertTrue(preferences.contains(deletedKey))
        coordinator = freshCoordinator()
        coordinator.bind("profile", "account")
        accept(status("delivered", 1, generation = "after-deletion"))
        assertTrue("Confirmed deletion must stay fenced across recreation", coordinator.sessions.value.isEmpty())
    }

    @Test fun anAuthoritativeFirstPageCannotRetireTargetsBeforePaginationCompletes() {
        val forgotten = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { _, _ -> }, now = { clock }, forget = { forgotten += it })
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        coordinator.retireMissingTargets(coordinator.capturePresenceReconciliation(), presencePage(nextCursor = "next"))
        assertTrue(coordinator.sessions.value.single().isRunning)
        assertTrue(forgotten.isEmpty())
        assertFalse(replyCompletionPreferences(context, "profile", "account")
            .contains("realtime.deleted." + replyDigest("conversation")))
    }

    @Test fun legacyUnknownStartStillEndsOngoingButDoesNotInventFinalReplyCorrelation() {
        accept(message("conversation.message.delta", "Legacy preview", 1, generation = null))
        assertTrue(coordinator.sessions.value.single().isRunning)
        accept(status("completed", 2, generation = null))
        assertFalse(coordinator.sessions.value.single().isRunning)
        assertTrue(publications.none { it.second })
    }

    @Test fun cancelAndFailureAreAccurateAndOldTaskCannotStopNextQueuedGeneration() {
        accept(status("delivered", 1, generation = "first"))
        accept(message("conversation.message.completed", "First reply", 1, generation = "first"))
        accept(status("queued", 1, generation = "next"))
        accept(status("completed", 2, generation = "first"))
        assertEquals(NativeConversationStatus.QUEUED, coordinator.sessions.value.single().status)
        assertEquals("next", coordinator.sessions.value.single().generationId)
        accept(status("delivered", 2, generation = "next"))
        accept(event("conversation.generation.cancelled", """{"conversationId":"conversation","generationId":"next"}"""))
        assertEquals(NativeConversationStatus.CANCELLED, coordinator.sessions.value.single().status)
        assertFalse(coordinator.sessions.value.single().isRunning)
        accept(status("failed", 1, generation = "failed"))
        assertEquals(NativeConversationStatus.FAILED, coordinator.sessions.value.single().status)
        assertFalse(coordinator.sessions.value.single().isRunning)
    }

    @Test fun completionPreservesQueuedOrRunningNextGenerationInBothBodyStatusOrders() {
        listOf(false, true).forEach { statusBeforeBody ->
            listOf("queued", "delivered").forEach { nextStatus ->
                coordinator.leave()
                replyCompletionPreferences(context, "profile", "account").edit().clear().commit()
                coordinator = coordinator()
                coordinator.bind("profile", "account")
                publications.clear()
                accept(status("delivered", 1, generation = "first"))
                if (statusBeforeBody) accept(status("completed", 2, generation = "first"))
                else accept(message("conversation.message.completed", "First final", 1, generation = "first"))
                accept(status(nextStatus, 1, generation = "next"))
                if (statusBeforeBody) accept(message("conversation.message.completed", "First final", 1, generation = "first"))
                else accept(status("completed", 2, generation = "first"))

                val remaining = coordinator.sessions.value.single()
                assertEquals("Completion must retain the remaining generation", "next", remaining.generationId)
                assertEquals(if (nextStatus == "queued") NativeConversationStatus.QUEUED else NativeConversationStatus.RUNNING, remaining.status)
                assertEquals(NativeConversationStatus.COMPLETED, remaining.lastOutcome)
                assertTrue(remaining.isRunning)
                assertEquals(1, publications.count { it.second })
                accept(status("delivered", 2, generation = "next"))
                accept(event("conversation.generation.cancelled", """{"conversationId":"conversation","generationId":"next"}"""))
                assertFalse(coordinator.sessions.value.single().isRunning)
                assertEquals(NativeConversationStatus.CANCELLED, coordinator.sessions.value.single().status)
            }
        }
    }

    @Test fun firstFrameInitializesCutoffBeforeRejectingOldQueuedDeltaOrTerminal() {
        val firstFrames = listOf(
            status("queued", 1),
            message("conversation.message.delta", "Historical reply", 1),
            status("completed", 2),
            status("failed", 2),
        )
        firstFrames.forEach { frame ->
            val preferences = replyCompletionPreferences(context, "profile", "account")
            preferences.edit().clear().commit()
            coordinator = coordinator()
            coordinator.bind("profile", "account")
            publications.clear()
            accept(requireNotNull(frame).at(clock - 600_000))
            assertTrue("首条历史事实不能发布通知", publications.isEmpty())
            assertTrue(coordinator.sessions.value.isEmpty())
            assertEquals(clock, preferences.getLong("first-enabled-at", 0L))
        }
    }

    @Test fun recoverableDisconnectResumesButExplicitLeaveAndAccountSwitchCancelOngoing() = runBlocking {
        val cancelled = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert },
            cancel = { cancelled += it }, now = { clock }, throttleMillis = 40)
        coordinator.bind("profile", "account")
        accept(status("delivered", 1))
        accept(message("conversation.message.delta", "First snapshot", 1))
        val target = coordinator.sessions.value.single().target
        coordinator.disconnect()
        assertEquals(NativeConversationStatus.DISCONNECTED, coordinator.sessions.value.single().status)
        assertTrue(coordinator.sessions.value.single().isRunning)
        assertTrue(cancelled.isEmpty())
        accept(message("conversation.message.delta", "Resumed snapshot", 2))
        assertEquals(NativeConversationStatus.RUNNING, coordinator.sessions.value.single().status)
        assertEquals("Resumed snapshot", coordinator.sessions.value.single().latestReply)

        coordinator.leave()
        assertEquals(listOf(target), cancelled)
        assertTrue(coordinator.sessions.value.isEmpty())
        val countAfterLeave = publications.size
        coordinator.refreshActive()
        accept(message("conversation.message.delta", "Late old frame", 3))
        delay(100)
        assertEquals(countAfterLeave, publications.size)

        coordinator.bind("profile", "account")
        accept(message("conversation.message.delta", "Running again", 4))
        coordinator.bind("other-profile", "other-account")
        assertEquals(listOf(target, target), cancelled)
        assertTrue(coordinator.sessions.value.isEmpty())
        accept(message("conversation.message.delta", "Old account", 5))
        delay(100)
        assertTrue(coordinator.sessions.value.isEmpty())
    }

    @Test fun leavingRetainsFinishedNotificationsWhileRemovingOnlyOngoingTargets() {
        val cancelled = mutableListOf<ReplyNotificationTarget>()
        coordinator = NativeConversationNotifications(context, scope, { session, alert -> publications += session to alert },
            cancel = { cancelled += it }, now = { clock })
        coordinator.bind("profile", "account")
        accept(message("conversation.message.completed", "Final", 1))
        accept(status("completed", 1))
        assertFalse(coordinator.sessions.value.single().isRunning)
        coordinator.leave()
        assertTrue(cancelled.isEmpty())
    }
}
