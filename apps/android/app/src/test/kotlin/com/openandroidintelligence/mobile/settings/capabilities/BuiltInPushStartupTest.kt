package com.openandroidintelligence.mobile.settings.capabilities

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.encrypted.store.AesGcmEncryptedBlobStore
import com.openandroidintelligence.encrypted.store.FileEncryptedOutboxPersistence
import com.openandroidintelligence.mobile.push.DevicePushRuntime
import com.openandroidintelligence.mobile.push.EncryptedPushStateStore
import com.openandroidintelligence.mobile.push.PushStateCodec
import com.openandroidintelligence.mobile.push.PushStateUnavailable
import com.openandroidintelligence.mobile.push.PushStoredState
import com.openandroidintelligence.mobile.push.PushSystemAccess
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    application = Application::class,
    instrumentedPackages = ["com.openandroidintelligence.encrypted.store"],
    shadows = [CapabilityPageKeystoreShadow::class],
)
class BuiltInPushStartupTest {
    @Test fun `旧格式加密账本留在原处且不阻断新设置`() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val installation = "push-cutover-test"
        val retiredFile = writeRetiredState(context.noBackupFilesDir, installation)
        val oldCiphertext = retiredFile.readBytes()

        val runtime = DevicePushRuntime(EncryptedPushStateStore.fromContext(context, installation), PushSystemAccess { false })
        val initial = runtime.snapshot().configuration
        assertFalse(initial.sms.enabled)
        assertFalse(initial.notifications.enabled)
        val configured = runtime.configure(initial.copy(sms = initial.sms.copy(enabled = true)), initial)

        assertTrue(configured.configuration.sms.enabled)
        assertTrue(runtime.snapshot().configuration.sms.enabled)
        assertArrayEquals(oldCiphertext, retiredFile.readBytes())
    }

    private fun writeRetiredState(noBackup: File, installation: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(installation.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val file = File(noBackup, "device-push-v1/$digest.bin")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        // 旧账本头部保留版本 6。新版拒绝旧头部，因此无需在测试中重写旧序列化器。
        val oldFormat = PushStateCodec.encode(PushStoredState(installation))
        ByteBuffer.wrap(oldFormat).putInt(6)
        val persistence = FileEncryptedOutboxPersistence(file)
        AesGcmEncryptedBlobStore(persistence, key).writePlaintext(oldFormat)
        assertThrows(PushStateUnavailable::class.java) { EncryptedPushStateStore(installation, persistence, key).load() }
        return file
    }
}
