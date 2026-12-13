package com.openandroidintelligence.mobile.push

import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.InMemoryOutboxPersistence
import com.openandroidintelligence.kernel.SmsScopeMode
import java.io.IOException
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import com.openandroidintelligence.encrypted.store.EncryptedOutboxPersistence
import org.junit.Test

class PushUpgradeTest {
    private val clock = TestPushClock()
    private val target = testPushEndpoint("host-a")
    private val config = PushConfiguration(
        notifications = NotificationPushSettings(true, NotificationPushScope(setOf("test.app"), setOf("测试")), setOf(target)),
        sms = SmsPushSettings(true, SmsPushScope(mode = SmsScopeMode.KEYWORDS, keywords = setOf("短信")), setOf(target)),
        retentionHours = 24,
    )
    private val sms = PushSms(88, clock.epoch, "sender", "测试短信")
    private val notification = PushNotification("os-key", "test.app", clock.epoch, "测试通知", "多行\n正文")

    private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")
    private val memory = InMemoryOutboxPersistence()
    private val blob = AesGcmEncryptedBlobStore(memory, key)
    private val store = EncryptedPushStateStore("upgrade", memory, key)

    @Test fun 升级保留配置游标和去重且绝不补发旧事件() {
        blob.writePlaintext(legacyBytes())
        val runtime = DevicePushRuntime(store, PushSystemAccess { true }, clock)
        runtime.signInForPush(target)
        assertEquals(config, runtime.snapshot().configuration)
        assertEquals(PushSmsCursor(88, clock.epoch), runtime.smsCursor())
        assertEquals(0, runtime.snapshot().pendingDeliveries)
        assertEquals(PushCaptureStatus.DUPLICATE, runtime.onSms(sms).status)
        assertEquals(PushCaptureStatus.DUPLICATE, runtime.onNotification(notification).status)
    }

    @Test fun 截断和迁移写入失败均保留旧密文() {
        val sample = legacyBytes()
        blob.writePlaintext(sample.copyOf(sample.lastIndex))
        val truncated = memory.read()
        assertThrows(PushStateUnavailable::class.java) { DevicePushRuntime(store, PushSystemAccess { true }, clock) }
        assertArrayEquals(truncated, memory.read())
        blob.writePlaintext(sample)
        val before = memory.read()
        val blocked = object : EncryptedOutboxPersistence by memory {
            override fun write(ciphertext: ByteArray) = throw IOException("磁盘不可用")
        }
        val unavailable = EncryptedPushStateStore("upgrade", blocked, key)
        assertThrows(PushStateUnavailable::class.java) { DevicePushRuntime(unavailable, PushSystemAccess { true }, clock) }
        assertArrayEquals(before, memory.read())
        assertEquals(config, DevicePushRuntime(store, PushSystemAccess { true }, clock).snapshot().configuration)
    }

    // 用 2608231f 的生产编码器和虚构数据生成，包含未提交短信、结果未知通知、撤回记录和已批准目标。
    private fun legacyBytes(): ByteArray {
        val encoded = """
            H4sIAAAAAAAC/+1XvY/cRBT3hUCSKh1KQ+Mu0m0y4xmPZ7ZKpFwAXSAICkCKdJqP57O1XtuyvRdO0UmIhgLaUKQJUaAjoqKm4y+B
            y/FfMOOPvV1BIqG9Jic/ydp5z7Pz5r35/d4be553ybPPotyvpAGvk4uet/X82oNPvC2ruOdyA3VzQ5Zlr79z/Nt3J78+7rV3k6Yp
            6+nNmxXMiwZuwFdyXmZusbeLhzlUdvB+ncggZFOlDGU65gZigRkCSSkRSKKQchLQkAYStCBxEEmjqUSggDJFBAlDrAkLaL9B5/bC
            7iNfal0s8manLHTiT8n2YPjQ+FO/9e1v+0rqGeTOksgqh7q2Np2lkDd34CDV0E4uF3Uy6azL17tweDfN96Eqq9Sap34fBN5QrIOk
            qFe9O3Uie/ur3AYbil0+l3Oo/alN3L4LdJovsqxzOoxrm5+0yAf1YVHN6lJq6AxH235Rpftp7vb8n4dunZRJkcMH6wG2tknraGXC
            qyIlG4q/jKN1PsS0Ek5rPw3uaKvH1eXdnS8/v//pnc8GoL98+uLP35+NQB+Bfj6AbiF1zfPeOvFuea+TC/bZcVDZM4pEnIlYQoQi
            joFKiTiVXJqYBEZwJSAiMRgeUMYoZoJLYMZAyAIeK016GLftxP2+980vzvDHI3+WtljNiyaNUy2bbucV6KIy7dGV5T2pIBuOSBXm
            0M7/66cnJ8++f5Afv3h+/MO3DsOJzHPIXKTdxNUVbeYdQ+rJzA7siViKWEh8bOFhzUNXcy/sKYG53THsIwsdzNGpbPtN2mTuL13j
            +/vrJy+f/uwfHa1E5I1FYiwS56cbXjeQpQdQHe4RJpBRGsWx1FTEgYg0MjpA3IKXASbLUiEFo0IqZkJBeahDMCiwLDJhjEKCFQBT
            SAYgwwhIyEVEGTKxRTZGMUFYBR2S/1UqflyWinper1WIviJ0nOw6tUtoVRykBioXFeftfLCRvIbctSUEVLeNqRwfpr3u8rZQta7S
            sumT18GgSSqQZtDXisB4ZxjLwfm7Mwy34y9O2XmmN4Qlfc6qjqzxcWTgyMA3/9bukHylyMwEDmxuesP/atIjD0YevPk8OLOv0gHr
            BuNYCgTaIG0bD3AssIywCCyZAqYiTXDgCIUjoTgjoYw1IgrZMcZcmHDtE/BqsWh0MYe9RT7LLbLH78KRfueKfrfohrIC83BDGa6l
            W/8A3UazTsYYAAA=
        """
        return GZIPInputStream(Base64.getMimeDecoder().decode(encoded).inputStream()).use { it.readBytes() }
    }
}
