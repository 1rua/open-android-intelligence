package com.openandroidintelligence.conversation.motion

import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.ExpandableRegion
import com.openandroidintelligence.design.components.PrimaryAction
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PredictiveBackGestureTest : SharedTransitionsAndPredictiveBackFixture() {
    @Test
    fun supportsNativePredictiveBackMatchesApi34Boundary() {
        assertFalse(supportsNativePredictiveBack(Build.VERSION_CODES.S))
        assertFalse(supportsNativePredictiveBack(Build.VERSION_CODES.TIRAMISU))
        assertTrue(supportsNativePredictiveBack(Build.VERSION_CODES.UPSIDE_DOWN_CAKE))
        assertTrue(supportsNativePredictiveBack(35))
    }

    @Test
    fun rememberPredictiveBackStateTracksEdgeDirectionReboundZeroRecompositionAndCompletion() {
        val panel = BackPanel().apply { mount("PredictivePanel", "predictive-panel") }
        val initialRecompose = panel.recomposeCount

        // 左边缘起滑应向右平移，右边缘起滑应向左平移，且不触发父组合体逐帧重组
        compose.runOnIdle {
            panel.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            panel.dispatcher.dispatchOnBackProgressed(BackEventCompat(40f, 100f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals(0.5f, panel.latestState.progress, 0.01f)
        val leftEdgeX = compose.onNodeWithTag("predictive-panel").fetchSemanticsNode().positionInRoot.x
        assertTrue("左边缘侧滑时 positionInRoot.x 应大于 0: $leftEdgeX", leftEdgeX > 0f)
        assertEquals("惰性读取进度不应触发宿主组合体重新组合", initialRecompose, panel.recomposeCount)

        // 取消后临界阻尼平滑回弹复原（全程 >= 0f），不触发 onBack
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { panel.dispatcher.dispatchOnBackCancelled() }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(32)
        assertTrue("取消后应平滑回弹而不是瞬跳: ${panel.latestState.progress}", panel.latestState.progress in 0.01f..0.49f)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(0f, panel.latestState.progress, 0.001f)
        assertEquals(0, panel.backCalls)
        assertEquals(initialRecompose, panel.recomposeCount)

        // 右边缘起滑应向左平移并支持正常完成复位
        compose.runOnIdle {
            panel.dispatcher.dispatchOnBackStarted(BackEventCompat(100f, 100f, 0f, BackEventCompat.EDGE_RIGHT))
            panel.dispatcher.dispatchOnBackProgressed(BackEventCompat(20f, 100f, 0.6f, BackEventCompat.EDGE_RIGHT))
        }
        compose.waitForIdle()
        val rightEdgeX = compose.onNodeWithTag("predictive-panel").fetchSemanticsNode().positionInRoot.x
        assertTrue("右边缘侧滑时 positionInRoot.x 应小于 0: $rightEdgeX", rightEdgeX < 0f)
        compose.runOnIdle { panel.dispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, panel.backCalls)
        assertEquals(0f, panel.latestState.progress, 0.001f)
    }

    private inner class BackPanel {
        var latestState = PredictiveBackState()
        var backCalls = 0
        var recomposeCount = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        fun mount(label: String, tag: String) {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                    val backState = rememberPredictiveBackState(
                        enabled = true,
                        onBack = { backCalls++ },
                        sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                    )
                    SideEffect { recomposeCount++ }
                    Box(
                        Modifier
                            .size(200.dp)
                            .predictiveBackSlideTransform(
                                stateProvider = {
                                    latestState = backState.value
                                    backState.value
                                },
                                reduced = false,
                            ),
                    ) {
                        Text(label, modifier = Modifier.testTag(tag))
                    }
                }
            }
            compose.waitForIdle()
        }
    }

    @Test
    fun rememberPredictiveBackStateCancelsReboundWithoutClobberingNextGesture() {
        val panel = BackPanel().apply { mount("RacePanel", "race-panel") }
        val initialRecompose = panel.recomposeCount

        compose.runOnIdle {
            panel.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            panel.dispatcher.dispatchOnBackProgressed(BackEventCompat(40f, 100f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()

        // 在第 1 次取消回弹中途（32ms）立即发起第 2 次手势推进到 0.7f
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { panel.dispatcher.dispatchOnBackCancelled() }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle {
            panel.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            panel.dispatcher.dispatchOnBackProgressed(BackEventCompat(70f, 100f, 0.7f, BackEventCompat.EDGE_LEFT))
        }
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            assertEquals("第 2 次手势进度不得被第 1 次手势取消清理覆盖", 0.7f, panel.latestState.progress, 0.01f)
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(initialRecompose, panel.recomposeCount)
    }

    @Test
    fun predictiveBackCompatHandlerReportsEdgeAndStateOnApi34() {
        var latestState = PredictiveBackState()
        var backCalls = 0
        lateinit var dispatcher: OnBackPressedDispatcher

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                PredictiveBackCompatHandler(
                    enabled = true,
                    onProgressChange = { latestState = it },
                    onBack = { backCalls++ },
                    sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                )
                Box(Modifier.size(120.dp)) { Text("CompatHandler") }
            }
        }

        compose.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_RIGHT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(40f, 100f, 0.4f, BackEventCompat.EDGE_RIGHT))
        }
        compose.waitForIdle()
        assertTrue(latestState.inProgress)
        assertEquals(0.4f, latestState.progress, 0.01f)
        assertEquals(BackEventCompat.EDGE_RIGHT, latestState.swipeEdge)

        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertFalse(latestState.inProgress)
        assertEquals(0f, latestState.progress, 0.001f)
        assertEquals(0, backCalls)

        compose.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.onBackPressed()
        }
        compose.waitForIdle()
        assertEquals(1, backCalls)
    }

    @Test
    fun predictiveBackCompatHandlerResetsProgressAfterCompletion() {
        var latestState by mutableStateOf(PredictiveBackState())
        var backCalls = 0
        lateinit var dispatcher: OnBackPressedDispatcher

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                PredictiveBackCompatHandler(
                    enabled = true,
                    onProgressChange = { latestState = it },
                    onBack = { backCalls++ },
                    sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                )
                Box(Modifier.size(120.dp)) { Text("ResetAfterComplete") }
            }
        }

        compose.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(75f, 100f, 0.75f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertTrue(latestState.inProgress)
        assertEquals(0.75f, latestState.progress, 0.01f)

        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, backCalls)
        assertFalse(latestState.inProgress)
        assertEquals(0f, latestState.progress, 0.001f)
    }

    @Test
    fun predictiveBackStaysZeroWhenDurationScaleIsZeroOnApi34() {
        var progressWhenReduced = -1f
        var reducedBackCalls = 0
        lateinit var dispatcher: OnBackPressedDispatcher

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(
                LocalMotionPolicy provides MotionPolicy(reduceMotion = false, durationScale = 0f),
            ) {
                val progress by rememberPredictiveBackProgress(
                    enabled = true,
                    onBack = { reducedBackCalls++ },
                    sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                )
                progressWhenReduced = progress
                Box(
                    Modifier
                        .size(200.dp)
                        .predictiveBackSlideTransform(progressProvider = { 0.6f }, reduced = true),
                ) {
                    Text("ReducedPanel", modifier = Modifier.testTag("reduced-panel"))
                }
            }
        }

        compose.runOnIdle {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(60f, 100f, 0.6f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals(0f, progressWhenReduced, 0.001f)
        assertEquals(0f, compose.onNodeWithTag("reduced-panel").fetchSemanticsNode().positionInRoot.x, 0.5f)
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, reducedBackCalls)
    }

    @Test
    fun predictiveBackFallsBackToLegacyBackHandlerOnApi33() {
        var legacyBackCalls = 0
        var legacyProgress = -1f
        lateinit var dispatcher: OnBackPressedDispatcher

        compose.setContent {
            dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                val progress by rememberPredictiveBackProgress(
                    enabled = true,
                    onBack = { legacyBackCalls++ },
                    sdkInt = Build.VERSION_CODES.TIRAMISU,
                )
                legacyProgress = progress
                Box(Modifier.size(120.dp)) { Text("LegacyBack") }
            }
        }
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, legacyBackCalls)
        assertEquals(0f, legacyProgress, 0.001f)
    }

    @Test
    fun slideTransformReturnsSameModifierWhenReducedAndFollowsRtlDirection() {
        val base = Modifier.padding(4.dp)
        assertSame(base, base.predictiveBackSlideTransform(progressProvider = { 0.5f }, reduced = true))
        assertNotEquals(base, base.predictiveBackSlideTransform(progressProvider = { -0.2f }, reduced = false))
        assertNotEquals(base, base.predictiveBackSlideTransform(progressProvider = { 1.5f }, reduced = false))
        assertEquals(1f, resolvePredictiveBackDirection(BackEventCompat.EDGE_LEFT, LayoutDirection.Rtl))
        assertEquals(-1f, resolvePredictiveBackDirection(BackEventCompat.EDGE_RIGHT, LayoutDirection.Ltr))
        assertEquals(1f, resolvePredictiveBackDirection(-1, LayoutDirection.Ltr))
        assertEquals(-1f, resolvePredictiveBackDirection(-1, LayoutDirection.Rtl))

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(
                    Modifier
                        .size(200.dp)
                        .predictiveBackSlideTransform(progressProvider = { 0.5f }, reduced = false)
                        .testTag("rtl-panel"),
                ) {
                    Text("RtlPanel")
                }
            }
        }
        val rtlX = compose.onNodeWithTag("rtl-panel").fetchSemanticsNode().positionInRoot.x
        assertTrue("RTL 无特定边缘时应向左负向位移: $rtlX", rtlX < 0f)
    }

    @Test
    fun expandableRegionAndPrimaryActionWorkWithMotionPolicy() {
        var expanded by mutableStateOf(false)
        var clicks = 0
        compose.setContent {
            OpenAndroidIntelligenceTheme(reduceMotion = false) {
                Column {
                    PrimaryAction(onClick = { clicks++ }, modifier = Modifier.testTag("expand-target")) {
                        Text("Trigger")
                    }
                    ExpandableRegion(expanded = expanded) {
                        Text("ExpandedBody")
                    }
                }
            }
        }
        compose.onNodeWithText("ExpandedBody").assertDoesNotExist()
        compose.onNodeWithTag("expand-target").performClick()
        assertEquals(1, clicks)
        compose.runOnIdle { expanded = true }
        compose.waitForIdle()
        compose.onNodeWithText("ExpandedBody").assertIsDisplayed()
    }

    @Test
    fun predictiveBackSlideTransformZeroRelayoutDuringDragAndZeroLayerAtRest() {
        var progress by mutableFloatStateOf(0f)
        var layoutPlacements = 0

        mountSlide({ progress }, { layoutPlacements++ })
        compose.waitForIdle()
        val fullWidthPx = with(compose.density) { 200.dp.toPx() }
        assertEquals(0f, compose.onNodeWithTag("slide-node").fetchSemanticsNode().positionInRoot.x, 0.5f)
        val settledPlacements = layoutPlacements
        val defaultScaleReduction = 0.04f

        // 0f -> 0.2f：首次进入拖动，触发图层挂载并开始位移
        compose.runOnIdle { progress = 0.2f }
        compose.waitForIdle()
        val expectedX02 = fullWidthPx * 0.2f + fullWidthPx * (0.2f * defaultScaleReduction) / 2f
        val afterFirstMoveX = compose.onNodeWithTag("slide-node").fetchSemanticsNode().positionInRoot.x
        assertEquals(expectedX02, afterFirstMoveX, 2f)
        val afterEnterDragPlacements = layoutPlacements

        // 连续推进 0.4f -> 0.7f -> 0.9f：图层开关恒为 true，子内容必须零额外重排
        listOf(0.4f, 0.7f, 0.9f).forEach { nextProgress ->
            compose.runOnIdle { progress = nextProgress }
            compose.waitForIdle()
            val expectedX = fullWidthPx * nextProgress + fullWidthPx * (nextProgress * defaultScaleReduction) / 2f
            assertEquals(
                expectedX,
                compose.onNodeWithTag("slide-node").fetchSemanticsNode().positionInRoot.x,
                2f,
            )
            assertEquals(
                "预测返回连续拖动到 $nextProgress 时子布局不应额外重排",
                afterEnterDragPlacements,
                layoutPlacements,
            )
        }
        assertTrue(settledPlacements >= 1)
    }

    private fun mountSlide(progress: () -> Float, onPlacement: () -> Unit) {
        compose.setContent {
            Box(
                Modifier
                    .size(200.dp)
                    .predictiveBackSlideTransform(progressProvider = progress, reduced = false)
                    .layout { measurable, constraints ->
                        val placeable = measurable.measure(constraints)
                        layout(placeable.width, placeable.height) {
                            onPlacement()
                            placeable.place(0, 0)
                        }
                    }
                    .testTag("slide-node"),
            ) {
                Text("SlideContent")
            }
        }
    }
}
