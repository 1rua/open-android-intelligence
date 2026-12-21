package com.openandroidintelligence.screen

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.openandroidintelligence.control.remote.PhoneControlOverlayColors
import com.openandroidintelligence.mobile.R as AppR
import com.openandroidintelligence.ui.resources.R
import kotlin.math.roundToInt

/** 右上角的折叠键始终留在窗口内，收起后同一按钮占满小球。 */
internal class PhoneOverlayControls(
    context: Context,
    private val colors: PhoneControlOverlayColors,
    private val heading: TextView,
    private val pause: MaterialButton,
    private val stop: Button,
    private val toggle: MaterialButton,
    private val pending: () -> Unit,
    private val collapsed: (Boolean) -> Unit,
) : FrameLayout(context) {
    private val morph = PhoneOverlayMotion(context)
    private val diameter = dp(56)
    private val content = LinearLayout(context)
    private var fraction = 0f
    private var paused = false
    private var compact = false
    val moving get() = morph.running

    init {
        content.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
            heading.apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(4), 0, diameter, 0)
            }
            addView(heading)
            addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER
                addView(pause, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(stop, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(8)
                })
            }, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(content, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        toggle.apply {
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            iconSize = dp(24)
            insetTop = 0
            insetBottom = 0
            setPadding(0, 0, 0, 0)
            cornerRadius = diameter / 2
        }
        addView(toggle, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.RIGHT).apply {
            topMargin = dp(4)
            rightMargin = dp(4)
        })
    }

    fun setPaused(value: Boolean) {
        paused = value
        val label = if (value) R.string.phone_overlay_paused else R.string.remote_phone_executing
        heading.setText(label)
        pause.setText(if (value) R.string.phone_overlay_resume else R.string.phone_overlay_pause)
        toggle.stateDescription = heading.text
        updateToggle()
    }

    fun changeCompact(value: Boolean, animate: Boolean) {
        compact = value
        collapsed(value)
        updateToggle()
        pending()
        content.importantForAccessibility = if (value) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val target = if (value) 1f else 0f
        if (!animate) setFraction(target)
        else morph.animate(PhoneOverlayMotion.Transition.MORPH, fraction, target, ::setFraction) { requestLayout() }
    }

    private fun updateToggle() {
        val filled = compact && !paused
        toggle.backgroundTintList = ColorStateList.valueOf(if (filled) colors.primary else colors.secondaryContainer)
        toggle.iconTint = ColorStateList.valueOf(if (filled) colors.onPrimary else colors.onSecondaryContainer)
        toggle.setIconResource(when {
            !compact -> AppR.drawable.ic_phone_overlay_collapse
            paused -> android.R.drawable.ic_media_pause
            else -> AppR.drawable.ic_phone_overlay_expand
        })
        toggle.contentDescription = context.getString(if (compact) R.string.phone_overlay_expand else R.string.phone_overlay_collapse)
    }

    private fun setFraction(value: Float) {
        fraction = value
        content.alpha = (1f - value * 2f).coerceAtLeast(0f)
        // 透明的按钮仍会接收点击。淡出完成即退出命中范围，取消已经排队的按压。
        val visible = content.alpha > 0f
        if (!visible && content.visibility == VISIBLE) content.cancelPendingInputEvents()
        content.visibility = if (visible) VISIBLE else INVISIBLE
        pause.isEnabled = visible
        stop.isEnabled = visible
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        fun extent(size: Int) = (size + (minOf(size, diameter) - size) * fraction).roundToInt()
        setMeasuredDimension(extent(measuredWidth), extent(measuredHeight))
    }

    fun retire() {
        morph.cancel()
        stop.isEnabled = true
        (heading.parent as? LinearLayout)?.removeView(heading)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
