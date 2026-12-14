package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.kernel.SmsScopeMode
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SmsPushScopeTest {
    private val endpoint = testPushEndpoint("host")
    private val key = SecretKeySpec(ByteArray(32) { 11 }, "AES")
    private val clock = TestPushClock()
    private fun store(memory: InMemoryOutboxPersistence) = EncryptedPushStateStore("sms-scopes", memory, key)
    private fun configuration(scope: SmsPushScope) = PushConfiguration(sms = SmsPushSettings(true, scope, setOf(endpoint)))
    private fun runtime(scope: SmsPushScope, memory: InMemoryOutboxPersistence = InMemoryOutboxPersistence()) =
        DevicePushRuntime(store(memory), PushSystemAccess { true }, clock).apply {
            configure(configuration(scope)); signInForPush(endpoint)
        }
    private fun sms(id: Long, sender: String = "sender", body: String? = "code secret body") =
        PushSms(id, clock.epoch, sender, body)
    private fun keywords(values: Set<String>) = SmsPushScope(mode = SmsScopeMode.KEYWORDS, keywords = values)

    @Test fun allAndPhoneNumberModesRemainIndependentAndExact() {
        assertEquals(SmsScopeMode.ALL, SmsPushScope().mode)
        assertFalse(PushConfiguration().sms.enabled)
        val phone = runtime(SmsPushScope(setOf("BANK-ID", "+86 13800000000")))
        assertEquals(PushCaptureStatus.ENQUEUED, phone.onSms(sms(1, "BANK-ID")).status)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, phone.onSms(sms(2, "bank-id")).status)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, phone.onSms(sms(3, "+8613800000000")).status)
        val empty = runtime(SmsPushScope(mode = SmsScopeMode.PHONE_NUMBERS))
        assertFalse(empty.isCollectionAllowed(PushKind.SMS))
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, empty.onSms(sms(4)).status)
    }

    @Test fun keywordOrIgnoreCaseAndSqlSpecialCharactersAreLiteral() {
        val runtime = runtime(keywords(setOf("absent", "CAFÉ", "%", "_", "'")))
        for ((index, text) in listOf("café", "10%", "a_b", "o'neal").withIndex())
            assertEquals(text, PushCaptureStatus.ENQUEUED, runtime.onSms(sms(index + 1L, body = text)).status)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, runtime.onSms(sms(10, body = "ordinary text")).status)
        runtime.configure(configuration(keywords(emptySet())))
        assertFalse(runtime.isCollectionAllowed(PushKind.SMS))
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertEquals(4L, runtime.snapshot().revokedDeliveries)
    }

    @Test fun fullBodyAndInternalProofSurviveRestartWhileOnlyBodyIsDelivered() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val original = runtime(keywords(setOf("CODE", "unused")), memory)
        val captured = original.onSms(sms(1))
        assertEquals(PushCaptureStatus.ENQUEUED, captured.status)
        val first = pendingAttempts(original).single()
        assertEquals(captured.eventId, first.event.eventId)
        assertEquals(endpoint, first.endpoint)
        assertTrue(first.requestId.isNotBlank())
        assertTrue(first.event.payloadJson.contains("code secret body"))
        assertFalse(first.event.payloadJson.contains("matchedKeywords"))
        assertFalse(first.event.payloadJson.contains("CODE"))
        val cursor = PushSmsCursor(1, clock.epoch)
        assertEquals(cursor, original.smsCursor())
        val restarted = DevicePushRuntime(store(memory), PushSystemAccess { true }, clock)
        restarted.signInForPush(endpoint)
        val retry = pendingAttempts(restarted).single()
        assertEquals(first.requestId, retry.requestId)
        assertEquals(first.event, retry.event)
        assertEquals(cursor, restarted.smsCursor())
        restarted.configure(configuration(keywords(setOf("code", "new-condition"))))
        assertEquals(1, restarted.snapshot().queuedEvents)
        assertEquals(cursor, restarted.smsCursor())
        restarted.configure(configuration(keywords(setOf("new-condition"))))
        assertEquals(0, restarted.snapshot().queuedEvents)
        assertEquals(cursor, restarted.smsCursor())
        assertEquals(1L, restarted.snapshot().revokedDeliveries)
    }

    @Test fun 重启后仍可用采集时命中的关键词复核无正文短信且不会外发关键词() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val original = runtime(keywords(setOf("CODE", "unused")), memory)
        val row = sms(1, body = null).copy(matchedKeywords = setOf("CODE"))
        assertEquals(PushCaptureStatus.ENQUEUED, original.onSms(row).status)
        val restarted = DevicePushRuntime(store(memory), PushSystemAccess { true }, clock)
        restarted.signInForPush(endpoint)
        restarted.configure(configuration(keywords(setOf("code"))))
        val payload = pendingAttempts(restarted).single().event.payloadJson
        assertFalse(payload.contains("matchedKeywords"))
        assertFalse(payload.contains("CODE", ignoreCase = true))
        restarted.configure(configuration(keywords(setOf("unused"))))
        assertEquals(0, restarted.snapshot().queuedEvents)
        assertEquals(1L, restarted.snapshot().revokedDeliveries)
    }

    private suspend fun pendingAttempts(runtime: DevicePushRuntime, expected: Int = 1): List<PushDelivery> {
        val transport = TestPushTransport { PushOutcome.NOT_SENT }
        val result = runtime.deliver(transport)
        assertEquals(expected, result.pending)
        assertEquals(expected, transport.deliveries.size)
        return transport.deliveries
    }

    @Test fun switchingFromAllRechecksQueuedBodyWithoutRewindingCursor() {
        val runtime = runtime(SmsPushScope())
        runtime.onSms(sms(1, body = "没有匹配内容"))
        assertEquals(1, runtime.snapshot().queuedEvents)
        val cursor = runtime.smsCursor()
        runtime.configure(configuration(keywords(setOf("code"))))
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(cursor, runtime.smsCursor())
    }

    @Test fun phoneAndKeywordChangesKeepOnlyProvablePendingRowsAndExactRequestsAndDeadlines() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val runtime = runtime(SmsPushScope(), memory)
        val apple = sms(1, "A", "code apple")
        val pear = sms(2, "B", "code pear")
        val a = runtime.onSms(apple)
        val b = runtime.onSms(pear)
        val cursor = PushSmsCursor(2, clock.epoch)
        assertEquals(cursor, runtime.smsCursor())
        val before = pendingAttempts(runtime, expected = 2)
        assertEquals(setOf(a.eventId, b.eventId), before.map { it.event.eventId }.toSet())
        val aBefore = before.single { it.event.eventId == a.eventId }
        runtime.configure(configuration(SmsPushScope(setOf("A"))))
        assertEquals(1, runtime.snapshot().queuedEvents)
        assertEquals(aBefore, pendingAttempts(runtime).single())
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(cursor, runtime.smsCursor())
        runtime.configure(configuration(keywords(setOf("APPLE"))))
        assertEquals(aBefore, pendingAttempts(runtime).single())
        runtime.configure(configuration(keywords(setOf("pear"))))
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertEquals(2L, runtime.snapshot().revokedDeliveries)
        val restarted = DevicePushRuntime(store(memory), PushSystemAccess { true }, clock)
        restarted.signInForPush(endpoint)
        restarted.configure(configuration(SmsPushScope()))
        assertEquals(PushCaptureResult(PushCaptureStatus.DUPLICATE, b.eventId), restarted.onSms(pear))
        assertEquals(PushCaptureResult(PushCaptureStatus.DUPLICATE, a.eventId), restarted.onSms(apple))
        assertEquals(cursor, restarted.smsCursor())
        assertEquals(0, restarted.snapshot().queuedEvents)
        assertEquals(0, restarted.deliver(TestPushTransport()).attempted)
    }

    @Test fun resendAfterRestartAndBeforeEachSendAttemptRevalidatesScope() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val runtime = runtime(keywords(setOf("code")), memory)
        runtime.onSms(sms(1))
        runtime.deliver(TestPushTransport { PushOutcome.NOT_SENT })
        val restarted = DevicePushRuntime(store(memory), PushSystemAccess { true }, clock)
        restarted.signInForPush(endpoint)
        val transport = TestPushTransport()
        transport.beforeVerify = { restarted.configure(configuration(keywords(setOf("absent")))) }
        restarted.deliver(transport)
        assertTrue(transport.deliveries.isEmpty())
        assertEquals(0, restarted.snapshot().queuedEvents)
        assertEquals(1L, restarted.snapshot().revokedDeliveries)
    }

    @Test fun staleConfigurationCompareIsAtomicButQueueDeliveriesAndCursorUpdatesDoNotCauseConflicts() = runBlocking {
        val runtime = runtime(SmsPushScope())
        val original = runtime.snapshot().configuration
        runtime.onSms(sms(1))
        val queued = pendingAttempts(runtime).single()
        runtime.configure(original.copy(retentionHours = 96), expectedConfiguration = original)
        assertEquals(queued, pendingAttempts(runtime).single())
        val revision = runtime.snapshot().revision
        val conflict = assertThrows(IllegalStateException::class.java) {
            runtime.configure(original.copy(retentionHours = 1), expectedConfiguration = original)
        }
        assertEquals("PUSH_CONFIGURATION_CHANGED", conflict.message)
        assertEquals(revision, runtime.snapshot().revision)
        assertEquals(96, runtime.snapshot().configuration.retentionHours)
        val expected = runtime.snapshot().configuration
        runtime.deliver(TestPushTransport())
        assertEquals(0, runtime.snapshot().queuedEvents)
        runtime.configure(expected.copy(retentionHours = 24), expectedConfiguration = expected)
        assertEquals(24, runtime.snapshot().configuration.retentionHours)
    }

    @Test fun twoEditorsWithTheSameBaseCannotOverwriteEachOther() {
        val runtime = runtime(SmsPushScope())
        val base = runtime.snapshot().configuration
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val results = listOf(24, 48).map { hours -> pool.submit(Callable {
                check(start.await(2, TimeUnit.SECONDS))
                runCatching { runtime.configure(base.copy(retentionHours = hours), expectedConfiguration = base); hours }
            }) }
            start.countDown()
            val values = results.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, values.count { it.isSuccess })
            assertEquals("PUSH_CONFIGURATION_CHANGED", values.single { it.isFailure }.exceptionOrNull()!!.message)
            assertEquals(values.single { it.isSuccess }.getOrThrow(), runtime.snapshot().configuration.retentionHours)
        } finally { pool.shutdownNow() }
    }

    @Test fun rejectedRowsAdvanceOnlyTheCurrentScopeCursorAndNeverRewindItOnEdits() {
        val scope = keywords(setOf("code"))
        val runtime = runtime(scope)
        assertTrue(runtime.advanceSmsCursor(PushSmsCursor(128, clock.epoch), scope))
        val cursor = runtime.smsCursor()
        val changed = keywords(setOf("other"))
        runtime.configure(configuration(changed))
        assertEquals(cursor, runtime.smsCursor())
        assertFalse(runtime.advanceSmsCursor(PushSmsCursor(129, clock.epoch), scope))
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE,
            runtime.onSms(sms(129, body = "other"), expectedScope = scope).status)
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertEquals(cursor, runtime.smsCursor())
        assertTrue(runtime.advanceSmsCursor(PushSmsCursor(129, clock.epoch), changed))
        runtime.onRemoteAccountChanged(null, null, null)
        assertFalse(runtime.advanceSmsCursor(PushSmsCursor(130, clock.epoch), changed))
    }
}
