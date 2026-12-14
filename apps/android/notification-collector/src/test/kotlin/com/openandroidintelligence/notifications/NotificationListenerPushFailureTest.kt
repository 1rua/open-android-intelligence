package com.openandroidintelligence.notifications

import android.app.Notification
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.UserHandle
import android.service.notification.StatusBarNotification
import com.openandroidintelligence.core.model.AuthorizationDecision
import com.openandroidintelligence.core.model.NotificationCollectionPolicyV1
import com.openandroidintelligence.core.model.NotificationFieldAccess
import com.openandroidintelligence.core.model.NotificationRuleMode
import com.openandroidintelligence.core.model.OnDemandNotificationRead
import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import java.io.IOException
import java.util.concurrent.CancellationException
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationListenerPushFailureTest {
    @Test
    fun 主动推送读取来源应用名并保留展开后的多行正文() {
        val received = mutableListOf<RawNotification>()
        withListener({ received += it }) { listener, _ ->
            val source = "com.example.mail"
            shadowOf(listener.packageManager).installPackage(PackageInfo().apply {
                packageName = source
                applicationInfo = ApplicationInfo().apply {
                    packageName = source
                    nonLocalizedLabel = "测试邮件"
                }
            })
            val event = notification(1)
            event.notification.extras.putCharSequence(Notification.EXTRA_TEXT, "摘要")
            event.notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, " 首行\n尾行 ")
            listener.onNotificationPosted(event)
            assertEquals("测试邮件", received.single().appLabel)
            assertEquals(" 首行\n尾行 ", received.single().body)
        }
    }

    @Test
    fun 推送写盘失败被记录且系统回调仍处理独立的被动读取() {
        val disk = InMemoryOutboxPersistence()
        var writes = 0
        val persistence = object : EncryptedOutboxPersistence by disk {
            override fun write(ciphertext: ByteArray) {
                writes++
                if (writes == 1) throw IOException("测试写入失败")
                disk.write(ciphertext)
            }
        }
        val store = AesGcmEncryptedBlobStore(persistence, SecretKeySpec(ByteArray(32), "AES"))
        withListener({ store.writePlaintext(it.notificationKey.encodeToByteArray()) }) { listener, collector ->
            val first = notification(1)
            listener.onNotificationPosted(first)
            assertEquals(NotificationPushSourceIssue.CAPTURE_FAILED, NotificationPushSource.lastIssue)
            assertEquals(1, writes)
            assertNull(store.readPlaintext())
            val captured = collector.captureOnDemandBlocking(OnDemandNotificationRead("after-write-failure", 1u, 10))
            assertEquals(first.key, captured.records.single().recordKey)

            val next = notification(2)
            listener.onNotificationPosted(next)
            assertEquals(2, writes)
            assertEquals(next.key, store.readPlaintext()?.decodeToString())
        }
    }

    @Test
    fun 系统通知回调继续传播取消() {
        val cancelled = CancellationException("测试取消")
        withListener({ throw cancelled }) { listener, _ ->
            assertSame(cancelled, assertThrows(CancellationException::class.java) {
                listener.onNotificationPosted(notification(1))
            })
        }
    }

    private fun withListener(
        write: (RawNotification) -> Unit,
        verify: (OpenAndroidIntelligenceNotificationListenerService, AndroidNotificationCollector) -> Unit,
    ) {
        val collector = AndroidNotificationCollector(authorization = { _, _, _ -> AuthorizationDecision.allow() })
        val observer = object : NotificationPushObserver {
            override fun canCaptureActiveNotifications() = false
            override fun capture(packageName: String, read: () -> RawNotification?) = write(requireNotNull(read()))
        }
        NotificationCollectionAccess.install { false }
        val service = Robolectric.buildService(OpenAndroidIntelligenceNotificationListenerService::class.java).create()
        val listener = service.get()
        try {
            collector.applyPolicyBlocking(NotificationCollectionPolicyV1(
                NotificationRuleMode.ALLOWLIST, listOf("com.example.mail"), NotificationFieldAccess.CONTENT, 1u,
            ))
            listener.installCollector(collector)
            listener.onListenerConnected()
            NotificationCollectionAccess.install { true }
            NotificationPushSource.install(observer)
            verify(listener, collector)
        } finally {
            NotificationPushSource.clear(observer)
            NotificationCollectionAccess.install { false }
            service.destroy()
        }
    }

    @Suppress("DEPRECATION")
    private fun notification(id: Int) = StatusBarNotification(
        "com.example.mail", "com.example.mail", id, null, 1000, 1, 0, Notification(), UserHandle.getUserHandleForUid(1000), 100L,
    )
}
