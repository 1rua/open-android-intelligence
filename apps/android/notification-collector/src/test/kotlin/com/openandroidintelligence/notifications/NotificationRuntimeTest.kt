package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.AuthorizationDecision
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationAuthorization
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.OnDemandNotificationRead
import com.openandroidintelligence.policy.InMemoryNotificationPolicyPersistence
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationRuntimeTest {
    @Test
    fun start_reconciles_policy_update_that_lands_during_initial_apply() {
        val authority = authorityWithContentPolicy()
        val blockingAuthorization = BlockingNotificationAuthorization()
        val collector = AndroidNotificationCollector(authorization = blockingAuthorization).also {
            it.applyPolicyBlocking(authority.snapshot().policy)
            assertTrue(it.onPosted(RawNotification("mail", "mail-key", "Mail", "title", "body", null, 1)))
        }
        blockingAuthorization.blockNextEvaluation()
        val runtime = NotificationRuntime(
            initialCollector = collector,
            policyAuthority = authority,
        )
        val updatePublished = CountDownLatch(1)
        val updateObserver = authority.addListener { state ->
            if (state.policy.policyRevision == 2uL) updatePublished.countDown()
        }
        val startThread = Thread { runtime.start() }
        val updateThread = Thread {
            authority.localController().apply(
                NotificationCollectionPolicyV1(
                    NotificationRuleMode.ALLOWLIST,
                    listOf("chat"),
                    NotificationFieldAccess.CONTENT,
                    2u,
                ),
                authorizationRevision = 2u,
                granted = true,
            )
        }

        startThread.start()
        try {
            assertTrue(blockingAuthorization.entered.await(5, TimeUnit.SECONDS))
            updateThread.start()
            assertTrue(updatePublished.await(5, TimeUnit.SECONDS))
        } finally {
            blockingAuthorization.release()
            startThread.join(5_000)
            updateThread.join(5_000)
            updateObserver.close()
            runtime.stop()
        }

        assertFalse(startThread.isAlive)
        assertFalse(updateThread.isAlive)
        assertTrue(collector.onPosted(RawNotification("chat", "chat-key", "Chat", "title", "body", null, 2)))
        assertEquals(
            2uL,
            collector.captureOnDemandBlocking(OnDemandNotificationRead("latest-policy", 2u, 10)).policyRevision,
        )
    }

    @Test
    fun start_applies_latest_snapshot_after_initial_apply_when_listener_is_delayed() {
        val authority = authorityWithContentPolicy()
        val blockingAuthorization = BlockingNotificationAuthorization()
        val collector = AndroidNotificationCollector(authorization = blockingAuthorization).also {
            it.applyPolicyBlocking(authority.snapshot().policy)
            assertTrue(it.onPosted(RawNotification("mail", "mail-key", "Mail", "title", "body", null, 1)))
        }
        blockingAuthorization.blockNextEvaluation()
        val runtime = NotificationRuntime(
            initialCollector = collector,
            policyAuthority = authority,
        )
        val listenerEntered = CountDownLatch(1)
        val allowListenerToReturn = CountDownLatch(1)
        val delayedListener = authority.addListener { state ->
            if (state.policy.policyRevision == 2uL) {
                listenerEntered.countDown()
                check(allowListenerToReturn.await(5, TimeUnit.SECONDS)) { "delayed listener was not released" }
            }
        }
        val startThread = Thread { runtime.start() }
        val updateThread = Thread {
            authority.localController().apply(
                NotificationCollectionPolicyV1(
                    NotificationRuleMode.ALLOWLIST,
                    listOf("chat"),
                    NotificationFieldAccess.CONTENT,
                    2u,
                ),
                authorizationRevision = 2u,
                granted = true,
            )
        }

        startThread.start()
        try {
            assertTrue(blockingAuthorization.entered.await(5, TimeUnit.SECONDS))
            updateThread.start()
            assertTrue(listenerEntered.await(5, TimeUnit.SECONDS))
            blockingAuthorization.release()
            startThread.join(5_000)

            assertFalse(startThread.isAlive)
            assertTrue(collector.onPosted(RawNotification("chat", "chat-key", "Chat", "title", "body", null, 2)))
            assertEquals(
                2uL,
                collector.captureOnDemandBlocking(OnDemandNotificationRead("latest-policy", 2u, 10)).policyRevision,
            )
        } finally {
            blockingAuthorization.release()
            allowListenerToReturn.countDown()
            startThread.join(5_000)
            updateThread.join(5_000)
            delayedListener.close()
            runtime.stop()
        }

        assertFalse(updateThread.isAlive)
    }

    @Test
    fun local_revoke_reapplies_policy_and_removes_active_collector_state() {
        val authority = PersistentNotificationPolicyAuthority(InMemoryNotificationPolicyPersistence())
        val controller = authority.localController()
        val policy = NotificationCollectionPolicyV1(
            NotificationRuleMode.ALLOWLIST,
            listOf("mail"),
            NotificationFieldAccess.CONTENT,
            1u,
        )
        controller.apply(policy, authorizationRevision = 1u, granted = true)
        val collector = AndroidNotificationCollector(authorization = authority)
        val runtime = NotificationRuntime(
            initialCollector = collector,
            policyAuthority = authority,
        )
        runtime.start()
        assertTrue(collector.onPosted(RawNotification("mail", "key", "Mail", "title", "body", null, 1)))

        controller.revoke(authorizationRevision = 2u)

        assertFalse(collector.onRemoved("key"))
        runtime.stop()
    }

    private fun authorityWithContentPolicy(): PersistentNotificationPolicyAuthority {
        val authority = PersistentNotificationPolicyAuthority(InMemoryNotificationPolicyPersistence())
        authority.localController().apply(
            NotificationCollectionPolicyV1(
                NotificationRuleMode.ALLOWLIST,
                listOf("mail"),
                NotificationFieldAccess.CONTENT,
                1u,
            ),
            authorizationRevision = 1u,
            granted = true,
        )
        return authority
    }
}
private class BlockingNotificationAuthorization : NotificationAuthorization {
    private val blockNext = java.util.concurrent.atomic.AtomicBoolean(false)
    val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun blockNextEvaluation() {
        blockNext.set(true)
    }

    fun release() {
        released.countDown()
    }

    override fun decide(
        packageName: String,
        fieldAccess: NotificationFieldAccess,
        policyRevision: ULong,
    ): AuthorizationDecision {
        if (blockNext.compareAndSet(true, false)) {
            entered.countDown()
            check(released.await(5, TimeUnit.SECONDS)) { "blocked authorization was not released" }
        }
        return AuthorizationDecision.allow()
    }
}
