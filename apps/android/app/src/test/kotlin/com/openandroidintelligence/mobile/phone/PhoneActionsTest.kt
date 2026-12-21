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
import android.os.PowerManager
import android.provider.CallLog.Calls
import android.provider.Telephony.Sms
import android.telephony.SubscriptionManager
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.ScreenAction
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.mobile.OpenAndroidIntelligenceApplication
import com.openandroidintelligence.mobile.BuildConfig
import com.openandroidintelligence.mobile.phone.transport.PhoneDispatcher
import com.openandroidintelligence.mobile.phone.transport.PhoneRequest
import com.openandroidintelligence.mobile.phone.transport.PhoneRequestBook
import com.openandroidintelligence.mobile.phone.transport.fields
import com.openandroidintelligence.notifications.OpenAndroidIntelligenceNotificationListenerService
import com.openandroidintelligence.screen.PhoneControlOverlay
import com.openandroidintelligence.screen.RecordingWindow
import com.openandroidintelligence.screen.ScreenAccessibilityService
import com.openandroidintelligence.screen.ScreenCommand
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSubscriptionManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = OpenAndroidIntelligenceApplication::class)
class PhoneActionsTest {
    private val app get() = ApplicationProvider.getApplicationContext<OpenAndroidIntelligenceApplication>()
    private val settings get() = app.phoneSettings
    private val phone by lazy { PhoneActions(app) }

    private fun execute(operation: String, args: String = "{}", standby: () -> Boolean = { false }) = runBlocking {
        phone.execute(operation, Json.parse(args) as JsonValue.JObject, "controller", {},
            { error("读取不得进入系统派发") }, { error("读取不应调用写入确认") }, standbyAuthorized = standby)
    }

    private fun restricted(operation: String): Boolean {
        if (BuildConfig.ALLOW_PHONE_CONTROL) return false
        assertEquals("PHONE_CONTROL_DISABLED", failure { execute(operation) })
        return true
    }

    private fun enable(group: BuiltInDeviceCapability, mode: CapabilityAuthorizationMode = CapabilityAuthorizationMode.READ_ONLY) {
        settings.setDeviceCapabilityPolicy(group, CapabilityPolicy(true, mode), settings.policy(group))
    }

    private fun allowSms(mode: CapabilityAuthorizationMode) {
        enable(BuiltInDeviceCapability.SMS, mode)
        shadowOf(app as Application).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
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

    @Test fun 锁屏数据读取同时要求待命与本机权限且撤销待命后旧结果不得交付() {
        if (restricted("sms.query")) return
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        var standby = true
        fun sms() = execute("sms.query") { standby }
        assertEquals("LOCAL_CAPABILITY_DISABLED", failure { sms() })
        enable(BuiltInDeviceCapability.SMS)
        shadowOf(app as Application).denyPermissions(Manifest.permission.READ_SMS)
        assertEquals("READ_SMS_REQUIRED", failure { sms() })
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_SMS)
        val data = Rows(Sms.Inbox.CONTENT_URI, listOf(listOf(1L, "sender", "new", 1_000L, 0)))
        ShadowContentResolver.registerProviderInternal("sms", data)
        val first = sms()
        assertEquals(1, JsonFields.objects(first.data, "records").size)
        first.requireContentAccess()
        standby = false
        assertEquals("SCREEN_DEVICE_LOCKED", failure { first.requireContentAccess() })
        assertEquals("SCREEN_DEVICE_LOCKED", failure { sms() })
        assertEquals(1, data.reads)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        assertEquals("LOCAL_AUTHORIZATION_CHANGED", failure { first.requireContentAccess() })
    }

    @Test fun 待命不放行锁屏操作或写入() {
        if (restricted("sms.send")) return
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        for (mode in listOf(CapabilityAuthorizationMode.MANUAL, CapabilityAuthorizationMode.AUTOMATIC)) {
            for (group in listOf(BuiltInDeviceCapability.SCREEN, BuiltInDeviceCapability.SMS)) {
                settings.setDeviceCapabilityPolicy(group, CapabilityPolicy(true, mode), settings.policy(group))
            }
            for (operation in listOf("ui.tap", "ui.dump_tree", "ui.capture_som", "sms.send")) {
                assertEquals("SCREEN_DEVICE_LOCKED", failure { execute(operation) { true } })
            }
        }
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun 熄屏未上锁时手动发送立即拒绝且不挂载确认窗() = runTest {
        if (restricted("sms.send")) return@runTest
        allowSms(CapabilityAuthorizationMode.MANUAL)
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val window = RecordingWindow(service.getSystemService(android.view.WindowManager::class.java))
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            PhoneControlOverlay(service, window).use { overlay ->
                PhoneLocalControlUiRegistry.current = overlay
                val power = app.getSystemService(PowerManager::class.java)
                // 模拟系统先熄屏、广播尚未到达且锁屏尚未生效。
                shadowOf(power).turnScreenOn(false)
                assertFalse(power.isInteractive)
                assertFalse(app.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
                val args = Json.of(mapOf("recipient" to "5550100", "text" to "测试短信")) as JsonValue.JObject
                val failure = runCatching {
                    phone.execute("sms.send", args, "controller", {}, { error("不应派发短信") },
                        { error("熄屏时不能进入确认流程") }, "desktop")
                }.exceptionOrNull() as? PhoneFailure
                assertEquals("SCREEN_DEVICE_LOCKED", failure?.code)
                assertEquals(true, failure?.denied)
                assertEquals(0, window.addCount)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    @Config(sdk = [33], shadows = [PhoneSmsTest.SystemSms::class])
    fun 熄屏未上锁时自动短信可进入系统派发且收件箱可读() = runBlocking {
        if (restricted("sms.send")) return@runBlocking
        allowSms(CapabilityAuthorizationMode.AUTOMATIC)
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_SMS)
        ShadowContentResolver.registerProviderInternal("sms", Rows(Sms.Inbox.CONTENT_URI, emptyList()))
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfoList(emptyList())
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        val power = app.getSystemService(PowerManager::class.java)
        shadowOf(power).turnScreenOn(false)
        assertFalse(power.isInteractive)
        assertFalse(app.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        val args = Json.of(mapOf("recipient" to "5550100", "text" to "测试短信")) as JsonValue.JObject
        val beforeSend = PhoneFailure("TEST_SMS_DISPATCH")
        val failure = runCatching {
            phone.execute("sms.send", args, "controller", {}, { throw beforeSend }, { error("自动短信无需确认") })
        }.exceptionOrNull()
        // 确认进入系统派发前的关口，在测试中阻止实际提交。
        assertSame(beforeSend, failure)
        assertTrue(JsonFields.objects(execute("sms.query").data, "records").isEmpty())
    }

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun 排队的短信先返回执行中且可查询取消和读取() = runBlocking {
        if (restricted("sms.send")) return@runBlocking
        allowSms(CapabilityAuthorizationMode.MANUAL)
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_SMS)
        ShadowContentResolver.registerProviderInternal("sms", Rows(Sms.Inbox.CONTENT_URI, emptyList()))
        val service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        val window = RecordingWindow(service.getSystemService(android.view.WindowManager::class.java))
        // 请求会切换到真实的 IO 线程。主线程保留真实时钟，使虚拟超时不会抢先到期。
        Dispatchers.setMain(coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
        try {
            PhoneRequestBook(app).use { book ->
                PhoneControlOverlay(service, window).use { overlay ->
                    PhoneLocalControlUiRegistry.current = overlay
                    checkQueuedSms(book, window)
                    assertEquals(1, window.addCount)
                    assertTrue(window.registered.isEmpty())
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun checkQueuedSms(book: PhoneRequestBook, window: RecordingWindow) = coroutineScope {
        fun request(op: String, args: JsonValue.JObject) = PhoneRequest(UUID.randomUUID().toString(), op, args, System.currentTimeMillis() + 90_000)
        val first = request("sms.send", fields("recipient" to "5550100", "text" to "第一条"))
        val queued = request("sms.send", fields("recipient" to "5550100", "text" to "第二条"))
        val work = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + work)
        val dispatcher = PhoneDispatcher(scope, "controller", book, System::currentTimeMillis, {}) { call, owner, check, _, waiting ->
            phone.execute(call.operation, call.args, owner, check, { error("不应派发短信") }, waiting, "desktop")
        }
        suspend fun target(op: String, id: String) = dispatcher.handle(request(op, fields("targetRequestId" to id)))
        try {
            withTimeout(5_000) {
                val shown = dispatcher.handle(first)
                assertEquals(shown.error, "awaiting_confirmation", shown.state)
                assertEquals(1, window.registered.size)
                val waiting = dispatcher.handle(queued)
                assertEquals(waiting.error, "running", waiting.state)
                assertEquals("running", target("request.status", queued.id).state)
                assertEquals("awaiting_confirmation", target("request.status", first.id).state)
                assertEquals("completed", dispatcher.handle(request("sms.query", fields())).state)
                assertEquals("cancelled", target("request.cancel", queued.id).state)
                assertEquals("cancelled", target("request.status", queued.id).state)
                assertEquals("cancelled", target("request.cancel", first.id).state)
            }
        } finally {
            work.cancelAndJoin()
        }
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
        assertEquals(false, JsonFields.bool(result.data, "truncated"))
        val partial = execute("sms.query", """{"senders":["sender"],"query":"查询","limit":1}""")
        assertEquals(true, JsonFields.bool(partial.data, "truncated"))
        assertEquals("3", JsonFields.string(JsonFields.objects(partial.data, "records").single(), "id"))
        assertEquals(2, data.reads)
        shadowOf(app as Application).denyPermissions(Manifest.permission.READ_SMS)
        assertEquals("READ_SMS_REQUIRED", failure { result.requireContentAccess() })
    }

    @Test fun 同一时刻的零时区与正负偏移按相同边界筛选且无时区的时间无效() {
        if (restricted("sms.query")) return
        enable(BuiltInDeviceCapability.SMS)
        shadowOf(app as Application).grantPermissions(Manifest.permission.READ_SMS)
        val data = Rows(Sms.Inbox.CONTENT_URI, listOf(
            listOf(1L, "sender", "new", 60_000L, 0),
            listOf(2L, "sender", "old", 59_999L, 0),
        ))
        ShadowContentResolver.registerProviderInternal("sms", data)
        for (instant in listOf("1970-01-01T00:01:00Z", "1970-01-01T08:01:00+08:00",
            "1969-12-31T20:31:00-03:30", "1970-01-01T08:01+08:00")) {
            val result = execute("sms.query", """{"receivedAfter":"$instant"}""")
            assertEquals("1", JsonFields.string(JsonFields.objects(result.data, "records").single(), "id"))
        }
        assertEquals("SCHEMA_INVALID", failure { execute("sms.query", """{"receivedAfter":"1970-01-01T00:01:00"}""") })
    }

    @Test fun 节点长按只使用系统动作且坐标长按遵守可执行时长范围() {
        fun action(input: String, op: String = "ui.long_press"): ScreenAction {
            val args = Json.parse("""{"snapshotId":"view",$input}""") as JsonValue.JObject
            return (PhoneArguments(args).screenCommand(op) as ScreenCommand.Screen).action
        }
        val node = """"nodeId":"button""""
        val point = """"x":12,"y":13"""
        assertEquals(ScreenAction.LongPress("button"), action(node))
        assertEquals("SCHEMA_INVALID", failure { action("""$node,"durationMs":600""") })
        assertEquals(ScreenAction.LongPress(null, 12, 13, 600), action(point))
        for (duration in listOf(500L, 3_000L)) {
            assertEquals(ScreenAction.LongPress(null, 12, 13, duration), action("""$point,"durationMs":$duration"""))
        }
        for (duration in listOf(499, 3_001)) {
            assertEquals("SCHEMA_INVALID", failure { action("""$point,"durationMs":$duration""") })
        }
        val swipe = """$point,"endX":40,"endY":50,"durationMs":50"""
        assertEquals(ScreenAction.Swipe(12, 13, 40, 50, 50), action(swipe, "ui.swipe"))
        assertEquals(ScreenAction.Drag(12, 13, 40, 50, 50), action(swipe, "ui.drag"))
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
        val result = execute("call_log.query", """{"directions":["incoming"],"limit":1}""")
        val row = JsonFields.objects(result.data, "records").single()
        assertEquals(false, JsonFields.bool(result.data, "truncated"))
        val partial = execute("call_log.query", """{"limit":1}""")
        assertEquals(true, JsonFields.bool(partial.data, "truncated"))
        assertEquals(1, JsonFields.objects(partial.data, "records").size)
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
            val query = """{"query":"邮件","limit":1}"""
            val result = execute("notifications.query", query)
            val record = JsonFields.objects(result.data, "records").single()
            assertEquals("org.example.mail", JsonFields.string(record, "packageName"))
            assertEquals(false, JsonFields.bool(result.data, "truncated"))
            shadowOf(service).addActiveNotification("org.example.mail", 3, note)
            val partial = execute("notifications.query", query)
            assertEquals(true, JsonFields.bool(partial.data, "truncated"))
            assertEquals(1, JsonFields.objects(partial.data, "records").size)
            selection.update(NotificationPolicyUpdate(selection.snapshot().revision, emptyList()))
            assertEquals("LOCAL_AUTHORIZATION_CHANGED", failure { result.requireContentAccess() })
            val empty = execute("notifications.query")
            assertTrue(JsonFields.objects(empty.data, "records").isEmpty())
            assertEquals(false, JsonFields.bool(empty.data, "truncated"))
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
