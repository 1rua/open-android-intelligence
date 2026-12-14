package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.spec.SecretKeySpec

class DevicePushRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = testPushEndpoint("host-a")
    private val b = testPushEndpoint("host-b")
    private val key = SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES")
    private val notification get() = PushNotification("os-key", "test.app", clock.epoch, "test title", "secret notification body")
    private val sms get() = PushSms(42, clock.epoch, "sender", "secret sms body")
    private val clock = TestPushClock()
    private fun configuration(endpoints: Set<PushEndpoint> = setOf(a, b)) = PushConfiguration(
        notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), endpoints),
        sms = SmsPushSettings(true, SmsPushScope(setOf("sender")), endpoints),
    )
    private fun runtime(persistence: EncryptedOutboxPersistence = InMemoryOutboxPersistence(), access: PushSystemAccess = PushSystemAccess { true }) =
        DevicePushRuntime(EncryptedPushStateStore("installation", persistence, key), access, clock, 500)
    private fun ready(persistence: EncryptedOutboxPersistence = InMemoryOutboxPersistence()) = runtime(persistence).also {
        it.configure(configuration()); it.signInForPush(a)
    }

    @Test fun defaultsDisableBothPushSettingsIndependently() {
        val runtime = runtime()
        val config = runtime.snapshot().configuration
        assertFalse(config.sms.enabled)
        assertFalse(config.notifications.enabled)
        assertTrue(config.sms.endpoints.isEmpty())
        assertEquals(72, config.retentionHours)
        assertEquals(PushCaptureStatus.LOGGED_OUT, runtime.onSms(sms).status)
        runtime.signInForPush(a)
        assertEquals(PushCaptureStatus.DISABLED, runtime.onSms(sms).status)
    }

    @Test fun installationConfigurationAndPendingPerEndpointStateSurviveRealEncryptedFileRestart() = runBlocking {
        val file = temporary.newFile("push.bin")
        // An absent ciphertext file is the only valid empty state.
        val persistence = FileEncryptedOutboxPersistence(java.io.File(file.parentFile, "state.bin"))
        val runtime = ready(persistence)
        val event = runtime.onNotification(notification)
        assertEquals(PushCaptureStatus.ENQUEUED, event.status)
        val transport = TestPushTransport { delivery -> if (delivery.endpoint == a) PushOutcome.DELIVERED else PushOutcome.NOT_SENT }
        assertEquals(1, runtime.deliver(transport).delivered)
        val disk = persistence.read()!!
        assertFalse(disk.toString(Charsets.UTF_8).contains("secret notification body"))
        val recovered = runtime(persistence)
        assertEquals(configuration(), recovered.snapshot().configuration)
        assertEquals(1, recovered.snapshot().pendingDeliveries)
        assertTrue(recovered.deliver(transport).paused)
        recovered.signInForPush(a)
        transport.state = { PushOutcome.DELIVERED }
        assertEquals(1, recovered.deliver(transport).delivered)
        assertEquals(0, recovered.snapshot().queuedEvents)
        assertEquals(PushCaptureStatus.DUPLICATE, recovered.onNotification(notification).status)
        assertEquals(listOf(a, b, b), transport.deliveries.map { it.endpoint })
        assertEquals(transport.deliveries[1].requestId, transport.deliveries[2].requestId)
    }

    @Test fun retryingEndpointCannotStarveOnlineEndpointAcrossBatchRestarts() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        var current = ready(persistence)
        val eventIds = (1L..65L).map { id ->
            current.onSms(sms.copy(providerId = id)).also {
                assertEquals(PushCaptureStatus.ENQUEUED, it.status)
            }.eventId!!
        }.toSet()
        val transport = TestPushTransport { delivery ->
            if (delivery.endpoint == a) PushOutcome.NOT_SENT else PushOutcome.DELIVERED
        }
        repeat(10) {
            assertTrue(current.deliver(transport).attempted <= 64)
            current = runtime(persistence).also { it.signInForPush(a) }
        }
        val acknowledged = transport.deliveries.filter { it.endpoint == b }.map { it.event.eventId }
        assertEquals("Every online target must advance despite a retrying queue head", 65, acknowledged.size)
        assertEquals("Every event must reach the online target exactly once", eventIds, acknowledged.toSet())
        assertEquals(65, current.snapshot().queuedEvents)
        assertEquals(65, current.snapshot().pendingDeliveries)
        assertEquals(0L, current.snapshot().expiredEvents)
        assertEquals(0L, current.snapshot().revokedDeliveries)

        transport.state = { PushOutcome.DELIVERED }
        repeat(2) { current.deliver(transport) }
        assertEquals(0, runtime(persistence).snapshot().pendingDeliveries)
        assertEquals(65, transport.deliveries.count { it.endpoint == b })
        eventIds.forEach { id -> assertTrue(transport.deliveries.any { it.endpoint == a && it.event.eventId == id }) }
        (1L..65L).forEach { id ->
            assertEquals(PushCaptureStatus.DUPLICATE, current.onSms(sms.copy(providerId = id)).status)
        }
    }

    @Test fun unavailableEndpointYieldsToOtherTargetInSingleDeliveryBatchesAfterRestart() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = ready(persistence)
        val eventId = current.onSms(sms).eventId!!
        val sent = TestPushTransport()
        val transport = object : PushTransport by sent {
            override suspend fun verifyEndpoint(endpoint: PushEndpoint) =
                if (endpoint == a) EndpointVerification.UNAVAILABLE else EndpointVerification.VALID
        }
        assertEquals(1, current.deliver(transport, maxDeliveries = 1).failures)
        val reopened = runtime(persistence).also { it.signInForPush(a) }
        assertEquals(1, reopened.deliver(transport, maxDeliveries = 1).delivered)
        assertEquals(listOf(b), sent.deliveries.map { it.endpoint })
        assertEquals(eventId, sent.deliveries.single().event.eventId)
        assertEquals(1, reopened.snapshot().pendingDeliveries)
        assertEquals(1, reopened.deliver(sent, maxDeliveries = 1).delivered)
        assertEquals(0, runtime(persistence).snapshot().queuedEvents)
    }

    @Test fun interruptedBatchResumesWithTheNextTargetAfterRestart() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val current = ready(persistence)
        current.onSms(sms)
        val entered = CompletableDeferred<Unit>()
        val suspendedVerification = CompletableDeferred<EndpointVerification>()
        val sent = TestPushTransport()
        val transport = object : PushTransport by sent {
            override suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification {
                assertEquals(a, endpoint)
                entered.complete(Unit)
                return suspendedVerification.await()
            }
        }
        val interrupted = async { current.deliver(transport) }
        entered.await()
        interrupted.cancel()
        withTimeout(1_000) { interrupted.join() }
        assertTrue(sent.deliveries.isEmpty())
        val reopened = runtime(persistence).also { it.signInForPush(a) }
        assertEquals(1, reopened.deliver(sent, maxDeliveries = 1).delivered)
        assertEquals("Interrupted work must yield to the next target", listOf(b), sent.deliveries.map { it.endpoint })
        assertEquals(1, reopened.snapshot().pendingDeliveries)
    }

    @Test fun stableIdsNeverIncludeAccountAndAddingAnEndpointDoesNotBackfillOldEvents() = runBlocking {
        val runtime = ready()
        val first = runtime.onSms(sms)
        assertEquals(first.eventId, runtime.onSms(sms).eventId)
        assertEquals(PushCaptureStatus.DUPLICATE, runtime.onSms(sms).status)
        val c = testPushEndpoint("host-c")
        runtime.configure(configuration(setOf(a, b, c)))
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertEquals(setOf(a, b), transport.deliveries.map { it.endpoint }.toSet())
        assertTrue(transport.deliveries.all { it.event.payloadJson.contains("secret sms body") })
    }

    @Test fun 未经提交就返回的成功不能出队() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms)
        val transport = object : PushTransport by TestPushTransport() {
            override suspend fun send(delivery: PushDelivery, stillAuthorized: () -> Boolean, beginDispatch: () -> Unit) =
                PushOutcome.DELIVERED
        }
        assertEquals(0, runtime.deliver(transport).delivered)
        assertEquals(2, runtime.snapshot().pendingDeliveries)
        assertEquals(2, runtime.deliver(TestPushTransport()).delivered)
    }

    @Test fun independentScopesAndSystemPermissionsAreRecheckedOnCollectionAndDelivery() = runBlocking {
        var granted = true
        val runtime = runtime(access = PushSystemAccess { granted })
        runtime.configure(configuration().copy(sms = SmsPushSettings(false)))
        runtime.signInForPush(a)
        assertEquals(PushCaptureStatus.DISABLED, runtime.onSms(sms).status)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, runtime.onNotification(notification.copy(packageName = "other.app")).status)
        assertEquals(PushCaptureStatus.ENQUEUED, runtime.onNotification(notification).status)
        granted = false
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertEquals(0, transport.deliveries.size)
        assertEquals(1, runtime.snapshot().queuedEvents)
    }

    @Test fun notificationPushRequiresBothAllowedAppAndOneKeywordAndAlwaysCarriesContent() = runBlocking {
        val runtime = runtime()
        fun applyScope(packageIds: Set<String>, keywords: Set<String>) {
            runtime.configure(configuration(setOf(a)).copy(notifications = NotificationPushSettings(
                enabled = true, scope = NotificationPushScope(packageIds, keywords), endpoints = setOf(a),
            )))
        }
        applyScope(emptySet(), emptySet())
        runtime.signInForPush(a)
        assertFalse(runtime.isCollectionAllowed(PushKind.NOTIFICATION))
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, runtime.onNotification(notification).status)
        applyScope(setOf("test.app"), emptySet())
        val unrelated = runtime.onNotification(notification.copy(notificationKey = "unrelated", title = null, body = null))
        assertEquals(PushCaptureStatus.ENQUEUED, unrelated.status)
        applyScope(setOf("test.app"), setOf("TITLE", "body"))
        assertEquals(1L, runtime.snapshot().revokedDeliveries)
        assertEquals(0, runtime.snapshot().queuedEvents)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, runtime.onNotification(notification.copy(packageName = "not.allowed")).status)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, runtime.onNotification(notification.copy(title = "other", body = "other")).status)
        assertEquals(PushCaptureStatus.ENQUEUED, runtime.onNotification(notification.copy(body = "content")).status)
        assertEquals(PushCaptureStatus.ENQUEUED, runtime.onNotification(notification.copy(title = "other")).status)
        val transport = TestPushTransport()
        assertEquals(2, runtime.deliver(transport).delivered)
        assertTrue(transport.deliveries.any { "test title" in it.event.payloadJson && "content" in it.event.payloadJson })
        assertTrue(transport.deliveries.any { "secret notification body" in it.event.payloadJson })
    }

    @Test fun narrowingSmsScopeOrRemovingExactEndpointPurgesOnlyDisallowedDeliveries() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms)
        runtime.onNotification(notification)
        runtime.configure(configuration().copy(sms = configuration().sms.copy(scope = SmsPushScope(setOf("other-sender")))))
        assertEquals(1, runtime.snapshot().queuedEvents)
        runtime.configure(runtime.snapshot().configuration.let { it.copy(notifications = it.notifications.copy(endpoints = setOf(b))) })
        assertEquals(1, runtime.snapshot().pendingDeliveries)
        val transport = TestPushTransport()
        runtime.deliver(transport)
        assertEquals(listOf(b), transport.deliveries.map { it.endpoint })
        assertEquals(3L, runtime.snapshot().revokedDeliveries)
    }

    @Test fun logoutCancelsRealSuspendingAttemptAndLoginRevalidatesBeforeRetrying() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms)
        val entered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Unit>()
        val transport = object : PushTransport {
            override suspend fun verifyEndpoint(endpoint: PushEndpoint) = EndpointVerification.VALID
            override suspend fun send(delivery: PushDelivery, stillAuthorized: () -> Boolean, beginDispatch: () -> Unit): PushOutcome {
                entered.complete(Unit)
                never.await()
                error("MUST_BE_CANCELLED")
            }
        }
        val run = async { runtime.deliver(transport) }
        entered.await()
        runtime.onRemoteAccountChanged(null, null, null)
        withTimeout(1_000) { run.await() }
        assertEquals(2, runtime.snapshot().pendingDeliveries)
        assertEquals(PushCaptureStatus.LOGGED_OUT, runtime.onNotification(notification).status)
        val recoveredTransport = TestPushTransport()
        runtime.signInForPush(a)
        assertEquals(2, runtime.deliver(recoveredTransport).delivered)
        assertEquals(setOf(a, b), recoveredTransport.verified.toSet())
        assertEquals(2, recoveredTransport.verified.size)
    }

    @Test fun aRevokeDuringEndpointValidationPreventsAnyPayloadLeavingTheDevice() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms)
        val transport = TestPushTransport()
        transport.beforeVerify = { runtime.configure(PushConfiguration()) }
        runtime.deliver(transport)
        assertTrue(transport.deliveries.isEmpty())
        assertEquals(0, runtime.snapshot().queuedEvents)
    }

    @Test fun callbackWakesSystemWorkAfterConfigureEnqueueAndLoginButNotMaintenance() {
        val runtime = runtime()
        var wakes = 0
        runtime.onWorkAvailable = { wakes++ }
        runtime.configure(configuration())
        runtime.signInForPush(a)
        runtime.onSms(sms)
        runtime.onSms(sms)
        runtime.maintain()
        assertEquals(3, wakes)
        runtime.onWorkAvailable = { throw IllegalStateException("scheduler offline") }
        runtime.onNotification(notification)
        assertTrue(runtime.schedulingFailed)
        assertEquals(2, runtime.snapshot().queuedEvents)
    }

    @Test fun capacityRejectsNewEventsAndDoesNotAdvanceSmsCursorOrLoseAcceptedContent() {
        val runtime = runtime()
        runtime.configure(configuration().copy(maxEvents = 1))
        runtime.signInForPush(a)
        runtime.onSms(sms)
        val cursor = runtime.smsCursor()
        assertEquals(PushCaptureStatus.QUEUE_FULL, runtime.onSms(sms.copy(providerId = 43)).status)
        assertEquals(cursor, runtime.smsCursor())
        assertEquals(1, runtime.snapshot().queuedEvents)
        assertEquals(1L, runtime.snapshot().capacityRejections)
    }

    @Test fun expiryRunsWhileLoggedOutAndClockRollbackCannotExtendIt() {
        val runtime = runtime()
        runtime.configure(configuration().copy(retentionHours = 1))
        runtime.signInForPush(a)
        runtime.onSms(sms)
        runtime.onRemoteAccountChanged(null, null, null)
        clock.elapsed += PUSH_HOUR_MS
        clock.epoch -= PUSH_HOUR_MS
        assertEquals(0, runtime.maintain().queuedEvents)
        assertEquals(1L, runtime.snapshot().expiredEvents)
    }

    @Test fun restartWithWallClockRollbackKeepsPendingEventsAndTheirOriginalDeadline() = runBlocking {
        val persistence = InMemoryOutboxPersistence()
        val original = runtime(persistence)
        original.configure(configuration().copy(retentionHours = 1))
        original.signInForPush(a)
        original.onSms(sms)
        val sent = TestPushTransport { PushOutcome.NOT_SENT }
        original.deliver(sent)
        val before = sent.deliveries.first().event
        clock.epoch -= PUSH_HOUR_MS
        val restarted = runtime(persistence)
        assertEquals(1, restarted.snapshot().queuedEvents)
        assertEquals(0L, restarted.snapshot().expiredEvents)
        restarted.signInForPush(a)
        val after = TestPushTransport { PushOutcome.NOT_SENT }
        restarted.deliver(after)
        assertEquals(before, after.deliveries.first().event)
        clock.elapsed += PUSH_HOUR_MS
        assertEquals(0, restarted.maintain().queuedEvents)
        assertEquals(1L, restarted.snapshot().expiredEvents)
    }

    @Test fun damagedCiphertextAndMissingInstallationOwnershipFailClosedWithoutReset() {
        val memory = InMemoryOutboxPersistence()
        val runtime = ready(memory)
        runtime.onSms(sms)
        val ciphertext = memory.read()!!
        ciphertext[ciphertext.lastIndex] = (ciphertext.last().toInt() xor 1).toByte()
        memory.write(ciphertext)
        assertThrows(PushStateUnavailable::class.java) { runtime(memory) }
        assertArrayEquals(ciphertext, memory.read())
        val other = InMemoryOutboxPersistence()
        ready(other)
        assertThrows(PushStateUnavailable::class.java) { DevicePushRuntime(EncryptedPushStateStore("another-installation", other, key), PushSystemAccess { true }, clock) }
    }

    @Test fun verifiedConfigurationFailurePausesEgressUntilAnEditIsSaved() {
        val bytes = InMemoryOutboxPersistence()
        var fail = false
        val persistence = object : EncryptedOutboxPersistence by bytes {
            override fun write(ciphertext: ByteArray) { if (fail) throw IllegalStateException("disk full") else bytes.write(ciphertext) }
        }
        val runtime = ready(persistence)
        runtime.onSms(sms)
        val before = runtime.snapshot()
        fail = true
        assertThrows(IllegalStateException::class.java) { runtime.configure(PushConfiguration()) }
        assertFalse(runtime.isCollectionAllowed(PushKind.SMS))
        assertEquals(before.configuration, runtime.snapshot().configuration)
        assertEquals(before.revision, runtime.snapshot().revision)
        assertThrows(PushStateUnavailable::class.java) { runtime.maintain() }

        fail = false
        runtime.configure(before.configuration)
        assertFalse(runtime.isCollectionAllowed(PushKind.SMS))
        assertEquals(1, runtime(persistence).snapshot().queuedEvents)
        val edited = before.configuration.copy(retentionHours = 24)
        assertEquals(edited, runtime.configure(edited, before.configuration).configuration)
        assertTrue(runtime.isCollectionAllowed(PushKind.SMS))
    }

    @Test fun 大于六十四千字节的短信保留多行全文和游标并在重启后去重() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val long = sms.copy(body = " 前一行\n" + "文".repeat(65_537) + "\r\n 结尾 ")
        val source = ready(memory)
        assertEquals(PushCaptureStatus.ENQUEUED, source.onSms(long).status)
        val restored = runtime(memory).apply { signInForPush(a) }
        assertEquals(PushSmsCursor(long.providerId, long.receivedAtEpochMs), restored.smsCursor())
        assertEquals(PushCaptureStatus.DUPLICATE, restored.onSms(long).status)
        val transport = TestPushTransport()
        restored.deliver(transport)
        val payload = com.openandroidintelligence.gateway.schema.Json.parse(transport.deliveries.first().event.payloadJson)
        with(com.openandroidintelligence.gateway.schema.JsonFields) {
            assertEquals(long.body, string(obj(field(obj(payload), "record")), "body"))
        }
    }

    @Test fun 整条放不下时逐目标记录失败并允许下一条短信入队() = runBlocking {
        val memory = InMemoryOutboxPersistence()
        val local = ready(memory)
        local.configure(configuration().copy(maxQueueBytes = 8_192))
        val rejected = local.onSms(sms.copy(body = "文".repeat(3_000)))
        assertEquals(PushCaptureStatus.TOO_LARGE, rejected.status)
        val recovered = runtime(memory).apply { signInForPush(a) }
        assertEquals(PushSmsCursor(sms.providerId, sms.receivedAtEpochMs), recovered.smsCursor())
        assertEquals(0, recovered.snapshot().queuedEvents)
        assertEquals(setOf(a.remoteTarget.identity, b.remoteTarget.identity), recovered.snapshot().lastFailureByTarget.keys)
        assertTrue(recovered.snapshot().lastFailureByTarget.values.all {
            it.eventId == rejected.eventId && it.reason == PushOutcome.TOO_LARGE
        })
        assertEquals(PushCaptureStatus.ENQUEUED, recovered.onSms(sms.copy(providerId = 43)).status)
        assertEquals(2, recovered.deliver(TestPushTransport()).delivered)
    }

    @Test fun invalidSettingsAndOversizePayloadAreRejectedWithoutInventingAnEvent() {
        assertThrows(IllegalArgumentException::class.java) { PushConfiguration(retentionHours = 0) }
        assertThrows(IllegalArgumentException::class.java) { PushConfiguration(retentionHours = 169) }
        val runtime = ready()
        assertEquals(PushCaptureStatus.TOO_LARGE, runtime.onSms(sms.copy(body = "x".repeat(MAX_PUSH_EVENT_BYTES))).status)
        assertEquals(0, runtime.snapshot().queuedEvents)
    }
    @Test fun 配置撤销落盘后调度失败不能回滚原决定() {
        val runtime = ready()
        runtime.onSms(sms)
        runtime.onWorkAvailable = {
            assertEquals(0, runtime.snapshot().queuedEvents)
            assertFalse(runtime.snapshot().configuration.sms.enabled)
            throw IllegalStateException("网络离线")
        }
        runtime.configure(PushConfiguration())
        assertEquals(2L, runtime.snapshot().revokedDeliveries)
        assertTrue(runtime.schedulingFailed)
        assertFalse(runtime.snapshot().configuration.notifications.enabled)
        assertEquals(0, runtime.snapshot().queuedEvents)
    }

    @Test fun wideningScopeKeepsPendingContentAndDoesNotRevokeItsRoute() = runBlocking {
        val runtime = ready()
        runtime.onNotification(notification)
        runtime.configure(configuration().let { it.copy(notifications = it.notifications.copy(
            scope = it.notifications.scope.copy(packageIds = setOf("test.app", "another.app")))) })
        assertEquals(1, runtime.snapshot().queuedEvents)
        assertEquals(0L, runtime.snapshot().revokedDeliveries)
        val transport = TestPushTransport()
        assertEquals(2, runtime.deliver(transport).delivered)
    }

    @Test fun shorteningLocalRetentionKeepsTheOriginalRequestAndPendingEvent() = runBlocking {
        val runtime = ready()
        runtime.onSms(sms)
        val transport = TestPushTransport { PushOutcome.NOT_SENT }
        runtime.deliver(transport)
        val original = transport.deliveries.first().event
        runtime.configure(configuration().copy(retentionHours = 1))
        transport.state = { PushOutcome.NOT_SENT }
        runtime.deliver(transport)
        transport.state = { PushOutcome.DELIVERED }
        runtime.deliver(transport)
        assertEquals(6, transport.deliveries.size)
        assertEquals(2, transport.deliveries.map { it.requestId }.distinct().size)
        assertTrue(transport.deliveries.all { it.event == original })
    }

}

internal class TestPushClock(var epoch: Long = 1_800_000_000_000, var elapsed: Long = 0) : PushClock {
    override fun epochMs() = epoch
    override fun elapsedMs() = elapsed
}

internal fun testPushEndpoint(host: String): PushEndpoint = RemotePushTarget(
    "https://remote.example", "owner", 3, "push-client", "sha256:" + "1".repeat(64),
    host, "sha256:" + "2".repeat(64), "phone-host", "sha256:" + "3".repeat(64), "harness", "workspace", "session",
).endpoint()

internal fun DevicePushRuntime.signInForPush(endpoint: PushEndpoint) {
    val target = endpoint.remoteTarget
    onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
}

/** 队列状态测试使用的传输替身。 */
internal class TestPushTransport(var state: (PushDelivery) -> PushOutcome = { PushOutcome.DELIVERED }) : PushTransport {
    val deliveries = mutableListOf<PushDelivery>()
    val verified = mutableListOf<PushEndpoint>()
    var beforeVerify: (() -> Unit)? = null
    override suspend fun verifyEndpoint(endpoint: PushEndpoint): EndpointVerification {
        verified += endpoint
        beforeVerify?.invoke()
        return EndpointVerification.VALID
    }
    override suspend fun send(delivery: PushDelivery, stillAuthorized: () -> Boolean, beginDispatch: () -> Unit): PushOutcome {
        check(stillAuthorized())
        deliveries += delivery
        val result = state(delivery)
        if (result != PushOutcome.NOT_SENT) beginDispatch()
        return result
    }
}
