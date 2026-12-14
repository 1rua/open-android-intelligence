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

    @Test fun 大范围通知筛选跨文件重启保留队列游标和撤销统计() = runBlocking {
        for (count in listOf(257, 1_025, 2_049)) {
            val fixture = LargeScope(count)
            val captured = fixture.captureBeforeRestart()
            fixture.verifyRestartAndExpiry(captured)
        }
    }

    private inner class LargeScope(private val count: Int) {
        val packages = (1..count).mapTo(linkedSetOf()) { "com.example.selected$it" }
        val clock = TestPushClock()
        val file = temporary.root.resolve("notification-$count.bin")
        val cursor = PushSmsCursor(73, clock.epoch - 100)
        val notification = PushNotification("last-selected", packages.last(), clock.epoch, "title", "encrypted body $count")
        val removedNotification = PushNotification("removed", packages.first(), clock.epoch)
        val configuration = PushConfiguration(
            notifications = NotificationPushSettings(true, NotificationPushScope(packages), setOf(a, b)),
            sms = SmsPushSettings(true, SmsPushScope(setOf("sender")), setOf(a, b)),
        )
        val retainedConfiguration = configuration.copy(retentionHours = 1)
        fun store() = EncryptedPushStateStore("notification-$count", FileEncryptedOutboxPersistence(file), key)

        suspend fun captureBeforeRestart(): Map<PushNotification, String> {
            val original = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
            original.configure(configuration)
            original.signInForPush(a)
            assertTrue(original.advanceSmsCursor(cursor, configuration.sms.scope))
            // 先撤销一条已采集的通知，再恢复全部应用。
            val removed = original.onNotification(removedNotification)
            assertEquals(PushCaptureStatus.ENQUEUED, removed.status)
            original.configure(configuration.copy(notifications = configuration.notifications.copy(
                scope = NotificationPushScope(packages - packages.first()),
            )))
            original.configure(configuration)
            val captured = original.onNotification(notification)
            assertEquals(PushCaptureStatus.ENQUEUED, captured.status)
            val transport = TestPushTransport { PushOutcome.OUTCOME_UNKNOWN }
            assertEquals(2, original.deliver(transport).pending)
            assertEquals(setOf(a, b), transport.deliveries.map { it.endpoint }.toSet())
            assertEquals(2, transport.deliveries.map { it.requestId }.distinct().size)
            val event = transport.deliveries.map { it.event }.distinct().single()
            assertEquals(captured.eventId, event.eventId)
            assertEquals(PushKind.NOTIFICATION, event.kind)
            assertTrue(event.payloadJson.contains("encrypted body $count"))
            assertEquals(clock.epoch + 72 * PUSH_HOUR_MS, event.expiresAtEpochMs)
            original.configure(retainedConfiguration)
            assertUnknownDeliveries(original)
            val ciphertext = file.readBytes().toString(Charsets.UTF_8)
            assertFalse(ciphertext.contains("encrypted body $count"))
            assertFalse(ciphertext.contains(packages.last()))
            assertFalse(ciphertext.contains(event.eventId))
            return mapOf(removedNotification to checkNotNull(removed.eventId), notification to event.eventId)
        }

        private fun assertUnknownDeliveries(runtime: DevicePushRuntime) {
            val snapshot = runtime.snapshot()
            assertEquals(retainedConfiguration, snapshot.configuration)
            assertEquals(packages, snapshot.configuration.notifications.scope.packageIds)
            assertEquals(1, snapshot.queuedEvents)
            assertEquals(2, snapshot.pendingDeliveries)
            assertEquals(2, snapshot.unknownDeliveries)
            assertEquals(cursor, runtime.smsCursor())
            assertEquals(2L, snapshot.revokedDeliveries)
            assertEquals(0L, snapshot.expiredEvents)
            assertEquals(0L, snapshot.capacityRejections)
        }

        suspend fun verifyRestartAndExpiry(captured: Map<PushNotification, String>) {
            val restarted = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
            assertFalse(restarted.snapshot().hasLoggedInAccount)
            assertUnknownDeliveries(restarted)
            restarted.signInForPush(a)
            val before = restarted.snapshot()
            val retry = TestPushTransport()
            assertEquals(0, restarted.deliver(retry).attempted)
            assertTrue(retry.deliveries.isEmpty())
            assertDuplicates(restarted, captured)
            assertEquals(PushCaptureStatus.OUT_OF_SCOPE, restarted.onNotification(
                notification.copy(notificationKey = "unselected", packageName = "com.example.unselected"),
            ).status)
            assertEquals(before, restarted.snapshot())
            clock.epoch += PUSH_HOUR_MS - 1
            clock.elapsed += PUSH_HOUR_MS - 1
            restarted.maintain()
            assertUnknownDeliveries(restarted)
            clock.epoch += 1
            clock.elapsed += 1
            val expired = restarted.maintain()
            assertEquals(0, expired.queuedEvents)
            assertEquals(0, expired.pendingDeliveries)
            assertEquals(0, expired.unknownDeliveries)
            assertEquals(1L, expired.expiredEvents)
            assertEquals(cursor, restarted.smsCursor())
            assertEquals(retainedConfiguration, expired.configuration)
            val afterExpiry = DevicePushRuntime(store(), PushSystemAccess { true }, clock)
            afterExpiry.signInForPush(a)
            assertEquals(expired, afterExpiry.snapshot())
            assertEquals(cursor, afterExpiry.smsCursor())
            // 延长保留期后，已撤销和已到期的通知在最长采集窗口内都不得重发。
            afterExpiry.configure(configuration.copy(retentionHours = 168))
            clock.epoch = notification.postedAtEpochMs + 168 * PUSH_HOUR_MS - 1
            assertDuplicates(afterExpiry, captured)
            assertEquals(0, afterExpiry.deliver(retry).attempted)
            assertTrue(retry.deliveries.isEmpty())
        }

        private fun assertDuplicates(runtime: DevicePushRuntime, captured: Map<PushNotification, String>) {
            for ((row, id) in captured) {
                assertEquals(PushCaptureResult(PushCaptureStatus.DUPLICATE, id), runtime.onNotification(row))
            }
        }
    }

    @Test fun lastOf2049SelectedApplicationsStillEnqueuesAfterRestartAndUnselectedApplicationCannot() = runBlocking {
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
        val before = restarted.snapshot()
        assertEquals(1, before.queuedEvents)
        assertEquals(2, before.pendingDeliveries)
        assertEquals(PushCaptureStatus.OUT_OF_SCOPE, restarted.onNotification(
            selected.copy(notificationKey = "unselected", packageName = "com.example.unselected"),
        ).status)
        assertEquals(before, restarted.snapshot())
        val transport = TestPushTransport()
        assertEquals(2, restarted.deliver(transport).delivered)
        assertEquals(setOf(a, b), transport.deliveries.map { it.endpoint }.toSet())
        val event = transport.deliveries.map { it.event }.distinct().single()
        assertEquals(result.eventId, event.eventId)
        assertTrue(event.payloadJson.contains(packages.last()))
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
