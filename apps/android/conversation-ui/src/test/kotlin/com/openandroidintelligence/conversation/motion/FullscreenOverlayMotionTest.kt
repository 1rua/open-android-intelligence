package com.openandroidintelligence.conversation.motion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.resume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FullscreenOverlayMotionTest : SharedTransitionsAndPredictiveBackFixture() {
    @Test
    fun fullscreenPredictiveSlideOverlayTracksParallaxZeroRecompositionAndCommitsWithoutBounceBack() {
        val overlay = SlideOverlay().apply { mount() }
        compose.waitForIdle()
        val fullWidthPx = with(compose.density) { 240.dp.toPx() }
        val initBgRecompose = overlay.bgRecomposeCount
        val initFgRecompose = overlay.fgRecomposeCount

        // 左边缘起滑推进至 0.5f：前景右移约 +0.5w，背景向左做 28% 视差与缩放，且全程零重组
        compose.runOnIdle {
            overlay.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            overlay.dispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 100f, 0.5f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()

        val fgDraggedX = compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x
        val bgDraggedX = compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x
        assertEquals(fullWidthPx * 0.5f, fgDraggedX, 2f)
        assertTrue("左边缘拖拽时背景应向左视差退后: bgX=$bgDraggedX", bgDraggedX < -fullWidthPx * 0.05f)
        assertEquals("拖拽期间背景不得重组", initBgRecompose, overlay.bgRecomposeCount)
        assertEquals("拖拽期间前景不得重组", initFgRecompose, overlay.fgRecomposeCount)

        // 松手提交返回：必须在松手位置继续滑出，绝不弹回 x = 0
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { overlay.dispatcher.onBackPressed() }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(16)
        compose.waitForIdle()
        val afterCommitX = compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x
        assertTrue(
            "提交返回后前景必须继续从拖出位置滑出而非弹回原点: dragged=$fgDraggedX, afterCommit=$afterCommitX",
            afterCommitX >= fgDraggedX - 1f && afterCommitX > fullWidthPx * 0.45f,
        )

        // 退出动画完成后彻底卸载覆盖层，背景复原到原点
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(1, overlay.dismissCalls)
        assertTrue(
            compose.onAllNodesWithTag("phone-fullscreen-settings-container").fetchSemanticsNodes().isEmpty(),
        )
        assertEquals(0f, compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x, 0.5f)
    }

    private inner class SlideOverlay(private val closeOnDismiss: Boolean = true, private val reduced: Boolean = false) {
        var overlayOpen by mutableStateOf(true)
        var dismissCalls = 0
        var bgRecomposeCount = 0
        var fgRecomposeCount = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var capturedController: PredictiveOverlayBackController

        fun mount() {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                OpenAndroidIntelligenceTheme(reduceMotion = reduced) {
                    Box(Modifier.size(240.dp)) {
                        val controller = rememberPredictiveOverlayBackController(
                            overlayOpen = overlayOpen,
                            enabled = overlayOpen,
                            reduced = reduced,
                            onDismiss = {
                                dismissCalls++
                                if (closeOnDismiss) overlayOpen = false
                            },
                            sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                        )
                        capturedController = controller
                        FullscreenPredictiveSlideOverlay(
                            controller = controller,
                            reduced = reduced,
                            modifier = Modifier.fillMaxSize(),
                            overlayTestTag = "phone-fullscreen-settings-container",
                            backgroundContent = {
                                SideEffect { bgRecomposeCount++ }
                                Box(Modifier.fillMaxSize().testTag("overlay-background")) {
                                    Text("OverlayBg")
                                }
                            },
                            overlayContent = {
                                SideEffect { fgRecomposeCount++ }
                                Box(Modifier.fillMaxSize().testTag("overlay-foreground")) {
                                    Text("OverlayFg")
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun fullscreenPredictiveSlideOverlayTracksRightEdgeDirectionAndReboundsOnCancel() {
        val overlay = SlideOverlay(closeOnDismiss = false).apply { mount() }
        compose.waitForIdle()
        val fullWidthPx = with(compose.density) { 240.dp.toPx() }
        val initialOpenBgX = compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x
        val initBgRecompose = overlay.bgRecomposeCount
        val initFgRecompose = overlay.fgRecomposeCount

        // 右边缘起滑推进至 0.5f：前景向左负向位移，背景向右靠近原点并保持视差区间
        compose.runOnIdle {
            overlay.dispatcher.dispatchOnBackStarted(BackEventCompat(240f, 100f, 0f, BackEventCompat.EDGE_RIGHT))
            overlay.dispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 100f, 0.5f, BackEventCompat.EDGE_RIGHT))
        }
        compose.waitForIdle()

        val fgRightDraggedX = compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x
        val bgRightDraggedX = compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x
        assertEquals(-fullWidthPx * 0.5f, fgRightDraggedX, 2f)
        assertTrue("右边缘拖拽时背景应保留在视差正偏移区 (0..$initialOpenBgX): bgX=$bgRightDraggedX", bgRightDraggedX in 1f..(initialOpenBgX - 1f))
        assertEquals(initBgRecompose, overlay.bgRecomposeCount)
        assertEquals(initFgRecompose, overlay.fgRecomposeCount)

        // 半途取消手势：临界阻尼平滑回弹复原，不触发 onDismiss 也不卸载
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { overlay.dispatcher.dispatchOnBackCancelled() }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(32)
        val midReboundX = compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x
        assertTrue(
            "取消后应处于平滑回弹中间位置 (${fgRightDraggedX}..0): actual=$midReboundX",
            midReboundX > fgRightDraggedX + 1f && midReboundX < -1f,
        )
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(0, overlay.dismissCalls)
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        assertEquals(0f, compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x, 0.5f)
        assertEquals(initialOpenBgX, compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x, 0.5f)
    }

    @Test
    fun fullscreenPredictiveSlideOverlayDegradesTo150msCrossfadeWhenReduced() {
        val overlay = SlideOverlay(reduced = true).apply { mount() }
        // 初始即处于打开态时不得在挂载首帧重复动画
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        assertEquals(1f, overlay.capturedController.openProgress.value, 0.001f)
        assertEquals(0f, compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x, 0.5f)

        // 减少动态下手势拖动不产生横向位移与背景视差
        compose.runOnIdle {
            overlay.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            overlay.dispatcher.dispatchOnBackProgressed(BackEventCompat(120f, 100f, 0.6f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        assertEquals(0f, compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x, 0.5f)
        assertEquals(0f, compose.onNodeWithTag("overlay-background").fetchSemanticsNode().positionInRoot.x, 0.5f)

        // 提交关闭：执行 150ms 线性淡出（45ms 时仍保持挂载无位移，超过 150ms 后彻底卸载）
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { overlay.dispatcher.onBackPressed() }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(45)
        compose.waitForIdle()
        assertEquals(1, overlay.dismissCalls)
        assertEquals(
            1,
            compose.onAllNodesWithTag("phone-fullscreen-settings-container").fetchSemanticsNodes().size,
        )
        assertTrue(
            "减少动态关闭中段应处于 150ms 线性淡出: ${overlay.capturedController.openProgress.value}",
            overlay.capturedController.openProgress.value in 0.05f..0.95f,
        )
        assertEquals(0f, compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x, 0.5f)

        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertTrue(
            compose.onAllNodesWithTag("phone-fullscreen-settings-container").fetchSemanticsNodes().isEmpty(),
        )

        assertReopened(overlay)
    }

    private fun assertReopened(overlay: SlideOverlay) {
        // 重新打开：走 150ms 无位移线性淡入（先让 LaunchedEffect 挂载覆盖层再推进 45ms 采样）
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { overlay.overlayOpen = true }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(45)
        compose.waitForIdle()
        assertEquals(
            1,
            compose.onAllNodesWithTag("phone-fullscreen-settings-container").fetchSemanticsNodes().size,
        )
        assertTrue(
            "减少动态打开中段应处于 150ms 线性淡入: ${overlay.capturedController.openProgress.value}",
            overlay.capturedController.openProgress.value in 0.05f..0.95f,
        )
        assertEquals(0f, compose.onNodeWithTag("overlay-foreground").fetchSemanticsNode().positionInRoot.x, 0.5f)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithTag("phone-fullscreen-settings-container").assertIsDisplayed()
        assertEquals(1f, overlay.capturedController.openProgress.value, 0.001f)
    }

    @Test
    fun fullscreenOverlaySkipsBackgroundDrawWhenFullySettledAndResumesOnDrag() {
        val scene = OverlayDrawProbe().apply { mount() }
        fun triggerDraw() {
            compose.runOnIdle {
                val bitmap = Bitmap.createBitmap(
                    scene.hostView.width.coerceAtLeast(1),
                    scene.hostView.height.coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888,
                )
                scene.hostView.draw(Canvas(bitmap))
            }
        }
        compose.waitForIdle()
        triggerDraw()
        val settledBgDraws = scene.bgDrawCount
        assertEquals("覆盖层全开遮挡时底层背景应完全跳过绘制", 0, settledBgDraws)

        // 覆盖层完全遮挡且静止时，触发前景内容更新并重绘不得连带重绘底层背景
        compose.runOnIdle { scene.overlayTick = 1 }
        compose.waitForIdle()
        triggerDraw()
        assertEquals("覆盖层全开遮挡时前景重绘不得触发底层背景绘制", settledBgDraws, scene.bgDrawCount)

        // 派发预测性返回露出底层后，底层背景立即恢复绘制
        compose.runOnIdle {
            scene.dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 100f, 0f, BackEventCompat.EDGE_LEFT))
            scene.dispatcher.dispatchOnBackProgressed(BackEventCompat(96f, 100f, 0.4f, BackEventCompat.EDGE_LEFT))
        }
        compose.waitForIdle()
        triggerDraw()
        assertTrue("预测返回露出底层后应恢复背景绘制: settled=$settledBgDraws, afterDrag=${scene.bgDrawCount}", scene.bgDrawCount > settledBgDraws)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun coldMountClosingWhileAwaitingFirstFrameResetsOverlayMounted() = runTest {
        verifyColdMountAbort(cancelInsteadOfResume = false)
        verifyColdMountAbort(cancelInsteadOfResume = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun kotlinx.coroutines.test.TestScope.verifyColdMountAbort(cancelInsteadOfResume: Boolean) {
        val controller = PredictiveOverlayBackController(initialOpen = false)
        var frameCallback: ((Long) -> Unit)? = null
        val clock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R =
                suspendCancellableCoroutine { cont ->
                    frameCallback = { nanos -> cont.resume(onFrame(nanos)) }
                }
        }
        val openJob = launch(clock) { controller.syncOpenState(open = true, reduced = false) }
        runCurrent()
        assertTrue("等待冷挂载首帧时应已挂载", controller.overlayMounted)
        assertEquals(0f, controller.openProgress.value, 0.001f)
        assertNotNull(frameCallback)

        // 首帧返回或取消前状态已翻转为关闭，模拟冷挂载首帧期间状态回退。
        controller.latestOpenState = false
        if (cancelInsteadOfResume) openJob.cancel() else frameCallback!!.invoke(16_000_000L)
        runCurrent()
        openJob.join()
        assertFalse(
            "冷挂载首帧期间提前退出且进度为 0 时必须复位 overlayMounted (cancel=$cancelInsteadOfResume)",
            controller.overlayMounted,
        )
    }

    private inner class OverlayDrawProbe {
        var bgDrawCount = 0
        var overlayTick by mutableIntStateOf(0)
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var hostView: View

        fun mount() {
            compose.setContent {
                dispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                hostView = LocalView.current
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
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .drawBehind { bgDrawCount++ },
                                ) {
                                    Text("OverlayBg")
                                }
                            },
                            overlayContent = {
                                Box(Modifier.fillMaxSize()) {
                                    Text("OverlayFg-$overlayTick")
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
