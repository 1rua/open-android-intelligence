package com.openandroidintelligence.mobile

import com.openandroidintelligence.capability.*
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.kernel.SmsScopeMode
import com.openandroidintelligence.mobile.push.*
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DevicePushCompositionSmsTest {
    private val endpoint = testPushEndpoint("host")
    private val now = System.currentTimeMillis()
    private val scope = SmsPushScope(senderAddresses = setOf("retained-phone-draft"),
        mode = SmsScopeMode.KEYWORDS, keywords = setOf("code", "parcel"))
    private fun runtime() = DevicePushRuntime(
        EncryptedPushStateStore("composition-sms", InMemoryOutboxPersistence(), SecretKeySpec(ByteArray(32) { 3 }, "AES")),
        PushSystemAccess { true },
    ).apply {
        configure(PushConfiguration(sms = SmsPushSettings(true, scope, setOf(endpoint))))
        signInForPush(endpoint)
    }

    @Test fun rejectedNativePageRequestsAnotherBoundedCycleAndNextMatchIsCapturedWithoutNewOsEvent() = runBlocking {
        val runtime = runtime()
        val queries = mutableListOf<DevicePushSmsQuery>()
        val source = object : TestSources() {
            override fun captureSms(query: DevicePushSmsQuery, isCurrent: () -> Boolean,
                advanceSkippedCursor: (Long, Long) -> Boolean, enqueueDurably: (DevicePushSms) -> Boolean): Boolean {
                queries += query
                assertTrue(isCurrent())
                assertFalse(query.allSenders)
                assertTrue(query.senders.isEmpty())
                assertEquals(setOf("code", "parcel"), query.keywords)
                if (query.afterId == null) {
                    for (id in 1L..query.maxRecords.toLong()) assertTrue(advanceSkippedCursor(id, now))
                    return true
                }
                assertEquals(128L, query.afterId)
                assertTrue(enqueueDurably(DevicePushSms(129, now, "sender", "code secret body", null, null)))
                return false
            }
        }
        val more = captureSmsPage(runtime, source) { true }
        assertTrue(more)
        assertEquals(0, runtime.snapshot().pendingDeliveries)
        assertFalse(pushCycleComplete(runtime.snapshot(), more))
        val last = captureSmsPage(runtime, source) { true }
        assertFalse(last)
        assertEquals(2, queries.size)
        assertEquals(PushSmsCursor(129, now), runtime.smsCursor())
        assertEquals(1, runtime.snapshot().pendingDeliveries)
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertTrue(transport.deliveries.single().event.payloadJson.contains("code secret body"))
        assertTrue(pushCycleComplete(runtime.snapshot(), last))
    }

    @Test fun changedScopeInvalidatesBothSkippedCursorAndEnqueueCallbacksBeforeDisclosure() {
        val runtime = runtime()
        val source = object : TestSources() {
            override fun captureSms(query: DevicePushSmsQuery, isCurrent: () -> Boolean,
                advanceSkippedCursor: (Long, Long) -> Boolean, enqueueDurably: (DevicePushSms) -> Boolean): Boolean {
                assertTrue(isCurrent())
                val configuration = runtime.snapshot().configuration
                runtime.configure(configuration.copy(sms = configuration.sms.copy(scope = SmsPushScope())))
                assertFalse(isCurrent())
                assertFalse(advanceSkippedCursor(128, now))
                // 范围扩大后，旧采集回调仍须失效。
                assertFalse(enqueueDurably(DevicePushSms(129, now, "sender", "code secret body", null, null)))
                return false
            }
        }
        captureSmsPage(runtime, source) { true }
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertNull(runtime.smsCursor())
    }

    private abstract class TestSources : DevicePushSources {
        override fun installNotificationObserver(observer: DevicePushNotificationObserver) = Unit
        override fun clearNotificationObserver(observer: DevicePushNotificationObserver) = Unit
        override fun setNotificationCollectionAccess(allowed: () -> Boolean) = Unit
        override fun captureActiveNotifications() = Unit
    }
}
