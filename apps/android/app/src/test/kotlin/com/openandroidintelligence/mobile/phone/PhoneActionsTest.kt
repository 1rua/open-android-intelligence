package com.openandroidintelligence.mobile.phone

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog.Calls
import android.provider.Telephony.Sms
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.notifications.OpenAndroidIntelligenceNotificationListenerService
import com.openandroidintelligence.screen.PhoneControlOverlay
import com.openandroidintelligence.screen.RecordingWindow
import com.openandroidintelligence.screen.ScreenAccessibilityService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class PhoneActionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
    private val settings get() = app.phoneSettings
    private val phone by lazy { PhoneActions(app) }

    private fun execute(operation: String, args: String = "{}") = runBlocking {
        phone.execute(operation, Json.parse(args) as JsonValue.JObject, "controller", {},
            { error("读取不得进入系统派发") }, { error("读取不应调用写入确认") })
    }

    private fun restricted(operation: String): Boolean {
        if (BuildConfig.ALLOW_PHONE_CONTROL) return false
        assertEquals("PHONE_CONTROL_DISABLED", failure { execute(operation) })
        return true
    }

    private fun enable(group: BuiltInDeviceCapability) {
        settings.setDeviceCapabilityPolicy(group, CapabilityPolicy(true, CapabilityAuthorizationMode.READ_ONLY), settings.policy(group))
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun 暂停在真实执行入口阻止操控和截图且不会修改授权策略() {
        if (restricted("ui.tap")) return
        val group = BuiltInDeviceCapability.SCREEN
        val enabled = CapabilityPolicy(true, CapabilityAuthorizationMode.AUTOMATIC)
        settings.setDeviceCapabilityPolicy(group, enabled, settings.policy(group))
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val window = RecordingWindow(service.getSystemService(android.view.WindowManager::class.java))
        val registry = PhoneLocalControlUiRegistry
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            PhoneControlOverlay(service, window).use { overlay ->
                registry.current = overlay
                runBlocking { overlay.executing("read"); overlay.finish("read") }
                registry.setPaused(true)
                for (operation in listOf("ui.tap", "ui.dump_tree", "ui.capture_som")) {
                    assertEquals("LOCAL_CONTROL_PAUSED", failure { execute(operation) })
                }
                assertFalse(settings.emergencyStopped.value)
                assertEquals(enabled, settings.policy(group))
                registry.setPaused(false)
                assertEquals("ACCESSIBILITY_SERVICE_UNAVAILABLE", failure { execute("ui.tap") })
            }
        } finally {
            registry.endActivity(clearPause = true)
            registry.restoreActivity()
            Dispatchers.resetMain()
        }
    }

    @Test fun 关闭或只读时发送被拒绝且急停不清除设置() {
        if (restricted("sms.send")) return
        val sms = BuiltInDeviceCapability.SMS
        assertEquals("LOCAL_CAPABILITY_DISABLED", failure { execute("sms.query") })
        enable(sms)
        assertEquals("LOCAL_READ_ONLY", failure { execute("sms.send") })
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        assertEquals("SCREEN_DEVICE_LOCKED", failure { execute("sms.query") })
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        settings.stop()
        assertEquals("LOCAL_EMERGENCY_STOP", failure { execute("sms.query") })
        assertTrue(settings.policy(sms).enabled)
        assertEquals(true, JsonFields.bool(execute("phone.status").data, "emergencyStopped"))
    }

    @Test fun 收件箱按发件人时间与正文过滤后才限制条数且撤销后禁止重读() {
        if (restricted("sms.query")) return
        enable(BuiltInDeviceCapability.SMS)
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_SMS)
        val data = Rows(Sms.Inbox.CONTENT_URI, listOf(
            listOf(1L, "other", "查询", 5000L, 0),
            listOf(2L, "sender", "未命中", 4900L, 0),
            listOf(3L, "sender", "查询结果", 2000L, 0),
            listOf(4L, "sender", "查询", 1000L, 0),
        ))
        ShadowContentResolver.registerProviderInternal("sms", data)
        val result = execute("sms.query",
            """{"senders":["sender"],"query":"查询","receivedAfter":"1970-01-01T00:00:02Z","limit":1}""")
        assertEquals("3", JsonFields.string(JsonFields.objects(result.data, "records").single(), "id"))
        assertEquals(1, data.reads)
        shadowOf(app as Application).denyPermissions(Manifest.permission.READ_SMS)
        assertEquals("READ_SMS_REQUIRED", failure { result.requireContentAccess() })
    }

    @Test fun 通话记录隐藏号码不能由正文或关键词推断() {
        if (restricted("call_log.query")) return
        enable(BuiltInDeviceCapability.CALL)
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_CALL_LOG)
        val data = Rows(Calls.CONTENT_URI, listOf(
            listOf(1, Calls.INCOMING_TYPE, 5000L, 8L, "123456", Calls.PRESENTATION_RESTRICTED),
            listOf(2, Calls.OUTGOING_TYPE, 4000L, 6L, "5550100", Calls.PRESENTATION_ALLOWED),
        ))
        ShadowContentResolver.registerProviderInternal("call_log", data)
        val result = execute("call_log.query", """{"directions":["incoming"]}""")
        val row = JsonFields.objects(result.data, "records").single()
        assertEquals(true, JsonFields.bool(row, "numberHidden"))
        assertEquals(JsonValue.JNull, JsonFields.field(row, "number"))
        val filtered = execute("call_log.query", """{"query":"123456"}""")
        assertTrue(JsonFields.objects(filtered.data, "records").isEmpty())
    }

    @Test fun 活动通知只读当前白名单且撤销后旧结果不可交付() {
        if (restricted("notifications.query")) return
        enable(BuiltInDeviceCapability.NOTIFICATION)
        val component = ComponentName(app, OpenAndroidIntelligenceNotificationListenerService::class.java)
        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(component, true)
        val service = Robolectric.buildService(OpenAndroidIntelligenceNotificationListenerService::class.java).create().get()
        service.onListenerConnected()
        try {
            val note = Notification.Builder(app, "test").setContentTitle("摘要").setContentText("示例邮件").build()
            shadowOf(service).addActiveNotification("org.example.mail", 1, note)
            shadowOf(service).addActiveNotification("org.example.other", 2, note)
            val selection = settings.notificationScope
            selection.update(NotificationPolicyUpdate(selection.snapshot().revision, listOf("org.example.mail")))
            val result = execute("notifications.query", """{"query":"邮件"}""")
            val record = JsonFields.objects(result.data, "records").single()
            assertEquals("org.example.mail", JsonFields.string(record, "packageName"))
            selection.update(NotificationPolicyUpdate(selection.snapshot().revision, emptyList()))
            assertEquals("LOCAL_AUTHORIZATION_CHANGED", failure { result.requireContentAccess() })
            assertTrue(JsonFields.objects(execute("notifications.query").data, "records").isEmpty())
        } finally {
            service.onListenerDisconnected()
        }
    }

    private fun failure(block: () -> Unit): String = assertThrows(PhoneFailure::class.java, block).code

    private class Rows(val expected: Uri, val entries: List<List<Any?>>) : ContentProvider() {
        var reads = 0
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            assertEquals(expected, uri)
            assertEquals("date DESC, _id DESC", sortOrder)
            reads++
            return MatrixCursor(checkNotNull(projection)).also { cursor -> entries.forEach { cursor.addRow(it) } }
        }
        override fun insert(uri: Uri, values: ContentValues?) = error("只读")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("只读")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("只读")
        override fun getType(uri: Uri) = error("不读取类型")
    }
}
