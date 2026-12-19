package com.openandroidintelligence.screen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import android.view.animation.PathInterpolator
import com.google.android.material.R as MaterialR
import com.google.android.material.motion.MotionUtils
import com.openandroidintelligence.control.remote.PhoneControlOverlayTheme

internal fun Context.overlayMotionEnabled(): Boolean {
    val app = applicationContext as? PhoneControlOverlayTheme
    val scale = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
    return scale > 0f && app?.prefersReducedOverlayMotion() != true
}

/** 只改变窗口内的透明度和实测尺寸，避免通过位移或缩放把可见内容绘制到保护区外。 */
internal class PhoneOverlayMotion(private val context: Context) {
    enum class Transition(val duration: Int, val easing: Int, val fallback: Int) {
        ENTER(MaterialR.attr.motionDurationMedium2, MaterialR.attr.motionEasingEmphasizedDecelerateInterpolator, 300),
        EXIT(MaterialR.attr.motionDurationShort4, MaterialR.attr.motionEasingEmphasizedAccelerateInterpolator, 200),
        MORPH(MaterialR.attr.motionDurationMedium2, MaterialR.attr.motionEasingEmphasizedInterpolator, 300),
    }

    private var current: ValueAnimator? = null
    val running: Boolean get() = current != null

    fun cancel() {
        val previous = current ?: return
        current = null
        previous.cancel()
    }

    fun animate(transition: Transition, from: Float, to: Float, apply: (Float) -> Unit, complete: (() -> Unit)? = null) {
        cancel()
        if (from == to || !context.overlayMotionEnabled()) {
            apply(to)
            complete?.invoke()
            return
        }
        val next = ValueAnimator.ofFloat(from, to)
        next.duration = MotionUtils.resolveThemeDuration(context, transition.duration, transition.fallback).toLong()
        next.interpolator = MotionUtils.resolveThemeInterpolator(context, transition.easing, PathInterpolator(.2f, 0f, 0f, 1f))
        next.addUpdateListener { apply(it.animatedValue as Float) }
        next.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // 取消也会触发结束回调，旧的淡出不能拆掉已经恢复使用的窗口。
                if (current !== animation) return
                current = null
                complete?.invoke()
            }
        })
        current = next
        next.start()
    }
}
