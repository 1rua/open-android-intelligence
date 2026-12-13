package com.openandroidintelligence.conversation.motion

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.material3.MotionScheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Dp
import com.openandroidintelligence.ui.design.MotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 用公开规格和逐帧结果验证设计系统的动效与无障碍行为。 */
class MotionPhysicsTest {
    @Test
    fun defaultSpatialMotionUsesMaterialExpressiveAtEachSpeed() {
        val scheme = MotionScheme.expressive()
        assertEquals(scheme.fastSpatialSpec<Float>(), MotionSpecs.spatialFast(false))
        assertEquals(scheme.defaultSpatialSpec<Float>(), MotionSpecs.spatialDefault(false))
        assertEquals(scheme.slowSpatialSpec<Float>(), MotionSpecs.spatialSlow(false))
    }

    @Test
    fun rubberbandResistsProgressivelyAndHandlesBoundaries() {
        val smallOvershoot = MotionSpecs.rubberband(100f, 1000f)
        val largeOvershoot = MotionSpecs.rubberband(500f, 1000f)
        val negativeOvershoot = MotionSpecs.rubberband(-100f, 1000f)

        assertTrue(smallOvershoot > 0f && smallOvershoot < 100f)
        assertTrue(largeOvershoot > smallOvershoot && largeOvershoot < 500f)
        assertTrue(smallOvershoot / 100f > largeOvershoot / 500f, "Resistance must increase with overshoot")
        assertEquals(-smallOvershoot, negativeOvershoot, 0.0001f)
        assertEquals(0f, MotionSpecs.rubberband(100f, 0f))
        assertEquals(0f, MotionSpecs.rubberband(100f, -10f))
    }

    @Test
    fun momentumProjectionDecaysWithLowerDecelerationRateAndScalesWithVelocity() {
        val slowVelocity = MotionSpecs.project(1000f)
        val fastVelocity = MotionSpecs.project(2000f)
        val backwardVelocity = MotionSpecs.project(-1000f)
        val higherFriction = MotionSpecs.project(1000f, decelerationRate = 0.990f)
        val lowerFriction = MotionSpecs.project(1000f, decelerationRate = 0.998f)

        assertTrue(slowVelocity > 0f)
        assertTrue(fastVelocity > slowVelocity, "Higher initial velocity must project further")
        assertTrue(backwardVelocity < 0f, "Negative velocity must project backward")
        assertEquals(0f, MotionSpecs.project(0f))
        assertTrue(higherFriction < lowerFriction, "Lower decelerationRate must decay faster and project shorter")
        assertTrue(abs(slowVelocity + backwardVelocity) < 0.0001f)
    }

    @Test
    fun motionPolicyIsReducedCoversSwitchAndDurationScale() {
        assertFalse(MotionPolicy(reduceMotion = false, durationScale = 1f).isReduced)
        assertFalse(MotionPolicy(reduceMotion = false, durationScale = 0.5f).isReduced)
        assertTrue(MotionPolicy(reduceMotion = true, durationScale = 1f).isReduced)
        assertTrue(MotionPolicy(reduceMotion = false, durationScale = 0f).isReduced)
        assertTrue(MotionPolicy(reduceMotion = false, durationScale = -0.5f).isReduced)
    }

    @Test
    fun resizingAndOpacityUseOfficialEffectsWithoutOvershoot() {
        val scheme = MotionScheme.expressive()
        assertEquals(scheme.fastEffectsSpec<Float>(), MotionSpecs.effectsFast(false))
        assertEquals(scheme.defaultEffectsSpec<Float>(), MotionSpecs.effectsDefault(false))
        assertEquals(scheme.slowEffectsSpec<Float>(), MotionSpecs.effectsSlow(false))
        assertEquals(scheme.defaultEffectsSpec<Float>(), MotionSpecs.disclosureSize(false))
        assertEquals(scheme.defaultEffectsSpec<Float>(), MotionSpecs.disclosureFade(false))
        assertEquals(scheme.slowEffectsSpec<Float>(), MotionSpecs.expand(false))
        assertEquals(scheme.defaultEffectsSpec<Float>(), MotionSpecs.collapse(false))
    }

    @Test
    fun layoutAndOpacityMoveMonotonicallyInBothDirections() {
        listOf(
            MotionSpecs.effectsFast<Float>(false),
            MotionSpecs.effectsDefault<Float>(false),
            MotionSpecs.effectsSlow<Float>(false),
            MotionSpecs.fade<Float>(false),
            MotionSpecs.emphasized<Float>(false),
            MotionSpecs.morph<Float>(false),
            MotionSpecs.expand<Float>(false),
            MotionSpecs.collapse<Float>(false),
            MotionSpecs.disclosureSize<Float>(false),
            MotionSpecs.disclosureRevealProgress(false),
            MotionSpecs.disclosureFade<Float>(false),
        ).forEach { spec ->
            val expanding = TargetBasedAnimation(spec, Float.VectorConverter, 0f, 1f)
            val collapsing = TargetBasedAnimation(spec, Float.VectorConverter, 1f, 0f)
            assertTrue(expanding.durationNanos > 0)
            var previousSize = 0f
            var previousAlpha = 1f
            for (frame in 1..100) {
                val size = expanding.getValueFromNanos(expanding.durationNanos * frame / 100)
                val alpha = collapsing.getValueFromNanos(collapsing.durationNanos * frame / 100)
                assertTrue(size in previousSize..1f)
                assertTrue(alpha in 0f..previousAlpha)
                previousSize = size
                previousAlpha = alpha
            }
            assertEquals(1f, previousSize)
            assertEquals(0f, previousAlpha)
        }
    }

    @Test
    fun explicitStandardMotionAndVisibilityThresholdsArePreserved() {
        assertEquals(MotionScheme.standard().defaultSpatialSpec<Float>(), MotionSpecs.spatialDefault(false, false))
        val fast = MotionSpecs.spatialFast(false, expressive = false, visibilityThreshold = Dp.VisibilityThreshold)
        val bounds = MotionSpecs.spatialDefault(false, visibilityThreshold = Rect.VisibilityThreshold)
        val reveal = MotionSpecs.disclosureRevealProgress(false)
        assertEquals(Dp.VisibilityThreshold, assertIs<SpringSpec<Dp>>(fast).visibilityThreshold)
        assertEquals(Rect.VisibilityThreshold, assertIs<SpringSpec<Rect>>(bounds).visibilityThreshold)
        assertEquals(0.001f, assertIs<SpringSpec<Float>>(reveal).visibilityThreshold)
        assertEquals(MotionScheme.expressive().fastSpatialSpec<Float>(), MotionSpecs.disclosureChevron(false))
    }

    @Test
    fun bothReducedMotionSourcesRemoveDisplacementAndOnlyKeepShortLinearFades() {
        listOf(MotionPolicy(reduceMotion = true), MotionPolicy(durationScale = 0f)).forEach { policy ->
            val reduced = policy.isReduced
            listOf<FiniteAnimationSpec<Float>>(
                MotionSpecs.spatialFast(reduced),
                MotionSpecs.spatialDefault(reduced),
                MotionSpecs.spatialSlow(reduced),
                MotionSpecs.modalEnter(reduced),
                MotionSpecs.modalExit(reduced),
                MotionSpecs.spatial(reduced),
                MotionSpecs.emphasized(reduced),
                MotionSpecs.morph(reduced),
                MotionSpecs.snappy(reduced),
                MotionSpecs.entrance(reduced),
                MotionSpecs.expand(reduced),
                MotionSpecs.collapse(reduced),
                MotionSpecs.press(reduced),
                MotionSpecs.disclosureSize(reduced),
                MotionSpecs.disclosureRevealProgress(reduced),
                MotionSpecs.disclosureChevron(reduced),
            ).forEach { spec ->
                val animation = TargetBasedAnimation(spec, Float.VectorConverter, 0f, 1f)
                assertEquals(0L, animation.durationNanos)
                assertEquals(1f, animation.getValueFromNanos(0L))
            }
            listOf<FiniteAnimationSpec<Float>>(
                MotionSpecs.effectsFast(reduced),
                MotionSpecs.effectsDefault(reduced),
                MotionSpecs.effectsSlow(reduced),
                MotionSpecs.fade(reduced),
                MotionSpecs.reducedFade(),
                MotionSpecs.disclosureFade(reduced),
                MotionSpecs.staggerEnter(index = 3, reduced = reduced),
            ).forEach { spec ->
                val fade = TargetBasedAnimation(spec, Float.VectorConverter, 0f, 1f)
                assertEquals(150_000_000L, fade.durationNanos)
                assertEquals(0.5f, fade.getValueFromNanos(fade.durationNanos / 2))
            }
        }
    }

    @Test
    fun staggerKeepsInitialValuesUntilTheRowStartsThenFollowsEffectsMotion() {
        val delayed = TargetBasedAnimation(MotionSpecs.staggerEnter(2, false), Float.VectorConverter, 0f, 1f)
        val effects = TargetBasedAnimation(MotionScheme.expressive().defaultEffectsSpec(), Float.VectorConverter, 0f, 1f)
        val delay = MotionSpecs.staggerDelayMillis(2, false) * 1_000_000L
        assertEquals(0f, delayed.getValueFromNanos(delay / 2))
        assertEquals(effects.durationNanos + delay, delayed.durationNanos)
        val sample = effects.durationNanos / 2
        assertEquals(effects.getValueFromNanos(sample), delayed.getValueFromNanos(delay + sample))
    }

    @Test
    fun staggerDelayRespectsBoundsAndReducedMotion() {
        assertEquals(0, MotionSpecs.staggerDelayMillis(index = -1, reduced = false))
        assertTrue(MotionSpecs.staggerDelayMillis(2, reduced = false) > MotionSpecs.staggerDelayMillis(1, reduced = false))
        assertEquals(MotionSpecs.StaggerMax, MotionSpecs.staggerDelayMillis(100, reduced = false))
        assertEquals(0, MotionSpecs.staggerDelayMillis(5, reduced = true))
    }
}
