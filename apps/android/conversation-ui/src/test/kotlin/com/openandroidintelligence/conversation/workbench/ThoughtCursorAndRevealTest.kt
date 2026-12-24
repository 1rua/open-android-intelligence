package com.openandroidintelligence.conversation.workbench

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.MotionPolicy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThoughtCursorAndRevealTest : ThoughtStreamingUIFixture() {
    @Test
    fun t3_R5_StreamingThoughtBody_Keeps_NonEmpty_Batches_And_CursorPosition() {
        compose.mainClock.autoAdvance = false
        val scene = LiveThought()
        scene.mount()
        scene.firstBatch()
        val stateAfterFirst = requireNotNull(scene.decoration)
        assertTrue(stateAfterFirst.batches.isNotEmpty(), "渐显批次绝不可被清空")
        assertTrue(
            stateAfterFirst.presentation.sourceRevealEnd > stateAfterFirst.presentation.sourceRevealStart,
            "sourceRevealEnd 必须大于 sourceRevealStart",
        )
        assertNotNull(stateAfterFirst.cursorPosition, "排版注册后必须存在有效光标坐标")
        val firstCursorX = stateAfterFirst.cursorPosition!!.x

        scene.nextBatch()
        compose.mainClock.advanceTimeBy(33)
        compose.waitForIdle()

        assertTrue(stateAfterFirst.batches.size >= 2, "连续增量应保有 >= 2 个渐显批次")
        assertNotNull(stateAfterFirst.cursorPosition)
        assertTrue(
            stateAfterFirst.cursorPosition!!.x > firstCursorX,
            "增量推进后光标必须右移: ${stateAfterFirst.cursorPosition!!.x} > $firstCursorX",
        )
        assertNotNull(stateAfterFirst.trailOrigin, "光标推进必须激活 trailOrigin 拖尾")

        scene.finish()
        compose.mainClock.advanceTimeBy(350)
        compose.waitForIdle()

        assertFalse(stateAfterFirst.presentation.active)
        assertTrue(stateAfterFirst.batches.isEmpty(), "终态排空窗口过后渐显批次应全部过期清空")
    }

    private inner class LiveThought {
        var decoration: StreamingDecorationState? = null
        val frameState = mutableStateOf(
            StreamingPresentationFrame(
                text = "",
                active = true,
                batchId = 0L,
                start = 0,
                end = 0,
            ),
        )
        val liveState = mutableStateOf(true)
        val thoughtState = mutableStateOf("首先")

        fun mount() {
            compose.setContent {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                    MaterialTheme(colorScheme = lightColorScheme(primary = CursorColor)) {
                        StreamingThoughtBody(
                            thoughtText = thoughtState.value,
                            frame = frameState.value,
                            live = liveState.value,
                            reduceMotion = false,
                            identityKey = "compose-thought-test",
                            modifier = Modifier.width(280.dp),
                        ) { blocks, active ->
                            decoration = LocalStreamingDecoration.current
                            MarkdownDocumentView(blocks = blocks, isStreaming = active)
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
        }

        fun firstBatch() {
            // 注入第 1 批增量 "首先"（0..2）
            compose.runOnIdle {
                frameState.value = StreamingPresentationFrame(
                    text = "首先",
                    active = true,
                    batchId = 1L,
                    start = 0,
                    end = 2,
                )
            }
            compose.waitUntil(1_000) {
                compose.mainClock.advanceTimeByFrame()
                decoration?.cursorPosition != null
            }
        }

        fun nextBatch() {
            // 紧接着在 120ms 渐显窗内注入第 2 批增量，光标应右移且激活拖尾
            compose.runOnIdle {
                thoughtState.value = "首先检查网络接口并输出诊断"
                frameState.value = StreamingPresentationFrame(
                    text = "首先检查网络接口并输出诊断",
                    active = true,
                    batchId = 2L,
                    start = 2,
                    end = 13,
                )
            }
        }

        fun finish() {
            // 终态排空后，active 与 batches 归零
            compose.runOnIdle {
                liveState.value = false
                frameState.value = StreamingPresentationFrame(
                    text = "首先检查网络接口并输出诊断",
                    active = false,
                    batchId = 2L,
                    start = 13,
                    end = 13,
                )
            }
        }
    }

    @Test
    fun t3_R5_MarkdownThoughtBlockView_Pixel_Cursor_And_Prefix_Reveal() {
        compose.mainClock.autoAdvance = false
        val fullThought = "推".repeat(80)
        val card = ThoughtCard(fullThought, "thought-card-host").apply { mount() }

        val firstText = visibleCharText('推')
        assertTrue(
            firstText.length < fullThought.length,
            "思考卡首帧不能一次性弹出全部 80 字（实际: ${firstText.length}）",
        )
        assertTrue(fullThought.startsWith(firstText), "首帧可见文本必须是完整思考的严格前缀")

        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            cursorPixelCount(card.contentView, "thought-card-host") > 3
        }

        // 推进至全部排空并结束流式
        compose.runOnIdle {
            card.isStreamingState.value = false
            card.isCompleteState.value = true
        }
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        assertEquals(0, cursorPixelCount(card.contentView, "thought-card-host"))
    }

    private inner class ThoughtCard(private val fullThought: String, private val tag: String) {
        val isStreamingState = mutableStateOf(true)
        val isCompleteState = mutableStateOf(false)
        lateinit var contentView: View
        fun mount() {
            compose.setContent {
                CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                    MaterialTheme(colorScheme = lightColorScheme(primary = CursorColor)) {
                        contentView = LocalView.current
                        Box(
                            modifier = Modifier
                                .width(300.dp)
                                .testTag(tag),
                        ) {
                            MarkdownThoughtBlockView(
                                block = TimelineBlock.ThoughtBlock(
                                    thought = fullThought,
                                    isComplete = isCompleteState.value,
                                ),
                                isStreaming = isStreamingState.value,
                            )
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    @Test
    fun t3_R5_MessageTimeline_Host_Streams_Thought_Then_Reply() {
        compose.mainClock.autoAdvance = false
        val thoughtText = "推".repeat(80)
        val replyText = "回".repeat(50)
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        lateinit var contentView: View

        compose.setContent {
            CompositionLocalProvider(LocalMotionPolicy provides MotionPolicy(reduceMotion = false)) {
                MaterialTheme(colorScheme = lightColorScheme(primary = CursorColor)) {
                    contentView = LocalView.current
                    Box(
                        modifier = Modifier
                            .width(320.dp)
                            .testTag("timeline-thought-host"),
                    ) {
                        MessageTimeline(entries = entries.value)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        // 推送仅含流式思考的条目
        val streamingThoughtEntry = streamingThought(thoughtText)
        assertInitialThought(entries, streamingThoughtEntry, thoughtText, contentView)

        assertThoughtToReply(entries, streamingThoughtEntry, thoughtText, replyText, contentView)
    }

    @Test fun 思考恢复尚未追上时收到新分片仍从屏幕进度继续() {
        val key = "turn_r5:thought:0"
        val seen = "推".repeat(100)
        val full = "推".repeat(500)
        val previous = TimelineReadingPlayback(null) { _, _ -> }
        previous.prepare(listOf(streamingThought(seen)))
        previous.thoughtDrawn(key, seen)
        val entry = mutableStateOf(streamingThought(full).copy(
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, 2)))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                val current = entry.value
                val registry = rememberStreamingPresentations(listOf(current), owner = "turn_r5")
                registry.reading = previous
                MarkdownThoughtBlockView(TimelineBlock.ThoughtBlock(current.reasoning.first().text, false),
                    isStreaming = true, thoughtKey = key, presentations = registry)
            }
        }
        compose.waitUntil(3_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').length > seen.length
        }
        val before = visibleCharText('推').length
        assertTrue(before in 101 until full.length, "先展示已读前缀和一部分补文，实际 $before")
        compose.runOnIdle {
            entry.value = streamingThought(full + "推".repeat(30)).copy(
                presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 3))
        }
        compose.mainClock.advanceTimeBy(48)
        val after = visibleCharText('推').length
        assertTrue(after in (before + 1) until full.length, "不能因实时分片跳过补文，实际从 $before 到 $after")
    }

    @Test fun 仍展开的思考从后台返回只补先前看不到的部分() {
        val key = "turn_r5:thought:0"
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        val visible = mutableStateOf(true)
        val reading = TimelineReadingPlayback(null) { _, _ -> }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val current = entries.value
            val registry = rememberStreamingPresentations(current, "turn", enabled = visible.value)
            registry.reading = reading
            MaterialTheme {
                current.firstOrNull()?.let { entry ->
                    MarkdownThoughtBlockView(TimelineBlock.ThoughtBlock(entry.reasoning.first().text, false),
                        isStreaming = true, thoughtKey = key, presentations = registry)
                }
            }
        }
        compose.mainClock.advanceTimeBy(32)
        fun accept(count: Int) {
            val row = streamingThought("推".repeat(count))
            entries.value = reading.prepare(listOf(row))
        }
        compose.runOnIdle { accept(150) }
        compose.waitUntil(3_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').length in 10..149
        }
        val seen = visibleCharText('推').length
        compose.runOnIdle { visible.value = false }
        compose.mainClock.advanceTimeBy(64)
        compose.runOnIdle { accept(500) }
        compose.mainClock.advanceTimeBy(320)
        compose.runOnIdle { visible.value = true }
        val lengths = List(14) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').length
        }
        assertTrue(lengths.first() >= seen && lengths.zipWithNext().all { (a, b) -> a <= b } &&
            lengths.any { it in (seen + 1) until 500 }, "恢复前 $seen 字，返回后逐帧为 $lengths")
    }

    @Test fun 收起期间收到的实时思考再展开时从已看位置继续() {
        val key = "turn_r5:thought:0"
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        val reading = TimelineReadingPlayback(null) { _, _ -> }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val current = entries.value
            val registry = rememberStreamingPresentations(current, "thought-toggle")
            registry.reading = reading
            MaterialTheme {
                current.firstOrNull()?.let { entry ->
                    MarkdownThoughtBlockView(TimelineBlock.ThoughtBlock(entry.reasoning.first().text, false),
                        isStreaming = true, thoughtKey = key, presentations = registry)
                }
            }
        }
        compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { entries.value = reading.prepare(listOf(streamingThought("推".repeat(100)))) }
        compose.waitUntil(3_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').length == 100
        }
        compose.onNodeWithText("正在思考", substring = true).performClick()
        compose.runOnIdle { entries.value = reading.prepare(listOf(streamingThought("推".repeat(420)))) }
        compose.mainClock.advanceTimeBy(6_000)
        compose.onNodeWithText("正在思考", substring = true).performClick()
        compose.waitUntil(3_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').isNotEmpty()
        }
        val reopened = visibleCharText('推').length
        assertTrue(reopened in 100..150, "再次展开的首段只应包含此前看过的 100 字及少量续写，实际为 $reopened 字")
    }

    private fun streamingThought(thoughtText: String): TimelineEntry {
        return TimelineEntry(
            key = "turn_r5",
            sender = "assistant",
            text = "",
            isUser = false,
            timestamp = 1L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = true,
            generationId = "gen_r5",
            reasoning = listOf(MessageReasoning("r1", thoughtText, 0, false)),
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 1L),
        )
    }

    private fun assertInitialThought(
        entries: MutableState<List<TimelineEntry>>, streamingThoughtEntry: TimelineEntry,
        thoughtText: String, contentView: View,
    ) {
        compose.runOnIdle { entries.value = listOf(streamingThoughtEntry) }
        val thoughtHeader = compose.onNodeWithText("思考过程")
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            thoughtHeader.isDisplayed()
        }

        thoughtHeader.performClick()
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('推').isNotEmpty()
        }
        val firstThoughtVisible = visibleCharText('推')
        assertTrue(
            firstThoughtVisible.isNotEmpty() && firstThoughtVisible.length < thoughtText.length,
            "展开过程卡后首次看见的思考必须是真前缀（实际长度 ${firstThoughtVisible.length}）",
        )
        assertTrue(thoughtText.startsWith(firstThoughtVisible))

        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            cursorPixelCount(contentView, "timeline-thought-host") > 3
        }
    }

    private fun assertThoughtToReply(
        entries: MutableState<List<TimelineEntry>>, streamingThoughtEntry: TimelineEntry,
        thoughtText: String, replyText: String, contentView: View,
    ) {
        // 思考完成、正文开始流式到达，验证互不阻塞
        compose.runOnIdle {
            entries.value = listOf(
                streamingThoughtEntry.copy(
                    text = replyText,
                    reasoning = listOf(MessageReasoning("r1", thoughtText, 0, true)),
                    presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 2L),
                ),
            )
        }
        compose.waitUntil(1_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('回').isNotEmpty()
        }

        val firstReplyVisible = visibleCharText('回')
        assertTrue(
            firstReplyVisible.isNotEmpty() && replyText.startsWith(firstReplyVisible),
            "正文开始流式呈现且受流式引擎控制: ${firstReplyVisible.length}",
        )

        compose.runOnIdle {
            entries.value = listOf(
                streamingThoughtEntry.copy(
                    text = replyText,
                    isStreaming = false,
                    reasoning = listOf(MessageReasoning("r1", thoughtText, 0, true)),
                    presentation = StreamPresentationMetadata(StreamPresentationOrigin.LIVE, 3L),
                ),
            )
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertTrue(visibleCharText('回').length in firstReplyVisible.length until replyText.length)
        compose.mainClock.advanceTimeBy(420)
        compose.waitForIdle()

        assertEquals(replyText, visibleCharText('回'))
        assertEquals(0, cursorPixelCount(contentView, "timeline-thought-host"))
    }

    @Test
    fun t3_R5_Early_Completion_Drains_Smoothly_Without_HardCut() {
        compose.mainClock.autoAdvance = false
        val fullThought = "思".repeat(90)
        val card = ThoughtCard(fullThought, "thought-drain-host").apply { mount() }

        // 锁定手动展开状态，确保结束流式后仍可观测正文排空收尾。
        compose.onNodeWithText("正在思考", substring = true).performClick()
        compose.onNodeWithText("正在思考", substring = true).performClick()
        compose.waitForIdle()

        // 等待出现流式部分前缀与光标，但尚未显示完 90 字。
        compose.waitUntil(2_000) {
            compose.mainClock.advanceTimeByFrame()
            val currentLen = visibleCharText('思').length
            currentLen in 1 until fullThought.length && cursorPixelCount(card.contentView, "thought-drain-host") > 3
        }

        // 在未排空前提前结束流式。
        compose.runOnIdle {
            card.isStreamingState.value = false
            card.isCompleteState.value = true
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        val midDrainLen = visibleCharText('思').length
        assertTrue(
            midDrainLen < fullThought.length,
            "提前结束流式后必须继续平滑排空，不能瞬间弹出全量文本（当前: $midDrainLen）",
        )
        assertTrue(
            cursorPixelCount(card.contentView, "thought-drain-host") > 3,
            "排空进行中光标必须保持显示",
        )

        // 推进到刚排空至全量 90 字并再经历 120ms 淡入收尾窗口。
        compose.waitUntil(2_000) {
            compose.mainClock.advanceTimeByFrame()
            visibleCharText('思').length == fullThought.length
        }
        compose.mainClock.advanceTimeBy(180)
        compose.waitForIdle()

        assertEquals(fullThought, visibleCharText('思'))
        assertEquals(0, cursorPixelCount(card.contentView, "thought-drain-host"))
    }

    private fun visibleCharText(targetChar: Char): String =
        compose.onAllNodes(hasText(targetChar.toString(), substring = true), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { it.config[SemanticsProperties.Text] }
            .map { it.text }
            .filter { text -> text.isNotEmpty() && text.all { it == targetChar } }
            .maxByOrNull { it.length }
            .orEmpty()

    private fun cursorPixelCount(contentView: View, tag: String): Int {
        val bounds = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return compose.countCursorPixels(contentView, bounds)
    }
}
