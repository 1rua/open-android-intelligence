package com.openandroidintelligence.notifications

import org.junit.Assert.*
import org.junit.Test

class NotificationPushSourceTest {
    @Test fun sourceHasNoDependencyOnPassiveCollectorAndExtractsOnlyAfterItsOwnGate() {
        var allow = false
        var reads = 0
        val records = mutableListOf<RawNotification>()
        val observer = object : NotificationPushObserver {
            override fun capture(packageName: String, read: () -> RawNotification?) {
                if (allow && packageName == "allowed.app") read()?.let(records::add)
            }
        }
        NotificationPushSource.install(observer)
        try {
            val raw: () -> RawNotification = {
                reads++
                RawNotification("allowed.app", "key", null, null, null, null, 100)
            }
            NotificationPushSource.posted("allowed.app", raw)
            assertEquals(0, reads)
            allow = true
            NotificationPushSource.posted("other.app", raw)
            assertEquals(0, reads)
            NotificationPushSource.posted("allowed.app", raw)
            assertEquals(1, records.size)
        } finally { NotificationPushSource.clear(observer) }
    }

    @Test fun 观察者在提取期间移除时不交付正文() {
        var writes = 0
        val observer = object : NotificationPushObserver {
            override fun capture(packageName: String, read: () -> RawNotification?) {
                if (read() != null) writes++
            }
        }
        NotificationPushSource.install(observer)
        try {
            NotificationPushSource.posted("app") {
                NotificationPushSource.clear(observer)
                RawNotification("app", "key", null, "private", "text", null, 100)
            }
            assertEquals(0, writes)
        } finally { NotificationPushSource.clear(observer) }
    }
    @Test fun activeSnapshotReconcilesOnlyWhileTheSameOsListenerIsConnected() {
        val owner = Any()
        var reads = 0
        var loggedIn = false
        NotificationCollectionAccess.install { loggedIn }
        NotificationPushSource.connected(owner) { reads++ }
        try {
            NotificationPushSource.captureActive()
            assertEquals(0, reads)
            loggedIn = true
            NotificationPushSource.captureActive()
            assertEquals(1, reads)
            NotificationPushSource.disconnected(Any())
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
            loggedIn = false
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
            NotificationPushSource.disconnected(owner)
            loggedIn = true
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
        } finally {
            NotificationPushSource.disconnected(owner)
            NotificationCollectionAccess.install { false }
        }
    }

}
