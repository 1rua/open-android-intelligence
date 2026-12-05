package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.capability.DevicePushNotification
import com.openandroidintelligence.capability.DevicePushNotificationObserver
import com.openandroidintelligence.capability.DevicePushSms
import com.openandroidintelligence.capability.DevicePushSmsQuery
import com.openandroidintelligence.capability.DevicePushSources
import com.openandroidintelligence.control.remote.ControlOperation
import com.openandroidintelligence.control.remote.ControlOrigin
import com.openandroidintelligence.control.remote.RemoteControlPrincipal
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.mobile.capturePushNotification
import com.openandroidintelligence.mobile.captureSmsPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class DevicePushInstallationPolicyTest {
    @Test fun 撤权与收件身份落盘交错时两类正文均不得返回() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            val reference = fixture.prepare(kind)
            fixture.authorize(reference)
            fixture.disk.beforeNextWrite = { fixture.setEnabled(kind, false) }
            val denied = assertThrows(IllegalStateException::class.java) { fixture.read(reference) }
            assertEquals("PUSH_AUTHORIZATION_CHANGED", denied.message)
            assertFalse(fixture.runtime.remoteLedger.remoteDeliveryEnabled(reference.operation(), fixture.reader))
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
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
            var sends = 0
            val transport = fixture.transport { reference, beforeSend ->
                beforeSend()
                assertFalse(Json.canonical(reference.encode()).contains("测试正文"))
                fixture.authorize(reference)
                val payload = JsonFields.obj(Json.parse(fixture.read(reference)))!!
                assertEquals(other.name.lowercase(), JsonFields.string(payload, "kind"))
                sends++
            }
            fixture.runtime.deliver(transport, maxDeliveries = 1)
            assertEquals(1, sends)
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
            fixture.setEnabled(kind, true)
            assertTrue(fixture.runtime.isCollectionAllowed(kind))
        }
    }

    @Test fun 开关切换拦截旧尝试且下一轮用原编号重投未派发事件() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            assertEquals(PushCaptureStatus.ENQUEUED, fixture.capture(kind).status)
            val prepared = mutableListOf<RemotePushReference>()
            val sent = mutableListOf<RemotePushReference>()
            fixture.runtime.deliver(fixture.transport { reference, beforeSend ->
                prepared += reference
                fixture.setEnabled(kind, false)
                fixture.setEnabled(kind, true)
                beforeSend()
                sent += reference
            })
            assertTrue(sent.isEmpty())
            assertEquals(fixture.configuration, fixture.runtime.snapshot().configuration)
            assertTrue(fixture.runtime.isCollectionAllowed(kind))
            val newEvent = fixture.capture(kind, 2)
            assertEquals(PushCaptureStatus.ENQUEUED, newEvent.status)
            fixture.runtime.deliver(fixture.transport { reference, beforeSend ->
                beforeSend()
                sent += reference
            })
            val original = prepared.single()
            assertEquals(setOf(original.eventId, newEvent.eventId), sent.map { it.eventId }.toSet())
            assertEquals(original, sent.single { it.eventId == original.eventId })
        }
    }

    @Test fun 已取到本机结果后关闭会拒绝再次出队和确认消费() = runBlocking {
        for (kind in PushKind.entries) {
            val fixture = Fixture()
            val reference = fixture.prepare(kind)
            fixture.authorize(reference)
            assertTrue(fixture.read(reference).contains("测试正文"))
            val policy = fixture.runtime.remoteLedger.remoteDeliveryPolicy(reference.operation(), fixture.reader)
            fixture.runtime.remoteLedger.requireRemoteDeliveryContent(reference.operation(), fixture.reader, policy)
            fixture.setEnabled(kind, false)
            assertThrows(IllegalStateException::class.java) {
                fixture.runtime.remoteLedger.requireRemoteDeliveryContent(reference.operation(), fixture.reader, policy)
            }
            assertThrows(IllegalStateException::class.java) {
                fixture.runtime.remoteLedger.acknowledgeRemoteDelivery(reference.deliveryId, reference.eventId, reference.payloadDigest, fixture.reader)
            }
            assertEquals(1, fixture.runtime.snapshot().queuedEvents)
            fixture.setEnabled(kind, true)
            assertThrows(IllegalStateException::class.java) {
                fixture.runtime.remoteLedger.requireRemoteDeliveryContent(reference.operation(), fixture.reader, policy)
            }
            assertTrue(fixture.read(reference).contains("测试正文"))
        }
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
        val reader = RemoteControlPrincipal(ControlOrigin.fromCanonical(target.origin), target.accountId, "desktop-client",
            target.phoneHostDeviceId, "sha256:" + "4".repeat(64), target.phoneHostKeyFingerprint)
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

        fun authorize(reference: RemotePushReference) =
            runtime.remoteLedger.approveRemoteRecipient(runtime.remoteLedger.recipientApproval(reference.operation(), reader)!!) {}

        fun read(reference: RemotePushReference): String =
            runtime.remoteLedger.readRemoteDelivery(reference.deliveryId, reference.eventId, reference.payloadDigest, reader)

        fun notification() = DevicePushNotification("notification-key", "test.app", clock.epoch, "标题", "测试正文", null, null)

        fun capture(kind: PushKind, id: Long = 1): PushCaptureResult = when (kind) {
            PushKind.NOTIFICATION -> runtime.onNotification(PushNotification("key-$id", "test.app", clock.epoch, "标题", "测试正文"))
            PushKind.SMS -> runtime.onSms(PushSms(id, clock.epoch, "sender", "测试正文"))
        }

        suspend fun prepare(kind: PushKind): RemotePushReference {
            assertEquals(PushCaptureStatus.ENQUEUED, capture(kind).status)
            var received: RemotePushReference? = null
            runtime.deliver(transport { reference, beforeSend ->
                beforeSend()
                received = reference
            })
            return checkNotNull(received)
        }

        fun transport(notify: (RemotePushReference, () -> Unit) -> Unit): RemotePushTransport {
            val session = object : RemotePushSession {
                override val target = this@Fixture.target
                override fun isCurrent() = true
                override suspend fun notifyReference(requestId: String, reference: RemotePushReference, beforeSend: () -> Unit) {
                    notify(reference, beforeSend)
                }
            }
            return RemotePushTransport(runtime, { _, action -> action(session) }) { true }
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

private fun RemotePushReference.operation() = ControlOperation.Delivery(deliveryId, eventId, payloadDigest, false)
