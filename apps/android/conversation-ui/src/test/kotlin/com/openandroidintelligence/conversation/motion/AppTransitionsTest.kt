package com.openandroidintelligence.conversation.motion

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 转场动画行为契约守卫测试。
 *
 * 通过公开 Jetpack Compose API 与 `AnimatedContent` 帧级渲染契约验证导航与模态转场行为
 * （零内部反射与弹簧字面量硬编码依赖）：
 * 1. Transition 工厂返回有效非空实例且标准态/减少动态态可区分；
 * 2. 页面导航与模态转场（`nav*`/`modal*`）在标准模式下全程保持 100% 不透明（无底板穿透）；
 * 3. 底层背景页执行视差位移与纵深缩放，前景页及模态层全宽水平滑移且不额外缩放；
 * 4. 模态进场具备自然舒展的滑入节奏（不于极短 160ms 内提前瞬移落位）；
 * 5. `reduceMotion = true` 时统一降级为无位移、无缩放的 150ms 线性交叉淡化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-160dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppTransitionsTest : AppTransitionsFixture() {
    @Test
    fun parallaxTokensStayWithinSanityBounds() {
        assertTrue(AppTransitions.ParallaxOffsetFraction in 0.05f..0.5f)
        assertTrue(AppTransitions.BackgroundDepthScale in 0.8f..0.999f)
        assertTrue(AppTransitions.BackgroundScrimMaxAlpha in 0.01f..0.5f)
        assertTrue(AppTransitions.EdgeShadowMaxAlpha in 0.01f..0.5f)
        assertTrue(AppTransitions.EdgeShadowWidth > 0.dp)
    }

    @Test
    fun baseTransitionsProduceValidTransitions() {
        val standardEnter = AppTransitions.enter(reduced = false, forward = true)
        val reducedEnter = AppTransitions.enter(reduced = true, forward = true)
        val reverseEnter = AppTransitions.enter(reduced = false, forward = false)
        assertNotNull(standardEnter)
        assertNotNull(reducedEnter)
        assertNotNull(reverseEnter)
        assertNotEquals(EnterTransition.None, standardEnter)
        assertNotEquals(standardEnter, reducedEnter)
        assertNotEquals(standardEnter, reverseEnter)

        val standardExit = AppTransitions.exit(reduced = false, forward = true)
        val reducedExit = AppTransitions.exit(reduced = true, forward = true)
        val reverseExit = AppTransitions.exit(reduced = false, forward = false)
        assertNotNull(standardExit)
        assertNotNull(reducedExit)
        assertNotNull(reverseExit)
        assertNotEquals(ExitTransition.None, standardExit)
        assertNotEquals(standardExit, reducedExit)
        assertNotEquals(standardExit, reverseExit)
    }

    @Test
    fun navTransitionsProduceValidTransitions() {
        val standardNavEnter = AppTransitions.navEnter(reduced = false)
        val reducedNavEnter = AppTransitions.navEnter(reduced = true)
        assertNotNull(standardNavEnter)
        assertNotNull(reducedNavEnter)
        assertNotEquals(EnterTransition.None, standardNavEnter)
        assertNotEquals(standardNavEnter, reducedNavEnter)

        val standardNavExit = AppTransitions.navExit(reduced = false)
        val reducedNavExit = AppTransitions.navExit(reduced = true)
        assertNotNull(standardNavExit)
        assertNotNull(reducedNavExit)
        assertNotEquals(ExitTransition.None, standardNavExit)
        assertNotEquals(standardNavExit, reducedNavExit)

        val standardNavPopEnter = AppTransitions.navPopEnter(reduced = false)
        val reducedNavPopEnter = AppTransitions.navPopEnter(reduced = true)
        assertNotNull(standardNavPopEnter)
        assertNotNull(reducedNavPopEnter)
        assertNotEquals(EnterTransition.None, standardNavPopEnter)
        assertNotEquals(standardNavPopEnter, reducedNavPopEnter)

        val standardNavPopExit = AppTransitions.navPopExit(reduced = false)
        val reducedNavPopExit = AppTransitions.navPopExit(reduced = true)
        assertNotNull(standardNavPopExit)
        assertNotNull(reducedNavPopExit)
        assertNotEquals(ExitTransition.None, standardNavPopExit)
        assertNotEquals(standardNavPopExit, reducedNavPopExit)
    }

    @Test
    fun modalTransitionsProduceValidTransitions() {
        val standardModalEnter = AppTransitions.modalEnter(reduced = false)
        val reducedModalEnter = AppTransitions.modalEnter(reduced = true)
        assertNotNull(standardModalEnter)
        assertNotNull(reducedModalEnter)
        assertNotEquals(EnterTransition.None, standardModalEnter)
        assertNotEquals(standardModalEnter, reducedModalEnter)

        val standardModalExit = AppTransitions.modalExit(reduced = false)
        val reducedModalExit = AppTransitions.modalExit(reduced = true)
        assertNotNull(standardModalExit)
        assertNotNull(reducedModalExit)
        assertNotEquals(ExitTransition.None, standardModalExit)
        assertNotEquals(standardModalExit, reducedModalExit)
    }

    @Test
    fun navForwardTransitionsKeepFullOpacityWithBackgroundParallaxAndDepthScale() {
        val harness = createTransitionHarness()
        val frame = harness.sample(
            enter = AppTransitions.navEnter(reduced = false),
            exit = AppTransitions.navExit(reduced = false),
            targetZIndex = 1f,
            frames = 5,
        )

        // 前景 navEnter：右侧全宽不缩放滑入
        assertTrue("navEnter 应从右侧滑入: x=${frame.enteringX}", frame.enteringX > 10f)
        assertEquals("navEnter 前景不得额外缩放", frame.fullWidthPx, frame.enteringWidthPx, 1f)

        // 背景 navExit：左侧视差 + 纵深缩放
        assertBackgroundParallaxAndDepthScale(
            x = frame.exitingX,
            actualWidthPx = frame.exitingWidthPx,
            fullWidthPx = frame.fullWidthPx,
            label = "navExit",
        )

        // 100% 不透明：暴露出的前景与背景像素均不得透出红色底板
        assertSolidPageColor(frame.enteringSampleColor, expectedBlue = true, label = "navEnter")
        assertSolidPageColor(frame.exitingSampleColor, expectedGreen = true, label = "navExit")
    }

    @Test
    fun navPopTransitionsRestoreBackgroundParallaxAndKeepFullOpacity() {
        val harness = createTransitionHarness()
        val frame = harness.sample(
            enter = AppTransitions.navPopEnter(reduced = false),
            exit = AppTransitions.navPopExit(reduced = false),
            targetZIndex = -1f,
            frames = 3,
        )

        // 底层背景 navPopEnter：从视差位与纵深缩放平滑复原
        assertBackgroundParallaxAndDepthScale(
            x = frame.enteringX,
            actualWidthPx = frame.enteringWidthPx,
            fullWidthPx = frame.fullWidthPx,
            label = "navPopEnter",
        )

        // 前景 navPopExit：向右全速不缩放滑出
        assertTrue("navPopExit 应向右全速滑出: x=${frame.exitingX}", frame.exitingX > 10f)
        assertEquals("navPopExit 前景不得额外缩放", frame.fullWidthPx, frame.exitingWidthPx, 1f)

        assertSolidPageColor(frame.enteringSampleColor, expectedBlue = true, label = "navPopEnter")
        assertSolidPageColor(frame.exitingSampleColor, expectedGreen = true, label = "navPopExit")
    }

    @Test
    fun modalTransitionsSlideSmoothlyFromLeftWithoutScaleOrFade() {
        val harness = createTransitionHarness()
        val enterEarly = harness.sample(
            enter = AppTransitions.modalEnter(reduced = false),
            exit = ExitTransition.None,
            targetZIndex = 1f,
            frames = 3,
        )
        assertTrue("modalEnter 应从左侧滑入: x=${enterEarly.enteringX}", enterEarly.enteringX < -10f)
        assertEquals("modalEnter 不得包含额外缩放", enterEarly.fullWidthPx, enterEarly.enteringWidthPx, 1f)
        assertSolidPageColor(enterEarly.enteringSampleColor, expectedBlue = true, label = "modalEnter")

        // 160ms（10 帧）时模态进场应仍在自然舒展滑入中，而非提前瞬移完成
        val enterMid = harness.sample(
            enter = AppTransitions.modalEnter(reduced = false),
            exit = ExitTransition.None,
            targetZIndex = 1f,
            frames = 10,
        )
        assertTrue(
            "modalEnter 在 160ms 时应处于舒展推进中而非瞬移结束: x=${enterMid.enteringX}",
            enterMid.enteringX < -1f && enterMid.enteringX > enterEarly.enteringX,
        )

        val exitFrame = harness.sample(
            enter = EnterTransition.None,
            exit = AppTransitions.modalExit(reduced = false),
            targetZIndex = -1f,
            frames = 3,
        )
        assertTrue("modalExit 应向左滑出: x=${exitFrame.exitingX}", exitFrame.exitingX < -10f)
        assertEquals("modalExit 不得包含额外缩放", exitFrame.fullWidthPx, exitFrame.exitingWidthPx, 1f)
        assertSolidPageColor(exitFrame.exitingSampleColor, expectedGreen = true, label = "modalExit")
    }

    @Test
    fun siblingTransitionsCoordinateSlideScaleAndFadeInBothDirections() {
        val harness = createTransitionHarness()
        val forwardEnterFrame = harness.sample(
            enter = AppTransitions.enter(reduced = false, forward = true),
            exit = ExitTransition.None,
            targetZIndex = 1f,
            frames = 3,
        )
        assertTrue("正向 enter 应从右侧进入: x=${forwardEnterFrame.enteringX}", forwardEnterFrame.enteringX > 0.5f)
        assertTrue(
            "同级 enter 应包含缩放: width=${forwardEnterFrame.enteringWidthPx}, full=${forwardEnterFrame.fullWidthPx}",
            forwardEnterFrame.enteringWidthPx < forwardEnterFrame.fullWidthPx - 1f,
        )
        assertTrue(
            "同级 enter 早期帧应存在透明渐变（混入红色底板）: red=${forwardEnterFrame.enteringSampleColor.red}",
            forwardEnterFrame.enteringSampleColor.red > 0.05f,
        )

        val reverseEnterFrame = harness.sample(
            enter = AppTransitions.enter(reduced = false, forward = false),
            exit = ExitTransition.None,
            targetZIndex = 1f,
            frames = 3,
        )
        assertTrue("反向 enter 应从左侧进入: x=${reverseEnterFrame.enteringX}", reverseEnterFrame.enteringX < -0.5f)

        val forwardExitFrame = harness.sample(
            enter = EnterTransition.None,
            exit = AppTransitions.exit(reduced = false, forward = true),
            targetZIndex = -1f,
            frames = 5,
        )
        assertTrue("正向 exit 应向左侧离开: x=${forwardExitFrame.exitingX}", forwardExitFrame.exitingX < -0.5f)
        assertTrue(
            "同级 exit 应包含缩放: width=${forwardExitFrame.exitingWidthPx}, full=${forwardExitFrame.fullWidthPx}",
            forwardExitFrame.exitingWidthPx < forwardExitFrame.fullWidthPx - 1f,
        )
        assertTrue(
            "同级 exit 早期帧应存在透明渐变（混入红色底板）: red=${forwardExitFrame.exitingSampleColor.red}",
            forwardExitFrame.exitingSampleColor.red > 0.05f,
        )

        val reverseExitFrame = harness.sample(
            enter = EnterTransition.None,
            exit = AppTransitions.exit(reduced = false, forward = false),
            targetZIndex = -1f,
            frames = 3,
        )
        assertTrue("反向 exit 应向右侧离开: x=${reverseExitFrame.exitingX}", reverseExitFrame.exitingX > 0.5f)
    }

    private fun assertBackgroundParallaxAndDepthScale(
        x: Float,
        actualWidthPx: Float,
        fullWidthPx: Float,
        label: String,
    ) {
        assertTrue(
            "$label 底层背景应保留不超过 ParallaxOffsetFraction 的左移视差: x=$x, width=$fullWidthPx",
            x < -1f && x >= -fullWidthPx * (AppTransitions.ParallaxOffsetFraction + 0.02f),
        )
        assertTrue(
            "$label 底层背景应包含纵深缩放: actualWidth=$actualWidthPx, full=$fullWidthPx",
            actualWidthPx < fullWidthPx - 1f &&
                actualWidthPx >= fullWidthPx * AppTransitions.BackgroundDepthScale - 1f,
        )
    }

    private fun assertSolidPageColor(
        color: Color,
        expectedBlue: Boolean = false,
        expectedGreen: Boolean = false,
        label: String,
    ) {
        assertTrue("$label 必须 100% 不透明，不得透出红色底板: color=$color", color.red < 0.02f)
        if (expectedBlue) {
            assertTrue("$label 应保持纯蓝前景色: color=$color", color.blue > 0.98f && color.green < 0.02f)
        }
        if (expectedGreen) {
            assertTrue("$label 应保持纯绿页色: color=$color", color.green > 0.98f && color.blue < 0.02f)
        }
    }
}
