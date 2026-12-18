package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantSessionLayoutTest : AssistantSessionRootCases() {
    @Test
    fun measuredHeightIsReportedToTheHost() {
        val heights = mutableListOf<Int>()
        render(heights = heights)

        compose.waitForIdle()

        assertTrue("根节点应当回传一次测量高度", heights.isNotEmpty())
        assertTrue("窗口高度必须是正数，实际 $heights", heights.last() > 0)
    }

    @Test
    fun expandingTheConversationReportsANewTallerHeight() {
        val heights = mutableListOf<Int>()
        val controller = render(heights = heights)
        compose.waitForIdle()
        val compactHeight = heights.last()

        compose.runOnIdle {
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
        }
        compose.waitForIdle()
        val expandedHeight = heights.last()

        // 展开后窗口必须变高：会话框出现，窗口高度跟随测量而不是停在输入栏高度。
        assertTrue(
            "展开后高度应大于紧凑态，compact=$compactHeight expanded=$expandedHeight",
            expandedHeight > compactHeight,
        )
    }

    @Test
    fun composerTracksEachImeHeightOnceAndReturnsToTheNavigationBar() {
        val window = KeyboardWindow()
        window.mount()
        with(window) {
            checkImeTravel(checkMeasuredHeight = true)
            val compactBottomWithoutIme = inputBottomPx()
            compose.runOnIdle { controller.dispatch(AssistantUiEvent.SendRequested(accepted = true)) }
            checkImeTravel()
            compose.runOnIdle { frozen = true }
            checkImeTravel()
            // 键盘仍显示时退出全屏，普通会话立即按当前键盘高度贴底。
            val imeBottomPx = 480
            dispatchIme(imeBottomPx)
            compose.runOnIdle {
                frozen = false
                controller.dispatch(AssistantUiEvent.SessionShown)
            }
            assertEquals(compactBottomWithoutIme - (imeBottomPx - navigationBarPx), inputBottomPx(), 1f)
        }
    }

    private inner class KeyboardWindow {
        lateinit var hostView: View
        var measuredHeight = 0
        val controller = AssistantSessionUiController()
        val screenshot = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val previews = AssistantLocalPreviews()
        var frozen by mutableStateOf(false)
        val navigationBarPx = 24

        fun mount() {
            compose.setContent {
                hostView = LocalView.current
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        if (frozen) {
                            AssistantFrozenSelectionScene(
                                screenshot = screenshot,
                                previews = previews,
                                draft = "",
                                onDraftChange = {},
                                enabled = true,
                                isGenerating = false,
                                isStopping = false,
                                hasUnknownOutcome = false,
                                onSend = { true },
                                onStop = {},
                                controller = controller,
                            )
                        } else {
                            AssistantSessionRoot(
                                draft = "",
                                onDraftChange = {},
                                enabled = true,
                                isGenerating = false,
                                isStopping = false,
                                hasUnknownOutcome = false,
                                onSend = { true },
                                onStop = {},
                                onExit = {},
                                modifier = Modifier.align(Alignment.BottomCenter),
                                controller = controller,
                                onContentHeightChanged = { measuredHeight = it },
                            )
                        }
                    }
                }
            }
        }

        fun dispatchIme(imeBottomPx: Int) {
            compose.runOnUiThread {
                hostView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, navigationBarPx))
                        .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, imeBottomPx))
                        .setVisible(WindowInsets.Type.ime(), imeBottomPx > 0)
                        .build(),
                )
            }
            compose.waitForIdle()
        }
        fun inputBottomPx(): Float = with(compose.density) {
            compose.onNodeWithTag(AssistantCompactBarTags.INPUT).getUnclippedBoundsInRoot().bottom.toPx()
        }

        // 较高键盘、换成较矮键盘、关闭后再次打开。紧凑态的测量高度也只计入一次留白。
        fun checkImeTravel(checkMeasuredHeight: Boolean = false) {
            dispatchIme(0)
            val bottomWithoutIme = inputBottomPx()
            val heightWithoutIme = measuredHeight
            for (imeBottomPx in listOf(540, 320, 0, 480, 0)) {
                dispatchIme(imeBottomPx)
                val expectedLiftPx = (imeBottomPx - navigationBarPx).coerceAtLeast(0)
                assertEquals(expectedLiftPx.toFloat(), bottomWithoutIme - inputBottomPx(), 1f)
                if (checkMeasuredHeight) assertEquals(heightWithoutIme + expectedLiftPx, measuredHeight)
            }
        }
    }

    @Test
    fun heightIsReportedForEveryMeasurementNotOnlyTheFirst() {
        val heights = mutableListOf<Int>()
        var draft by mutableStateOf("")
        val controller = AssistantSessionUiController()
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Box(Modifier.size(360.dp, 640.dp)) {
                        AssistantSessionRoot(
                            draft = draft,
                            onDraftChange = {},
                            enabled = true,
                            isGenerating = false,
                            isStopping = false,
                            hasUnknownOutcome = false,
                            onSend = { true },
                            onStop = {},
                            onExit = {},
                            controller = controller,
                            onContentHeightChanged = { heights += it },
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        val first = heights.size

        // 输入栏随草稿增高：这一步会重新测量，高度必须再次回传，而不是只在首帧上报。
        compose.runOnIdle { draft = List(4) { "第${it + 1}行" }.joinToString("\n") }
        compose.waitForIdle()

        assertTrue("首次测量应当上报", first > 0)
        assertTrue("后续测量也应当上报，实际次数 ${heights.size}（首次 $first）", heights.size > first)
    }

    @Test
    fun `浮窗展开后历史过程卡静态呈现且新实时过程卡逐帧展开`() {
        val panel = ProcessPanel()
        panel.mount()
        val historyCard = compose.onNodeWithTag("turn-process-summary:a-turn")
        historyCard.assertIsDisplayed()
        compose.onNodeWithText("[grep_code]").assertDoesNotExist()
        val historyHeight = historyCard.fetchSemanticsNode().boundsInRoot.height

        compose.mainClock.autoAdvance = false
        panel.appendLiveTool()
        val liveCardTag = "turn-process-summary:live-turn"
        // 每帧重新查询卡片。首次查询可能早于新卡片挂载，查询对象会保留首次匹配的节点。
        val heights = List(16) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            assertEquals(historyHeight, historyCard.fetchSemanticsNode().boundsInRoot.height, 1f)
            compose.onAllNodesWithTag(liveCardTag).fetchSemanticsNodes().singleOrNull()?.boundsInRoot?.height ?: 0f
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val liveCard = compose.onNodeWithTag(liveCardTag)
        liveCard.assertIsDisplayed()
        val fullHeight = liveCard.fetchSemanticsNode().boundsInRoot.height
        val intermediateHeights = heights.filter { it > 0f && it < fullHeight }.distinct()
        assertTrue("实时过程卡应逐帧展开，逐帧高度=$heights，最终高度=$fullHeight", intermediateHeights.size > 1)

        compose.onNodeWithText("[read_file]").assertDoesNotExist()
        liveCard.performClick()
        compose.onNodeWithText("bar.kt").assertDoesNotExist()
        compose.onNodeWithText("[read_file]").performClick()
        compose.onNodeWithText("bar.kt").assertIsDisplayed()
    }

    private inner class ProcessPanel {
        val historyStep = NativeExecutionStep("s-hist-root", "ev-h", "grep_code", "foo", "hit", NativeExecutionStatus.COMPLETED, 1L)
        val liveStep = NativeExecutionStep("s-live-root", "ev-l", "read_file", "bar.kt", null, NativeExecutionStatus.RUNNING, 1L)
        var timeline by mutableStateOf(
            listOf(
                TimelineEntry(
                    key = "a-turn",
                    sender = "assistant",
                    text = "",
                    isUser = false,
                    timestamp = 2L,
                    pendingAcceptance = false,
                    batchGroupId = null,
                    generationId = "g-turn",
                    executionSteps = listOf(historyStep),
                    presentation = StreamPresentationMetadata(
                        origin = StreamPresentationOrigin.SNAPSHOT,
                        revision = 1L,
                        toolOrigins = mapOf(historyStep.stepId to StreamPresentationOrigin.SNAPSHOT),
                    ),
                ),
            ),
        )
        var generation by mutableStateOf(GenerationState.IDLE)
        val controller = AssistantSessionUiController()

        fun mount() {
            compose.setContent {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                    MaterialTheme {
                        Box(Modifier.size(360.dp, 640.dp)) {
                            AssistantSessionRoot(
                                draft = "",
                                onDraftChange = {},
                                enabled = true,
                                isGenerating = generation == GenerationState.RUNNING,
                                isStopping = false,
                                hasUnknownOutcome = false,
                                onSend = { true },
                                onStop = {},
                                onExit = {},
                                timeline = timeline,
                                threadId = "assistant-thread-reveal",
                                generation = generation,
                                controller = controller,
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
            }
            compose.waitForIdle()
        }

        fun appendLiveTool() {
            compose.runOnIdle {
                timeline += timeline.single().copy(
                    key = "live-turn",
                    timestamp = 3L,
                    isStreaming = true,
                    generationId = "g-live",
                    executionGenerationState = GenerationState.RUNNING,
                    executionSteps = listOf(liveStep),
                    presentation = StreamPresentationMetadata(
                        origin = StreamPresentationOrigin.LIVE,
                        revision = 1L,
                        toolOrigins = mapOf(liveStep.stepId to StreamPresentationOrigin.LIVE),
                    ),
                )
                generation = GenerationState.RUNNING
            }
        }
    }
}
