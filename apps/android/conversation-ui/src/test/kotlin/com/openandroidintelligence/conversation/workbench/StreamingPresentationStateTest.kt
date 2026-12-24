package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.SNAPSHOT
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamingPresentationStateTest {
    @Test fun 局域网连续快速输出时显示进度紧跟已收正文() {
        val state = StreamingPresentationState()
        var worstLag = 0
        // 每 80 毫秒到 24 字，持续 4 秒。显示不能越来越落后。
        for (time in 0L until 4_000L step 16) {
            if (time % 80 == 0L) {
                state.update(state.receivedText + "雨".repeat(24), time, LIVE, true, time * 1_000_000)
            }
            state.advance(time * 1_000_000)
            worstLag = maxOf(worstLag, state.pendingBuffer.length)
        }
        assertTrue("最多滞后两批，实际最多落后 ${worstLag} 字", worstLag <= 48)
        state.update(state.receivedText, 4_000, LIVE, false, 4_000_000_000)
        repeat(10) { state.advance(4_016_000_000L + it * 16_000_000L) }
        assertEquals("收尾不能再逐字播放数秒", state.receivedText, state.displayedText)
    }

    @Test fun 同版快照与实时闭合语法同帧仍不获得触觉() {
        val state = StreamingPresentationState("**旧文", 0)
        state.update("**旧文**", 1, LIVE, true, 0)
        val before = state.displayedText
        state.update("**旧文**恢复字", 1, SNAPSHOT, true, 1_000_000)
        assertEquals(before, state.displayedText)
        val advance = state.advance(100_000_000)
        assertTrue(advance.liveSourceRanges.isNotEmpty())
        val color = androidx.compose.ui.graphics.Color.Black
        val inline = buildMarkdownInline(state.displayedText, MarkdownColors(color, color, color, color, color, color))
        val offsets = sourceOffsetsFor(inline, MarkdownSourceText.original(state.displayedText))
        assertTrue(advance.liveSourceRanges.flatMap {
            visibleSourceRanges(inline.annotated.text, offsets, it.first, it.last + 1)
        }.isEmpty())
        assertTrue(inline.annotated.text.startsWith("旧文恢"))
    }
    @Test fun 连续输入有余量时逐帧平滑显示且不随网络波动逐批跳字() {
        val state = StreamingPresentationState()
        var last = 0
        var previous = 0
        val gaps = mutableListOf<Int>()
        for (time in 0..3000 step 16) {
            // 模拟每 160 毫秒到 9 字，持续有一小段可显示的缓冲。
            if (time % 160 == 0) state.update("雨".repeat(12 + time / 160 * 9), time.toLong(), LIVE, true, time * 1_000_000L)
            state.advance(time * 1_000_000L)
            if (state.revealOffset > previous) {
                gaps += time - last
                last = time
                previous = state.revealOffset
            }
        }
        assertTrue("持续输入不应每三帧才跳一次", gaps.count { it == 16 } >= 100)
        assertTrue("分片到达间隙仍应平滑显示", gaps.max() <= 48)
        assertTrue("只保留少量待显示正文", state.pendingBuffer.length <= 18)
    }

    @Test fun 首批立即显示一个字素且突发全文不会瞬间弹出() {
        val state = StreamingPresentationState()
        val advance = state.update("字".repeat(150), 1, LIVE, true, 0)
        assertEquals("字", state.displayedText)
        assertTrue(advance.hapticEligible)
        assertEquals(149, state.pendingBuffer.length)
        assertTrue(state.advance(16_000_000).changed)
        val next = state.advance(34_000_000)
        assertTrue(next.changed)
        assertTrue(state.displayedText.length in 2 until 150)
        assertEquals("字".repeat(150), state.receivedText)
    }

    @Test fun 长回答确认后只短暂过渡且无多秒积压() {
        val state = StreamingPresentationState()
        val text = "正文".repeat(2000)
        state.update(text, 1, LIVE, true, 0)
        state.update(text, 2, LIVE, false, 1_000_000)
        var completed = 0L
        for (time in 17L..8_000L step 17) {
            val step = state.advance(time * 1_000_000)
            if (time == 17L) assertTrue("保留过渡帧", step.advancedGraphemes in 1 until text.length - 1)
            if (!state.isPresenting) {
                completed = time
                break
            }
        }
        assertTrue("四千字突发只安排少量过渡帧，实际用时 ${completed} 毫秒", completed in 34L..64L)
        assertEquals(text, state.displayedText)
        assertEquals("", state.pendingBuffer)
        assertFalse(state.isPresenting)
    }

    @Test fun 取消成功和终态同样排空且没有新的网络正文也能完成() {
        val state = StreamingPresentationState()
        state.update("保留已收内容".repeat(40), 1, LIVE, true, 0)
        state.update(state.receivedText, 1, LIVE, false, 1_000_000)
        for (tick in 1L..130L) state.advance(tick * 20_000_000)
        assertEquals(state.receivedText, state.displayedText)
        assertFalse(state.isPresenting)
    }

    @Test fun 首屏快照直接显示且不登记旧动画() {
        val state = StreamingPresentationState()
        val change = state.update("恢复的旧正文", 4, SNAPSHOT, true, 0)
        assertEquals("恢复的旧正文", state.displayedText)
        assertFalse(change.hapticEligible)
        assertFalse(state.isPresenting)
        assertFalse(state.advance(1_000_000_000).changed)
        val live = state.update("恢复的旧正文新", 5, LIVE, true, 1_010_000_000)
        assertEquals("恢复的旧正文新", state.displayedText)
        assertTrue(live.hapticEligible)
    }

    @Test fun 断线补回五百字按原位置追赶且只有后续实时新增有触觉() {
        val state = StreamingPresentationState()
        val live = "前"
        state.update(live, 1, LIVE, true, 0)
        val snapshot = live + "补".repeat(500)
        val restored = state.update(snapshot, 2, SNAPSHOT, true, 8_000_000_000)
        assertEquals("前", state.displayedText)
        assertFalse(restored.hapticEligible)
        var completed = 0
        for (time in 16..5_000 step 16) {
            val step = state.advance((8_000L + time) * 1_000_000)
            if (time == 16) assertTrue("先展示新增部分的起点", step.advancedGraphemes in 1 until 500)
            assertFalse(step.hapticEligible)
            if (!state.needsFrame) {
                completed = time
                break
            }
        }
        assertTrue("补回时间 $completed", completed in 32..160)
        assertEquals(snapshot, state.displayedText)
        val next = snapshot + "实时续写".repeat(30)
        state.update(next, 3, LIVE, true, 14_000_000_000)
        val advance = state.advance(14_034_000_000)
        assertTrue(state.displayedText.length in (snapshot.length + 1) until next.length)
        assertTrue(advance.hapticEligible)
        assertEquals(listOf(snapshot.length until state.revealOffset), advance.liveSourceRanges)
    }

    @Test fun 已读一百字时合并的五百字历史和实时续写分开处理() {
        val history = "文".repeat(500)
        val state = StreamingPresentationState(history.take(100), 1)
        state.update(history + "持续写下去", 2, LIVE, true, 0, snapshotTextLength = 500, resume = true)
        assertEquals(100, state.revealOffset)
        var live = false
        for (time in 16L..3900 step 16) {
            val step = state.advance(time * 1_000_000)
            if (state.revealOffset <= 500) assertFalse(step.hapticEligible)
            if (step.hapticEligible) live = true
        }
        assertTrue("合并的后续实时新增仍有触觉", live)
        assertEquals(history + "持续写下去", state.displayedText)
    }

    @Test fun 续读历史时多批实时正文仍连续渐显并保留触觉范围() {
        val history = "旧".repeat(80)
        val state = StreamingPresentationState(history.take(10), 1)
        state.update(history + "第一段", 2, LIVE, true, 0, snapshotTextLength = 80, resume = true)
        val newText = history + "第一段第二段"
        val append = state.update(newText, 3, LIVE, true, 5_000_000, snapshotTextLength = 80, resume = true)
        val live = (16L..4_000 step 16).flatMap { time ->
            state.advance(time * 1_000_000).liveSourceRanges.flatMap { it.toList() }
        }

        assertFalse("同一次续读的后续追加不能重置渐显批次", append.corrected)
        assertEquals((80..85).toList(), live)
        assertEquals(newText, state.displayedText)
    }

    @Test fun 同文回执与旧修订不覆盖实时正文或清空积压() {
        val state = StreamingPresentationState()
        val live = "实时正文".repeat(30)
        state.update(live, 5, LIVE, true, 0)
        val offset = state.revealOffset
        assertFalse(state.update(live, 5, SNAPSHOT, true, 1).changed)
        assertFalse(state.update("旧内容", 4, SNAPSHOT, false, 2).changed)
        assertFalse(state.update("相同修订的冲突正文", 5, SNAPSHOT, false, 3).changed)
        assertFalse(state.update(live, 6, SNAPSHOT, true, 4).changed)
        assertEquals(live, state.receivedText)
        assertEquals(offset, state.revealOffset)
        val advance = state.advance(34_000_000)
        assertTrue(state.revealOffset in (offset + 1) until live.length)
        assertTrue(state.isPresenting)
        assertTrue(advance.hapticEligible)
        assertEquals(listOf(offset until state.revealOffset), advance.liveSourceRanges)
    }

    @Test fun 权威非前缀改写直接校正且不产生新字触觉() {
        val state = StreamingPresentationState()
        state.update("旧正文还在输出", 1, LIVE, true, 0)
        val correction = state.update("更正后的内容", 2, SNAPSHOT, false, 1)
        assertTrue(correction.corrected)
        assertFalse(correction.hapticEligible)
        assertEquals("更正后的内容", state.displayedText)
        assertFalse(state.isPresenting)
    }

    @Test fun 全部UTF16分割都不会输出半个代理对且最终全文相等() {
        val text = "中e\u0301👩🏽‍💻🇨🇳文\n终"
        for (split in 0..text.length) {
            val state = StreamingPresentationState()
            state.update(text.substring(0, split), 1, LIVE, true, 0)
            assertValidSurrogates(state.displayedText)
            state.update(text, 2, LIVE, false, 1_000_000)
            for (time in 1L..10L) {
                state.advance(time * 34_000_000)
                assertValidSurrogates(state.displayedText)
            }
            assertEquals("分割位置 $split", text, state.displayedText)
        }
    }

    @Test fun 后到组合符与ZWJ只续接末字素不重复触觉() {
        val accents = StreamingPresentationState()
        accents.update("e", 1, LIVE, true, 0)
        val accent = accents.update("e\u0301", 2, LIVE, true, 1)
        assertEquals("e\u0301", accents.displayedText)
        assertFalse(accent.hapticEligible)
        val emoji = StreamingPresentationState()
        emoji.update("👩", 1, LIVE, true, 0)
        emoji.update("👩‍", 2, LIVE, true, 1)
        assertEquals("👩", emoji.displayedText)
        val joined = emoji.update("👩‍💻", 3, LIVE, true, 2)
        assertEquals("👩‍💻", emoji.displayedText)
        assertFalse(joined.hapticEligible)
    }

    @Test fun 停顿不会产生重复推进且恢复后可以继续() {
        val state = StreamingPresentationState()
        state.update("字", 1, LIVE, true, 0)
        repeat(20) { assertFalse(state.advance((it + 1L) * 34_000_000).changed) }
        state.update("字新内容", 2, LIVE, true, 700_000_000)
        state.advance(740_000_000)
        assertTrue(state.revealOffset > 1)
        assertTrue(state.isPresenting)
    }

    @Test fun 高频推进只采样不排队补震且关闭不产生触觉() {
        val throttle = StreamingHapticThrottle()
        val triggers = (0L..1000L step 10).filter { throttle.shouldTrigger(it * 1_000_000, 20) }
        assertTrue(triggers.size in 6..9)
        assertTrue(triggers.zipWithNext().all { (a, b) -> b - a >= 100 })
        assertFalse(throttle.shouldTrigger(2_000_000_000, 0))
        assertFalse(throttle.shouldTrigger(2_000_000_000, 20, eligible = false))
        assertTrue(throttle.shouldTrigger(2_000_000_000, 1))
        assertFalse(throttle.shouldTrigger(2_000_000_001, 1))
        throttle.reset()
        assertTrue(throttle.shouldTrigger(2_000_000_002, 1))
    }

    @Test fun 相同修订确认结束之后迟到流式状态不复活光标() {
        val state = StreamingPresentationState()
        state.update("正文".repeat(40), 1, LIVE, true, 0)
        state.update(state.receivedText, 1, SNAPSHOT, false, 1_000_000)
        state.update(state.receivedText, 1, LIVE, true, 2_000_000)
        assertTrue(state.needsFrame)
        for (tick in 1L..130L) state.advance(tick * 20_000_000)
        assertEquals(state.receivedText, state.displayedText)
        assertFalse(state.isPresenting)
        assertFalse(state.needsFrame)

        val restored = state.receivedText + "迟到的历史补文"
        val change = state.update(restored, 2, SNAPSHOT, true, 2_601_000_000)
        assertEquals(restored, state.displayedText)
        assertFalse(change.hapticEligible)
        assertFalse(state.isPresenting)
        assertFalse(state.needsFrame)
    }

    @Test fun 不完整尾部没有可推进字素时不请求空帧() {
        for (text in listOf("\uD83D", "👩‍")) {
            val state = StreamingPresentationState()
            state.update(text, 1, LIVE, true, 0)
            assertFalse(state.needsFrame)
            assertEquals("", state.displayedText)
            val complete = if (text.length == 1) "😀" else "👩‍💻"
            state.update(complete, 2, LIVE, true, 1)
            assertTrue(state.needsFrame)
            state.advance(34_000_000)
            assertEquals(complete, state.displayedText)
            assertFalse(state.needsFrame)
        }
    }

    @Test fun 终态补齐最后连接符只结束原字素不触觉() {
        val state = StreamingPresentationState()
        state.update("👩", 1, LIVE, true, 0)
        state.update("👩‍", 2, LIVE, true, 1)
        state.update("👩‍", 2, LIVE, false, 2)
        val final = state.advance(300_000_000)
        assertEquals("👩‍", state.displayedText)
        assertFalse(final.hapticEligible)
        assertEquals(0, final.advancedGraphemes)
        assertFalse(state.isPresenting)
    }

    private fun assertValidSurrogates(text: String) {
        text.forEachIndexed { index, char ->
            if (char.isHighSurrogate()) assertTrue(index + 1 < text.length && text[index + 1].isLowSurrogate())
            if (char.isLowSurrogate()) assertTrue(index > 0 && text[index - 1].isHighSurrogate())
        }
    }
}
