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

    @Test fun failedLocalRevocationKeepsItsRecordAndOtherTargetsProceedAfterRestart() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        var current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        val original = current.onSms(PushSms(1, clock.epoch, "sender", "old body")).eventId!!
        current.deliver(TestPushTransport { PushReceiptState.ACCEPTED })
        current.configure(configuration(setOf(b)))
        val cleanup = PushRevocation(a, setOf(original))
        assertEquals(listOf(cleanup), current.pendingRevocations())
        val transport = TestPushTransport()
        val collection = RecordingCollection(original)
        var failures = 0
        val revocations = mutableListOf<PushRevocation>()
        repeat(2) { cycle ->
            assertFalse(runDevicePushCycle(current, transport,
                revoke = { revocations += it; throw IllegalStateException("模拟本机清理失败") },
                captureActiveNotifications = { collection.notification(current, cycle) },
                captureSmsPage = { collection.sms(current, cycle) },
                onRevocationFailure = { _ -> failures++ },
            ))
            assertEquals("每轮仍可采集两类事件", 1 + (cycle + 1) * 2, collection.expected.size)
            assertEquals(0, current.snapshot().pendingDeliveries)
            assertEquals(listOf(cleanup), current.pendingRevocations())
            current = runtime(persistence).also { it.signInForPush(a) }
            assertEquals(setOf(b), current.snapshot().configuration.sms.endpoints)
            assertEquals(listOf(cleanup), current.pendingRevocations())
        }
        assertEquals(2, failures)
        assertEquals(listOf(cleanup, cleanup), revocations)
        assertEquals(setOf(b), transport.verified.toSet())
        assertEquals(setOf(b), transport.deliveries.map { it.endpoint }.toSet())
        assertEquals(collection.expected, transport.deliveries.map { it.event.eventId }.toSet())
        assertEquals(collection.expected.size, transport.deliveries.size)
        assertEquals(1, transport.polls)

        assertTrue(runDevicePushCycle(current, transport,
            revoke = { assertEquals(cleanup, it) },
            captureActiveNotifications = {},
            captureSmsPage = { false },
            onRevocationFailure = { _ -> fail("目标 A 的清理应已恢复") },
        ))
        assertTrue(runtime(persistence).pendingRevocations().isEmpty())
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

    @Test fun cancelledCleanupDoesNotStopOtherTargetsWhileCycleIsActive() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        val eventId = current.onSms(PushSms(1, clock.epoch, "sender", "body")).eventId!!
        current.configure(configuration(setOf(b)))
        val transport = TestPushTransport()
        var captures = 0
        var failures = 0
        assertFalse(runDevicePushCycle(current, transport,
            revoke = { throw CancellationException("PUSH_CONNECTION_CHANGED") },
            captureActiveNotifications = { captures++ },
            captureSmsPage = { captures++; false },
            onRevocationFailure = { _ -> failures++ },
        ))
        assertEquals(2, captures)
        assertEquals(1, failures)
        assertEquals(listOf(b), transport.deliveries.map { it.endpoint })
        assertEquals(listOf(PushRevocation(a, setOf(eventId))), runtime(persistence).pendingRevocations())
    }

    @Test fun stoppingTheWholeCycleStillCancelsCleanupAndNeverStartsCollectionOrDelivery() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = runtime(persistence).apply {
            configure(configuration(setOf(a, b)))
            signInForPush(a)
        }
        val eventId = current.onSms(PushSms(1, clock.epoch, "sender", "body")).eventId!!
        current.configure(configuration(setOf(b)))
        val entered = CompletableDeferred<Unit>()
        val suspended = CompletableDeferred<Unit>()
        val transport = TestPushTransport()
        var captures = 0
        var failures = 0
        val cycle = async {
            runDevicePushCycle(current, transport,
                revoke = { entered.complete(Unit); suspended.await() },
                captureActiveNotifications = { captures++ },
                captureSmsPage = { captures++; false },
                onRevocationFailure = { _ -> failures++ },
            )
        }
        entered.await()
        cycle.cancel()
        withTimeout(1_000) { cycle.join() }
        assertTrue(cycle.isCancelled)
        assertEquals(0, captures)
        assertEquals(0, failures)
        assertTrue(transport.deliveries.isEmpty())
        assertEquals(listOf(PushRevocation(a, setOf(eventId))), runtime(persistence).pendingRevocations())
        assertEquals(1, current.snapshot().pendingDeliveries)
    }
}
