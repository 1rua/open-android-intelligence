package com.openandroidintelligence.conversation.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HorizontalDisclosureRevealTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun horizontalDisclosureRevealAnimatesLeftToRightWithoutReflowAndMirrorsInRtl() {
        val backdrop = Color(0xFFFF0000)
        val cardColor = Color(0xFF0000FF)
        lateinit var rootView: View
        var childRecompositions = 0

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    rootView = LocalView.current
                    Box(Modifier.size(width = 200.dp, height = 48.dp).background(backdrop).testTag("reveal-host-ltr")) {
                        HorizontalDisclosureReveal(
                            animateEntrance = true,
                            cornerRadius = 0.dp,
                            modifier = Modifier.size(width = 200.dp, height = 48.dp).testTag("reveal-ltr"),
                        ) {
                            SideEffect { childRecompositions++ }
                            Box(Modifier.size(width = 200.dp, height = 48.dp).background(cardColor))
                        }
                    }
                }
            }
        }
        // 推进 4 帧（前 2 帧完成首组合与启动时间戳登记，后 2 帧推进约 32ms，弹簧处于 ~21%-36% 展开区间）：
        // 左侧已显现卡片色，右侧尚未揭示仍透出红色底板，且首帧测量宽度稳定
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val earlyBounds = compose.onNodeWithTag("reveal-ltr").fetchSemanticsNode().boundsInRoot
        val expectedWidthPx = with(compose.density) { 200.dp.toPx() }
        assertEquals("水平揭示首帧测量宽度必须稳定，避免内部文本重排", expectedWidthPx, earlyBounds.width, 1f)
        val earlyMap = captureBitmap("reveal-host-ltr", rootView)
        val leftPixel = earlyMap[(earlyMap.width * 0.1f).toInt(), earlyMap.height / 2]
        val rightPixel = earlyMap[(earlyMap.width * 0.9f).toInt(), earlyMap.height / 2]
        assertTrue("LTR 早段左侧应已显露出蓝色卡片: left=$leftPixel", leftPixel.blue > 0.25f)
        assertTrue("LTR 早段右侧应仍被裁切保留红色底板: right=$rightPixel", rightPixel.red > 0.95f && rightPixel.blue < 0.05f)
        val recompositionsBeforeSettle = childRecompositions

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("水平揭示逐帧仅在绘制层生效，不得触发子树重组", recompositionsBeforeSettle, childRecompositions)
        val settledMap = captureBitmap("reveal-host-ltr", rootView)
        assertColor("LTR 收敛后右侧应完全显现", cardColor, settledMap[(settledMap.width * 0.9f).toInt(), settledMap.height / 2])
    }

    @Test
    fun horizontalDisclosureRevealMirrorsRightToLeftInRtlLayout() {
        val backdrop = Color(0xFFFF0000)
        val cardColor = Color(0xFF0000FF)
        lateinit var rootView: View

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(
                LocalMotionPolicy provides MotionPolicy(reduceMotion = false),
                LocalLayoutDirection provides LayoutDirection.Rtl,
            ) {
                MaterialTheme {
                    rootView = LocalView.current
                    Box(Modifier.size(width = 200.dp, height = 48.dp).background(backdrop).testTag("reveal-host-rtl")) {
                        HorizontalDisclosureReveal(
                            animateEntrance = true,
                            cornerRadius = 0.dp,
                            modifier = Modifier.size(width = 200.dp, height = 48.dp),
                        ) {
                            Box(Modifier.size(width = 200.dp, height = 48.dp).background(cardColor))
                        }
                    }
                }
            }
        }
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val earlyMap = captureBitmap("reveal-host-rtl", rootView)
        val leftPixel = earlyMap[(earlyMap.width * 0.1f).toInt(), earlyMap.height / 2]
        val rightPixel = earlyMap[(earlyMap.width * 0.9f).toInt(), earlyMap.height / 2]
        assertTrue("RTL 早段右侧应先显露蓝色卡片: right=$rightPixel", rightPixel.blue > 0.25f)
        assertTrue("RTL 早段左侧应仍被裁切保留红色底板: left=$leftPixel", leftPixel.red > 0.95f && leftPixel.blue < 0.05f)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    @Test
    fun horizontalDisclosureRevealDegradesToNoDisplacementFadeInReduceMotionAndSkipsWhenDisabled() {
        val backdrop = Color(0xFFFF0000)
        val cardColor = Color(0xFF0000FF)
        lateinit var rootView: View

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    rootView = LocalView.current
                    Column {
                        RevealSample("reveal-reduced-host", true, backdrop, cardColor)
                        RevealSample("reveal-disabled-host", false, backdrop, cardColor)
                    }
                }
            }
        }
        // 首帧未推进前，animateEntrance=false 必须已完整不透明呈现
        val disabledMap = captureBitmap("reveal-disabled-host", rootView)
        assertColor("animateEntrance=false 左侧应立即完整呈现", cardColor, disabledMap[(disabledMap.width * 0.1f).toInt(), disabledMap.height / 2])
        assertColor("animateEntrance=false 右侧应立即完整呈现", cardColor, disabledMap[(disabledMap.width * 0.9f).toInt(), disabledMap.height / 2])

        // 推进 5 帧（~80ms，150ms 线性淡化中段）：减少动态模式下左右两侧透明度一致，无任何水平裁切
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val midReducedMap = captureBitmap("reveal-reduced-host", rootView)
        val midLeft = midReducedMap[(midReducedMap.width * 0.1f).toInt(), midReducedMap.height / 2]
        val midRight = midReducedMap[(midReducedMap.width * 0.9f).toInt(), midReducedMap.height / 2]
        assertTrue("减少动态中段左侧应处于线性半透明淡入: $midLeft", midLeft.blue in 0.15f..0.85f)
        assertTrue("减少动态中段右侧应处于线性半透明淡入: $midRight", midRight.blue in 0.15f..0.85f)
        assertEquals("减少动态模式下左右两端不得存在水平裁切差值", midLeft.blue, midRight.blue, 0.03f)

        // 推进超过 150ms 后完整收敛为卡片色
        compose.mainClock.advanceTimeBy(120)
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val endReducedMap = captureBitmap("reveal-reduced-host", rootView)
        assertColor("减少动态 150ms 后应完全淡入", cardColor, endReducedMap[(endReducedMap.width * 0.9f).toInt(), endReducedMap.height / 2])
        compose.mainClock.autoAdvance = true
    }

    @androidx.compose.runtime.Composable
    private fun RevealSample(tag: String, enabled: Boolean, backdrop: Color, cardColor: Color) {
        val size = Modifier.size(width = 200.dp, height = 48.dp)
        Box(size.background(backdrop).testTag(tag)) {
            HorizontalDisclosureReveal(animateEntrance = enabled, cornerRadius = 0.dp, modifier = size) {
                Box(size.background(cardColor))
            }
        }
    }

    private fun captureBitmap(tag: String, rootView: View): PixelMap {
        val bounds = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        return compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(
                bounds.width.toInt().coerceAtLeast(1),
                bounds.height.toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            rootView.draw(canvas)
            bitmap.asImageBitmap()
        }.toPixelMap()
    }

    private fun assertColor(message: String, expected: Color, actual: Color) {
        assertEquals(message, expected.red, actual.red, 0.03f)
        assertEquals(message, expected.green, actual.green, 0.03f)
        assertEquals(message, expected.blue, actual.blue, 0.03f)
    }
}
