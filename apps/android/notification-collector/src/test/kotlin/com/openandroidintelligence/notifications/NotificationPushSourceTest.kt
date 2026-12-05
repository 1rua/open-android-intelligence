package com.openandroidintelligence.notifications

import org.junit.Assert.*
import org.junit.Test

class NotificationPushSourceTest {
    @Test fun sourceHasNoDependencyOnPassiveCollectorAndExtractsOnlyAfterItsOwnGate() {
        var allow = false
        var reads = 0
        val records = mutableListOf<RawNotification>()
        val observer = object : NotificationPushObserver {
            override fun canCaptureActiveNotifications() = allow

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
            override fun canCaptureActiveNotifications() = true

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
        var pushAllowed = false
        val observer = object : NotificationPushObserver {
            override fun canCaptureActiveNotifications() = pushAllowed
            override fun capture(packageName: String, read: () -> RawNotification?) = error("不应收到单条通知")
        }
        NotificationCollectionAccess.install { false }
        NotificationPushSource.install(observer)
        NotificationPushSource.connected(owner) { reads++ }
        try {
            NotificationPushSource.captureActive()
            assertEquals(0, reads)
            pushAllowed = true
            NotificationPushSource.captureActive()
            assertEquals(1, reads)
            NotificationPushSource.disconnected(Any())
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
            pushAllowed = false
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
            NotificationPushSource.disconnected(owner)
            pushAllowed = true
            NotificationPushSource.captureActive()
            assertEquals(2, reads)
        } finally {
            NotificationPushSource.disconnected(owner)
            NotificationPushSource.clear(observer)
            NotificationCollectionAccess.install { false }
        }
    }

}
