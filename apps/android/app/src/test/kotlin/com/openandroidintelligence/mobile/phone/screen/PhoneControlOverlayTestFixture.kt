package com.openandroidintelligence.screen

import android.graphics.Rect
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowMetrics
import android.widget.Button
import org.junit.Assert.assertTrue

internal class RecordingWindow(private val manager: WindowManager, private val attach: Boolean = false) : WindowManager by manager {
    val registered = mutableSetOf<View>()
    var addCount = 0
        private set
    var removeCount = 0
        private set
    var nextError: RuntimeException? = null
    val displayBounds = Rect(0, 0, 400, 800)

    override fun addView(view: View, params: ViewGroup.LayoutParams) {
        addCount++
        nextError?.let {
            nextError = null
            throw it
        }
        if (attach) manager.addView(view, params) else view.layoutParams = params
        assertTrue(registered.add(view))
    }

    override fun removeViewImmediate(view: View) {
        removeCount++
        assertTrue(registered.remove(view))
        if (attach) manager.removeViewImmediate(view)
    }

    override fun updateViewLayout(view: View, params: ViewGroup.LayoutParams) {
        assertTrue(view in registered)
        if (attach) manager.updateViewLayout(view, params) else view.layoutParams = params
    }

    @Suppress("DEPRECATION")
    override fun getMaximumWindowMetrics(): WindowMetrics = WindowMetrics(Rect(displayBounds), WindowInsets.Builder().build())

    fun layout(height: Int) {
        val window = registered.single()
        window.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        window.layout(0, 0, 320, height)
    }
}

internal fun dispatchTouch(button: Button, action: Int, flags: Int = 0, touchX: Float = 10f) {
    val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
    val position = MotionEvent.PointerCoords().apply { x = touchX; y = 10f; pressure = 1f; size = 1f }
    val event = MotionEvent.obtain(0, 1, action, 1, arrayOf(pointer), arrayOf(position),
        0, 0, 1f, 1f, 1, 0, InputDevice.SOURCE_TOUCHSCREEN, flags)
    try { button.dispatchTouchEvent(event) } finally { event.recycle() }
}
