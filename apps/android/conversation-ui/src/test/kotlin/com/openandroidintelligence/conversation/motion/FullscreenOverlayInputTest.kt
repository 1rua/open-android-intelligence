package com.openandroidintelligence.conversation.motion

import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onParent
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.runtime.Composable

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FullscreenOverlayInputTest : SharedTransitionsAndPredictiveBackFixture() {
    @Test
    fun fullscreenOverlayConsumesBackgroundPointerReboundsBlockedCommitAndHonorsNullTagAndBridgeReduced() {
        val scene = BlockedOverlay().apply { mount() }
        assertTrue(compose.onAllNodesWithTag("phone-fullscreen-settings-container").fetchSemanticsNodes().isEmpty())

        // 1. 验证覆盖层空白区彻底拦截触摸事件，不穿透到底层背景点击事件
        compose.onNodeWithTag("overlay-blank-surface").performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals("覆盖层未消费区域必须拦截点穿事件", 0, scene.backgroundClicks)

        // 2. 验证宿主未改变 overlayOpen 时，提交手势经过 3 帧窗口后仍能平滑回弹至全开态
        compose.runOnIdle {
            scene.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            scene.dispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 100f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals(0.5f, scene.capturedController.openProgress.value, 0.02f)
        compose.runOnIdle { scene.dispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(1, scene.dismissAttempts)
        assertEquals(1f, scene.capturedController.openProgress.value, 0.001f)
        assertEquals(0f, compose.onNodeWithTag("overlay-blank-surface").fetchSemanticsNode().positionInRoot.x, 0.5f)

        // 3. 验证显式向 Bridge 传入 reduced = true 时，即使外层政策为 false 也不发生拖动位移
        compose.runOnIdle { scene.bridgeReduced = true }
        compose.waitForIdle()
        compose.runOnIdle {
            scene.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            scene.dispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 100f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals(1f, scene.capturedController.openProgress.value, 0.001f)
        assertEquals(0f, compose.onNodeWithTag("overlay-blank-surface").fetchSemanticsNode().positionInRoot.x, 0.5f)
    }

    private inner class BlockedOverlay {
        var backgroundClicks = 0
        var dismissAttempts = 0
        var bridgeReduced by mutableStateOf(false)
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var capturedController: PredictiveOverlayBackController

        fun mount() {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                OpenAndroidIntelligenceTheme(reduceMotion = false) {
                    Box(Modifier.size(240.dp)) {
                        val controller = rememberPredictiveOverlayBackController(
                            overlayOpen = true,
                            enabled = false,
                            reduced = false,
                            onDismiss = {},
                            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        )
                        capturedController = controller
                        // 未传 overlayTestTag 时默认值为 null，不自动挂接默认 tag
                        FullscreenPredictiveSlideOverlay(
                            controller = controller,
                            reduced = false,
                            modifier = Modifier.fillMaxSize(),
                            backgroundContent = {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .clickable { backgroundClicks++ },
                                ) {
                                    Text("BgButton")
                                }
                            },
                            overlayContent = {
                                PredictiveBackOverlayBridge(
                                    controller = controller,
                                    enabled = true,
                                    onDismiss = { dismissAttempts++ },
                                    reduced = bridgeReduced,
                                    sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                                )
                                Box(Modifier.fillMaxSize().testTag("overlay-blank-surface")) {
                                    Text("OverlayContent")
                                }
                            },
                        )
                    }
                }
            }
            compose.waitForIdle()
        }
    }

    @Test
    fun fullscreenOverlayAllowsInnerVerticalScrollAndJitteryClicksWithoutLeakingToBackground() {
        val scene = ScrollableOverlay().apply { mount() }

        // 1. 内层带微抖动点击应稳定触发，不受外层 pointerInput 干扰
        compose.onNodeWithTag("inner-button").performTouchInput {
            down(center)
            advanceEventTime(16)
            moveBy(Offset(2f, 2f))
            advanceEventTime(16)
            up()
        }
        compose.waitForIdle()
        assertEquals("微抖动点击应正常触发内层回调", 1, scene.innerClicks)

        // 2. 内层小步增量竖向拖动应顺畅滚动，且不穿透到底层背景
        compose.onNodeWithTag("overlay-scroll").performTouchInput {
            down(center)
            repeat(5) {
                advanceEventTime(16)
                moveBy(Offset(0f, -20f))
            }
            up()
        }
        compose.waitForIdle()
        assertTrue("内层应顺畅滚动: innerScroll=${scene.innerScrollState.value}", scene.innerScrollState.value > 0)
        assertEquals("覆盖层滚动不得穿透到底层背景", 0, scene.bgScrollState.value)

        // 3. 覆盖层空白区域点击与滑动均不得穿透到底层背景
        compose.onNodeWithTag("overlay-blank").performTouchInput { click(center) }
        compose.waitForIdle()
        assertEquals("覆盖层空白区域点击不得穿透到底层", 0, scene.bgClicks)
        assertEquals("覆盖层操作后底层滚动仍保持为 0", 0, scene.bgScrollState.value)
    }

    private inner class ScrollableOverlay {
        var bgClicks = 0
        var innerClicks = 0
        lateinit var innerScrollState: ScrollState
        lateinit var bgScrollState: ScrollState

        fun mount() {
            compose.setContent {
                OpenAndroidIntelligenceTheme(reduceMotion = false) {
                    Box(Modifier.size(240.dp)) {
                        val controller = rememberPredictiveOverlayBackController(
                            overlayOpen = true,
                            enabled = true,
                            reduced = false,
                            onDismiss = {},
                            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        )
                        FullscreenPredictiveSlideOverlay(
                            controller = controller,
                            reduced = false,
                            modifier = Modifier.fillMaxSize(),
                            backgroundContent = {
                                BackgroundRows()
                            },
                            overlayContent = {
                                OverlayRows()
                            },
                        )
                    }
                }
            }
            compose.waitForIdle()
        }

        @Composable
        private fun BackgroundRows() {
            bgScrollState = rememberScrollState()
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(bgScrollState)
                    .testTag("bg-scroll"),
            ) {
                repeat(10) { idx ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clickable { bgClicks++ },
                    ) {
                        Text("BgRow-$idx")
                    }
                }
            }
        }

        @Composable
        private fun OverlayRows() {
            innerScrollState = rememberScrollState()
            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(innerScrollState)
                    .testTag("overlay-scroll"),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clickable { innerClicks++ }
                        .testTag("inner-button"),
                ) {
                    Text("InnerButton")
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("overlay-blank"),
                ) {
                    Text("OverlayBlank")
                }
                repeat(10) { idx ->
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("InnerRow-$idx")
                    }
                }
            }
        }
    }

    @Test
    fun fullscreenOverlayIsolatesAccessibilityAndFocusWhenFullyOccluded() {
        val scene = AccessibleOverlay().apply { mount() }
        val hasInvisibleToUser = SemanticsMatcher.keyIsDefined(SemanticsProperties.InvisibleToUser)

        // 覆盖层关闭时底层可见且可获焦
        val bgWrapper = compose.onNodeWithTag("bg-a11y-root", useUnmergedTree = true).onParent()
        bgWrapper.assert(hasInvisibleToUser.not())
        compose.runOnIdle { scene.bgFocusRequester.requestFocus() }
        compose.waitForIdle()
        assertTrue(scene.bgFocused)

        // 打开覆盖层并稳定到全遮挡态：自动清除底层焦点，背景宿主节点打上 InvisibleToUser 隔离（不擦除子 testTag），且再次请求焦点被取消
        compose.runOnIdle { scene.overlayOpen = true }
        compose.waitForIdle()
        assertFalse("覆盖层全遮挡后应清除底层已持有焦点", scene.bgFocused)
        bgWrapper.assert(hasInvisibleToUser)
        compose.onNodeWithTag("bg-a11y-root", useUnmergedTree = true).assertExists()
        compose.runOnIdle { scene.bgFocusRequester.requestFocus() }
        compose.waitForIdle()
        assertFalse("覆盖层全遮挡时底层不得再次获焦", scene.bgFocused)

        val recomposeAtSettledOpen = scene.bgRecomposeCount
        // 预测性返回拖出 0.4f 露出底层：解除无障碍隐藏且底层可重新获焦，同时全程零背景重组
        compose.runOnIdle {
            scene.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            scene.dispatcher.dispatchOnBackProgressed(BackEventCompat(96f, 100f, 0.4f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals("露出底层切换隔离态期间不得触发背景重组", recomposeAtSettledOpen, scene.bgRecomposeCount)
        bgWrapper.assert(hasInvisibleToUser.not())
        compose.runOnIdle { scene.bgFocusRequester.requestFocus() }
        compose.waitForIdle()
        assertTrue("覆盖层部分拉回露出底层后应恢复底层获焦能力", scene.bgFocused)
    }

    @Test
    fun fullscreenOverlayColdMountDefersStartAndAllowsSpringOvershootBeforeSettling() {
        val scene = ColdMountOverlay(reduced = false).apply { mount() }
        val fullWidthPx = with(compose.density) { 240.dp.toPx() }
        val hasInvisibleToUser = SemanticsMatcher.keyIsDefined(SemanticsProperties.InvisibleToUser)
        val bgWrapper = compose.onNodeWithTag("bg-overshoot-root", useUnmergedTree = true).onParent()

        compose.mainClock.autoAdvance = false
        compose.runOnIdle { scene.overlayOpen = true }
        // 推进帧直到 LaunchedEffect 冷挂载覆盖层，并验证 withFrameNanos 等待首帧测量完成前 openProgress 仍保持 0f。
        var mountFrames = 0
        while (!scene.capturedController.overlayMounted && mountFrames < 4) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            mountFrames++
        }
        assertTrue("冷挂载应触发 overlayMounted=true (mountFrames=$mountFrames)", scene.capturedController.overlayMounted)
        assertEquals("冷挂载首帧应等待一帧再起跑弹簧", 0f, scene.capturedController.openProgress.value, 0.0001f)
        // 再推进一帧唤醒 withFrameNanos，弹簧从 0f 完整起跑。
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals("起跑帧起始进度仍应为 0f", 0f, scene.capturedController.openProgress.value, 0.0001f)

        var maxProgress = 0f
        var maxFgX = Float.NEGATIVE_INFINITY
        var sawOvershootWhileRunning = false
        var sawUnoccludedDuringOvershoot = false

        repeat(60) {
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(16)
            val progress = scene.capturedController.openProgress.value
            val fgX = compose.onNodeWithTag("overlay-overshoot-fg", useUnmergedTree = true)
                .fetchSemanticsNode().positionInRoot.x
            if (progress > maxProgress) maxProgress = progress
            if (fgX > maxFgX) maxFgX = fgX
            if (progress > 1.001f && scene.capturedController.openProgress.isRunning) {
                sawOvershootWhileRunning = true
                val invisible = bgWrapper.fetchSemanticsNode().config.contains(SemanticsProperties.InvisibleToUser)
                if (!invisible) sawUnoccludedDuringOvershoot = true
            }
        }

        assertTrue("MD3 Expressive 进场弹簧应自然过冲至 > 1.005f: maxProgress=$maxProgress", maxProgress > 1.005f)
        assertTrue("前景 translationX 不得截断过冲位移: maxFgX=$maxFgX, fullWidth=$fullWidthPx", maxFgX > fullWidthPx * 0.005f)
        assertTrue("过冲期间弹簧应保持运行态", sawOvershootWhileRunning)
        assertTrue("过冲期间底层背景不得提前标记为 InvisibleToUser", sawUnoccludedDuringOvershoot)

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1f, scene.capturedController.openProgress.value, 0.001f)
        assertFalse("弹簧静止后 isRunning 应为 false", scene.capturedController.openProgress.isRunning)
        assertEquals(0f, compose.onNodeWithTag("overlay-overshoot-fg", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x, 0.5f)
        bgWrapper.assert(hasInvisibleToUser)
    }

    @Test
    fun fullscreenOverlayOpenWithReducedMotionHasNoOvershootOrTranslation() {
        val scene = ColdMountOverlay(reduced = true).apply { mount() }
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { scene.overlayOpen = true }

        var maxProgress = 0f
        repeat(20) {
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(16)
            val progress = scene.capturedController.openProgress.value
            if (progress > maxProgress) maxProgress = progress
            val fgNodes = compose.onAllNodesWithTag("overlay-overshoot-fg", useUnmergedTree = true).fetchSemanticsNodes()
            if (fgNodes.isNotEmpty()) {
                assertEquals("减少动态下不得产生横向位移", 0f, fgNodes.first().positionInRoot.x, 0.5f)
            }
        }
        assertTrue("减少动态下不得过冲: maxProgress=$maxProgress", maxProgress <= 1.0f)

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1f, scene.capturedController.openProgress.value, 0.001f)
    }

    private inner class ColdMountOverlay(private val reduced: Boolean) {
        var overlayOpen by mutableStateOf(false)
        lateinit var capturedController: PredictiveOverlayBackController

        fun mount() {
            compose.setContent {
                OpenAndroidIntelligenceTheme(reduceMotion = reduced) {
                    Box(Modifier.size(240.dp)) {
                        val controller = rememberPredictiveOverlayBackController(
                            overlayOpen = overlayOpen,
                            enabled = overlayOpen,
                            reduced = reduced,
                            onDismiss = { overlayOpen = false },
                            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        )
                        capturedController = controller
                        FullscreenPredictiveSlideOverlay(
                            controller = controller,
                            reduced = reduced,
                            modifier = Modifier.fillMaxSize(),
                            backgroundContent = {
                                Box(Modifier.fillMaxSize().testTag("bg-overshoot-root")) {
                                    Text("BgOvershoot")
                                }
                            },
                            overlayContent = {
                                Box(Modifier.fillMaxSize().testTag("overlay-overshoot-fg")) {
                                    Text("FgOvershoot")
                                }
                            },
                        )
                    }
                }
            }
            compose.waitForIdle()
        }
    }

    private inner class AccessibleOverlay {
        var overlayOpen by mutableStateOf(false)
        var bgRecomposeCount = 0
        var bgFocused = false
        val bgFocusRequester = FocusRequester()
        lateinit var dispatcher: OnBackPressedDispatcher

        fun mount() {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                OpenAndroidIntelligenceTheme(reduceMotion = false) {
                    Box(Modifier.size(240.dp)) {
                        val controller = rememberPredictiveOverlayBackController(
                            overlayOpen = overlayOpen,
                            enabled = overlayOpen,
                            reduced = false,
                            onDismiss = { overlayOpen = false },
                            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        )
                        FullscreenPredictiveSlideOverlay(
                            controller = controller,
                            reduced = false,
                            modifier = Modifier.fillMaxSize(),
                            backgroundContent = {
                                SideEffect { bgRecomposeCount++ }
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .testTag("bg-a11y-root"),
                                ) {
                                    Box(
                                        Modifier
                                            .size(48.dp)
                                            .testTag("bg-focus-target")
                                            .focusRequester(bgFocusRequester)
                                            .onFocusChanged { bgFocused = it.isFocused }
                                            .focusable(),
                                    )
                                }
                            },
                            overlayContent = {
                                Box(Modifier.fillMaxSize().testTag("overlay-fg")) {
                                    Text("OverlayFg")
                                }
                            },
                        )
                    }
                }
            }
            compose.waitForIdle()
        }
    }
}
