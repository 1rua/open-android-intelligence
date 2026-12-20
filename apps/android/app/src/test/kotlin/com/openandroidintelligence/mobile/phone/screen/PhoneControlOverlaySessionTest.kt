package com.openandroidintelligence.screen

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import com.openandroidintelligence.control.remote.ControlRequestException
import com.openandroidintelligence.control.remote.PhoneControlActivity
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.mobile.phone.PhoneSettings
import com.openandroidintelligence.ui.resources.R
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneControlOverlaySessionTest {
    private val registry = PhoneLocalControlUiRegistry
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var overlay: PhoneControlOverlay
    private lateinit var manager: RecordingWindow
    private lateinit var service: ScreenAccessibilityService

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        Settings.Global.putFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        // 真实按钮会在抬起后向已附着窗口投递点击，必须让主线程能收到这次回调。
        manager = RecordingWindow(service.getSystemService(WindowManager::class.java), attach = true)
        overlay = PhoneControlOverlay(service, manager)
        registry.current = overlay
    }

    @After fun tearDown() {
        overlay.close()
        registry.endActivity(clearPause = true)
        registry.restoreActivity()
        Dispatchers.resetMain()
    }

    @Test fun 连续读屏与操控共用窗口且在途等待不计入闲置时间() = runTest {
        overlay.executing("read")
        val view = manager.registered.single()
        main.idle()
        val protection = overlay.captureProtection()
        assertTrue(requireNotNull(protection).ready)
        val session = registry.activity.value
        assertEquals(PhoneControlActivity.ACTIVE, session.status)
        assertNotNull(session.activityId)
        overlay.finish("read")
        main.idleFor(Duration.ofSeconds(29))
        overlay.executing("tap")
        main.idleFor(Duration.ofMinutes(1))
        assertSame(view, manager.registered.single())
        assertEquals(protection, overlay.captureProtection())
        assertEquals(session, registry.activity.value)
        overlay.finish("tap")
        main.idleFor(Duration.ofSeconds(29))
        assertSame(view, manager.registered.single())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(1, manager.addCount)
        assertEquals(1, manager.removeCount)
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        assertNull(registry.activity.value.activityId)
        assertNull(overlay.protectedBounds)
    }

    @Test fun 点击暂停立即阻止排队和后续请求且手动继续后只接受新请求() = runTest {
        overlay.executing("first")
        val queued = async { runCatching { overlay.executing("queued") } }
        runCurrent()
        val active = registry.activity.value
        press(R.string.phone_overlay_pause)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        assertNotEquals(active.activityId, registry.activity.value.activityId)
        val blocked = runCatching { overlay.executing("blocked") }
        assertEquals("LOCAL_CONTROL_PAUSED", (blocked.exceptionOrNull() as ControlRequestException).code)
        press(R.string.phone_overlay_resume)
        overlay.finish("first")
        assertTrue(queued.await().exceptionOrNull() is ControlRequestException)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        assertNotEquals(active, registry.activity.value)
        overlay.executing("new")
        overlay.finish("new")
        assertEquals(1, manager.addCount)
        press(R.string.remote_phone_stop)
        assertTrue(manager.registered.isEmpty())
        val afterStop = runCatching { overlay.executing("stopped") }
        assertEquals("LOCAL_EMERGENCY_STOP", (afterStop.exceptionOrNull() as ControlRequestException).code)
    }

    @Test fun 后台急停在监听器执行前使旧凭据失效且重连和解锁不能恢复() = runTest {
        overlay.executing("reading")
        val previous = registry.screenAccess
        val stopped = mutableListOf<String?>()
        registry.observeEmergencyStop { stopped += previous.failure() }.use {
            val worker = Thread { overlay.emergencyStop() }
            worker.start()
            worker.join()
        }
        assertEquals(listOf("LOCAL_EMERGENCY_STOP"), stopped)
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        registry.endActivity()
        registry.restoreActivity()
        registry.screenLocked(overlay, true)
        registry.screenLocked(overlay, false)
        registry.executing(overlay)
        assertEquals("LOCAL_EMERGENCY_STOP", registry.screenAccess.failure())
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        main.idle()
        assertTrue(manager.registered.isEmpty())
    }

    @Test fun 无障碍解绑期间从设置急停后重连不恢复暂停浮窗() = runTest {
        overlay.executing("read")
        overlay.finish("read")
        registry.setPaused(true)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        overlay.close()
        assertNull(registry.current)
        val previousMounts = manager.addCount

        val settings = PhoneSettings(service)
        settings.stop()
        assertTrue(settings.emergencyStopped.value)
        overlay = PhoneControlOverlay(service, manager)
        registry.current = overlay
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        assertEquals(previousMounts, manager.addCount)
    }

    @Test fun 遮挡的按下移动或抬起都不能确认暂停或急停() = runTest {
        overlay.executing("read")
        overlay.finish("read")
        for (label in listOf(R.string.phone_overlay_pause, R.string.remote_phone_stop)) {
            rejectObscuredPress(label)
            assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        }
        val pending = async { overlay.confirm("confirm", "ui.tap") }
        runCurrent()
        for (label in listOf(R.string.remote_phone_allow, R.string.remote_phone_deny, R.string.remote_phone_stop)) {
            rejectObscuredPress(label)
            runCurrent()
            assertFalse(pending.isCompleted)
        }
        press(R.string.remote_phone_allow)
        assertTrue(pending.await())
        overlay.finish("confirm")
    }

    @Test fun 按住允许后滑出按钮再抬起不会给迟到的点击留下确认权限() = runTest {
        val pending = async { overlay.confirm("slide-out", "ui.tap") }
        runCurrent()
        main.idle()
        val allow = manager.registered.single().buttons().single { it.text == service.getString(R.string.remote_phone_allow) }
        val outside = allow.width + android.view.ViewConfiguration.get(service).scaledTouchSlop + 1f
        dispatchTouch(allow, MotionEvent.ACTION_DOWN)
        dispatchTouch(allow, MotionEvent.ACTION_MOVE, touchX = outside)
        dispatchTouch(allow, MotionEvent.ACTION_UP, touchX = outside)
        main.idle()
        runCurrent()
        assertFalse(pending.isCompleted)
        allow.performClick()
        main.idle()
        runCurrent()
        assertFalse(pending.isCompleted)
        press(R.string.remote_phone_allow)
        assertTrue(pending.await())
        overlay.finish("slide-out")
    }

    private fun rejectObscuredPress(label: Int) {
        val button = manager.registered.single().buttons().single { it.text == service.getString(label) }
        button.layout(0, 0, 300, 100)
        val actions = listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)
        for (flag in listOf(MotionEvent.FLAG_WINDOW_IS_OBSCURED, MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) {
            for (obscured in actions) {
                for (action in actions) dispatchTouch(button, action, if (action == obscured) flag else 0)
                main.idle()
                // 系统点击可能迟到，不得复用上次实触的授权。
                button.performClick()
            }
        }
        assertTrue(button.filterTouchesWhenObscured)
    }

    @Test fun 锁屏和断线收起浮窗但恢复连接后必须本机继续() = runTest {
        overlay.executing("read")
        overlay.finish("read")
        registry.setPaused(true)
        main.idleFor(Duration.ofMinutes(10))
        val paused = registry.activity.value
        assertEquals(PhoneControlActivity.PAUSED, paused.status)
        service.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        main.idle()
        assertTrue(manager.registered.isEmpty())
        registry.endActivity()
        service.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        main.idle()
        assertTrue(manager.registered.isEmpty())
        registry.restoreActivity()
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        assertNotEquals(paused.activityId, registry.activity.value.activityId)
        assertEquals(1, manager.registered.size)
        assertTrue(runCatching { overlay.executing("not-resumed") }.isFailure)
        registry.endActivity(clearPause = true)
        registry.restoreActivity()
        assertEquals(PhoneControlActivity.IDLE, registry.activity.value.status)
        assertTrue(manager.registered.isEmpty())
        overlay.executing("new-owner")
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    @Test fun 暂停时撤下待确认内容并让旧的允许按钮永久失效() = runTest {
        overlay.executing("read")
        overlay.finish("read")
        val pending = async { runCatching { overlay.confirm("next", "ui.tap") } }
        runCurrent()
        val old = manager.registered.single().buttons().single { it.text == service.getString(R.string.remote_phone_allow) }
        registry.setPaused(true)
        runCurrent()
        assertEquals("LOCAL_CONTROL_PAUSED", (pending.await().exceptionOrNull() as ControlRequestException).code)
        assertFalse(old.isEnabled)
        assertFalse(old.performClick())
        assertEquals(1, manager.addCount)
        assertEquals(0, manager.removeCount)
        press(R.string.phone_overlay_resume)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    @Test fun 解锁重挂失败保留暂停且重试成功仍需用户继续() = runTest {
        for (error in listOf(WindowManager.BadTokenException(), WindowManager.InvalidDisplayException())) {
            overlay.executing("read")
            registry.setPaused(true)
            service.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
            main.idle()
            assertTrue(manager.registered.isEmpty())
            val removed = manager.removeCount
            manager.nextError = error
            service.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            main.idle()
            overlay.finish("read")
            assertTrue(manager.registered.isEmpty())
            assertEquals(removed, manager.removeCount)
            assertPausedWithoutWindow()
            main.idleFor(Duration.ofSeconds(3))
            assertEquals(1, manager.registered.size)
            assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
            press(R.string.phone_overlay_resume)
            overlay.executing("after-resume")
            overlay.finish("after-resume")
        }
    }

    @Test fun 重连与通知继续都无法在挂载失败时放行且切换服务能恢复() = runTest {
        overlay.executing("read")
        overlay.finish("read")
        registry.setPaused(true)
        registry.endActivity()
        manager.nextError = WindowManager.InvalidDisplayException()
        registry.restoreActivity()
        assertPausedWithoutWindow()
        manager.nextError = WindowManager.BadTokenException()
        registry.setPaused(false)
        assertPausedWithoutWindow()
        overlay.close()
        manager.nextError = WindowManager.BadTokenException()
        overlay = PhoneControlOverlay(service, manager)
        registry.current = overlay
        assertPausedWithoutWindow()
        val before = manager.addCount
        main.idleFor(Duration.ofSeconds(3))
        assertEquals(before + 1, manager.addCount)
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        registry.setPaused(false)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        overlay.executing("after-reconnect")
    }

    private suspend fun assertPausedWithoutWindow() {
        assertEquals(PhoneControlActivity.PAUSED, registry.activity.value.status)
        assertNotNull(registry.activity.value.activityId)
        assertNull(overlay.protectedBounds)
        val blocked = runCatching { overlay.executing("paused") }
        assertEquals("LOCAL_CONTROL_PAUSED", (blocked.exceptionOrNull() as ControlRequestException).code)
    }

    private fun press(label: Int) {
        val button = manager.registered.single().buttons().single { it.text == service.getString(label) }
        button.layout(0, 0, 300, 100)
        dispatchTouch(button, MotionEvent.ACTION_DOWN)
        dispatchTouch(button, MotionEvent.ACTION_UP)
        main.idle()
    }
}

internal fun View.buttons(): List<Button> = when (this) {
    is Button -> listOf(this)
    is ViewGroup -> (0 until childCount).flatMap { getChildAt(it).buttons() }
    else -> emptyList()
}
