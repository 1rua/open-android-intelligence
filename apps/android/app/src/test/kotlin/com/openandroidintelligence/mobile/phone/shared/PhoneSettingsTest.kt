package com.openandroidintelligence.mobile.phone

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.DataOutputStream
import java.io.File
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneSettingsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    @Test fun 新安装默认不开放数据且旧版显式选择跨重启保留() {
        val sms = BuiltInDeviceCapability.SMS
        assertFalse(PhoneSettings(app).policy(sms).enabled)
        val prefs = app.getSharedPreferences("open_android_intelligence_device_capabilities", Context.MODE_PRIVATE)
        val key = Base64.getUrlEncoder().withoutPadding().encodeToString("built-in-device:sms".toByteArray())
        prefs.edit().putInt("android_capability_authorization_model", 5)
            .putString("device_capability_policy.capability.$key", """{"enabled":true,"mode":"AUTOMATIC"}""")
            .putLong("device_capability_policy.revision", 9).putString("other", "kept").commit()
        val settings = PhoneSettings(app)
        val saved = CapabilityPolicy(true, CapabilityAuthorizationMode.AUTOMATIC)
        assertEquals(saved, settings.policy(sms))
        assertEquals(9L, settings.state.value.revision)
        if (!com.openandroidintelligence.mobile.BuildConfig.ALLOW_PHONE_CONTROL) {
            assertNull(settings.compareAndSetCapabilityPolicies(9L, mapOf(sms.policyKey to saved)))
            assertEquals(saved, settings.policy(sms))
            return
        }
        settings.setDeviceCapabilityPolicy(sms, saved.copy(enabled = false), saved)
        assertEquals(saved.copy(enabled = false), PhoneSettings(app).policy(sms))
        assertEquals("kept", prefs.getString("other", null))
        assertNull(settings.compareAndSetCapabilityPolicies(9L, mapOf(sms.policyKey to saved)))
        assertFalse(settings.policy(sms).enabled)
    }

    @Test fun 旧通知白名单继续生效且旧版本保存不得覆盖新选择() {
        val file = File(app.noBackupFilesDir, "notification-read-policy.bin")
        DataOutputStream(file.outputStream()).use { output ->
            val header = "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_READ_POLICY_V1".toByteArray()
            output.writeInt(header.size)
            output.write(header)
            output.writeLong(2)
            output.writeBoolean(true)
            output.writeByte(0)
            output.writeLong(1)
            output.writeInt(1)
            val packageId = "com.example.mail".toByteArray()
            output.writeInt(packageId.size)
            output.write(packageId)
        }
        val selection = PhoneSettings(app).notificationScope
        assertEquals(listOf("com.example.mail"), selection.snapshot().packageIds)
        val before = selection.snapshot().revision
        assertTrue(selection.update(NotificationPolicyUpdate(before, emptyList())) is NotificationPolicyUpdateOutcome.Accepted)
        assertEquals(NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE"),
            selection.update(NotificationPolicyUpdate(before, listOf("com.example.other"))))
        assertTrue(PhoneSettings(app).notificationScope.snapshot().packageIds.isEmpty())
        assertTrue(file.exists())
    }
}
