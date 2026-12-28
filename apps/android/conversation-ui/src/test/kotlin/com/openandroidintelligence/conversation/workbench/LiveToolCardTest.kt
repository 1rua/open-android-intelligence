package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveToolCardTest : ToolCallCardFixture() {
    @Test fun `原生提问工具记录可查阅题目和选项但不能充当待答请求`() {
        val args = """{"questions":[{"question":"选哪些","options":["甲","乙"],"is_multi_select":true}]}"""
        val block = TimelineBlock.ToolCallBlock("ask_question", args)
        compose.setContent { MaterialTheme { MarkdownToolCallView(block) } }
        compose.onNodeWithText("[ask_question]").performClick()
        compose.onNodeWithText("选哪些").assertIsDisplayed()
        compose.onNodeWithText("甲").assertIsDisplayed()
        compose.onNodeWithText("乙").assertIsDisplayed()
        compose.onNodeWithText("可多选").assertIsDisplayed()
        compose.onNodeWithText("提交回答").assertDoesNotExist()
    }

    private class FakeClock(var now: Long = 0L)

    private fun nativeToolEntry(
        row: String,
        vararg steps: NativeExecutionStep,
        turn: String? = row,
        toolOrigins: Map<String, StreamPresentationOrigin> = emptyMap(),
    ) = TimelineEntry(
        key = row,
        sender = "assistant",
        text = "",
        isUser = false,
        timestamp = 1L,
        pendingAcceptance = false,
        batchGroupId = null,
        generationId = turn,
        executionSteps = steps.toList(),
        presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1L, toolOrigins),
    )

    private fun TimelineDisplayItem.toolKeys(): List<String> {
        val run = (this as TimelineDisplayItem.Execution).run
        return run.steps.filterIsInstance<ExecutionStep.ToolCall>().map { it.toolCallKey(run.segmentKey) }
    }

    @Test
    fun toolCardRevealTrackerRequiresExplicitLiveCallAndEstablishedBaseline() {
        val first = NativeExecutionStep("first", "event-1", "read_file", "{}", status = NativeExecutionStatus.RUNNING)
        val absent = first.copy(stepId = "unknown", eventId = "event-2")
        val history = first.copy(stepId = "history", eventId = "event-3")
        val fresh = first.copy(stepId = " fresh ", eventId = "event-4")
        val live = StreamPresentationOrigin.LIVE
        val snapshot = StreamPresentationOrigin.SNAPSHOT
        val firstReady = nativeToolEntry("baseline", first, toolOrigins = mapOf("first" to live))
        val model = TimelineDisplayModel()
        val tracker = ToolCardRevealTracker(clockMillis = { 0L })
        val baseline = model.build(listOf(firstReady))
        tracker.sync(baseline, ready = false)
        assertTrue(tracker.snapshotPendingKeys().isEmpty())
        tracker.sync(baseline)
        assertTrue(tracker.snapshotPendingKeys().isEmpty())

        val later = nativeToolEntry("later", absent, history, fresh, toolOrigins = mapOf("history" to snapshot, "fresh" to live))
        val items = model.build(listOf(firstReady, later))
        tracker.sync(items)
        val (unknownKey, historyKey, freshKey) = items.last().toolKeys()
        assertEquals(setOf(freshKey), tracker.snapshotPendingKeys(), "来源未知的首步也不能让过程摘要播放入场")
        assertFalse(tracker.consumeEntranceAnimation(unknownKey))
        assertFalse(tracker.consumeEntranceAnimation(historyKey))
        assertTrue(tracker.consumeEntranceAnimation(freshKey))
        assertFalse(tracker.consumeEntranceAnimation(freshKey))

        val settled = later.copy(executionSteps = listOf(absent, history, fresh.copy(status = NativeExecutionStatus.COMPLETED)))
        tracker.sync(model.build(listOf(firstReady, settled)))
        assertTrue(tracker.snapshotPendingKeys().isEmpty())
    }

    @Test
    fun toolCardKeySurvivesGenerationHandoffAndSeparatesCallsInOtherTurns() {
        val live = StreamPresentationOrigin.LIVE
        val started = NativeExecutionStep(" call ", "event-start", "bash", "pwd", status = NativeExecutionStatus.RUNNING)
        val ended = started.copy(stepId = "call", eventId = "event-done", status = NativeExecutionStatus.COMPLETED)
        listOf(null, "request:turn").forEach { provisionalTurn ->
            val model = TimelineDisplayModel()
            val tracker = ToolCardRevealTracker(clockMillis = { 0L })
            tracker.sync(emptyList())
            val sources = mapOf("call" to live)
            val provisional = nativeToolEntry("first-row", started, turn = provisionalTurn, toolOrigins = sources)
            val firstItems = model.build(listOf(provisional))
            val callKey = firstItems.single().toolKeys().single()
            tracker.sync(firstItems)
            assertTrue(tracker.consumeEntranceAnimation(callKey))

            val authority = nativeToolEntry("real-row", ended, turn = "real-turn", toolOrigins = sources)
            val upgradedItems = model.build(listOf(authority))
            tracker.sync(upgradedItems)
            assertEquals(callKey, upgradedItems.single().toolKeys().single())
            assertFalse(tracker.consumeEntranceAnimation(callKey))

            val another = nativeToolEntry("another-row", ended, turn = "another-turn", toolOrigins = sources)
            val nextItems = model.build(listOf(authority, another))
            tracker.sync(nextItems)
            val anotherKey = nextItems.last().toolKeys().single()
            assertTrue(anotherKey != callKey)
            assertTrue(tracker.consumeEntranceAnimation(anotherKey))
        }
    }

    @Test
    fun toolCardRevealTrackerExpiresPendingKeysIndependentlyWithoutExtension() {
        var nowMillis = 1_000L
        val tracker = ToolCardRevealTracker(clockMillis = { nowMillis })
        val model = TimelineDisplayModel()
        val live = StreamPresentationOrigin.LIVE
        val stepA = NativeExecutionStep("a", "event-a", "first", "one")
        val stepB = NativeExecutionStep("b", "event-b", "second", "two")
        tracker.sync(emptyList())
        tracker.sync(model.build(listOf(nativeToolEntry("same-turn", stepA, toolOrigins = mapOf("a" to live)))))

        nowMillis = 1_400L
        val items = model.build(listOf(nativeToolEntry("same-turn", stepA, stepB, toolOrigins = mapOf("a" to live, "b" to live))))
        tracker.sync(items)
        assertEquals(200L, tracker.nextExpirationDelayMillis())

        nowMillis = 1_650L
        val (keyA, keyB) = items.single().toolKeys()
        assertFalse(tracker.consumeEntranceAnimation(keyA))
        assertTrue(tracker.consumeEntranceAnimation(keyB))
    }

    @Test
    fun `仅首次出现的实时过程摘要逐帧撑开布局`() {
        val step = NativeExecutionStep("call", "event", "read_file", "{}", status = NativeExecutionStatus.COMPLETED)
        val snapshot = StreamPresentationOrigin.SNAPSHOT
        val live = StreamPresentationOrigin.LIVE
        val history = nativeToolEntry("history-process", step, toolOrigins = mapOf("call" to snapshot))
        val realtime = nativeToolEntry("live-process", step, toolOrigins = mapOf("call" to live))
        var entries by mutableStateOf(listOf(history))
        var mounted by mutableStateOf(true)
        val tracker = ToolCardRevealTracker(clockMillis = { 0L })
        val timing = ExecutionTimingStore { 0L }

        compose.mainClock.autoAdvance = false
        compose.setContent {
            val items = rememberTimelineDisplayItems(entries)
            remember(items) { tracker.sync(items) }
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Column(Modifier.width(320.dp)) {
                        if (mounted) {
                            val item = items.last()
                            key(item.key) {
                                TimelineDisplayRow(item, { _, _ -> }, timing, toolCardRevealTracker = tracker)
                            }
                        }
                        Text("下方内容", Modifier.testTag("after-process"))
                    }
                }
            }
        }

        val historyFirstTop = afterFrame()
        assertTrue(historyFirstTop > 0)
        assertEquals(historyFirstTop, settledTop(), "历史摘要首帧应有完整高度")

        compose.runOnIdle { entries += realtime }
        val frames = List(8) { afterFrame() }
        val fullTop = settledTop()
        assertTrue(frames.filter { it > 0f && it < fullTop }.distinct().size > 1,
            "实时摘要应分多帧撑开布局，逐帧=$frames，最终=$fullTop")
        compose.onNodeWithText("[read_file]").assertDoesNotExist()

        compose.runOnIdle { mounted = false }
        repeat(2) { afterFrame() }
        compose.onNodeWithTag("turn-process-summary:${realtime.key}").assertDoesNotExist()
        compose.runOnIdle { mounted = true }
        val reattached = List(3) { afterFrame() }
        assertEquals(fullTop, reattached.last(), "同一摘要重新挂载后应立即占满最终高度")
        assertTrue(reattached.drop(1).all { it == fullTop })
    }

    private fun afterFrame(): Float {
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        return compose.onNodeWithTag("after-process").fetchSemanticsNode().boundsInRoot.top
    }
    private fun settledTop(): Float {
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        return afterFrame()
    }

    @Test
    fun freshToolCardExpandsVerticallyAndRemainsClickable() {
        val block = toolCall(toolName = "read_file", command = "a.kt", output = "ok")

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme {
                    Column(Modifier.width(240.dp)) {
                        MarkdownToolCallView(block = block, revealKey = "fresh-tool-1", animateEntrance = true)
                        Text("下方内容", Modifier.testTag("after-tool"))
                    }
                }
            }
        }
        fun afterToolTop() = compose.onNodeWithTag("after-tool").fetchSemanticsNode().boundsInRoot.top
        val frames = List(8) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            afterToolTop()
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        val fullTop = afterToolTop()
        assertTrue(frames.filter { it > 0f && it < fullTop }.distinct().size > 1)

        compose.onNodeWithText("a.kt").assertDoesNotExist()
        compose.onNodeWithText("[read_file]").performClick()
        compose.onNodeWithText("a.kt").assertIsDisplayed()
    }

    @Test
    fun freshToolCardDegradesToNoDisplacementLinearFadeInReduceMotion() {
        val backdrop = Color(0xFFFF0000)
        lateinit var rootView: View
        val block = toolCall(toolName = "read_file", command = "a.kt", output = "ok")

        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = true)) {
                MaterialTheme {
                    rootView = LocalView.current
                    Box(Modifier.size(width = 240.dp, height = 56.dp).background(backdrop).testTag("tool-reveal-reduced-host")) {
                        MarkdownToolCallView(
                            block = block,
                            revealKey = "fresh-tool-reduced",
                            animateEntrance = true,
                        )
                    }
                }
            }
        }
        repeat(5) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        val bounds = compose.onNodeWithTag("tool-reveal-reduced-host").fetchSemanticsNode().boundsInRoot
        val midMap = compose.runOnIdle {
            val bitmap = Bitmap.createBitmap(bounds.width.toInt().coerceAtLeast(1), bounds.height.toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-bounds.left, -bounds.top)
            rootView.draw(canvas)
            bitmap.asImageBitmap()
        }.toPixelMap()
        // 采样上下卡片底色区（避开文字区域）验证左右两端同步半透明淡入、无水平裁切差值
        val leftBg = midMap[(midMap.width * 0.08f).toInt(), (midMap.height * 0.15f).toInt()]
        val rightBg = midMap[(midMap.width * 0.92f).toInt(), (midMap.height * 0.15f).toInt()]
        assertTrue(leftBg.red < 0.98f || leftBg.green > 0.05f || leftBg.blue > 0.05f, "减少动态中段左侧应处于半透明淡入而非纯红: left=$leftBg")
        assertTrue(rightBg.red < 0.98f || rightBg.green > 0.05f || rightBg.blue > 0.05f, "减少动态中段右侧应同样处于半透明淡入而非被水平裁切: right=$rightBg")
        assertEquals(leftBg.red, rightBg.red, 0.05f)
        assertEquals(leftBg.blue, rightBg.blue, 0.05f)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
    }

    @Test
    fun interruptedToolCallCollapsesWithWarningAndRevealsCommandOnExpand() {
        val block = toolCall(command = "sleep 999", isRunning = true)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block, isStreaming = false)
            }
        }

        compose.onNodeWithText("执行已中断 · 未返回结果", substring = true).assertIsDisplayed()
        compose.onNodeWithText("结果未知", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("执行已中断").assertIsDisplayed()
        compose.onNodeWithText("sleep 999").assertDoesNotExist()

        compose.onNodeWithText("执行已中断", substring = true).performClick()

        compose.onNodeWithText("命令").assertIsDisplayed()
        compose.onNodeWithText("sleep 999").assertIsDisplayed()
        compose.onNodeWithText("未返回结果").assertIsDisplayed()
        compose.onNodeWithText("无输出").assertDoesNotExist()
    }

    @Test
    fun failedToolCallCollapsedShowsErrorAndExpandsToErrorOutput() {
        val block = toolCall(
            command = "am start -a non.existent",
            output = "ActivityNotFoundException: 无法找到 Activity",
            isSuccess = false,
            summary = "Activity not found",
        )

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        // 失败摘要优先出现在徽标栏（规格 §4.2：状态或 summary）。
        compose.onNodeWithText("Activity not found").assertIsDisplayed()
        compose.onNodeWithContentDescription("执行失败").assertIsDisplayed()
        compose.onNodeWithText("ActivityNotFoundException", substring = true).assertDoesNotExist()

        compose.onNodeWithText("Activity not found").performClick()

        compose.onNodeWithText("错误输出").assertIsDisplayed()
        compose.onNodeWithText("ActivityNotFoundException", substring = true).assertIsDisplayed()
    }

    @Test
    fun successWithoutOutputShowsNoOutputAfterExpand() {
        val block = toolCall(output = null, summary = null)

        compose.setContent {
            MaterialTheme {
                MarkdownToolCallView(block = block)
            }
        }

        compose.onNodeWithText("执行成功").performClick()

        compose.onNodeWithText("无输出").assertIsDisplayed()
        compose.onNodeWithText("命令").assertIsDisplayed()
    }

    @Test
    fun toolCallShowsObservedDurationInSummaryBar() {
        val clock = FakeClock()
        val store = ExecutionTimingStore { clock.now }
        store.observe("a1#0", running = true)
        clock.now = 2_400L
        store.observe("a1#0", running = false)

        val block = toolCall()

        compose.setContent {
            CompositionLocalProvider(LocalExecutionTiming provides store) {
                MaterialTheme {
                    MarkdownToolCallView(block = block, timingKey = "a1#0")
                }
            }
        }

        compose.onNodeWithText("执行成功", substring = true).assertIsDisplayed()
        compose.onNodeWithText("2.4 秒", substring = true).assertIsDisplayed()
    }
}
