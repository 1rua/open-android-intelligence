package com.openandroidintelligence.conversation.workbench

import android.view.View
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.SNAPSHOT
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 从真实消息入口验证组合订阅，避免纯注册器测试通过而气泡永远停在空投影。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StreamingReplyComposeTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var contentView: View

    @Test fun 切回时已显示的临时回答转正式消息后每一帧都保留原文() {
        val seen = "字".repeat(120)
        val local = reply(seen).copy(key = "remote-stream:draft", presentation = StreamPresentationMetadata(SNAPSHOT, 40))
        val entries = mutableStateOf(listOf(local))
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { MessageTimeline(entries.value, modifier = Modifier.width(320.dp)) } }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        assertEquals(seen, visibleReplyText())

        // 重开时先收到本地未结束的快照，随后正式事件采用新的消息 ID 和修订号。
        val confirmed = reply(seen + "字".repeat(80)).copy(key = "confirmed", isStreaming = false, replyPhase = ReplyPhase.FINAL)
        compose.runOnIdle { entries.value = listOf(confirmed) }
        var previous = seen
        repeat(15) {
            compose.mainClock.advanceTimeByFrame()
            val current = visibleReplyText()
            assertTrue("归档第 ${it + 1} 帧从 ${previous.length} 字退到 ${current.length} 字", current.startsWith(previous))
            previous = current
        }
        assertEquals(confirmed.text, previous)
    }

    @Test fun 空时间线收到实时大块后正文持续订阅推进并在终态排空光标() {
        val received = "字".repeat(150)
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = CursorColor)) {
                contentView = LocalView.current
                MessageTimeline(entries.value, modifier = Modifier.width(320.dp))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()

        val live = reply(received)
        compose.runOnIdle { entries.value = listOf(live) }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val firstFrame = visibleReplyText()
        assertTrue("首帧不能直接弹出整段接收内容", firstFrame.length < received.length)
        assertTrue("所有可见内容都是完整接收正文的前缀", received.startsWith(firstFrame))

        val progressing = advanceUntilText { it.length > firstFrame.length && it.length < received.length }
        assertTrue("没有再次修改 entries，气泡也必须订阅并展示后续吐字帧", progressing.isNotEmpty())
        compose.waitUntil(5_000) {
            compose.mainClock.advanceTimeByFrame()
            cursorPixelCount() > 3
        }

        // 保留同一份全文和修订，只改变终态；此时仍有缓冲，验证终态不依赖新的正文帧。
        compose.runOnIdle { entries.value = listOf(live.copy(isStreaming = false)) }
        compose.mainClock.advanceTimeBy(320)
        advanceUntilText { it == received }
        compose.mainClock.advanceTimeBy(200)
        compose.waitForIdle()
        assertEquals(received, visibleReplyText())
        assertEquals("缓冲排空后气泡内不应留下光标或主题色拖尾", 0, cursorPixelCount())

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(received, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
        assertTrue("大块正文应经过真实排版并跨行显示", layouts.single().lineCount > 1)
    }

    @Test fun 高频连续到达时无需暂停输入也能看到长文中段() {
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { MessageTimeline(entries.value, modifier = Modifier.width(320.dp)) } }
        compose.mainClock.advanceTimeByFrame()
        val progress = mutableListOf<Int>()
        repeat(170) { index ->
            val live = reply("字".repeat(280 + index * 2)).copy(presentation = StreamPresentationMetadata(LIVE, index + 1L))
            compose.runOnIdle { entries.value = listOf(live) }
            compose.mainClock.advanceTimeByFrame()
            if (index % 10 == 9) progress.add(visibleReplyText().length)
        }
        assertTrue("输入尚在继续时已有排版，记录为 $progress", progress.first() > 0)
        assertTrue("长文要在输入结束前持续增长，记录为 $progress", progress.count { it > 256 } >= 3)
        assertTrue(progress.zipWithNext().all { (a, b) -> a < b })
    }

    @Test fun `连续到达的新分片不延后上一批正文的显示`() {
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { MessageTimeline(entries.value, modifier = Modifier.width(320.dp)) } }
        compose.mainClock.advanceTimeByFrame()

        val first = reply("字".repeat(210))
        compose.runOnIdle { entries.value = listOf(first) }
        val seen = advanceUntilText { it.length in 2 until first.text.length }
        assertTrue(seen.length < first.text.length)

        val next = first.copy(text = first.text + "字".repeat(18), presentation = StreamPresentationMetadata(LIVE, 2))
        compose.runOnIdle { entries.value = listOf(next) }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        val caughtUp = visibleReplyText()
        assertTrue("下一批正在显示时，上一批正文应已完整上屏，当前 ${caughtUp.length} 字", caughtUp.length >= first.text.length)
        assertTrue(next.text.startsWith(caughtUp))
    }

    @Test fun `实时同一条消息停止流式时不再等待下一轮时钟`() {
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { MessageTimeline(entries.value, modifier = Modifier.width(320.dp)) } }
        compose.mainClock.advanceTimeByFrame()
        val live = reply("字".repeat(200))
        compose.runOnIdle { entries.value = listOf(live) }
        advanceUntilText { it.length in 2 until live.text.length }
        compose.runOnIdle { entries.value = listOf(live.copy(isStreaming = false)) }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        assertEquals(live.text, visibleReplyText())
    }

    @Test fun 首次挂载完整快照直接展示且不产生动态光标() {
        val received = "字".repeat(150)
        val cached = reply(received).copy(presentation = StreamPresentationMetadata(SNAPSHOT, 1))
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = CursorColor)) {
                contentView = LocalView.current
                MessageTimeline(listOf(cached), modifier = Modifier.width(320.dp))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        assertEquals("恢复快照首次上屏就是完整正文", received, visibleReplyText())
        assertEquals("缓存即使仍带流式状态也不重播动态光标", 0, cursorPixelCount())
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        assertEquals(received, visibleReplyText())
        assertEquals(0, cursorPixelCount())
    }

    @Test fun 正在播放的气泡收到历史补拉后持续显示且最终完整() {
        val entries = mutableStateOf(emptyList<TimelineEntry>())
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                MessageTimeline(entries.value, modifier = Modifier.width(320.dp))
            }
        }
        val live = reply("字".repeat(150))
        compose.runOnIdle { entries.value = listOf(live) }
        advanceUntilText { it.length in 2 until live.text.length }

        val snapshot = live.copy(text = "字".repeat(240), presentation = StreamPresentationMetadata(SNAPSHOT, 2))
        compose.runOnIdle { entries.value = listOf(snapshot) }
        // 事实重组、帧驱动接收、正文布局分别使用一帧。
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        assertTrue(visibleReplyText().length in 2 until live.text.length)
        advanceUntilText { it == snapshot.text }
    }

    @Test fun 同帧发布快照和实时续写也要从原处连续推进() {
        val entries = MutableStateFlow(emptyList<TimelineEntry>())
        val composedRevisions = mutableListOf<Long>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            val current = entries.collectAsState().value
            SideEffect { current.singleOrNull()?.presentation?.revision?.let(composedRevisions::add) }
            MaterialTheme {
                MessageTimeline(current, modifier = Modifier.width(320.dp))
            }
        }
        val firstLive = reply("字".repeat(80))
        compose.runOnIdle { entries.value = listOf(firstLive) }
        advanceUntilText { it.length in 2 until firstLive.text.length }

        val restored = "字".repeat(160)
        val snapshot = firstLive.copy(text = restored, presentation =
            StreamPresentationMetadata(SNAPSHOT, 2, snapshotTextLength = restored.length))
        val next = snapshot.copy(text = restored + "字".repeat(80), presentation =
            StreamPresentationMetadata(LIVE, 3, snapshotTextLength = restored.length))
        compose.runOnIdle {
            entries.value = listOf(snapshot)
            entries.value = listOf(next)
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(setOf(1L, 3L), composedRevisions.toSet()) }
        val first = visibleReplyText()
        assertTrue(first.length in 2 until restored.length)
        val progressed = advanceUntilText { it.length in (restored.length + 1) until next.text.length }
        assertTrue(progressed.startsWith(restored))
    }

    private fun advanceUntilText(predicate: (String) -> Boolean): String {
        var actual = ""
        compose.waitUntil(timeoutMillis = 5_000) {
            // Markdown 尾段在后台解析；推进帧并给解析结果提交机会，不借助额外事实更新重组气泡。
            compose.mainClock.advanceTimeByFrame()
            actual = visibleReplyText()
            predicate(actual)
        }
        return actual
    }

    private fun visibleReplyText(): String = compose.onAllNodes(hasText("字", substring = true), useUnmergedTree = true)
        .fetchSemanticsNodes()
        .flatMap { it.config[SemanticsProperties.Text] }
        .map { it.text }
        .filter { text -> text.isNotEmpty() && text.all { it == '字' } }
        .maxByOrNull { it.length }.orEmpty()

    private fun cursorPixelCount(): Int {
        val bounds = compose.onNodeWithTag("message-bubble:reply", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        return compose.countCursorPixels(contentView, bounds)
    }

    private fun reply(text: String) = TimelineEntry("reply", "assistant", text, false, 1, false, null,
        isStreaming = true, generationId = "gen", presentation = StreamPresentationMetadata(LIVE, 1))
}
