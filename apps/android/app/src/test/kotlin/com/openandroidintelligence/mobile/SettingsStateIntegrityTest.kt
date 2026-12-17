package com.openandroidintelligence.mobile

import android.Manifest
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.settings.SettingsCategory
import com.openandroidintelligence.mobile.settings.settingsOwner
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SettingsStateIntegrityTest {
    @Test fun categoryOrderAndLegacyDetailOwnershipAreExplicit() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        assertEquals(
            listOf("外观与交互", "连接与账号", "通知与提醒", "设备能力（测试中）", "安全与隐私", "高级设置与关于"),
            SettingsCategory.entries.map { context.getString(it.labelRes) },
        )
        assertEquals(SettingsRoutes.PAIRING, settingsOwner(SettingsRoutes.NOTIFICATIONS))
        assertEquals(SettingsRoutes.PAIRING, settingsOwner(SettingsRoutes.PLUGINS))
        assertEquals(SettingsRoutes.PAIRING, settingsOwner("settings/device-capability/sms"))
        assertEquals(SettingsRoutes.ADVANCED, settingsOwner(SettingsRoutes.APP_UPDATES))
        assertEquals(SettingsRoutes.ADVANCED, settingsOwner(SettingsRoutes.BACKUP))
        assertEquals(SettingsRoutes.ADVANCED, settingsOwner(SettingsRoutes.LOGS))
        assertEquals(SettingsRoutes.SECURITY, settingsOwner(SettingsRoutes.AUDIT_LOG))
    }

    @Test fun aSystemNotificationDenialDoesNotRewriteTheSavedPreference() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val preferences = context.getSharedPreferences("settings-denial-test", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("enabled", true).commit()
        val settings = ReplyNotificationSettings(context, preferences)
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        settings.refreshPermission()
        assertFalse(settings.allowed.value)
        assertTrue(settings.enabled.value)
        assertTrue(preferences.getBoolean("enabled", false))
    }

    @Test fun failedPreferenceCommitIsReportedAndDoesNotPublishAnUnsavedToggle() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val real = context.getSharedPreferences("settings-commit-failure", Context.MODE_PRIVATE)
        real.edit().putBoolean("enabled", true).commit()
        val preferences = object : SharedPreferences by real {
            override fun edit(): SharedPreferences.Editor {
                val delegate = real.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = this
                    override fun commit(): Boolean = false
                }
            }
        }
        val settings = ReplyNotificationSettings(context, preferences)
        assertFalse(settings.setEnabled(false))
        assertTrue(settings.enabled.value)
        assertTrue(real.getBoolean("enabled", false))
    }

    @Test fun notificationPreferenceAndSystemGrantRemainIndependentFacts() {
        val state = SettingsUiState(replyNotificationsWired = true,
            replyNotificationsEnabled = true, replyNotificationsAllowed = false)
        assertTrue(state.replyNotificationsEnabled)
        assertFalse(state.replyNotificationsAllowed)
        assertFalse(state.isNotificationsGranted)
    }
}
