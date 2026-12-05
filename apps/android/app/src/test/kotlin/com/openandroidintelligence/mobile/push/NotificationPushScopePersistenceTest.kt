package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import java.io.IOException
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NotificationPushScopePersistenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val a = testPushEndpoint("host-a")
    private val b = testPushEndpoint("host-b")
    private val key = SecretKeySpec(ByteArray(32) { 17 }, "AES")

    @Test fun largeScopesKeepEncryptedQueueReceiptsCursorExpiryAndRevocationsAcrossFileRestarts() = runBlocking {
        for (count in listOf(257, 1_025, 2_049)) {
            val packages = (1..count).mapTo(linkedSetOf()) { "com.example.selected$it" }
            val clock = TestPushClock()
            val file = temporary.root.resolve("notification-$count.bin")
            fun store() = EncryptedPushStateStore("notification-$count", FileEncryptedOutboxPersistence(file), key)
            val original = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
            val configuration = PushConfiguration(
                notifications = NotificationPushSettings(true, NotificationPushScope(packages), setOf(a, b)),
                sms = SmsPushSettings(true, SmsPushScope(setOf("sender")), setOf(a, b)),
            )
            original.configure(configuration)
            original.signInForPush(a)
            val cursor = PushSmsCursor(73, clock.epoch - 100)
            assertTrue(original.advanceSmsCursor(cursor, configuration.sms.scope))

            // Create real pending cleanup, then restore the full selected application set.
            val removed = original.onNotification(PushNotification("removed", packages.first(), clock.epoch))
            assertEquals(PushCaptureStatus.ENQUEUED, removed.status)
            original.configure(configuration.copy(notifications = configuration.notifications.copy(
                scope = NotificationPushScope(packages - packages.first()),
            )))
            original.configure(configuration)
            val notification = PushNotification("last-selected", packages.last(), clock.epoch, "title", "encrypted body $count")
            val captured = original.onNotification(notification)
            assertEquals(PushCaptureStatus.ENQUEUED, captured.status)
            val receipts = mapOf(a to "receipt-a-$count", b to "receipt-b-$count")
            val transport = TestPushTransport().apply {
                receiptOverride = { delivery -> PushReceipt(delivery.endpoint, delivery.event.eventId,
                    receipts.getValue(delivery.endpoint), PushReceiptState.ACCEPTED) }
            }
            assertEquals(2, original.deliver(transport).accepted)
            val retainedConfiguration = configuration.copy(retentionHours = 1)
            original.configure(retainedConfiguration)

            val before = store().load()
            assertEquals(retainedConfiguration, before.configuration)
            assertEquals(packages, before.configuration.notifications.scope.packageIds)
            assertEquals(1, before.events.size)
            val queued = before.events.single()
            assertEquals(captured.eventId, queued.event.eventId)
            assertEquals(PushKind.NOTIFICATION, queued.event.kind)
            assertTrue(queued.event.payloadJson.contains("encrypted body $count"))
            assertEquals(receipts, queued.targets)
            assertEquals(clock.epoch + 72 * PUSH_HOUR_MS, queued.event.expiresAtEpochMs)
            assertEquals(clock.epoch + PUSH_HOUR_MS, queued.retentionDeadlineEpochMs)
            assertEquals(mapOf(removed.eventId!! to queued.event.expiresAtEpochMs,
                captured.eventId!! to queued.event.expiresAtEpochMs), before.seen)
            assertEquals(cursor, before.smsCursor)
            val pendingCleanup = setOf(removed.eventId!!)
            assertEquals(mapOf(a to pendingCleanup, b to pendingCleanup), before.revocations)
            assertEquals(2L, before.revokedDeliveries)
            assertEquals(0L, before.expiredEvents)
            assertEquals(0L, before.capacityRejections)
            val ciphertext = file.readBytes()
            assertFalse(ciphertext.contentEquals(PushStateCodec.encode(before)))
            assertFalse(ciphertext.toString(Charsets.UTF_8).contains("encrypted body $count"))
            assertFalse(ciphertext.toString(Charsets.UTF_8).contains(packages.last()))

            // New persistence, store and runtime instances must recover the actual encrypted file.
            val reopenedStore = store()
            assertEquals(before, reopenedStore.load())
            val restarted = DevicePushRuntime(reopenedStore, PushSystemAccess { true }, clock)
            assertEquals(before, reopenedStore.load())
            assertFalse(restarted.snapshot().hasLoggedInAccount)
            assertEquals(1, restarted.snapshot().queuedEvents)
            assertEquals(2, restarted.snapshot().pendingDeliveries)
            assertEquals(cursor, restarted.smsCursor())
            restarted.signInForPush(a)
            assertEquals(PushCaptureStatus.DUPLICATE, restarted.onNotification(notification).status)
            assertEquals(PushCaptureStatus.OUT_OF_SCOPE, restarted.onNotification(
                notification.copy(notificationKey = "unselected", packageName = "com.example.unselected"),
            ).status)
            assertEquals(before, store().load())

            clock.epoch += PUSH_HOUR_MS - 1
            clock.elapsed += PUSH_HOUR_MS - 1
            restarted.maintain()
            assertEquals(before.events, store().load().events)
            clock.epoch += 1
            clock.elapsed += 1
            restarted.maintain()
            val expired = store().load()
            assertTrue(expired.events.isEmpty())
            assertEquals(1L, expired.expiredEvents)
            assertEquals(before.seen, expired.seen)
            assertEquals(before.smsCursor, expired.smsCursor)
            assertEquals(retainedConfiguration, expired.configuration)
            assertEquals(mapOf(a to (pendingCleanup + captured.eventId!!),
                b to (pendingCleanup + captured.eventId!!)), expired.revocations)
            val afterExpiry = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
            assertEquals(0, afterExpiry.snapshot().queuedEvents)
            assertEquals(4, afterExpiry.snapshot().pendingRevocations)
            assertEquals(expired, store().load())
        }
    }

    @Test fun lastOf2049SelectedApplicationsStillEnqueuesAfterRestartAndUnselectedApplicationCannot() {
        val packages = (1..2_049).mapTo(linkedSetOf()) { "com.example.selected$it" }
        val clock = TestPushClock()
        val file = temporary.root.resolve("scope.bin")
        fun store() = EncryptedPushStateStore("notification-scope", FileEncryptedOutboxPersistence(file), key)
        val configuration = PushConfiguration(notifications = NotificationPushSettings(
            true, NotificationPushScope(packages), setOf(a, b),
        ))
        DevicePushRuntime(store(), PushSystemAccess { true }, clock).configure(configuration)
        val restarted = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
        assertEquals(configuration, restarted.snapshot().configuration)
        restarted.signInForPush(a)
        val selected = PushNotification("selected", packages.last(), clock.epoch, body = "last selected app")
        val result = restarted.onNotification(selected)
        assertEquals(PushCaptureStatus.ENQUEUED, result.status)
        val before = store().load()
        assertEquals(result.eventId, before.events.single().event.eventId)
        assertTrue(before.events.single().event.payloadJson.contains(packages.last()))
        assertEquals(setOf(a, b), before.events.single().targets.keys)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, restarted.onNotification(
            selected.copy(notificationKey = "unselected", packageName = "com.example.unselected"),
        ).status)
        assertEquals(before, store().load())
    }

    @Test fun 写入前的文件故障保留已保存快照且同一运行时可再次保存() {
        val file = temporary.root.resolve("retry.bin")
        val fixture = ConfigurationWriteFixture()
        val clock = TestPushClock()
        fun runtime() = DevicePushRuntime(EncryptedPushStateStore("file-retry", FileEncryptedOutboxPersistence(file), key),
            PushSystemAccess { true }, clock)
        val writer = runtime()
        val previous = writer.configure(fixture.initial)
        val ciphertext = file.readBytes()
        val blocked = temporary.newFolder("retry.bin.tmp")

        assertThrows(IOException::class.java) { writer.configure(fixture.edited, fixture.initial) }
        assertArrayEquals(ciphertext, file.readBytes())
        assertEquals(previous, writer.snapshot())

        assertTrue(blocked.renameTo(temporary.root.resolve("blocked")))
        val saved = writer.configure(fixture.edited, fixture.initial)
        assertEquals(previous.revision + 1, saved.revision)
        assertEquals(fixture.edited, saved.configuration)
        assertEquals(saved, runtime().snapshot())
    }

    @Test fun 原子替换失败但账本不变时允许再次保存() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime()
        val previous = writer.configure(fixture.initial)
        fixture.failNext = { throw IllegalStateException("模拟原子替换失败") }

        assertThrows(IllegalStateException::class.java) { writer.configure(fixture.edited, fixture.initial) }
        assertEquals(previous, writer.snapshot())
        assertEquals(fixture.edited, writer.configure(fixture.edited, fixture.initial).configuration)
    }

    @Test fun 首次编辑已落盘的产品默认配置失败后仍可重试() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime()
        val defaults = writer.snapshot()
        assertEquals(PushConfiguration(), defaults.configuration)
        assertTrue(defaults.revision > 0)
        assertNotNull(fixture.disk.read())
        fixture.failNext = { throw IOException("模拟首次设置写入失败") }

        assertThrows(IOException::class.java) { writer.configure(fixture.initial, defaults.configuration) }
        assertEquals(defaults, writer.snapshot())
        assertEquals(fixture.initial, writer.configure(fixture.initial, defaults.configuration).configuration)
        assertEquals(fixture.initial, fixture.runtime().snapshot().configuration)
    }

    @Test fun 初始冷读为空时写入报错不能证明原账本仍在() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime(TestPushClock(epoch = 0))
        assertNull(fixture.disk.read())
        fixture.failNext = { throw IOException("模拟没有可验证原账本的写入失败") }

        assertThrows(IOException::class.java) { writer.configure(fixture.initial) }
        assertNull(fixture.disk.read())
        fixture.assertClosed(writer)
    }

    @Test fun 替换已经发生但写入报告失败时封闭当前运行时() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime()
        writer.configure(fixture.initial)
        fixture.failNext = { ciphertext ->
            fixture.disk.write(ciphertext)
            throw IOException("模拟替换后提交结果不明")
        }

        assertThrows(IOException::class.java) { writer.configure(fixture.edited, fixture.initial) }
        assertEquals(fixture.edited, fixture.runtime().snapshot().configuration)
        fixture.assertClosed(writer)
    }

    @Test fun 原账本在失败后无法验证时保持封闭() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime()
        writer.configure(fixture.initial)
        fixture.failNext = {
            fixture.readable = false
            throw IOException("模拟写入失败后无法冷读")
        }

        assertThrows(IOException::class.java) { writer.configure(fixture.edited, fixture.initial) }
        fixture.readable = true
        assertEquals(fixture.initial, fixture.runtime().snapshot().configuration)
        fixture.assertClosed(writer)
    }

    @Test fun 同一安装的外部写入不会被失去权威状态的运行时覆盖() {
        val fixture = ConfigurationWriteFixture()
        val stale = fixture.runtime()
        stale.configure(fixture.initial)
        val external = fixture.runtime().configure(fixture.edited, fixture.initial)

        assertThrows(PushStateWriterConflict::class.java) { stale.configure(fixture.edited, fixture.initial) }
        fixture.assertClosed(stale)
        assertEquals(external, fixture.runtime().snapshot())
    }

    @Test fun 配置和版本相同时也必须校验完整授权账本() {
        val fixture = ConfigurationWriteFixture()
        val writer = fixture.runtime()
        writer.configure(fixture.initial)
        val persisted = fixture.store().load()
        val replaced = persisted.copy(authorizationGeneration = persisted.authorizationGeneration + 1)
        fixture.failNext = {
            val bytes = PushStateCodec.encode(replaced)
            try { AesGcmEncryptedBlobStore(fixture.disk, fixture.key).writePlaintext(bytes) } finally { bytes.fill(0) }
            throw IOException("模拟故障期间账本被替换")
        }

        assertThrows(IOException::class.java) { writer.configure(fixture.edited, fixture.initial) }
        assertEquals(replaced, fixture.store().load())
        fixture.assertClosed(writer)
    }

    private class ConfigurationWriteFixture {
        val disk = InMemoryOutboxPersistence()
        val key = SecretKeySpec(ByteArray(32) { 23 }, "AES")
        val initial = PushConfiguration(notifications = NotificationPushSettings(
            enabled = true, scope = NotificationPushScope(packageIds = setOf("test.mail")),
        ))
        val edited = initial.copy(notifications = initial.notifications.copy(enabled = false))
        var failNext: ((ByteArray) -> Nothing)? = null
        var readable = true
        private val clock = TestPushClock()
        private val persistence = object : EncryptedOutboxPersistence by disk {
            override fun read(): ByteArray? {
                if (!readable) throw IOException("模拟读取失败")
                return disk.read()
            }

            override fun write(ciphertext: ByteArray) {
                val fail = failNext
                failNext = null
                fail?.invoke(ciphertext)
                disk.write(ciphertext)
            }
        }

        fun store() = EncryptedPushStateStore("configuration-write", persistence, key)
        fun runtime(clock: PushClock = this.clock) = DevicePushRuntime(store(), PushSystemAccess { true }, clock)

        fun assertClosed(runtime: DevicePushRuntime) {
            assertThrows(PushStateUnavailable::class.java) { runtime.snapshot() }
            assertThrows(PushStateUnavailable::class.java) { runtime.configure(edited, initial) }
        }
    }
}
