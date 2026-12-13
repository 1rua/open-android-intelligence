package com.openandroidintelligence.conversation.motion

import androidx.compose.animation.core.AnimationVector
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.VectorizedFiniteAnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.material3.MotionScheme
import kotlin.math.abs

/**
 * 空间变换默认采用 Material 3 Expressive，颜色、透明度与触发布局重测的尺寸采用无过冲的 Effects。
 * 调用方传入 LocalMotionPolicy.current.isReduced，减少动态时取消位移，只保留极短线性淡化。
 */
object MotionSpecs {
    private val scheme = MotionScheme.expressive()

    // 旧控件、引导与助理仍依赖固定节拍，统一使用 Compose 自带缓动。
    const val Instant = 90
    const val Fast = 150
    const val Enter = 400
    const val ReducedMotionCrossfadeDuration = Fast
    const val StaggerStep = 40
    const val StaggerMax = 240
    val LinearOutSlowInEasing = androidx.compose.animation.core.LinearOutSlowInEasing
    val EmphasizedEasing = FastOutSlowInEasing
    val EmphasizedDecelerateEasing = LinearOutSlowInEasing
    val EmphasizedAccelerateEasing = FastOutLinearInEasing

    // 待旧按压控件退役后移除这两个兼容值。
    const val PressScaleDefault = 0.97f
    const val PressScaleCompact = 0.95f

    // 保留手势释放的初速度和工具卡片水平揭示的精细收敛阈值。
    val MomentumSpring = scheme.defaultSpatialSpec<Float>()
    const val DisclosureRevealVisibilityThreshold = 0.001f

    private fun spatialScheme(expressive: Boolean): MotionScheme =
        if (expressive) scheme else MotionScheme.standard()

    // 只为明确传入的精细阈值适配官方规格，保留原有弹簧的节奏和打断能力。
    private fun <T> FiniteAnimationSpec<T>.withThreshold(threshold: T?): FiniteAnimationSpec<T> =
        if (threshold != null && this is SpringSpec<T>) spring(dampingRatio, stiffness, threshold) else this

    fun <T> spatialFast(
        reduced: Boolean,
        expressive: Boolean = true,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduced) snap() else
        spatialScheme(expressive).fastSpatialSpec<T>().withThreshold(visibilityThreshold)

    fun <T> spatialDefault(
        reduced: Boolean,
        expressive: Boolean = true,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduced) snap() else
        spatialScheme(expressive).defaultSpatialSpec<T>().withThreshold(visibilityThreshold)

    fun <T> spatialSlow(
        reduced: Boolean,
        expressive: Boolean = true,
        visibilityThreshold: T? = null,
    ): FiniteAnimationSpec<T> = if (reduced) snap() else
        spatialScheme(expressive).slowSpatialSpec<T>().withThreshold(visibilityThreshold)

    fun <T> modalEnter(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        spatialDefault(reduced, visibilityThreshold = visibilityThreshold)

    fun <T> modalExit(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        spatialFast(reduced, visibilityThreshold = visibilityThreshold)

    fun <T> effectsFast(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) reducedFade() else scheme.fastEffectsSpec<T>().withThreshold(visibilityThreshold)

    fun <T> effectsDefault(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) reducedFade() else scheme.defaultEffectsSpec<T>().withThreshold(visibilityThreshold)

    fun <T> effectsSlow(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) reducedFade() else scheme.slowEffectsSpec<T>().withThreshold(visibilityThreshold)

    /** 无障碍要求使用固定的短线性淡化，不给位移或尺寸动画附加延迟。 */
    fun <T> reducedFade(): FiniteAnimationSpec<T> =
        TweenSpec(durationMillis = ReducedMotionCrossfadeDuration, easing = LinearEasing)

    /** 登录页的 SizeTransform 参与布局测量，避免越过目标尺寸。 */
    fun <T> spatial(reduced: Boolean): FiniteAnimationSpec<T> = morph(reduced)

    fun <T> fade(reduced: Boolean): FiniteAnimationSpec<T> = effectsDefault(reduced)

    fun <T> emphasized(reduced: Boolean): FiniteAnimationSpec<T> = morph(reduced)

    /** 尺寸使用 Effects 保持布局稳定，减少动态时则立即落位。 */
    fun <T> morph(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        if (reduced) snap() else scheme.defaultEffectsSpec<T>().withThreshold(visibilityThreshold)

    fun <T> disclosureSize(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        morph(reduced, visibilityThreshold)

    fun disclosureRevealProgress(reduced: Boolean): FiniteAnimationSpec<Float> =
        disclosureSize(reduced, DisclosureRevealVisibilityThreshold)

    fun <T> disclosureFade(reduced: Boolean): FiniteAnimationSpec<T> = effectsDefault(reduced)

    fun disclosureChevron(reduced: Boolean): FiniteAnimationSpec<Float> = spatialFast(reduced)

    fun <T> snappy(reduced: Boolean): FiniteAnimationSpec<T> = spatialFast(reduced)

    fun <T> entrance(reduced: Boolean): FiniteAnimationSpec<T> = spatialDefault(reduced)

    fun <T> expand(reduced: Boolean): FiniteAnimationSpec<T> =
        if (reduced) snap() else scheme.slowEffectsSpec()

    fun <T> collapse(reduced: Boolean): FiniteAnimationSpec<T> = morph(reduced)

    fun <T> press(reduced: Boolean, visibilityThreshold: T? = null): FiniteAnimationSpec<T> =
        spatialFast(reduced, visibilityThreshold = visibilityThreshold)

    /** 先限制索引再相乘，避免超长列表的延迟溢出。 */
    fun staggerDelayMillis(index: Int, reduced: Boolean): Int =
        if (reduced) 0 else index.coerceIn(0, StaggerMax / StaggerStep) * StaggerStep

    /** 抽屉行按顺序淡入，减少动态时取消错峰。 */
    fun <T> staggerEnter(index: Int, reduced: Boolean): FiniteAnimationSpec<T> {
        if (reduced) return reducedFade()
        val delayMillis = staggerDelayMillis(index, reduced)
        val spec = scheme.defaultEffectsSpec<T>()
        return if (delayMillis == 0) spec else DelayedEffects(spec, delayMillis * 1_000_000L)
    }

    fun rubberband(overshoot: Float, dimension: Float, constant: Float = 0.55f): Float {
        if (dimension <= 0f) return 0f
        return (overshoot * dimension * constant) / (dimension + constant * abs(overshoot))
    }

    fun project(initialVelocityPxPerSec: Float, decelerationRate: Float = 0.998f): Float =
        (initialVelocityPxPerSec / 1000f) * decelerationRate / (1f - decelerationRate)
}

/** 仅平移抽屉行的播放起点，值、速度和收敛时间仍由官方 Effects 计算。 */
private data class DelayedEffects<T>(
    val spec: FiniteAnimationSpec<T>,
    val delayNanos: Long,
) : FiniteAnimationSpec<T> {
    override fun <V : AnimationVector> vectorize(converter: TwoWayConverter<T, V>): VectorizedFiniteAnimationSpec<V> {
        val effects = spec.vectorize(converter)
        return object : VectorizedFiniteAnimationSpec<V> by effects {
            override fun getDurationNanos(initialValue: V, targetValue: V, initialVelocity: V): Long =
                delayNanos + effects.getDurationNanos(initialValue, targetValue, initialVelocity)

            override fun getValueFromNanos(playTimeNanos: Long, initialValue: V, targetValue: V, initialVelocity: V): V =
                if (playTimeNanos < delayNanos) initialValue else
                    effects.getValueFromNanos(playTimeNanos - delayNanos, initialValue, targetValue, initialVelocity)

            override fun getVelocityFromNanos(playTimeNanos: Long, initialValue: V, targetValue: V, initialVelocity: V): V =
                if (playTimeNanos < delayNanos) initialVelocity else
                    effects.getVelocityFromNanos(playTimeNanos - delayNanos, initialValue, targetValue, initialVelocity)
        }
    }
}
