package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class DevicePushRuntimeRetentionTest {
    private val clock = TestPushClock()
    private val target = testPushEndpoint("host-a")
    private val config = PushConfiguration(
        notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target)),
        retentionHours = 1,
    )
    private val notification = PushNotification("os-key", "test.app", clock.epoch, "title", "private-notification-body")
    private val memory = InMemoryOutboxPersistence()
    private val key = SecretKeySpec(ByteArray(32), "AES")
    private val store = EncryptedPushStateStore("retention", memory, key)

    private fun open() = DevicePushRuntime(store, PushSystemAccess { true }, clock).apply { signInForPush(target) }

    @Test fun 未知结果的通知到期后重启并延长保留期也不重发() = runBlocking {
        val runtime = open()
        runtime.configure(config)
        val first = runtime.onNotification(notification)
        assertEquals(PushCaptureStatus.ENQUEUED, first.status)
        val transport = TestPushTransport { PushOutcome.OUTCOME_UNKNOWN }
        assertEquals(1, runtime.deliver(transport).attempted)
        assertEquals(1, runtime.snapshot().unknownDeliveries)
        clock.epoch -= PUSH_HOUR_MS
        clock.elapsed += PUSH_HOUR_MS
        val expired = runtime.maintain()
        assertEquals(1L, expired.expiredEvents)
        assertEquals(0, expired.queuedEvents)
        assertEquals(0, expired.unknownDeliveries)

        val restarted = open()
        restarted.configure(config.copy(retentionHours = 72))
        val repeated = restarted.onNotification(notification)
        assertEquals(0, restarted.deliver(transport).attempted)
        assertEquals(PushCaptureResult(PushCaptureStatus.DUPLICATE, first.eventId), repeated)
        assertEquals(1, transport.deliveries.size)
    }

    @Test fun 已送通知按发布时间去重且在最长采集期限整点释放空间() = runBlocking {
        val runtime = open()
        val emptyBytes = runtime.configure(config).encryptedPlaintextBytes
        val posted = notification.copy(postedAtEpochMs = clock.epoch - 60_000)
        assertEquals(PushCaptureStatus.ENQUEUED, runtime.onNotification(posted).status)
        val transport = TestPushTransport()
        assertEquals(1, runtime.deliver(transport).delivered)
        clock.epoch = posted.postedAtEpochMs + 168 * PUSH_HOUR_MS - 1
        val restored = open()
        val active = restored.configure(config.copy(retentionHours = 168))
        assertEquals(0, active.queuedEvents)
        assertTrue(active.encryptedPlaintextBytes > emptyBytes)
        assertEquals(PushCaptureStatus.DUPLICATE, restored.onNotification(posted).status)
        assertEquals(0, restored.deliver(transport).attempted)
        clock.epoch += 1
        assertEquals(emptyBytes, restored.maintain().encryptedPlaintextBytes)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, restored.onNotification(posted).status)
        assertEquals(1, transport.deliveries.size)
    }

    @Test fun 多目标仅未送目标可在原期限内重试且到期后清除正文保留失败说明() = runBlocking {
        val pending = testPushEndpoint("host-b")
        val rejected = testPushEndpoint("host-c")
        val group = config.copy(notifications = config.notifications.copy(endpoints = setOf(target, pending, rejected)))
        val runtime = open()
        runtime.configure(group)
        val captured = runtime.onNotification(notification)
        val transport = TestPushTransport { delivery ->
            when (delivery.endpoint) {
                pending -> PushOutcome.NOT_SENT
                rejected -> PushOutcome.REJECTED
                else -> PushOutcome.OUTCOME_UNKNOWN
            }
        }
        assertEquals(3, runtime.deliver(transport).attempted)
        clock.epoch += PUSH_HOUR_MS - 1
        val resumed = open()
        resumed.configure(group.copy(retentionHours = 168))
        assertEquals(1, resumed.deliver(transport).attempted)
        assertEquals(pending, transport.deliveries.last().endpoint)
        assertEquals(1, transport.deliveries.filter { it.endpoint == pending }.map { it.requestId }.distinct().size)
        clock.epoch += 1
        val expired = resumed.maintain()
        assertEquals(0, expired.pendingDeliveries)
        assertEquals(1L, expired.expiredEvents)
        val plaintext = AesGcmEncryptedBlobStore(memory, key).readPlaintext()!!
        try {
            assertFalse(plaintext.decodeToString().contains(notification.body!!))
            assertTrue(plaintext.decodeToString().contains(captured.eventId!!))
        } finally { plaintext.fill(0) }
        val restored = open()
        assertEquals(PushCaptureStatus.DUPLICATE, restored.onNotification(notification).status)
        assertEquals(0, restored.deliver(transport).attempted)
        val failure = PushFailure(captured.eventId!!, PushOutcome.REJECTED)
        assertEquals(mapOf(rejected.remoteTarget.identity to failure), restored.snapshot().lastFailureByTarget)
    }

    @Test fun 短信去重占用原预算且满队不推进游标直到旧哈希到期() = runBlocking {
        val runtime = open()
        val smsOnly = PushConfiguration(sms = SmsPushSettings(true, endpoints = setOf(target)), retentionHours = 1)
        runtime.configure(smsOnly)
        val first = PushSms(1, clock.epoch, "sender", "x".repeat(4_096))
        assertEquals(PushCaptureStatus.ENQUEUED, runtime.onSms(first).status)
        // 将预算设为刚好容纳一条短信，上一条哈希未到期时同样大小的新短信应等待。
        val budget = runtime.snapshot().encryptedPlaintextBytes
        runtime.configure(smsOnly.copy(maxQueueBytes = budget, retentionHours = 168))
        assertEquals(1, runtime.deliver(TestPushTransport()).delivered)
        clock.epoch += PUSH_HOUR_MS
        val next = first.copy(providerId = 2, receivedAtEpochMs = clock.epoch)
        assertEquals(PushCaptureStatus.DUPLICATE, runtime.onSms(first).status)
        assertEquals(PushCaptureStatus.QUEUE_FULL, runtime.onSms(next).status)
        val restarted = open()
        assertEquals(PushSmsCursor(1, first.receivedAtEpochMs), restarted.smsCursor())
        assertEquals(1L, restarted.snapshot().capacityRejections)
        clock.epoch = first.receivedAtEpochMs + 168 * PUSH_HOUR_MS
        assertEquals(PushCaptureStatus.ENQUEUED, restarted.onSms(next).status)
        assertEquals(PushSmsCursor(2, next.receivedAtEpochMs), restarted.smsCursor())
        assertEquals(budget, restarted.snapshot().encryptedPlaintextBytes)
    }
}
