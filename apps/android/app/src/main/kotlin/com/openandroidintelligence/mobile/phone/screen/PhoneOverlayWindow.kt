package com.openandroidintelligence.screen

import android.graphics.PixelFormat
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import com.openandroidintelligence.control.ScreenBounds
import com.openandroidintelligence.control.ScreenDisplay
import com.openandroidintelligence.control.remote.LocalUiCaptureProtection
import kotlinx.coroutines.flow.MutableStateFlow

/** 拖动和变形使用真实窗口坐标。等待系统布局时，屏幕上的任意位置都不能作为远端触摸目标。 */
internal class PhoneOverlayWindow(private val manager: WindowManager) {
    private val insets = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
    private val history = mutableMapOf<ScreenDisplay, MutableList<ScreenBounds>>()
    private var display: ScreenDisplay? = null
    private var changedAt = SystemClock.uptimeMillis()
    private var secure = true
    private var x = 0
    private var y = 0
    private var atLeft = false
    private var atBottom = false
    private var view: PhoneControlOverlayView? = null
    val changes = MutableStateFlow(0L)
    @Volatile var protectedBounds: ScreenBounds? = null
        private set

    fun params() = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
        LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_SECURE or LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.RIGHT
        setFitInsetsTypes(insets)
        setFitInsetsIgnoringVisibility(true)
        if (Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
        windowAnimations = 0
        dimAmount = 0f
        setBlurBehindRadius(0)
        x = this@PhoneOverlayWindow.x
        y = this@PhoneOverlayWindow.y
    }

    fun watch(layout: PhoneControlOverlayView) {
        view = layout
        pending()
        layout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (view === layout) placed(layout)
        }
        // 仅改变窗口坐标时 View 宽高可能完全相同，系统不一定回调布局监听。
        layout.viewTreeObserver.addOnPreDrawListener {
            if (view === layout && protectedBounds == pendingBounds) placed(layout)
            true
        }
    }

    fun clear() {
        view = null
        protectedBounds = null
        changed()
    }

    fun pending() {
        protectedBounds = pendingBounds
        changed()
    }

    private fun changed() {
        changedAt = SystemClock.uptimeMillis()
        changes.value += 1
    }

    fun move(dx: Int, dy: Int) {
        val layout = view ?: return
        val params = layout.layoutParams as? LayoutParams ?: return
        // 从实测偏移量开始，贴边后反向移动无需先抵消越界距离。
        x = params.x - dx
        y = params.y + dy
        constrain(layout, params, dragged = true)
        x = params.x
        y = params.y
    }

    private fun constrain(layout: View, params: LayoutParams, dragged: Boolean = false): Boolean {
        val metrics = screenOr(null) { manager.maximumWindowMetrics } ?: return false
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(insets)
        val width = (metrics.bounds.width() - bars.left - bars.right - layout.width).coerceAtLeast(0)
        val height = (metrics.bounds.height() - bars.top - bars.bottom - layout.height).coerceAtLeast(0)
        if (dragged) rememberEdge(width, height)
        val left = if (atLeft) width else x.coerceIn(0, width)
        val top = if (atBottom) height else y.coerceIn(0, height)
        if (params.x == left && params.y == top) return false
        pending()
        params.x = left
        params.y = top
        manager.updateViewLayout(layout, params)
        return true
    }

    private fun rememberEdge(width: Int, height: Int) {
        // 四条边都能贴住。收起、展开或旋转不改变用户此前选择的贴边方向。
        atLeft = width > 0 && x >= width
        atBottom = height > 0 && y >= height
    }

    private fun placed(layout: PhoneControlOverlayView) {
        val params = layout.layoutParams as? LayoutParams ?: return
        if (constrain(layout, params) || layout.moving) return
        val screen = currentDisplay() ?: return
        val location = IntArray(2)
        layout.getLocationOnScreen(location)
        val (left, top) = location
        val actual = ScreenBounds(left, top, left + layout.width, top + layout.height)
        record(screen, actual, layout.confirming, params.x == 0 && params.y == 0)
    }

    private fun record(screen: ScreenDisplay, actual: ScreenBounds, confirming: Boolean, initial: Boolean) {
        if (display == screen && protectedBounds == actual) return
        if (!actual.inside(screen)) {
            if (protectedBounds != pendingBounds) pending()
            return
        }
        display = screen
        protectedBounds = actual
        // 历史只保留可能含本机确认内容的位置，普通控制条移动后按当前范围遮蔽。
        if (confirming) remember(screen, if (initial) ScreenBounds(0, 0, screen.widthPixels, actual.bottom) else actual)
        changed()
    }

    private fun remember(screen: ScreenDisplay, region: ScreenBounds) {
        val regions = history.getOrPut(screen) { mutableListOf() }
        if (regions.any { it.contains(region) }) return
        regions.removeAll { region.contains(it) }
        regions.add(region)
    }

    private fun ScreenBounds.contains(other: ScreenBounds) =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    private fun ScreenBounds.inside(screen: ScreenDisplay) =
        left >= 0 && top >= 0 && right <= screen.widthPixels && bottom <= screen.heightPixels && right > left && bottom > top

    @Suppress("DEPRECATION")
    private fun currentDisplay(): ScreenDisplay? = screenOr(null) {
        val bounds = manager.maximumWindowMetrics.bounds
        ScreenDisplay(bounds.width(), bounds.height(), manager.defaultDisplay.rotation)
            .takeIf { it.widthPixels > 0 && it.heightPixels > 0 }
    }

    fun capture(): LocalUiCaptureProtection? {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper())
        val screen = currentDisplay() ?: return null
        val current = view
        if (current != null) inspect(current)
        val ready = secure && screen == display && protectedBounds != pendingBounds && current?.moving != true
        val regions = history[screen].orEmpty().toMutableList()
        val actual = protectedBounds
        if (actual != null && actual.inside(screen) && regions.none { it.contains(actual) }) regions.add(actual)
        return LocalUiCaptureProtection(changes.value, screen, changedAt, regions, ready)
    }

    private fun inspect(current: PhoneControlOverlayView) {
        if (!hasSecureGeometry(current)) secure = false
        if (current.isLaidOut && !current.isLayoutRequested && protectedBounds != pendingBounds) placed(current)
    }

    private fun hasSecureGeometry(current: View): Boolean {
        val params = current.layoutParams as? LayoutParams ?: return false
        return params.windowAnimations == 0 && params.dimAmount == 0f && params.blurBehindRadius == 0 &&
            params.flags and LayoutParams.FLAG_SECURE != 0 && !hasExternalDrawing(current)
    }

    private fun hasExternalDrawing(node: View): Boolean =
        node.elevation != 0f || node.translationZ != 0f || node.translationX != 0f || node.translationY != 0f ||
            node.rotation != 0f || node.scaleX != 1f || node.scaleY != 1f ||
            (node is ViewGroup && (0 until node.childCount).any { hasExternalDrawing(node.getChildAt(it)) })

    private companion object {
        val pendingBounds = ScreenBounds(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
    }
}
