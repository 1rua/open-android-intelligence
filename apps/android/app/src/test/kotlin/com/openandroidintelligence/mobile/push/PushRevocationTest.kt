package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class PushRevocationTest {
    private val endpoint = testPushEndpoint("host")
    private val other = testPushEndpoint("other-host")
    private val key = SecretKeySpec(ByteArray(32) { (it + 10).toByte() }, "AES")
    private val clock = TestPushClock()
    private fun configuration(endpoints: Set<PushEndpoint> = setOf(endpoint)) = PushConfiguration(
        NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), endpoints),
        SmsPushSettings(true, SmsPushScope(), endpoints),
    )
    private fun runtime(persistence: InMemoryOutboxPersistence = InMemoryOutboxPersistence()) =
        DevicePushRuntime(EncryptedPushStateStore("revocation-installation", persistence, key), PushSystemAccess { true }, clock)
    private fun ready(persistence: InMemoryOutboxPersistence = InMemoryOutboxPersistence()) = runtime(persistence).also {
        it.configure(configuration()); it.signInForPush(endpoint)
    }
    private fun sms(id: Long = 1) = PushSms(id, clock.epoch, "sender", "sms-sensitive-body-$id")
    private fun notification() = PushNotification("key", "test.app", clock.epoch, "title", "notification-sensitive-body")

    @Test fun 关闭短信推送只撤销共享目标上的短信() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms())
        val notification = runtime.onNotification(notification()).eventId!!
        val transport = TestPushTransport { PushOutcome.NOT_SENT }
        runtime.deliver(transport)
        runtime.configure(configuration().copy(sms = configuration().sms.copy(enabled = false)))
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(1, runtime.snapshot().pendingDeliveries)
        transport.state = { PushOutcome.DELIVERED }
        val before = transport.deliveries.size
        assertEquals(1, runtime.deliver(transport).delivered)
        assertEquals(listOf(notification), transport.deliveries.drop(before).map { it.event.eventId })
        assertEquals(transport.deliveries[1].requestId, transport.deliveries.last().requestId)
    }

    @Test fun 移除正文和保留去重记录一同落盘且退出登录后可恢复() {
        val memory = InMemoryOutboxPersistence()
        val runtime = ready(memory)
        val eventId = runtime.onSms(sms()).eventId!!
        var notifications = 0
        runtime.onWorkAvailable = {
            notifications++
            val persisted = runtime(memory)
            assertEquals(0, persisted.snapshot().queuedEvents)
            assertEquals(1L, persisted.snapshot().revokedDeliveries)
        }
        runtime.configure(PushConfiguration())
        assertEquals(1, notifications)
        val plaintext = AesGcmEncryptedBlobStore(memory, key).readPlaintext()!!
        try {
            assertFalse(plaintext.toString(Charsets.UTF_8).contains("sms-sensitive-body"))
            assertTrue(plaintext.toString(Charsets.UTF_8).contains(eventId))
        } finally { plaintext.fill(0) }
        val reopened = runtime(memory)
        assertFalse(reopened.snapshot().hasLoggedInAccount)
        assertEquals(0, reopened.snapshot().queuedEvents)
        reopened.configure(configuration())
        reopened.signInForPush(endpoint)
        assertEquals(PushCaptureStatus.DUPLICATE, reopened.onSms(sms()).status)
    }

    @Test fun 切换账号代次不得接管已有正文且原账号恢复后仍能投递() = runBlocking {
        val local = ready()
        val event = local.onSms(sms())
        val switched = endpoint.remoteTarget.copy(accountEpoch = 2).endpoint()
        local.signInForPush(switched)
        assertFalse(local.isCollectionAllowed(PushKind.SMS))
        val transport = TestPushTransport()
        assertEquals(0, local.deliver(transport).attempted)
        assertEquals(1, local.snapshot().pendingDeliveries)
        local.signInForPush(endpoint)
        assertEquals(1, local.deliver(transport).delivered)
        assertEquals(event.eventId, transport.deliveries.single().event.eventId)
        assertEquals(endpoint, transport.deliveries.single().endpoint)
    }

    @Test fun 移除一个目标不影响其他目标且重新添加也不补投() = runBlocking {
        val runtime = ready()
        runtime.configure(configuration(setOf(endpoint, other)))
        val event = runtime.onSms(sms()).eventId!!
        runtime.configure(configuration(setOf(other)))
        runtime.configure(configuration(setOf(endpoint, other)))
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(1, runtime.snapshot().pendingDeliveries)
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertEquals(other, transport.deliveries.single().endpoint)
        assertEquals(event, transport.deliveries.single().event.eventId)
    }

    @Test fun 收窄发件人范围只撤销被排除的正文() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms().copy(senderAddress = "one"))
        val second = runtime.onSms(sms(2).copy(senderAddress = "two")).eventId!!
        runtime.configure(configuration().let { it.copy(sms = it.sms.copy(scope = SmsPushScope(setOf("two")))) })
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(1, runtime.snapshot().queuedEvents)
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertEquals(second, transport.deliveries.single().event.eventId)
    }

    @Test fun 批量清理后多次重启不丢失去重记录() {
        val memory = InMemoryOutboxPersistence()
        val runtime = ready(memory)
        val rows = (1L..140).map(::sms)
        rows.forEach { assertEquals(PushCaptureStatus.ENQUEUED, runtime.onSms(it).status) }
        runtime.configure(PushConfiguration())
        assertEquals(140L, runtime(memory).snapshot().revokedDeliveries)
        val reopened = ready(memory)
        rows.forEach { assertEquals(PushCaptureStatus.DUPLICATE, reopened.onSms(it).status) }
        assertEquals(0, reopened.snapshot().pendingDeliveries)
    }

    @Test fun 离线过期后持久记录统计且移除敏感内容() {
        val memory = InMemoryOutboxPersistence()
        val runtime = ready(memory)
        runtime.onSms(sms())
        runtime.onRemoteAccountChanged(null, null, null)
        clock.epoch += 73 * PUSH_HOUR_MS
        clock.elapsed += 73 * PUSH_HOUR_MS
        assertEquals(0, runtime.maintain().queuedEvents)
        assertEquals(1L, runtime(memory).snapshot().expiredEvents)
        val plaintext = AesGcmEncryptedBlobStore(memory, key).readPlaintext()!!
        try {
            assertFalse(plaintext.decodeToString().contains("sms-sensitive-body"))
        } finally { plaintext.fill(0) }
    }
}
