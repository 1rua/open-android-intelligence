package com.openandroidintelligence.screen

import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import com.openandroidintelligence.ui.resources.R
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 使用屏幕坐标计算位移。越过系统触摸阈值时先取消原按钮的按压，松手不能顺便触发暂停或急停。 */
internal class PhoneOverlayDrag(
    private val panel: View,
    private val move: (Int, Int) -> Unit,
    private val touched: () -> Unit,
    private val pending: () -> Unit,
) {
    private val slop = ViewConfiguration.get(panel.context).scaledTouchSlop
    private var tracking = false
    private var x = 0f
    private var y = 0f
    var dragging = false
        private set

    fun dispatch(event: MotionEvent, forward: (MotionEvent) -> Boolean): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) begin(event)
        if (!tracking) return forward(event)
        return when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> move(event, forward)
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (!dragging) cancelButton(event, forward)
                reset()
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finish(event, forward)
            else -> forward(event) || tracking
        }
    }

    private fun finish(event: MotionEvent, forward: (MotionEvent) -> Boolean): Boolean {
        if (!dragging) {
            // 系统可能合并掉所有移动事件，抬手也要确认位移没有越过拖动阈值。
            if (event.actionMasked == MotionEvent.ACTION_UP) move(event, forward) else forward(event)
        }
        reset()
        return true
    }

    private fun begin(event: MotionEvent) {
        tracking = event.deviceId != 0 && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)
        if (tracking) touched()
        x = event.rawX
        y = event.rawY
    }

    private fun move(event: MotionEvent, forward: (MotionEvent) -> Boolean): Boolean {
        val dx = event.rawX - x
        val dy = event.rawY - y
        if (!dragging) {
            if (hypot(dx, dy) <= slop) return forward(event) || tracking
            cancelButton(event, forward)
            dragging = true
            pending()
        }
        move(dx.roundToInt(), dy.roundToInt())
        x = event.rawX
        y = event.rawY
        return true
    }

    private fun cancelButton(event: MotionEvent, forward: (MotionEvent) -> Boolean) {
        val cancel = MotionEvent.obtain(event)
        try {
            cancel.action = MotionEvent.ACTION_CANCEL
            forward(cancel)
        } finally {
            cancel.recycle()
        }
    }

    fun reset() {
        tracking = false
        if (!dragging) return
        dragging = false
        panel.invalidate()
        touched()
    }

    fun addMoveActions(button: View) {
        val step = ViewConfiguration.get(panel.context).scaledTouchSlop * 6
        fun direction(label: Int, dx: Int, dy: Int) {
            ViewCompat.addAccessibilityAction(button, panel.context.getString(label)) { _, _ ->
                if (!button.isEnabled) return@addAccessibilityAction false
                touched()
                move(dx * step, dy * step)
                true
            }
        }
        direction(R.string.phone_overlay_left, -1, 0)
        direction(R.string.phone_overlay_right, 1, 0)
        direction(R.string.phone_overlay_up, 0, -1)
        direction(R.string.phone_overlay_down, 0, 1)
    }
}
