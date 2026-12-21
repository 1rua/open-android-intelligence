package com.openandroidintelligence.mobile.phone

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.AppearancePreferences
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.LocalProfileStore
import com.openandroidintelligence.mobile.settings.backup.SettingsBackupCodec
import com.openandroidintelligence.mobile.settings.backup.SettingsBackupCoordinator
import com.openandroidintelligence.mobile.updates.AppUpdateChannel
import com.openandroidintelligence.mobile.updates.AppUpdatePreferences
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
    private val prefs get() = app.getSharedPreferences("open_android_intelligence_device_capabilities", Context.MODE_PRIVATE)
    private val automatic = CapabilityPolicy(true, CapabilityAuthorizationMode.AUTOMATIC)
    private val readOnly = CapabilityPolicy(true, CapabilityAuthorizationMode.READ_ONLY)

    private fun previousSettings(vararg disabled: String) {
        val edit = prefs.edit().putInt("android_capability_authorization_model", 5)
            .putLong("device_capability_policy.revision", 9)
            .putStringSet("device_capability_policy.disabled", disabled.toSet())
            .putStringSet("device_capability_policy.local_primitives", emptySet())
            .putString("other", "kept")
        for (id in listOf("sms", "screen", "notification", "call")) {
            val key = Base64.getUrlEncoder().withoutPadding().encodeToString("built-in-device:$id".toByteArray())
            val mode = if (id == "sms" || id == "screen") "AUTOMATIC" else "READ_ONLY"
            edit.putString("device_capability_policy.capability.$key", """{"enabled":true,"mode":"$mode"}""")
        }
        assertTrue(edit.commit())
    }

    @Test fun 新安装默认不开放数据且旧版显式选择跨重启保留() {
        val sms = BuiltInDeviceCapability.SMS
        assertFalse(PhoneSettings(app).policy(sms).enabled)
        previousSettings()
        val settings = PhoneSettings(app)
        val saved = CapabilityPolicy(true, CapabilityAuthorizationMode.AUTOMATIC)
        assertEquals(saved, settings.policy(sms))
        assertEquals(9L, settings.state.value.revision)
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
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

    @Test fun 旧版缺少任一必填字段时不继承自动授权() {
        for (field in listOf("revision", "disabled", "local_primitives")) {
            previousSettings()
            assertTrue(prefs.edit().remove("device_capability_policy.$field").commit())
            val settings = PhoneSettings(app)
            for (group in BuiltInDeviceCapability.entries) {
                assertFalse(field, settings.policy(group).enabled)
                assertNotEquals(field, CapabilityAuthorizationMode.AUTOMATIC, settings.policy(group).mode)
            }
        }
    }

    @Test fun 原语和版本化操作禁用均生效且仅写入被禁用时保留只读() {
        previousSettings("kernel.sms.send", "org.openandroidintelligence.screen-control.control@1.0.0",
            "org.openandroidintelligence.notifications.query@1.0.0", "kernel.call-log.read")
        val settings = PhoneSettings(app)
        assertEquals(readOnly, settings.policy(BuiltInDeviceCapability.SMS))
        assertEquals(readOnly, settings.policy(BuiltInDeviceCapability.SCREEN))
        assertFalse(settings.policy(BuiltInDeviceCapability.NOTIFICATION).enabled)
        assertFalse(settings.policy(BuiltInDeviceCapability.CALL).enabled)
        previousSettings("kernel.screen.capture", "org.openandroidintelligence.sms.query@1.0.0")
        val denied = PhoneSettings(app)
        assertFalse(denied.policy(BuiltInDeviceCapability.SCREEN).enabled)
        assertFalse(denied.policy(BuiltInDeviceCapability.SMS).enabled)
    }

    @Test fun 旧作者范围禁用涵盖原语操作版本总开关及已撤下的声明() {
        previousSettings(
            "plugin:org.openandroidintelligence.sms:author1:kernel.sms.send",
            "plugin:org.openandroidintelligence.screen-reader:author2:org.openandroidintelligence.screen-reader.read@1.0.0",
            "plugin:org.openandroidintelligence.notifications:author3:capabilities",
            "plugin:org.openandroidintelligence.call-log:author4:removed.query@0.9.0",
        )
        val settings = PhoneSettings(app)
        assertTrue(BuiltInDeviceCapability.entries.none { settings.policy(it).enabled })
        previousSettings("plugin:org.openandroidintelligence.screen-control:author2:capabilities")
        val noControl = PhoneSettings(app)
        assertEquals(readOnly, noControl.policy(BuiltInDeviceCapability.SCREEN))
        assertEquals(automatic, noControl.policy(BuiltInDeviceCapability.SMS))
    }

    @Test fun 后台拒绝或其他包的历史决定不改变普通授权() {
        previousSettings("kernel.background.run", "plugin:org.openandroidintelligence.sms:author:kernel.background.run",
            "plugin:org.openandroidintelligence.sms.old:author:kernel.sms.send",
            "plugin:org.other.app:author:capabilities", "org.openandroidintelligence.sms.send@0.9.0")
        val settings = PhoneSettings(app)
        assertEquals(automatic, settings.policy(BuiltInDeviceCapability.SMS))
        assertEquals(automatic, settings.policy(BuiltInDeviceCapability.SCREEN))
        assertEquals(readOnly, settings.policy(BuiltInDeviceCapability.CALL))
        assertEquals(readOnly, settings.policy(BuiltInDeviceCapability.NOTIFICATION))
    }

    @Test fun 首次修改其他组后仍保留旧拒绝且允许用户重新授权() {
        if (!BuildConfig.ALLOW_PHONE_CONTROL) return
        previousSettings("kernel.sms.send", "plugin:org.openandroidintelligence.call-log:author:capabilities")
        val first = PhoneSettings(app)
        val screen = BuiltInDeviceCapability.SCREEN
        first.setDeviceCapabilityPolicy(screen, readOnly, automatic)
        val next = PhoneSettings(app)
        assertEquals(10L, next.state.value.revision)
        assertEquals(readOnly, next.policy(screen))
        assertEquals(readOnly, next.policy(BuiltInDeviceCapability.SMS))
        assertFalse(next.policy(BuiltInDeviceCapability.CALL).enabled)
        next.setDeviceCapabilityPolicy(BuiltInDeviceCapability.SMS, automatic, readOnly)
        assertEquals(automatic, PhoneSettings(app).policy(BuiltInDeviceCapability.SMS))
        assertEquals("kept", prefs.getString("other", null))
    }

    @Test fun 旧通知白名单继续生效且旧版本保存不得覆盖新选择() {
        previousSettings("kernel.notifications.read")
        val file = File(app.noBackupFilesDir, "notification-read-policy.bin")
        DataOutputStream(file.outputStream()).use { output ->
            val header = "OPEN_ANDROID_INTELLIGENCE_NOTIFICATION_READ_POLICY_V1".toByteArray()
            output.writeInt(header.size)
            output.write(header)
            output.writeLong(2)
            // 监听权限暂时关闭也会产生 false，旧名单仍是用户的独立选择。
            output.writeBoolean(false)
            output.writeByte(0)
            output.writeLong(1)
            output.writeInt(1)
            val packageId = "com.example.mail".toByteArray()
            output.writeInt(packageId.size)
            output.write(packageId)
        }
        val settings = PhoneSettings(app)
        assertFalse(settings.policy(BuiltInDeviceCapability.NOTIFICATION).enabled)
        val selection = settings.notificationScope
        assertEquals(listOf("com.example.mail"), selection.snapshot().packageIds)
        val before = selection.snapshot().revision
        if (!BuildConfig.ALLOW_PHONE_CONTROL) {
            assertFalse(selection.snapshot().installed)
            assertEquals(NotificationPolicyUpdateOutcome.Rejected("PHONE_CONTROL_DISABLED"),
                selection.update(NotificationPolicyUpdate(before, emptyList())))
            assertEquals(selection.snapshot(), PhoneSettings(app).notificationScope.snapshot())
            assertTrue(file.exists())
            return
        }
        assertTrue(selection.update(NotificationPolicyUpdate(before, emptyList())) is NotificationPolicyUpdateOutcome.Accepted)
        assertEquals(NotificationPolicyUpdateOutcome.Rejected("REVISION_STALE"),
            selection.update(NotificationPolicyUpdate(before, listOf("com.example.other"))))
        assertTrue(PhoneSettings(app).notificationScope.snapshot().packageIds.isEmpty())
        assertTrue(file.exists())
    }

    @Test fun 导出只包含当前版本能恢复的手机能力与通知读取范围() {
        previousSettings()
        val name = "com.example.mail"
        val saved = app.getSharedPreferences("phone_notification_scope", Context.MODE_PRIVATE)
        assertTrue(saved.edit().putStringSet("packages", setOf(name)).commit())
        val settings = PhoneSettings(app)
        val coordinator = SettingsBackupCoordinator(
            context = app, appearance = AppearancePreferences(app), profiles = LocalProfileStore(app), grants = settings,
            replyNotifications = null, runtime = null, appUpdates = AppUpdatePreferences(app, AppUpdateChannel.PREVIEW),
            notificationPolicy = settings.notificationScope,
        )
        val exported = coordinator.export()
        val sections = SettingsBackupCodec.decode(exported.json).sections
        assertTrue("appearance" in sections)
        assertEquals(BuildConfig.ALLOW_PHONE_CONTROL, "capabilities" in sections)
        assertEquals(BuildConfig.ALLOW_PHONE_CONTROL, "notificationCollection" in sections)
        assertEquals(BuildConfig.ALLOW_PHONE_CONTROL, exported.json.contains(name))
        val reloaded = PhoneSettings(app)
        assertEquals(automatic, reloaded.policy(BuiltInDeviceCapability.SMS))
        assertEquals(listOf(name), reloaded.notificationScope.snapshot().packageIds)
    }
}
