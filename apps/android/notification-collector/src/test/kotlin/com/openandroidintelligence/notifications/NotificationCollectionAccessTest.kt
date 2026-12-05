package com.openandroidintelligence.notifications

import com.openandroidintelligence.core.model.AuthorizationDecision
import com.openandroidintelligence.core.model.NotificationCaptureStatus
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.OnDemandNotificationRead
import com.openandroidintelligence.policy.InMemoryNotificationPolicyPersistence
import com.openandroidintelligence.policy.PersistentNotificationPolicyAuthority
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class NotificationCollectionAccessTest {
    @Before fun noLoginByDefault() { NotificationCollectionAccess.install { false } }
    @After fun resetGate() { NotificationCollectionAccess.install { false } }

    @Test fun uninstalledOrLoggedOutGateDoesNotCallTheRawOrSnapshotFactory() {
        var reads = 0
        val session = NotificationListenerSession(allowedCollector()) { reads++; listOf(candidate(raw())) }
        session.connect()
        assertNull(session.refresh())
        assertFalse(session.posted(PassiveNotification("test.app") { reads++; raw() }))
        assertEquals(0, reads)
        assertTrue(session.isConnected()) // OS listener availability and application login are distinct.
    }

    @Test fun logoutClearsPassiveCacheWithoutReadingNewNotificationsAndLoginRefreshesRealSnapshot() {
        var loggedIn = true
        var reads = 0
        NotificationCollectionAccess.install { loggedIn }
        val collector = allowedCollector()
        val session = NotificationListenerSession(collector) { reads++; listOf(candidate(raw("restored"))) }
        session.connect()
        assertTrue(session.posted(PassiveNotification("test.app") { reads++; raw("before-logout") }))
        assertEquals(1, reads)
        loggedIn = false
        assertFalse(session.posted(PassiveNotification("test.app") { reads++; raw("must-not-read") }))
        assertNull(session.refresh())
        assertEquals(1, reads)
        assertTrue(collector.captureOnDemandBlocking(OnDemandNotificationRead("logged-out", 1u, 10)).records.isEmpty())
        loggedIn = true
        assertNotNull(session.refresh())
        assertEquals(2, reads)
        assertEquals("restored", collector.captureOnDemandBlocking(OnDemandNotificationRead("after-login", 1u, 10)).records.single().recordKey)
    }

    @Test fun logoutDuringRawExtractionPreventsDeliveryToPassiveCollector() {
        var loggedIn = true
        NotificationCollectionAccess.install { loggedIn }
        val collector = allowedCollector()
        val session = NotificationListenerSession(collector) { emptyList() }
        session.connect()
        assertFalse(session.posted(PassiveNotification("test.app") { loggedIn = false; raw() }))
        assertTrue(collector.captureOnDemandBlocking(OnDemandNotificationRead("raced-post", 1u, 10)).records.isEmpty())
    }

    @Test fun logoutDuringOsSnapshotPreventsReconciliationAndDelivery() {
        var loggedIn = true
        NotificationCollectionAccess.install { loggedIn }
        val collector = allowedCollector()
        val session = NotificationListenerSession(collector) { loggedIn = false; listOf(candidate(raw())) }
        session.connect()
        assertNull(session.refresh())
        assertTrue(collector.captureOnDemandBlocking(OnDemandNotificationRead("raced-snapshot", 1u, 10)).records.isEmpty())
    }

    @Test fun aFailingOrReplacedGateCannotDeliverCapturedContent() {
        var reads = 0
        NotificationCollectionAccess.install { throw IllegalStateException("account state unavailable") }
        assertNull(NotificationCollectionAccess.capture { reads++; raw() })
        assertEquals(0, reads)
        NotificationCollectionAccess.install { true }
        assertNull(NotificationCollectionAccess.capture {
            reads++
            NotificationCollectionAccess.install { true }
            raw()
        })
        assertEquals(1, reads)
    }

    @Test fun anEnabledLoginGateDoesNotImplyPassiveAuthorizationOrDisableIndependentPush() {
        NotificationCollectionAccess.install { true }
        val passive = AndroidNotificationCollector()
        val session = NotificationListenerSession(passive) { emptyList() }
        session.connect()
        assertFalse(session.posted(candidate(raw())))
        var pushed = 0
        val observer = object : NotificationPushObserver {
            override fun canCaptureActiveNotifications() = false

            override fun capture(packageName: String, read: () -> RawNotification?) {
                if (packageName == "test.app" && read() != null) pushed++
            }
        }
        NotificationPushSource.install(observer)
        try {
            NotificationPushSource.posted("test.app") { raw() }
            assertEquals(1, pushed)
        } finally { NotificationPushSource.clear(observer) }
    }

    @Test fun 推送关闭时共享查询仍读取系统正文且推送白名单不改变读取范围() = runBlocking {
        val authority = PersistentNotificationPolicyAuthority(InMemoryNotificationPolicyPersistence())
        val policy = NotificationCollectionPolicyV1(NotificationRuleMode.ALLOWLIST, listOf("test.app"), NotificationFieldAccess.CONTENT, 1u)
        authority.localController().apply(policy, 1u, true)
        NotificationCollectionAccess.install { authority.snapshot().granted }
        val passive = raw("passive-key")
        val pushOnly = raw("push-key").copy(packageName = "push.app", body = "推送范围内的正文")
        val collector = AndroidNotificationCollector(authority).also { it.applyPolicyBlocking(policy) }
        val session = NotificationListenerSession(collector) { listOf(candidate(passive), candidate(pushOnly)) }
        val owner = Any()
        var pushEnabled = false
        val pushed = mutableListOf<RawNotification>()
        val observer = object : NotificationPushObserver {
            override fun canCaptureActiveNotifications() = pushEnabled
            override fun capture(packageName: String, read: () -> RawNotification?) {
                if (pushEnabled && packageName == pushOnly.packageName) read()?.let(pushed::add)
            }
        }
        session.connect()
        NotificationRuntimeFactoryRegistry.activeSession = session
        NotificationPushSource.install(observer)
        NotificationPushSource.connected(owner) { post -> post(pushOnly.packageName) { pushOnly } }
        try {
            verifyPushAndReadScopes(authority, pushed, pushOnly) { pushEnabled = true }
        } finally {
            NotificationPushSource.disconnected(owner)
            NotificationPushSource.clear(observer)
            session.disconnect()
            NotificationRuntimeFactoryRegistry.activeSession = null
        }
    }

    private suspend fun verifyPushAndReadScopes(
        authority: PersistentNotificationPolicyAuthority,
        pushed: List<RawNotification>,
        pushOnly: RawNotification,
        enablePush: () -> Unit,
    ) {
        NotificationPushSource.captureActive()
        assertTrue(pushed.isEmpty())
        assertEquals("body", sharedQuery(authority, "push-disabled").records.single().content?.body)

        enablePush()
        NotificationPushSource.captureActive()
        assertEquals(listOf(pushOnly), pushed)
        assertEquals("test.app", sharedQuery(authority, "push-enabled").records.single().metadata?.packageName)
        val excluded = sharedQuery(authority, "push-only", listOf(pushOnly.packageName))
        assertEquals(NotificationCaptureStatus.COMPLETE, excluded.status)
        assertTrue(excluded.records.isEmpty())

        authority.localController().apply(authority.snapshot().policy, 2u, false)
        assertNull(NotificationRuntimeFactoryRegistry.connectedCollector())
    }

    private suspend fun sharedQuery(
        authority: PersistentNotificationPolicyAuthority,
        operationId: String,
        packageIds: List<String> = emptyList(),
    ) = NotificationAgentQueryGateway(NotificationRuntimeFactoryRegistry::connectedCollector, authority).query(
        NotificationAgentQueryRequest(operationId, authority.snapshot().policy.policyRevision, 10,
            NotificationQueryFilter(packageIds = packageIds, fieldAccess = NotificationFieldAccess.CONTENT)),
    )

    private fun allowedCollector() = AndroidNotificationCollector(
        authorization = { _, _, _ -> AuthorizationDecision.allow() },
    ).apply { applyPolicyBlocking(NotificationCollectionPolicyV1(NotificationRuleMode.ALLOWLIST,
        listOf("test.app"), NotificationFieldAccess.CONTENT, 1u)) }
    private fun raw(key: String = "key") = RawNotification("test.app", key, "App", "title", "body", "channel", 100)
}
