package com.openandroidintelligence.screen

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.remote.PhoneControlActivity
import com.openandroidintelligence.control.remote.PhoneLocalControlUiRegistry
import com.openandroidintelligence.ui.resources.R
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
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
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [31, 34], qualifiers = "w400dp-h800dp-mdpi")
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneControlOverlayMoveTest {
    private val registry = PhoneLocalControlUiRegistry
    private val main get() = shadowOf(Looper.getMainLooper())
    private lateinit var service: ScreenAccessibilityService
    private lateinit var overlay: PhoneControlOverlay
    private lateinit var manager: RecordingWindow
    private val window get() = manager.registered.single()
    private val params get() = window.layoutParams as WindowManager.LayoutParams

    @Before fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        service = Robolectric.buildService(ScreenAccessibilityService::class.java).create().get()
        Settings.Global.putFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        manager = RecordingWindow(service.getSystemService(WindowManager::class.java))
        overlay = PhoneControlOverlay(service, manager)
        registry.current = overlay
    }

    @After fun tearDown() {
        overlay.close()
        registry.endActivity(clearPause = true)
        registry.restoreActivity()
        Dispatchers.resetMain()
    }

    @Test fun 手指拖动越界保持按钮可达且抬手不点击小球() = runTest {
        overlay.executing("first")
        overlay.finish("first")
        layout()
        val expanded = window.width
        assertTrue(expanded > 56)
        assertEquals(1f, window.alpha)
        toggle(R.string.phone_overlay_collapse).performClick()
        assertEquals(ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE), overlay.protectedBounds)
        assertFalse(requireNotNull(overlay.captureProtection()).ready)
        layout()
        assertEquals(56, window.width)
        assertEquals(56, window.height)
        val compact = requireNotNull(overlay.captureProtection())
        assertTrue(compact.ready)
        touch(MotionEvent.ACTION_DOWN, 20f, 20f)
        touch(MotionEvent.ACTION_MOVE, -600f, 1200f)
        assertFalse(requireNotNull(overlay.captureProtection()).ready)
        touch(MotionEvent.ACTION_UP, -600f, 1200f)
        layout()
        assertEquals(400 - window.width, params.x)
        assertEquals(800 - window.height, params.y)
        assertEquals(56, window.width)
        val moved = requireNotNull(overlay.captureProtection())
        assertTrue(moved.ready && moved.generation > compact.generation)
        overlay.executing("next")
        assertEquals(344, params.x)
        assertEquals(744, params.y)
        toggle(R.string.phone_overlay_expand).performClick()
        layout()
        assertEquals(expanded, window.width)
        assertEquals(400 - window.width, params.x)
        assertEquals(800 - window.height, params.y)
        toggle(R.string.phone_overlay_collapse).performClick()
        layout()
        assertEquals(344, params.x)
        assertEquals(744, params.y)
        assertEquals(1, manager.addCount)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    @Test fun 仅保留当前执行条的遮蔽范围且跨轮次不遗留拖动轨迹() = runTest {
        overlay.executing("first")
        layout()
        toggle(R.string.phone_overlay_collapse).performClick()
        layout()
        val compact = checkNotNull(overlay.captureProtection())
        assertTrue(compact.ready)
        assertEquals(listOf(overlay.protectedBounds), compact.maskedRegions)
        overlay.finish("first")
        main.idleFor(Duration.ofSeconds(31))
        assertTrue(manager.registered.isEmpty())
        assertTrue(checkNotNull(overlay.captureProtection()).maskedRegions.isEmpty())
        overlay.executing("next")
        layout()
        val next = checkNotNull(overlay.captureProtection())
        assertTrue(next.ready && next.generation > compact.generation)
        assertEquals(listOf(overlay.protectedBounds), next.maskedRegions)
    }

    @Test fun 无障碍方向动作可移动窗口且旋转重新限制可用区域() = runTest {
        overlay.executing("move")
        layout()
        val handle = toggle(R.string.phone_overlay_collapse)
        val actions = handle.createAccessibilityNodeInfo().actionList
        val down = actions.single { it.label == service.getString(R.string.phone_overlay_down) }
        repeat(20) { assertTrue(handle.performAccessibilityAction(down.id, null)) }
        assertEquals(800 - window.height, params.y)
        manager.displayBounds.set(0, 0, 800, 400)
        window.dispatchConfigurationChanged(Configuration(service.resources.configuration).apply {
            orientation = Configuration.ORIENTATION_LANDSCAPE
        })
        assertFalse(requireNotNull(overlay.captureProtection()).ready)
        layout()
        assertEquals(400 - window.height, params.y)
        assertTrue(requireNotNull(overlay.captureProtection()).ready)
    }

    @Test fun 从暂停按钮起点拖动只移动浮窗不触发操作() = runTest {
        overlay.executing("drag")
        layout()
        val pause = window.buttons().single { it.text == service.getString(R.string.phone_overlay_pause) }
        val stop = window.buttons().single { it.text == service.getString(R.string.remote_phone_stop) }
        listOf(pause, stop).forEach { button ->
            assertTrue(button.width >= 48 && button.height >= 48)
            assertTrue(button.isEnabled)
        }
        val rect = android.graphics.Rect()
        pause.getDrawingRect(rect)
        (window as android.view.ViewGroup).offsetDescendantRectToMyCoords(pause, rect)
        touch(MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY())
        touch(MotionEvent.ACTION_MOVE, rect.exactCenterX() - 24, rect.exactCenterY() + 8)
        touch(MotionEvent.ACTION_UP, rect.exactCenterX() - 24, rect.exactCenterY() + 8)
        main.idle()
        assertEquals(24, params.x)
        assertEquals(8, params.y)
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
    }

    @Test fun 未收到移动事件时快速抬手越过阈值也必须取消暂停和急停() = runTest {
        overlay.executing("fast-drag")
        layout()
        val distance = android.view.ViewConfiguration.get(service).scaledTouchSlop + 1
        listOf(R.string.phone_overlay_pause, R.string.remote_phone_stop).forEachIndexed { index, label ->
            val button = window.buttons().single { it.text == service.getString(label) }
            val bounds = android.graphics.Rect()
            button.getDrawingRect(bounds)
            (window as android.view.ViewGroup).offsetDescendantRectToMyCoords(button, bounds)
            touch(MotionEvent.ACTION_DOWN, bounds.exactCenterX(), bounds.exactCenterY())
            touch(MotionEvent.ACTION_UP, bounds.exactCenterX() - distance, bounds.exactCenterY())
            main.idle()
            assertEquals(distance * (index + 1), params.x)
            assertFalse(button.isPressed)
            // 即使系统随后投递迟到的点击，也不得保留这次按下的授权。
            button.performClick()
            assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        }
    }

    @Test fun 折叠中途全透明的操作按钮不可触摸且反向展开后重新可用() = runTest {
        animationClock()
        overlay.executing("collapse")
        layout()
        val width = window.width
        val pause = window.buttons().single { it.text == service.getString(R.string.phone_overlay_pause) }
        val stop = window.buttons().single { it.text == service.getString(R.string.remote_phone_stop) }
        toggle(R.string.phone_overlay_collapse).performClick()
        repeat(24) {
            if (window.width > (width + 56) / 2) {
                frames(1)
                layout()
            }
        }
        assertTrue(window.width in 57..((width + 56) / 2))
        assertFalse(pause.isEnabled)
        assertFalse(stop.isEnabled)
        touch(MotionEvent.ACTION_DOWN, 24f, window.height - 3f)
        touch(MotionEvent.ACTION_UP, 24f, window.height - 3f)
        main.idle()
        assertEquals(PhoneControlActivity.ACTIVE, registry.activity.value.status)
        toggle(R.string.phone_overlay_expand).performClick()
        frames(32)
        layout()
        assertTrue(pause.isEnabled)
        assertTrue(stop.isEnabled)
    }

    @Test fun 动画途中反向点击与退场时的新动作不会移除当前窗口() = runTest {
        animationClock()
        overlay.executing("first")
        val initial = window
        layout()
        val width = window.width
        toggle(R.string.phone_overlay_collapse).performClick()
        frames(4)
        layout()
        assertTrue(window.width in 57 until width)
        toggle(R.string.phone_overlay_expand).performClick()
        frames(32)
        layout()
        assertEquals(width, window.width)
        overlay.finish("first")
        main.idleFor(Duration.ofSeconds(30))
        frames(4)
        assertTrue(window.alpha > 0f && window.alpha < 1f)
        overlay.executing("next")
        frames(32)
        assertSame(initial, window)
        assertEquals(1f, window.alpha)
        assertEquals(0, manager.removeCount)
    }

    private fun animationClock() {
        // 使用逐帧时钟，防止测试系统在一次 idle 中把退场动画全部执行完毕。
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        Settings.Global.putFloat(service.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    }

    private fun frames(count: Int) {
        repeat(count) { main.idleFor(Duration.ofMillis(16)) }
    }

    private fun layout() {
        fun atMost(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.AT_MOST)
        window.measure(atMost(manager.displayBounds.width()), atMost(manager.displayBounds.height()))
        window.layout(0, 0, window.measuredWidth, window.measuredHeight)
        window.viewTreeObserver.dispatchOnPreDraw()
    }

    private fun toggle(description: Int): Button =
        window.buttons().single { it.contentDescription == service.getString(description) }

    private fun touch(action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(0, 1, action, x, y, 1f, 1f, 0, 1f, 1f, 1, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(window.dispatchTouchEvent(event))
        } finally {
            event.recycle()
        }
    }
}
