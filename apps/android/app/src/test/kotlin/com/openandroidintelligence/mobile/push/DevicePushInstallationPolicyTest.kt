package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.capability.DevicePushNotification
import com.openandroidintelligence.capability.DevicePushNotificationObserver
import com.openandroidintelligence.capability.DevicePushSms
import com.openandroidintelligence.capability.DevicePushSmsQuery
import com.openandroidintelligence.capability.DevicePushSources
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.mobile.capturePushNotification
import com.openandroidintelligence.mobile.captureSmsPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class DevicePushInstallationPolicyTest {
    @Test fun 撤权与提交状态落盘交错时两类正文均不得发出() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind).status)
            fixture.disk.beforeNextWrite = { fixture.setEnabled(kind, false) }
            assertEquals(0, fixture.runtime.deliver(fixture.transport).delivered)
            assertTrue(fixture.session.messages.isEmpty())
            assertFalse(fixture.runtime.isCollectionAllowed(kind))
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
            fixture.setEnabled(kind, true)
            assertEquals(1, fixture.runtime.deliver(fixture.transport).delivered)
        }
    }

    @Test fun 关闭一个总开关保留已选配置并让另一类继续投递() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            val other = PushKind.entries.single { it != kind }
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind).status)
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(other).status)
            fixture.setEnabled(kind, false)
            assertFalse(fixture.runtime.isCollectionAllowed(kind))
            assertEquals(PushCaptureStatus.DISABLED, fixture.capture(kind, 2).status)
            assertEquals(1, fixture.runtime.deliver(fixture.transport, maxDeliveries = 1).delivered)
            val summary = if (other == PushKind.NOTIFICATION) "【通知】" else "【短信】"
            assertTrue(fixture.session.messages.single().startsWith(summary))
            assertTrue(fixture.session.messages.single().endsWith("测试正文"))
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
            fixture.setEnabled(kind, true)
            assertTrue(fixture.runtime.isCollectionAllowed(kind))
        }
    }

    @Test fun 开关切换拦截旧尝试且下一轮用原编号重投未派发事件() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind).status)
            fixture.session.beforeDispatch = {
                fixture.setEnabled(kind, false)
                fixture.setEnabled(kind, true)
            }
            fixture.runtime.deliver(fixture.transport)
            assertTrue(fixture.session.messages.isEmpty())
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
            assertTrue(fixture.runtime.isCollectionAllowed(kind))
            val original = fixture.session.attempts.single()
            fixture.session.beforeDispatch = null
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind, 2).status)
            assertEquals(2, fixture.runtime.deliver(fixture.transport).delivered)
            assertEquals(2, fixture.session.attempts.count { it == original })
            assertEquals(2, fixture.session.attempts.distinct().size)
        }
    }

    @Test fun 急停后立即恢复仍拦截已经准备的投递() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind).status)
            fixture.session.beforeDispatch = fixture.runtime::onEmergencyStop
            assertEquals(0, fixture.runtime.deliver(fixture.transport).delivered)
            assertTrue(fixture.session.messages.isEmpty())
            assertEquals(1, fixture.runtime.snapshot().queuedEvents)
            fixture.session.beforeDispatch = null
            assertEquals(1, fixture.runtime.deliver(fixture.transport).delivered)
        }
    }

    @Test fun 读取通知正文时急停只拦截本次采集() {
        val fixture = Fixture()
        val result = capturePushNotification(fixture.runtime, "test.app", { true }) {
            fixture.runtime.onEmergencyStop()
            fixture.notification()
        }
        assertEquals(PushCaptureStatus.DISABLED, result?.status)
        assertEquals(0, fixture.runtime.snapshot().queuedEvents)
        val retry = capturePushNotification(fixture.runtime, "test.app", { true }, fixture::notification)
        assertEquals(PushCaptureStatus.ENQUEUED, retry?.status)
    }

    @Test fun 查询短信时急停使本页回调无法入队或推进已有游标() {
        val fixture = Fixture()
        val cursor = PushSmsCursor(1, fixture.now)
        assertTrue(fixture.runtime.advanceSmsCursor(cursor, fixture.configuration.sms.scope))
        val row = DevicePushSms(3, fixture.now, "sender", "测试正文", null, null)
        val interrupted = SmsPageSource { isCurrent, advanceSkippedCursor, enqueueDurably ->
            assertTrue(isCurrent())
            fixture.runtime.onEmergencyStop()
            assertFalse(isCurrent())
            assertFalse(advanceSkippedCursor(2, fixture.now))
            assertFalse(enqueueDurably(row))
        }
        captureSmsPage(fixture.runtime, interrupted) { true }
        assertEquals(1, interrupted.reads)
        assertEquals(0, fixture.runtime.snapshot().queuedEvents)
        assertEquals(cursor, fixture.runtime.smsCursor())

        val retry = SmsPageSource { _, _, enqueueDurably -> assertTrue(enqueueDurably(row)) }
        captureSmsPage(fixture.runtime, retry) { true }
        assertEquals(1, fixture.runtime.snapshot().queuedEvents)
        assertEquals(PushSmsCursor(3, fixture.now), fixture.runtime.smsCursor())
    }

    @Test fun 通知采集在关闭时不读取系统正文且关闭再开启也不接收旧回调() {
        val fixture = Fixture()
        fixture.setEnabled(PushKind.NOTIFICATION, false)
        assertNull(capturePushNotification(fixture.runtime, "test.app", { true }) { error("不应读取正文") })
        fixture.setEnabled(PushKind.NOTIFICATION, true)
        val result = capturePushNotification(fixture.runtime, "test.app", { true }) {
            fixture.setEnabled(PushKind.NOTIFICATION, false)
            fixture.setEnabled(PushKind.NOTIFICATION, true)
            fixture.notification()
        }
        assertEquals(PushCaptureStatus.DISABLED, result?.status)
        assertEquals(0, fixture.runtime.snapshot().queuedEvents)
        assertEquals(PushCaptureStatus.ENQUEUED,
            capturePushNotification(fixture.runtime, "test.app", { true }, fixture::notification)?.status)
    }

    @Test fun 短信总开关关闭时不查询且旧回调不能入队或推进游标() {
        val fixture = Fixture()
        val source = SmsPageSource { isCurrent, advanceSkippedCursor, enqueueDurably ->
            assertTrue(isCurrent())
            fixture.setEnabled(PushKind.SMS, false)
            fixture.setEnabled(PushKind.SMS, true)
            assertFalse(isCurrent())
            assertFalse(advanceSkippedCursor(1, fixture.now))
            assertFalse(enqueueDurably(DevicePushSms(2, fixture.now, "sender", "测试正文", null, null)))
        }
        fixture.setEnabled(PushKind.SMS, false)
        assertFalse(captureSmsPage(fixture.runtime, source) { true })
        assertEquals(0, source.reads)
        fixture.setEnabled(PushKind.SMS, true)
        captureSmsPage(fixture.runtime, source) { true }
        assertEquals(1, source.reads)
        assertEquals(0, fixture.runtime.snapshot().queuedEvents)
        assertNull(fixture.runtime.smsCursor())
    }

    private class SmsPageSource(
        private val onQuery: (() -> Boolean, (Long, Long) -> Boolean, (DevicePushSms) -> Boolean) -> Unit,
    ) : DevicePushSources {
        var reads = 0
            private set

        override fun captureSms(query: DevicePushSmsQuery, isCurrent: () -> Boolean,
            advanceSkippedCursor: (Long, Long) -> Boolean, enqueueDurably: (DevicePushSms) -> Boolean): Boolean {
            reads++
            onQuery(isCurrent, advanceSkippedCursor, enqueueDurably)
            return false
        }

        override fun clearNotificationObserver(observer: DevicePushNotificationObserver) = error("只测试短信采集")
        override fun installNotificationObserver(observer: DevicePushNotificationObserver) = error("只测试短信采集")
        override fun setNotificationCollectionAccess(allowed: () -> Boolean) = error("只测试短信采集")
        override fun captureActiveNotifications() = error("只测试短信采集")
    }

    private class Fixture {
        private val target = RemotePushTarget("https://remote.example", "same-account", 3, "phone-client",
            "sha256:" + "1".repeat(64), "desktop-host", "sha256:" + "2".repeat(64),
            "phone-host", "sha256:" + "3".repeat(64), "agent", "workspace", "session")
        val session = TestPushSession(target)
        val transport = RemotePushTransport(testPushTemplates, { _, action -> action(session) }) { true }
        private val allowed = PushKind.entries.toMutableSet()
        private val revisions = PushKind.entries.associateWith { 0L }.toMutableMap()
        val disk = PausingPersistence()
        private val clock = TestPushClock()
        val now get() = clock.epoch
        val configuration = PushConfiguration(
            notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app")), setOf(target.endpoint())),
            sms = SmsPushSettings(true, SmsPushScope(), setOf(target.endpoint())),
        )
        val runtime = DevicePushRuntime(
            EncryptedPushStateStore("installation-policy-test", disk, SecretKeySpec(ByteArray(32) { 16 }, "AES")),
            object : PushSystemAccess {
                override fun isGranted(kind: PushKind) = kind in allowed
                override fun authorizationRevision(kind: PushKind) = revisions[kind]?.takeIf { isGranted(kind) }
            }, clock,
        ).apply {
            configure(configuration)
            onRemoteAccountChanged(target.origin, target.accountId, target.accountEpoch)
        }

        fun setEnabled(kind: PushKind, enabled: Boolean) {
            if (enabled) allowed += kind else allowed -= kind
            revisions[kind] = revisions.getValue(kind) + 1
        }

        fun notification() = DevicePushNotification("notification-key", "test.app", clock.epoch, "标题", "测试正文", null, null)

        fun capture(kind: PushKind, id: Long = 1): PushCaptureResult = when (kind) {
            PushKind.NOTIFICATION -> runtime.onNotification(PushNotification("key-$id", "test.app", clock.epoch, "标题", "测试正文"))
            PushKind.SMS -> runtime.onSms(PushSms(id, clock.epoch, "sender", "测试正文"))
        }

    }

    private class PausingPersistence(private val backing: EncryptedOutboxPersistence = InMemoryOutboxPersistence()) :
        EncryptedOutboxPersistence by backing {
        var beforeNextWrite: (() -> Unit)? = null
        override fun write(ciphertext: ByteArray) {
            val duringWrite = beforeNextWrite
            beforeNextWrite = null
            duringWrite?.invoke()
            backing.write(ciphertext)
        }
    }
}
