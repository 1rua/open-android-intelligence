package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class DevicePushCycleTest {
    private val a = testPushEndpoint("host-a")
    private val b = testPushEndpoint("host-b")
    private val key = SecretKeySpec(ByteArray(32) { (it + 20).toByte() }, "AES")
    private val clock = TestPushClock()
    private fun configuration(endpoints: Set<PushEndpoint>) = PushConfiguration(
        NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), endpoints),
        SmsPushSettings(true, SmsPushScope(), endpoints),
    )
    private fun runtime(persistence: InMemoryOutboxPersistence) = DevicePushRuntime(
        EncryptedPushStateStore("cycle-installation", persistence, key), PushSystemAccess { true }, clock,
    )

    @Test fun 移除一个目标后另一目标在重启前后继续投递() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        var current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        val original = current.onSms(PushSms(1, clock.epoch, "sender", "old body")).eventId!!
        current.deliver(TestPushTransport { PushOutcome.NOT_SENT })
        current.configure(configuration(setOf(b)))
        val transport = TestPushTransport()
        val collection = RecordingCollection(original)
        repeat(2) { cycle ->
            assertTrue(runDevicePushCycle(current, transport,
                captureActiveNotifications = { collection.notification(current, cycle) },
                captureSmsPage = { collection.sms(current, cycle) },
            ))
            assertEquals("每轮仍可采集两类事件", 1 + (cycle + 1) * 2, collection.expected.size)
            assertEquals(0, current.snapshot().pendingDeliveries)
            current = runtime(persistence).also { it.signInForPush(a) }
            assertEquals(setOf(b), current.snapshot().configuration.sms.endpoints)
            assertEquals(1L, current.snapshot().revokedDeliveries)
        }
        assertEquals(setOf(b), transport.verified.toSet())
        assertEquals(setOf(b), transport.deliveries.map { it.endpoint }.toSet())
        assertEquals(collection.expected, transport.deliveries.map { it.event.eventId }.toSet())
        assertEquals(collection.expected.size, transport.deliveries.size)
    }

    private inner class RecordingCollection(original: String) {
        val expected = mutableSetOf(original)

        fun notification(runtime: DevicePushRuntime, cycle: Int) {
            val captured = runtime.onNotification(PushNotification("notification-$cycle", "test.app", clock.epoch, "标题", "正文"))
            assertEquals(PushCaptureStatus.ENQUEUED, captured.status)
            expected += checkNotNull(captured.eventId)
        }

        fun sms(runtime: DevicePushRuntime, cycle: Int): Boolean {
            val captured = runtime.onSms(PushSms(cycle + 2L, clock.epoch, "sender", "新正文"))
            assertEquals(PushCaptureStatus.ENQUEUED, captured.status)
            expected += checkNotNull(captured.eventId)
            return false
        }
    }

    @Test fun 一个目标断开不阻塞其他目标且仅重试确证未发的投递() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        val eventId = current.onSms(PushSms(1, clock.epoch, "sender", "body")).eventId!!
        val transport = TestPushTransport {
            if (it.endpoint == a) throw CancellationException("PUSH_CONNECTION_CHANGED")
            PushOutcome.DELIVERED
        }
        var captures = 0
        assertFalse(runDevicePushCycle(current, transport, { captures++ }, { captures++; false }))
        assertEquals(2, captures)
        assertEquals(listOf(a, b), transport.deliveries.map { it.endpoint })
        val restored = runtime(persistence).apply { signInForPush(a) }
        val online = TestPushTransport()
        assertTrue(runDevicePushCycle(restored, online, { captures++ }, { captures++; false }))
        assertEquals(a, online.deliveries.single().endpoint)
        assertEquals(eventId, online.deliveries.single().event.eventId)
    }

    @Test fun 取消整轮调度后不会继续派发其他目标() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        current.onSms(PushSms(1, clock.epoch, "sender", "body"))
        val entered = CompletableDeferred<Unit>()
        val suspended = CompletableDeferred<EndpointVerification>()
        val sent = TestPushTransport()
        val transport = object : PushTransport by sent {
            override suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification {
                entered.complete(Unit)
                return suspended.await()
            }
        }
        var captures = 0
        val cycle = async {
            runDevicePushCycle(current, transport, { captures++ }, { captures++; false })
        }
        entered.await()
        cycle.cancel()
        withTimeout(1_000) { cycle.join() }
        assertTrue(cycle.isCancelled)
        assertEquals(2, captures)
        assertTrue(sent.deliveries.isEmpty())
        assertEquals(2, runtime(persistence).snapshot().pendingDeliveries)
    }
}
