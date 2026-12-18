package com.openandroidintelligence.conversation.motion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-160dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReducedMotionTransitionTest : AppTransitionsFixture() {
    @Test
    fun reducedMotionTransitionsStripSlideAndScaleAndUse150msLinearFade() {
        val reducedFadeSpec = MotionSpecs.fade<Float>(reduced = true)
        assertTrue("减少动态淡入淡出规格应为 TweenSpec", reducedFadeSpec is TweenSpec<Float>)
        val tween = reducedFadeSpec as TweenSpec<Float>
        assertEquals(MotionSpecs.ReducedMotionCrossfadeDuration, tween.durationMillis)
        assertEquals(LinearEasing, tween.easing)

        val expectedReducedEnter = fadeIn(reducedFadeSpec)
        val expectedReducedExit = fadeOut(reducedFadeSpec)

        val enterList = listOf(
            AppTransitions.enter(reduced = true),
            AppTransitions.enter(reduced = true, forward = false),
            AppTransitions.navEnter(reduced = true),
            AppTransitions.navPopEnter(reduced = true),
            AppTransitions.modalEnter(reduced = true),
        )
        val exitList = listOf(
            AppTransitions.exit(reduced = true),
            AppTransitions.exit(reduced = true, forward = false),
            AppTransitions.navExit(reduced = true),
            AppTransitions.navPopExit(reduced = true),
            AppTransitions.modalExit(reduced = true),
        )

        enterList.forEach { transition ->
            assertEquals("减少动态进入必须等价于 150ms 线性 fadeIn", expectedReducedEnter, transition)
        }
        exitList.forEach { transition ->
            assertEquals("减少动态退出必须等价于 150ms 线性 fadeOut", expectedReducedExit, transition)
        }

        verifyReducedFrames(enterList, exitList)
    }

    private fun verifyReducedFrames(enterList: List<EnterTransition>, exitList: List<ExitTransition>) {
        // 真实运行帧校验：减少动态中段无位移、无缩放，且保留交叉淡化
        val harness = createTransitionHarness()
        enterList.zip(exitList).forEach { (enter, exit) ->
            val frame = harness.sample(
                enter = enter,
                exit = exit,
                targetZIndex = 1f,
                frames = 5,
            )
            assertEquals("减少动态下 enter 不得产生位移", 0f, frame.enteringX, 0.5f)
            assertEquals("减少动态下 exit 不得产生位移", 0f, frame.exitingX, 0.5f)
            assertEquals("减少动态下 enter 不得产生缩放", frame.fullWidthPx, frame.enteringWidthPx, 0.5f)
            assertEquals("减少动态下 exit 不得产生缩放", frame.fullWidthPx, frame.exitingWidthPx, 0.5f)
            assertTrue(
                "减少动态中段应处于半透明交叉淡化而非瞬间跳变: blue=${frame.enteringSampleColor.blue}",
                frame.enteringSampleColor.blue in 0.1f..0.9f,
            )
        }
    }

    @Test
    fun disclosureTransitionsExpandVerticallyInStandardModeAndFadeWithoutDisplacementWhenReduced() {
        assertDisclosureSpecs()
        mountDisclosure()
        val fullHeightPx = with(compose.density) { 100.dp.toPx() }

        // 1. 标准模式：展开早段（约 32-48ms）高度应处于 0 与满高度之间
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { expanded = true }
        compose.waitForIdle()
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        assertTrue(
            "标准模式展开早段应处于垂直生长中: height=$containerHeightPx, full=$fullHeightPx",
            containerHeightPx in 1 until (fullHeightPx - 4f).toInt(),
        )
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(fullHeightPx, containerHeightPx.toFloat(), 1f)

        verifyReducedDisclosure(fullHeightPx)
    }

    private fun assertDisclosureSpecs() {
        val standardExpand = AppTransitions.disclosureExpandVertical(reduced = false)
        val reducedExpand = AppTransitions.disclosureExpandVertical(reduced = true)
        val standardCollapse = AppTransitions.disclosureCollapseVertical(reduced = false)
        val reducedCollapse = AppTransitions.disclosureCollapseVertical(reduced = true)

        assertNotEquals(EnterTransition.None, standardExpand)
        assertNotEquals(ExitTransition.None, standardCollapse)
        assertNotEquals(standardExpand, reducedExpand)
        assertNotEquals(standardCollapse, reducedCollapse)
        assertEquals(
            "减少动态展开必须退化为无位移 150ms 线性 fadeIn",
            fadeIn(MotionSpecs.disclosureFade(reduced = true)),
            reducedExpand,
        )
        assertEquals(
            "减少动态收起必须退化为无位移 150ms 线性 fadeOut",
            fadeOut(MotionSpecs.disclosureFade(reduced = true)),
            reducedCollapse,
        )
    }

    private var expanded by mutableStateOf(false)
    private var reducedMode by mutableStateOf(false)
    private var runEpoch by mutableIntStateOf(0)
    private var containerHeightPx = 0
    private lateinit var hostView: View

    private fun mountDisclosure() {
        compose.setContent {
            hostView = LocalView.current
            key(runEpoch) {
                Box(
                    Modifier
                        .size(width = 160.dp, height = 160.dp)
                        .background(BackdropRed)
                        .testTag("disclosure-host"),
                ) {
                    Column {
                        AnimatedVisibility(
                            visible = expanded,
                            enter = AppTransitions.disclosureExpandVertical(reducedMode),
                            exit = AppTransitions.disclosureCollapseVertical(reducedMode),
                            modifier = Modifier.onGloballyPositioned { coords ->
                                containerHeightPx = coords.size.height
                            },
                        ) {
                            Box(
                                Modifier
                                    .width(120.dp)
                                    .height(100.dp)
                                    .background(PageBlue)
                                    .testTag("disclosure-body"),
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun verifyReducedDisclosure(fullHeightPx: Float) {
        // 2. 减少动态模式：展开中段无垂直高度位移（立即满高度），仅保留线性透明度渐显
        compose.runOnIdle {
            expanded = false
            reducedMode = true
            runEpoch++
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { expanded = true }
        compose.waitForIdle()
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        assertEquals(
            "减少动态展开不得产生垂直高度位移",
            fullHeightPx,
            containerHeightPx.toFloat(),
            1f,
        )
        val hostBounds = compose.onNodeWithTag("disclosure-host").fetchSemanticsNode().boundsInRoot
        val centerPixel = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(
                ceil(hostBounds.width).toInt().coerceAtLeast(1),
                ceil(hostBounds.height).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.translate(-hostBounds.left, -hostBounds.top)
            hostView.draw(canvas)
            bitmap.asImageBitmap().toPixelMap()
        }[with(compose.density) { 60.dp.toPx() }.toInt(), with(compose.density) { 50.dp.toPx() }.toInt()]
        assertTrue(
            "减少动态中段应处于半透明线性淡入而非瞬间跳变: blue=${centerPixel.blue}",
            centerPixel.blue in 0.1f..0.9f,
        )
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }
}

abstract class AppTransitionsFixture {
    @get:Rule
    val compose = createComposeRule()

    internal data class TransitionFrameSample(
        val fullWidthPx: Float,
        val enteringX: Float,
        val enteringWidthPx: Float,
        val exitingX: Float,
        val exitingWidthPx: Float,
        val enteringSampleColor: Color,
        val exitingSampleColor: Color,
    )

    internal fun createTransitionHarness(): TransitionHarness = TransitionHarness().also { it.mount() }

    internal inner class TransitionHarness {
        private var enterState by mutableStateOf(EnterTransition.None)
        private var exitState by mutableStateOf(ExitTransition.None)
        private var targetZIndexState by mutableStateOf(0f)
        private var drawEnteringState by mutableStateOf(true)
        private var drawExitingState by mutableStateOf(true)
        private var pageState by mutableIntStateOf(0)
        private var runEpoch by mutableIntStateOf(0)
        private lateinit var hostView: View
        private val pageCoordinates = mutableMapOf<Int, LayoutCoordinates>()

        fun mount() {
            compose.setContent {
                hostView = LocalView.current
                key(runEpoch) {
                    Box(
                        Modifier
                            .size(200.dp)
                            .background(BackdropRed)
                            .testTag("transition-host"),
                    ) {
                        AnimatedContent(
                            targetState = pageState,
                            transitionSpec = {
                                (enterState togetherWith exitState).apply {
                                    targetContentZIndex = targetZIndexState
                                }
                            },
                            label = "app-transitions-contract-test",
                        ) { target ->
                            val background = when {
                                target == 0 && drawExitingState -> PageGreen
                                target == 1 && drawEnteringState -> PageBlue
                                else -> Color.Transparent
                            }
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .onGloballyPositioned { coordinates ->
                                        pageCoordinates[target] = coordinates
                                    }
                                    .background(background)
                                    .testTag("transition-page-$target"),
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
        }

        fun sample(
            enter: EnterTransition,
            exit: ExitTransition,
            targetZIndex: Float,
            frames: Int,
        ): TransitionFrameSample {
            prepare(enter, exit, targetZIndex)
            val hostBounds = compose.onNodeWithTag("transition-host").fetchSemanticsNode().boundsInRoot
            val fullWidthPx = hostBounds.width

            compose.mainClock.autoAdvance = false
            compose.runOnIdle { pageState = 1 }
            compose.waitForIdle()
            repeat(frames) {
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }

            val enteringCoords = pageCoordinates[1]?.takeIf { it.isAttached }
            val exitingCoords = pageCoordinates[0]?.takeIf { it.isAttached }
            assertNotNull("采样过渡帧时应存在进入页布局坐标 transition-page-1", enteringCoords)
            if (exit != ExitTransition.None) {
                assertNotNull("采样过渡帧时应存在退出页布局坐标 transition-page-0", exitingCoords)
            }

            val pixelMap = pixels(hostBounds)
            compose.mainClock.autoAdvance = true
            val centerY = (hostBounds.height / 2f).roundToInt().coerceIn(0, pixelMap.height - 1)
            val (enteringLeft, enteringRight) = enteringCoords!!.unclippedHorizontalSpan(hostBounds.left)
            val exitingSpan = exitingCoords?.unclippedHorizontalSpan(hostBounds.left)
            val enteringSampleX = enteringPixel(targetZIndex, exitingSpan, enteringLeft, enteringRight, fullWidthPx)
                .coerceIn(0, pixelMap.width - 1)
            val exitingSampleX = exitingPixel(targetZIndex, exitingSpan, enteringLeft, enteringRight, fullWidthPx, pixelMap.width)
                .coerceIn(0, pixelMap.width - 1)

            return TransitionFrameSample(
                fullWidthPx = fullWidthPx,
                enteringX = enteringLeft,
                enteringWidthPx = enteringRight - enteringLeft,
                exitingX = exitingSpan?.first ?: 0f,
                exitingWidthPx = exitingSpan?.let { (left, right) -> right - left } ?: fullWidthPx,
                enteringSampleColor = pixelMap[enteringSampleX, centerY],
                exitingSampleColor = pixelMap[exitingSampleX, centerY],
            )
        }

        private fun prepare(enter: EnterTransition, exit: ExitTransition, targetZIndex: Float) {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle {
                pageCoordinates.clear()
                enterState = enter
                exitState = exit
                targetZIndexState = targetZIndex
                drawEnteringState = enter != EnterTransition.None
                drawExitingState = exit != ExitTransition.None
                pageState = 0
                runEpoch++
            }
            compose.waitForIdle()
        }

        private fun pixels(hostBounds: androidx.compose.ui.geometry.Rect) = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(
                ceil(hostBounds.width).toInt().coerceAtLeast(1),
                ceil(hostBounds.height).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.translate(-hostBounds.left, -hostBounds.top)
            hostView.draw(canvas)
            bitmap.asImageBitmap().toPixelMap()
        }

        private fun enteringPixel(
            targetZIndex: Float, exitingSpan: Pair<Float, Float>?,
            enteringLeft: Float, enteringRight: Float, fullWidthPx: Float,
        ): Int {
            return if (targetZIndex < 0f && exitingSpan != null && exitingSpan.first > 4f) {
                (exitingSpan.first / 2f).roundToInt()
            } else {
                visibleMidpointX(enteringLeft, enteringRight, fullWidthPx)
            }
        }

        private fun exitingPixel(
            targetZIndex: Float, exitingSpan: Pair<Float, Float>?, enteringLeft: Float,
            enteringRight: Float, fullWidthPx: Float, pixelWidth: Int,
        ): Int {
            if (exitingSpan == null) return pixelWidth / 2
            val (exitingLeft, exitingRight) = exitingSpan
            if (targetZIndex > 0f && enteringLeft > 4f) return (enteringLeft / 2f).roundToInt()
            if (targetZIndex > 0f && enteringRight < fullWidthPx - 4f) return ((enteringRight + fullWidthPx) / 2f).roundToInt()
            // 在另一页未覆盖的位置取样，避免软件画布依赖绘制顺序。
            val exposed = targetZIndex < 0f && drawEnteringState &&
                enteringRight in exitingLeft..(exitingRight.coerceAtMost(fullWidthPx) - 4f)
            return visibleMidpointX(if (exposed) enteringRight else exitingLeft, exitingRight, fullWidthPx)
        }

        private fun visibleMidpointX(left: Float, right: Float, fullWidthPx: Float): Int {
            val visibleLeft = left.coerceAtLeast(0f)
            val visibleRight = right.coerceAtMost(fullWidthPx)
            return ((visibleLeft + visibleRight) / 2f).roundToInt()
        }

        private fun LayoutCoordinates.unclippedHorizontalSpan(hostLeft: Float): Pair<Float, Float> {
            val left = localToRoot(Offset.Zero).x - hostLeft
            val right = localToRoot(Offset(size.width.toFloat(), 0f)).x - hostLeft
            return left to right
        }
    }

    internal companion object {
        val BackdropRed = Color(0xFFFF0000)
        val PageGreen = Color(0xFF00FF00)
        val PageBlue = Color(0xFF0000FF)
    }
}
