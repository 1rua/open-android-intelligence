package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.kernel.SmsScopeMode
import java.nio.ByteBuffer
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class PushStateCodecTest {
    private val clock = TestPushClock()
    private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    private val remote = RemotePushTarget(
        origin = "https://remote.example", accountId = "account", accountEpoch = 3,
        clientDeviceId = "phone-client", clientKeyFingerprint = fingerprint('1'),
        hostDeviceId = "agent-host", hostKeyFingerprint = fingerprint('2'),
        phoneHostDeviceId = "phone-host", phoneHostKeyFingerprint = fingerprint('3'),
        backend = "codex", workspaceId = "workspace", sessionId = "session",
        names = RemotePushTargetNames("书房电脑", "编码助手", "项目空间", "日常会话"),
    )

    @Test fun 加密队列跨重启保留名称和短信游标且结果未知不重发() = kotlinx.coroutines.runBlocking {
        val memory = InMemoryOutboxPersistence()
        val target = remote.endpoint()
        val config = PushConfiguration(
            notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app"), setOf("通知")), setOf(target)),
            sms = SmsPushSettings(true, SmsPushScope(mode = SmsScopeMode.KEYWORDS, keywords = setOf("代码")), setOf(target)),
        )
        fun open() = DevicePushRuntime(EncryptedPushStateStore("push-codec", memory, key), PushSystemAccess { true }, clock)
        val writer = open().apply {
            configure(config)
            signInForPush(target)
            onSms(PushSms(8, clock.epoch, "发送人", "代码和私密正文"))
        }
        assertEquals(1, writer.deliver(TestPushTransport { PushOutcome.OUTCOME_UNKNOWN }).pending)
        val restored = open().apply { signInForPush(target) }
        val loaded = restored.snapshot()
        assertEquals(config, loaded.configuration)
        assertEquals(remote.names, loaded.configuration.notifications.endpoints.single().remoteTarget.names)
        assertEquals(remote.names, loaded.configuration.sms.endpoints.single().remoteTarget.names)
        assertEquals(PushSmsCursor(8, clock.epoch), restored.smsCursor())
        assertEquals(1, loaded.unknownDeliveries)
        assertEquals(0, restored.deliver(TestPushTransport()).attempted)
        assertFalse(memory.read()!!.decodeToString().contains("私密正文"))
        assertFalse(memory.read()!!.decodeToString().contains("日常会话"))
    }

    @Test fun olderFutureAndTruncatedBytesFailClosedWithoutReplacingCiphertext() {
        val state = PushStateCodec.encode(PushStoredState("push-codec"))
        val version = ByteBuffer.wrap(state).int
        val invalid = (1 until version).map { previous -> state.withVersion(previous) } +
            listOf(state.withVersion(version + 1), state.copyOf(state.size - 1))
        invalid.forEach(::assertCiphertextRejected)
    }

    @Test fun 当前版本拒绝只有旧网关代次的目标且保留密文() {
        val bytes = PushStateCodec.encode(stateFor(remote))
        val target = Json.canonical(remote.encodeStored()).encodeToByteArray()
        val start = (0..bytes.size - target.size).first { bytes.copyOfRange(it, it + target.size).contentEquals(target) }
        val lengthOffset = start - Int.SIZE_BYTES
        // 旧目标有正数代次和 false 标记，后面没有 Remote 数据。
        val legacy = bytes.copyOfRange(0, lengthOffset) + bytes.copyOfRange(start + target.size, bytes.size)
        ByteBuffer.wrap(legacy).putLong(lengthOffset - Long.SIZE_BYTES - 1, 1).put(lengthOffset - 1, 0)
        assertCiphertextRejected(legacy)
    }

    private fun assertCiphertextRejected(plaintext: ByteArray) {
        val memory = InMemoryOutboxPersistence()
        AesGcmEncryptedBlobStore(memory, key).writePlaintext(plaintext)
        val ciphertext = memory.read()
        val store = EncryptedPushStateStore("push-codec", memory, key)
        assertThrows(PushStateUnavailable::class.java) { store.load() }
        assertThrows(PushStateUnavailable::class.java) { store.save(0, PushStoredState("push-codec")) }
        assertArrayEquals(ciphertext, memory.read())
    }

    @Test fun 名称变化不影响目标摘要和身份() {
        val renamed = remote.copy(names = remote.names.copy(session = "新会话名称"))
        val after = stateFor(renamed)
        assertEquals(remote.endpoint(), renamed.endpoint())
        assertEquals(remote.identity, renamed.identity)
        assertEquals(renamed.names, PushStateCodec.decode(PushStateCodec.encode(after))
            .configuration.sms.endpoints.single().remoteTarget.names)
    }

    @Test fun settingsRejectTwoSessionsOfOneAgentButAllowMultipleHostsAndBackends() {
        val first = remote.endpoint()
        val otherSession = remote.copy(workspaceId = "other-workspace", sessionId = "other-session").endpoint()
        val secondAgent = remote.copy(backend = "claude").endpoint()
        val secondHost = remote.copy(hostDeviceId = "second-host").endpoint()
        assertThrows(IllegalArgumentException::class.java) { NotificationPushSettings(endpoints = setOf(first, otherSession)) }
        assertThrows(IllegalArgumentException::class.java) { SmsPushSettings(endpoints = setOf(first, otherSession)) }
        val runtime = DevicePushRuntime(EncryptedPushStateStore("push-codec", InMemoryOutboxPersistence(), key), PushSystemAccess { true }, clock)
        val config = PushConfiguration(
            notifications = NotificationPushSettings(endpoints = setOf(first, secondAgent, secondHost)),
            sms = SmsPushSettings(endpoints = setOf(otherSession, secondAgent, secondHost)),
        )
        runtime.configure(config)
        assertEquals(config, runtime.snapshot().configuration)
    }

    private fun stateFor(target: RemotePushTarget) = PushStoredState("push-codec", configuration = PushConfiguration(
        sms = SmsPushSettings(enabled = true, endpoints = setOf(target.endpoint())),
    ))

    private fun ByteArray.withVersion(version: Int): ByteArray = copyOf().also { ByteBuffer.wrap(it).putInt(version) }
    private fun fingerprint(digit: Char) = "sha256:" + digit.toString().repeat(64)
}
