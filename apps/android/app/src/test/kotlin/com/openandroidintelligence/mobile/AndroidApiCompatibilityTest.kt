package com.openandroidintelligence.mobile

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.assistant.parcelFileDescriptor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 32, 33, 34, 35, 36], application = Application::class)
class AndroidApiCompatibilityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun host_manifest_supports_android_12_without_changing_compile_or_target_contract() {
        assertEquals(31, context.applicationInfo.minSdkVersion)
        assertEquals(35, context.applicationInfo.targetSdkVersion)
    }

    @Test
    fun 控机服务与广播只注册到完整版而两版保留聊天和助理() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS)
        val services = info.services.orEmpty().associateBy { it.name }
        val receivers = info.receivers.orEmpty().associateBy { it.name }
        val chat = services.getValue(AgentSessionForegroundService::class.java.name)
        val voice = services.getValue("com.openandroidintelligence.assistant.AssistantVoiceService")
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, chat.foregroundServiceType)
        assertEquals(Manifest.permission.BIND_VOICE_INTERACTION, voice.permission)
        val full = BuildConfig.FLAVOR == "full"
        val accessibility = services["com.openandroidintelligence.screen.ScreenAccessibilityService"]
        val listener = services["com.openandroidintelligence.notifications.OpenAndroidIntelligenceNotificationListenerService"]
        assertEquals(full, accessibility != null)
        assertEquals(full, listener != null)
        if (full) {
            assertEquals(Manifest.permission.BIND_ACCESSIBILITY_SERVICE, accessibility?.permission)
            assertEquals(Manifest.permission.BIND_NOTIFICATION_LISTENER_SERVICE, listener?.permission)
        }
        assertEquals(full, RemoteHostStandbyService::class.java.name in services)
        assertEquals(full, RemoteHostBootReceiver::class.java.name in receivers)
        assertEquals(full, "${context.packageName}.phone.standby.PhoneControlNotificationReceiver" in receivers)
    }

    @Test fun 控机权限与短信回执自定义权限只属于完整版() {
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val requested = info.requestedPermissions.orEmpty().toSet()
        val smsResult = "${context.packageName}.permission.SMS_SENT"
        val full = BuildConfig.FLAVOR == "full"
        assertEquals(full, info.permissions.orEmpty().any { it.name == smsResult })
        val exclusive = listOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG, Manifest.permission.FOREGROUND_SERVICE_SPECIAL_USE, smsResult,
            Manifest.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        for (permission in exclusive) assertEquals(permission, full, permission in requested)
        val shared = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.RECEIVE_BOOT_COMPLETED, Manifest.permission.FOREGROUND_SERVICE_DATA_SYNC)
        for (permission in shared) assertEquals(permission, true, permission in requested)
    }

    @Test
    fun assistant_parcelable_reader_is_available_on_every_supported_api() {
        assertNull(Bundle().apply { putParcelable("content", null) }.parcelFileDescriptor("content"))
    }
}
