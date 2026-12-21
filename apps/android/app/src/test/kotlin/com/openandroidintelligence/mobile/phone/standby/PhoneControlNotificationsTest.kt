package com.openandroidintelligence.mobile.phone.standby

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.control.remote.PhoneControlActivity
import com.openandroidintelligence.control.remote.PhoneControlSurface
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.mobile.LiveUpdateNotificationManagerShadow
import com.openandroidintelligence.mobile.REQUEST_PROMOTED_ONGOING
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31, 36], application = Application::class, shadows = [LiveUpdateNotificationManagerShadow::class])
class PhoneControlNotificationsTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val registry = PhoneLocalControlUiRegistry
    private val scope = CoroutineScope(SupervisorJob())
    private val visibility = MutableStateFlow(true)
    private val ui = Surface()

    @Before fun setup() {
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        registry.current = ui
        registry.restoreActivity()
        PhoneControlNotifications(app).observe(scope, visibility)
        idle()
    }

    @After fun teardown() {
        registry.endActivity(clearPause = true)
        registry.current = null
        registry.restoreActivity()
        scope.cancel()
    }

    @Test fun 操控中仅保留一张持续通知且结束后撤销() {
        assertTrue(manager.activeNotifications.isEmpty())
        registry.executing(ui)
        val live = current()
        assertTrue(live.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(live.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.VISIBILITY_PRIVATE, live.visibility)
        assertEquals(app.getString(UiR.string.phone_control_active_title), live.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(app.getString(UiR.string.phone_control_pause_action), live.actions.single().title)
        if (Build.VERSION.SDK_INT >= 36) {
            assertTrue(live.hasPromotableCharacteristics())
            assertTrue(live.extras.getBoolean(REQUEST_PROMOTED_ONGOING))
            assertEquals(app.getString(UiR.string.phone_control_active_chip), live.shortCriticalText)
            assertEquals(0, live.flags and Notification.FLAG_PROMOTED_ONGOING)
        } else {
            assertFalse(live.extras.getBoolean(REQUEST_PROMOTED_ONGOING))
        }
        registry.finished(ui)
        idle()
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun 暂停与继续只影响本轮且断线恢复不能绕过暂停() {
        registry.executing(ui)
        val pause = current().actions.single()
        act(pause)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        val resume = current().actions.single()
        assertTrue(resume.isAuthenticationRequired)
        assertEquals(app.getString(UiR.string.phone_control_resume_action), resume.title)
        registry.endActivity()
        idle()
        assertTrue(manager.activeNotifications.isEmpty())
        registry.restoreActivity()
        act(resume)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        val latest = current().actions.single()
        val lock = shadowOf(app.getSystemService(KeyguardManager::class.java))
        lock.setKeyguardLocked(true)
        act(latest)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        lock.setKeyguardLocked(false)
        act(latest)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        act(pause)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    @Test fun 通知切换与撤销时注销旧按钮且已经排队的广播不能改变新一轮状态() {
        registry.executing(ui)
        val pause = current().actions.single().actionIntent
        val delayed = shadowOf(pause).savedIntent
        registry.setPaused(true)
        val resume = current().actions.single().actionIntent
        assertTrue(shadowOf(pause).isCanceled)
        registry.setPaused(false)
        val latest = current().actions.single().actionIntent
        assertTrue(shadowOf(resume).isCanceled)
        assertFalse(shadowOf(latest).isCanceled)
        PhoneControlNotificationReceiver().onReceive(app, delayed)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        registry.finished(ui)
        idle()
        assertTrue(shadowOf(latest).isCanceled)
    }

    @Test fun 继续时的窗口回调发生急停不得重新发布活动状态() {
        registry.executing(ui)
        registry.setPaused(true)
        ui.onResume = registry::notifyEmergencyStop
        registry.setPaused(false)
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        assertEquals("LOCAL_EMERGENCY_STOP", registry.screenAccess.failure())
    }

    @Test @Config(sdk = [36])
    fun 禁用实况时降级为普通持续通知且撤销通知权限后清理() {
        Shadow.extract<LiveUpdateNotificationManagerShadow>(manager).promotedAllowed = false
        registry.executing(ui)
        val plain = current()
        assertTrue(plain.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertFalse(plain.extras.getBoolean(REQUEST_PROMOTED_ONGOING))
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        visibility.value = false
        idle()
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun current(): Notification {
        idle()
        return manager.activeNotifications.single().notification
    }

    private fun act(action: Notification.Action) {
        val command = shadowOf(action.actionIntent).savedIntent
        assertEquals(PhoneControlNotificationReceiver::class.java.name, command.component?.className)
        PhoneControlNotificationReceiver().onReceive(app, command)
        idle()
    }

    private class Surface : PhoneControlSurface {
        var onResume: (() -> Unit)? = null
        override val screenLocked = false
        override val protectedBounds = null
        override fun dismissActivity(code: String) = check(code.isNotBlank())
        override fun showPaused(paused: Boolean) {
            check(!screenLocked)
            if (!paused) onResume?.invoke()
        }
        override fun emergencyStop(): Nothing = error("不应通过通知触发急停")
        override suspend fun confirm(requestId: String, capability: String, localParameters: String?): Nothing =
            error("通知不可批准手机操作")
        override suspend fun executing(requestId: String): Nothing = error("通知不可触发手机操作")
        override suspend fun finish(requestId: String): Nothing = error("通知不可代替任务上报完成")
    }
}
