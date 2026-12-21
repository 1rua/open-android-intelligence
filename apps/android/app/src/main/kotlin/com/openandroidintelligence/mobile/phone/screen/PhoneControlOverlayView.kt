package com.openandroidintelligence.screen

import com.openandroidintelligence.ui.resources.R

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.ContextThemeWrapper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.resources.MaterialAttributes
import com.openandroidintelligence.control.remote.PhoneControlOverlayColors
import kotlin.math.roundToInt
import android.R.color as SystemColor

internal fun systemPhoneControlOverlayColors(context: Context): PhoneControlOverlayColors {
    val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    fun color(light: Int, night: Int) = context.getColor(if (dark) night else light)
    if (Build.VERSION.SDK_INT >= 34) return PhoneControlOverlayColors(
        surfaceContainerHigh = color(SystemColor.system_surface_container_high_light, SystemColor.system_surface_container_high_dark),
        onSurface = color(SystemColor.system_on_surface_light, SystemColor.system_on_surface_dark),
        onSurfaceVariant = color(SystemColor.system_on_surface_variant_light, SystemColor.system_on_surface_variant_dark),
        primary = color(SystemColor.system_primary_light, SystemColor.system_primary_dark),
        onPrimary = color(SystemColor.system_on_primary_light, SystemColor.system_on_primary_dark),
        secondaryContainer = color(SystemColor.system_secondary_container_light, SystemColor.system_secondary_container_dark),
        onSecondaryContainer = color(SystemColor.system_on_secondary_container_light, SystemColor.system_on_secondary_container_dark),
        error = color(SystemColor.system_error_light, SystemColor.system_error_dark),
        onError = color(SystemColor.system_on_error_light, SystemColor.system_on_error_dark),
    )
    // Android 12 和 13 提供动态色阶，错误色从 Material 3 明暗主题中解析。
    val theme = materialContext(context)
    return PhoneControlOverlayColors(
        surfaceContainerHigh = color(SystemColor.system_neutral1_50, SystemColor.system_neutral1_800),
        onSurface = color(SystemColor.system_neutral1_900, SystemColor.system_neutral1_100),
        onSurfaceVariant = color(SystemColor.system_neutral2_700, SystemColor.system_neutral2_200),
        primary = color(SystemColor.system_accent1_600, SystemColor.system_accent1_200),
        onPrimary = color(SystemColor.system_accent1_0, SystemColor.system_accent1_800),
        secondaryContainer = color(SystemColor.system_accent2_100, SystemColor.system_accent2_700),
        onSecondaryContainer = color(SystemColor.system_accent2_900, SystemColor.system_accent2_100),
        error = MaterialColors.getColor(theme, androidx.appcompat.R.attr.colorError, "PhoneControlOverlay"),
        onError = MaterialColors.getColor(theme, MaterialR.attr.colorOnError, "PhoneControlOverlay"),
    )
}

private fun materialContext(context: Context) =
    ContextThemeWrapper(context, MaterialR.style.Theme_Material3Expressive_DayNight_NoActionBar)

internal class PhoneControlOverlayView(
    context: Context,
    private val colors: PhoneControlOverlayColors,
    title: String,
    detail: String?,
    decide: ((Boolean) -> Unit)?,
    stop: () -> Unit,
) : LinearLayout(context) {
    private val material = materialContext(context)
    private val heading = TextView(material).apply {
        text = title
        setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleMedium)
        setTextColor(colors.onSurface)
    }
    private var detailView: ScrollView? = null
    private var allowButton: Button? = null
    private var denyButton: Button? = null
    private val stopButton = button(R.string.remote_phone_stop, colors.error, colors.onError, stop)
    private val presence = PhoneOverlayMotion(material)
    private var controls: PhoneOverlayControls? = null
    private var drag: PhoneOverlayDrag? = null
    private var compact = false
    private var screenPaused = false
    private var pauseButton: Button? = null
    private var toggleButton: Button? = null
    private var relayout: (() -> Unit)? = null
    val moving get() = controls?.moving == true || drag?.dragging == true
    val screenControls get() = controls != null
    val confirming get() = allowButton != null || detailView != null

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(this@PhoneControlOverlayView.colors.surfaceContainerHigh)
            cornerRadius = MaterialAttributes.resolveTypedValueOrThrow(
                material, MaterialR.attr.shapeCornerSizeExtraLarge, "PhoneControlOverlay",
            ).getDimension(resources.displayMetrics)
        }
        withoutShadow()
        clipChildren = true
        clipToPadding = true
        showConfirmation(title, detail, decide)
    }

    fun showConfirmation(title: String, detail: String?, decide: ((Boolean) -> Unit)?) {
        retireControls()
        retireConfirmation()
        removeAllViews()
        setPadding(dp(16), dp(12), dp(16), dp(12))
        heading.apply {
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            text = title
        }
        addView(heading)
        if (detail != null) {
            val scroll = ScrollView(context).apply {
                addView(TextView(material).apply {
                    text = detail
                    setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
                    setTextColor(colors.onSurfaceVariant)
                })
            }
            detailView = scroll
            // 受限高度优先压缩可滚动的详情，始终为拒绝和急停保留完整的实测高度。
            addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels / 3, 1f).apply {
                topMargin = dp(8)
            })
        }
        if (decide != null) {
            allowButton = button(R.string.remote_phone_allow, colors.primary, colors.onPrimary) { decide(true) }
                .also(::addAction)
            denyButton = button(R.string.remote_phone_deny, colors.secondaryContainer, colors.onSecondaryContainer) { decide(false) }
                .also(::addAction)
        }
        addAction(stopButton)
    }

    fun showExecuting(title: String) {
        retireConfirmation()
        heading.text = title
    }

    fun showControls(paused: Boolean, move: (Int, Int) -> Unit, touched: () -> Unit, pending: () -> Unit,
        pause: (Boolean) -> Unit) {
        screenPaused = paused
        if (controls == null) {
            retireConfirmation()
            removeAllViews()
            setPadding(0, 0, 0, 0)
            val handle = PhoneOverlayDrag(this, move, touched, pending)
            drag = handle
            val toggle = button(null, colors.secondaryContainer, colors.onSecondaryContainer, physicalOnly = false) {
                touched()
                controls?.changeCompact(!compact, true)
            }
            val action = button(R.string.phone_overlay_pause, colors.primary, colors.onPrimary) { pause(!screenPaused) }
            pauseButton = action
            toggleButton = toggle
            handle.addMoveActions(toggle)
            controls = PhoneOverlayControls(material, colors, heading, action, stopButton, toggle, pending) {
                compact = it
            }.also {
                addView(it)
                it.changeCompact(compact, false)
            }
        }
        pending()
        controls?.setPaused(paused)
        requestLayout()
    }

    fun trackConfig(onChange: () -> Unit) { relayout = onChange }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        drag?.reset()
        relayout?.invoke()
        requestLayout()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        drag?.dispatch(event) { super.dispatchTouchEvent(it) } ?: super.dispatchTouchEvent(event)

    fun enter(fresh: Boolean) {
        if (!fresh && alpha >= 1f && !presence.running) return
        if (fresh) alpha = 0f
        presence.animate(PhoneOverlayMotion.Transition.ENTER, alpha, 1f, { alpha = it })
    }

    fun exit(complete: () -> Unit) {
        presence.animate(PhoneOverlayMotion.Transition.EXIT, alpha, 0f, { alpha = it }, complete)
    }

    fun deactivate() {
        relayout = null
        presence.cancel()
        retireControls()
        retireConfirmation()
        stopButton.disableAction()
        visibility = GONE
    }

    private fun retireControls() {
        controls?.retire() ?: return
        drag?.reset()
        drag = null
        pauseButton?.disableAction()
        toggleButton?.disableAction()
        pauseButton = null
        toggleButton = null
        (stopButton.parent as? ViewGroup)?.removeView(stopButton)
        controls = null
    }

    private fun retireConfirmation() {
        allowButton?.let { it.disableAction(); removeView(it) }
        denyButton?.let { it.disableAction(); removeView(it) }
        detailView?.let(::removeView)
        allowButton = null
        denyButton = null
        detailView = null
    }

    private fun addAction(button: Button) {
        addView(button, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
    }

    private fun button(label: Int?, container: Int, content: Int, action: () -> Unit) =
        button(label, container, content, physicalOnly = true) { action() }

    private fun button(label: Int?, container: Int, content: Int, physicalOnly: Boolean,
        action: () -> Unit) = ControlButton(material, physicalOnly).apply {
        withoutShadow()
        backgroundTintList = ColorStateList.valueOf(container)
        rippleColor = requireNotNull(rippleColor).forContent(content)
        val target = MaterialAttributes.resolveMinimumAccessibleTouchTarget(material)
        minimumHeight = maxOf(minimumHeight, target)
        minimumWidth = maxOf(minimumWidth, target)
        isAllCaps = false
        if (label != null) setText(label)
        setTextColor(content)
        val shapes = shapeAppearance
        // 已挂载窗口在下一次按压前重读偏好，不在 View 上长期持有全局监听。
        fun refreshMotion() {
            val active = context.overlayMotionEnabled()
            if (active != shapeAppearance.isStateful) shapeAppearance = if (active) shapes else shapes.defaultShape
        }
        refreshMotion()
        bindPress(physicalOnly, ::refreshMotion, action)
    }

    private fun ControlButton.bindPress(physicalOnly: Boolean, refreshMotion: () -> Unit, action: () -> Unit) {
        var pausedAtPress = false
        setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                refreshMotion()
                pausedAtPress = screenPaused
            }
            false
        }
        setOnClickListener {
            val allowed = consumePhysicalPress()
            if (this === pauseButton && screenPaused != pausedAtPress) return@setOnClickListener
            if (allowed || !physicalOnly) action()
        }
    }

    private fun Button.disableAction() {
        setOnTouchListener(null)
        setOnClickListener(null)
        isClickable = false
        isEnabled = false
        cancelPendingInputEvents()
    }

    private fun View.withoutShadow() {
        stateListAnimator = null
        elevation = 0f
        translationZ = 0f
        outlineProvider = null
    }

    /** 复用原生按钮各状态的透明度，前景随用户的实际色板变化。 */
    private fun ColorStateList.forContent(content: Int): ColorStateList {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_pressed),
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_hovered),
            intArrayOf(),
        )
        val colors = IntArray(states.size) { index ->
            val source = getColorForState(states[index], defaultColor)
            MaterialColors.compositeARGBWithAlpha(content, Color.alpha(source))
        }
        return ColorStateList(states, colors)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
}

/** 系统会在触摸监听前过滤被遮住的事件。在同一处清掉整次按压，防止迟到的点击复用授权。 */
private class ControlButton(context: Context, physicalOnly: Boolean) : MaterialButton(context) {
    private var device: Int? = null
    private var completed = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    init { filterTouchesWhenObscured = physicalOnly }

    override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean {
        val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        val filtered = filterTouchesWhenObscured && event.flags and obscured != 0
        completed = false
        if (!super.onFilterTouchEventForSecurity(event) || filtered) {
            device = null
            isPressed = false
            cancelPendingInputEvents()
            return false
        }
        val source = event.deviceId.takeIf { it != 0 && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && inside(event) }
        if (source != device) device = null
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> device = source
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> device = null
            MotionEvent.ACTION_UP -> {
                completed = device != null
                device = null
            }
        }
        return true
    }

    // 滑出系统容差后，即使重新移回或收到迟到的无障碍点击也不能复用本次按压。
    private fun inside(event: MotionEvent): Boolean =
        event.x >= -slop && event.x < width + slop && event.y >= -slop && event.y < height + slop

    fun consumePhysicalPress(): Boolean = completed.also { completed = false }
}
