package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.SNAPSHOT
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import androidx.compose.runtime.snapshots.Snapshot
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamingPresentationRegistryTest {
    @get:Rule val snapshotIsolation = TestRule { base, _ ->
        object : Statement() {
            override fun evaluate() {
                // 注册器纯测试不创建 Recomposer，修改只保存在未应用快照内，不留全局 pending changes。
                val snapshot = Snapshot.takeMutableSnapshot()
                try { snapshot.enter { base.evaluate() } } finally { snapshot.dispose() }
            }
        }
    }
    @Test fun 在前台拆分成过程与终答时不把合并帧挂到终答上() {
        val step = NativeExecutionStep("read", "ev", "read", "{}")
        val draft = reply("remote-stream:attempt", "正在检查。" + "答".repeat(120)).copy(
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(step, 5, 0)),
        )
        val registry = StreamingPresentationRegistry(emptyList())
        registry.prepare(listOf(draft), true)
        registry.accept(listOf(draft), true, 0)
        registry.advance(48_000_000)
        val seen = requireNotNull(registry.frameFor(draft)).text.drop(5)
        assertTrue(seen.length in 1 until 120)
        val prior = reply("prior", "正在检查。").copy(replyPhase = ReplyPhase.PROGRESS, isStreaming = false)
        val answer = reply("host", draft.text.drop(5) + "完成").copy(replyPhase = ReplyPhase.FINAL, isStreaming = false)
        val archive = listOf(prior, answer)
        registry.prepare(archive, true)
        assertEquals(seen, registry.frameFor(answer)?.text)
        registry.accept(archive, true, 49_000_000)
        val shown = requireNotNull(registry.frameFor(answer))
        assertEquals(answer.text, shown.text)
        assertFalse(shown.active)
        assertFalse(shown.hapticEligible)
        assertFalse(registry.hasPending)
        registry.advance(220_000_000)
        assertEquals(answer.text, registry.frameFor(answer)?.text)
    }

    @Test fun 同轮合并正文在后台归档成多行时终答仅补回未读部分() {
        val step = NativeExecutionStep("read", "ev", "read", "{}")
        val draft = reply("remote-stream:attempt", "正在检查。已读部分", origin = SNAPSHOT).copy(
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(step, 5, 0)),
        )
        val earlier = reply("earlier", "先前的独立消息", origin = SNAPSHOT).copy(isStreaming = false)
        val initial = listOf(earlier, draft)
        val registry = StreamingPresentationRegistry(initial)
        registry.prepare(initial, true)
        registry.accept(initial, true, 0)
        registry.hide()
        val prior = reply("prior", "正在检查。", origin = SNAPSHOT).copy(isStreaming = false)
        val tool = reply("tool", "", origin = SNAPSHOT).copy(executionFact = true, executionSteps = listOf(step), isStreaming = false)
        val answer = reply("host", "已读部分" + "后".repeat(400), origin = SNAPSHOT).copy(isStreaming = false)
        val archive = listOf(earlier, prior, tool, answer)
        registry.prepare(archive, true)
        assertEquals("已读部分", registry.frameFor(answer)?.text)
        registry.accept(archive, true, 0)
        assertEquals("已读部分", registry.frameFor(answer)?.text)
        registry.advance(160_000_000)
        assertEquals(answer.text, registry.frameFor(answer)?.text)
        assertFalse(requireNotNull(registry.frameFor(answer)).hapticEligible)
    }

    @Test fun 先出现的空正文思考行收到正式回答时接替正在显示的临时正文() {
        val thought = reply("host", "", origin = SNAPSHOT).copy(
            isStreaming = false, clientMessageId = null, reasoning = listOf(MessageReasoning("r", "核对", 0, true)),
        )
        val draft = reply("remote-stream:draft", "字".repeat(120)).copy(clientMessageId = null)
        val registry = StreamingPresentationRegistry(listOf(thought))
        val rows = listOf(thought, draft)
        registry.prepare(rows, true)
        registry.accept(rows, true, 0)
        registry.advance(48_000_000)
        val seen = requireNotNull(registry.frameFor(draft)).text
        assertTrue(seen.length in 1 until draft.text.length)
        val host = thought.copy(text = draft.text + "完成", presentation = StreamPresentationMetadata(LIVE, 2))
        registry.prepare(listOf(host), true)
        assertEquals(seen, registry.frameFor(host)?.text)
        registry.accept(listOf(host), true, 49_000_000)
        // 提交前沿用临时正文，实时归档到达后本帧显示完整终答。
        assertEquals(host.text, registry.frameFor(host)?.text)
        registry.advance(220_000_000)
        assertEquals(host.text, registry.frameFor(host)?.text)
    }

    @Test fun 正式正文和新的无正文工具消息一起到达时沿用临时快照() {
        val draft = reply("remote-stream:draft", "字".repeat(120), origin = SNAPSHOT)
        val registry = StreamingPresentationRegistry(listOf(draft))
        val archive = reply("host", draft.text + "结束").copy(isStreaming = false)
        val tool = reply("history-tool:read", "", origin = SNAPSHOT).copy(isStreaming = false)
        val entries = listOf(tool, archive)
        registry.prepare(entries, true)
        assertEquals(draft.text, registry.frameFor(archive)?.text)
        registry.accept(entries, true, 0)
        assertTrue(requireNotNull(registry.frameFor(archive)).text.startsWith(draft.text))
    }

    @Test fun 冷重开时独立工具事实不抢占已读临时回复的归档身份() {
        val prior = reply("prior", "先读取文件", origin = SNAPSHOT).copy(orderSequence = 1, isStreaming = false)
        val draft = reply("remote-stream:attempt", "字".repeat(120)).copy(orderSequence = 2)
        var saved: ConversationReadingProgress? = null
        val first = TimelineReadingPlayback(null) { progress, _ -> saved = progress }
        first.prepare(listOf(prior, draft))
        first.drawn(prior, prior.text.length)
        first.drawn(draft, 80)
        first.flush()

        val archive = reply("host", draft.text + "结束", origin = SNAPSHOT).copy(isStreaming = false, orderSequence = 3)
        val tool = reply("tool", "", origin = SNAPSHOT).copy(executionFact = true, isStreaming = false, orderSequence = 2)
        val reading = TimelineReadingPlayback(requireNotNull(saved)) { _, _ -> }
        val restored = reading.prepare(listOf(prior, tool, archive))
        val registry = StreamingPresentationRegistry(restored).also { it.reading = reading }
        registry.prepare(restored, true)
        assertEquals("首帧保留上次已读的 80 字", draft.text.take(80), registry.frameFor(restored.last())?.text)
    }

    @Test fun 同轮早已存在的正文不应干扰当前气泡归档() {
        val prior = reply("prior", "先读一下文件", origin = SNAPSHOT).copy(isStreaming = false)
        val registry = StreamingPresentationRegistry(listOf(prior))
        val temp = reply("remote-stream:attempt", "字".repeat(120))
        val start = listOf(prior, temp)
        registry.prepare(start, true)
        registry.accept(start, true, 0)
        registry.advance(48_000_000)
        val seen = requireNotNull(registry.frameFor(temp)).text
        val archived = temp.copy(key = "archive", text = temp.text + "尾", isStreaming = false)
        val end = listOf(prior, archived)
        registry.prepare(end, true)
        assertNull("同一轮较早的独立正文仍保持原样", registry.frameFor(prior))
        assertEquals(seen, registry.frameFor(archived)?.text)
        registry.accept(end, true, 49_000_000)
        assertEquals(archived.text, registry.frameFor(archived)?.text)
        assertNull(registry.frameFor(prior))
        assertFalse(registry.hasPending)
    }

    @Test fun 重开后实时事件先于历史返回仍从上次已显示的位置继续() {
        val old = reply(text = "已读".repeat(80))
        var saved: ConversationReadingProgress? = null
        val first = TimelineReadingPlayback(null) { progress, _ -> saved = progress }
        first.prepare(listOf(old))
        first.drawn(old, 120)
        first.flush()

        val reading = TimelineReadingPlayback(requireNotNull(saved)) { _, _ -> }
        val registry = StreamingPresentationRegistry(emptyList()).also { it.reading = reading }
        val live = reply(text = old.text + "新增".repeat(80), revision = 2)
        val entries = reading.prepare(listOf(live))
        registry.prepare(entries, true)
        val seen = old.text.take(120)
        assertEquals("首个实时帧必须保留已显示前缀", seen, registry.frameFor(entries.single())?.text)
        registry.accept(entries, true, 0)
        assertTrue(requireNotNull(registry.frame).text.startsWith(seen))
        registry.advance(160_000_000)
        assertEquals(live.text, registry.frame?.text)
    }

    @Test fun 首次挂载现有LIVE和快照都以完整正文建立基线() {
        for (origin in listOf(LIVE, SNAPSHOT)) {
            val cached = reply(text = "缓存正文", origin = origin)
            val registry = StreamingPresentationRegistry(listOf(cached))
            assertTrue(registry.isBaseline(cached))
            assertNull(registry.frameFor(cached))
            registry.accept(listOf(cached), true, 0)
            assertNull(registry.frameFor(cached))
            assertFalse(registry.hasPending)
        }
    }

    @Test fun 基线仅修订或状态更新没有新文字时不出现动态光标() {
        val cached = reply(text = "缓存正文")
        val registry = StreamingPresentationRegistry(listOf(cached))
        val status = cached.copy(presentation = StreamPresentationMetadata(LIVE, 2))
        assertNull(registry.frameFor(status))
        registry.accept(listOf(status), true, 0)
        assertNull(registry.frame)
        assertTrue(registry.isBaseline(status))
    }

    @Test fun 新LIVE组合首帧不能完整闪现且接收后立即展示首字() {
        val registry = StreamingPresentationRegistry(emptyList())
        registry.accept(emptyList(), true, 0)
        val incoming = reply(text = "字".repeat(150))
        assertFalse(registry.isBaseline(incoming))
        assertEquals("", registry.frameFor(incoming)?.text)
        registry.accept(listOf(incoming), true, 1)
        assertEquals("字", registry.frameFor(incoming)?.text)
        assertTrue(registry.frameFor(incoming)?.active == true)
        assertTrue(registry.hasPending)
    }

    @Test fun 同批多条真实正文只让末尾活跃回复使用首帧投影() {
        val registry = StreamingPresentationRegistry(emptyList())
        val first = reply(key = "first", text = "已经结束的正文").copy(isStreaming = false)
        val tail = reply(key = "tail", text = "字".repeat(150))
        registry.prepare(listOf(first, tail), true)
        assertNull(registry.frameFor(first))
        assertEquals("", registry.frameFor(tail)?.text)
        registry.accept(listOf(first, tail), true, 0)
        assertNull(registry.frameFor(first))
        assertEquals("字", registry.frameFor(tail)?.text)
    }

    @Test fun 同修订追加也登记并从已有正文继续吐字() {
        val first = reply(text = "已有", revision = 0)
        val registry = StreamingPresentationRegistry(listOf(first))
        registry.accept(listOf(first), true, 0)
        val next = first.copy(text = "已有新增正文")
        assertEquals("已有", registry.frameFor(next)?.text)
        registry.accept(listOf(next), true, 1)
        assertEquals("已有新", registry.frameFor(next)?.text)
        assertTrue(registry.hasPending)
        registry.advance(40_000_000)
        assertTrue(registry.frameFor(next)!!.text.startsWith("已有新"))
    }

    @Test fun 隐藏与重新可见没有新修订时不重播光标和触觉() {
        val registry = StreamingPresentationRegistry(emptyList())
        val incoming = reply(text = "字")
        registry.accept(listOf(incoming), true, 0)
        val oldBatch = registry.frame!!.batchId
        registry.accept(listOf(incoming), false, 1)
        assertNull(registry.frameFor(incoming))
        assertFalse(registry.consumeHaptic(oldBatch))
        assertFalse(registry.hasPending)
        registry.accept(listOf(incoming), true, 2)
        assertTrue(registry.isBaseline(incoming))
        assertNull(registry.frameFor(incoming))
        registry.advance(100_000_000)
        assertNull(registry.frame)
    }

    @Test fun 重回前台仅追赶尚未显示的同一条正文且不补震() {
        val registry = StreamingPresentationRegistry(emptyList())
        val first = reply(text = "首段" + "字".repeat(100))
        registry.accept(listOf(first), true, 0)
        registry.advance(40_000_000)
        val seen = requireNotNull(registry.frame).text
        registry.hide()
        val hidden = reply(text = first.text + "后".repeat(400), revision = 2)
        registry.accept(listOf(hidden), false, 2_000_000_000)
        registry.prepare(listOf(hidden), true)
        assertEquals("切回的第一帧只能看到之前的进度", seen, registry.frameFor(hidden)?.text)
        registry.accept(listOf(hidden), true, 3_000_000_000)
        registry.advance(3_034_000_000)
        val shown = requireNotNull(registry.frameFor(hidden))
        assertTrue(shown.text.length in (seen.length + 1) until hidden.text.length)
        assertFalse(registry.consumeHaptic(shown.batchId))
        for (tick in 1L..8) registry.advance(3_034_000_000 + tick * 16_000_000)
        assertEquals(hidden.text, registry.frameFor(hidden)?.text)
        val next = hidden.copy(text = hidden.text + "新内容", presentation = StreamPresentationMetadata(LIVE, 3))
        registry.accept(listOf(next), true, 8_000_000_000)
        registry.advance(8_035_000_000)
        assertTrue(registry.frameFor(next)!!.hapticEligible)
    }

    @Test fun 无法持久记录的正文回前台仍从此前已显示位置继续() {
        val registry = StreamingPresentationRegistry(emptyList())
        val reading = TimelineReadingPlayback(null) { _, _ -> }
        reading.canRecord = { false }
        registry.reading = reading
        val first = reply(text = "前".repeat(90))
        val entries = reading.prepare(listOf(first))
        registry.accept(entries, true, 0)
        registry.advance(40_000_000)
        val seen = requireNotNull(registry.frameFor(first)).text
        assertTrue(seen.isNotEmpty())
        registry.hide()

        val extended = reply(text = first.text + "后".repeat(100), revision = 2)
        registry.prepare(listOf(extended), true)
        assertEquals(seen, registry.frameFor(extended)?.text)
    }

    @Test fun 活跃回复历史补拉保留显示进度并且不补震() {
        val registry = StreamingPresentationRegistry(emptyList())
        val live = reply(text = "字".repeat(150))
        registry.accept(listOf(live), true, 0)
        registry.advance(34_000_000)
        val liveFrame = requireNotNull(registry.frameFor(live))
        assertTrue(liveFrame.text.length in 2 until live.text.length)
        assertTrue(liveFrame.hapticEligible)

        val snapshot = live.copy(text = live.text + "历史补入的正文", presentation = StreamPresentationMetadata(SNAPSHOT, 2))
        registry.accept(listOf(snapshot), true, 36_000_000)
        val restored = requireNotNull(registry.frameFor(snapshot))
        assertEquals(liveFrame.text, restored.text)
        assertEquals(liveFrame.end, restored.start)
        assertEquals(restored.start, restored.end)
        assertTrue(restored.active)
        assertTrue(restored.liveSourceRanges.isEmpty())
        assertFalse(registry.consumeHaptic(restored.batchId))
        assertFalse(registry.consumeHaptic(liveFrame.batchId))
        assertTrue(registry.hasPending)

        val historical = reply(key = "history", text = "另一条恢复正文", revision = 3, origin = SNAPSHOT)
        registry.accept(listOf(snapshot, historical), true, 37_000_000)
        assertNull(registry.frameFor(historical))
    }

    @Test fun 合并后的补文连续显示且只对实时后缀触觉反馈() {
        val registry = StreamingPresentationRegistry(emptyList())
        val live = reply(text = "实时".repeat(70))
        registry.accept(listOf(live), true, 0)
        registry.advance(34_000_000)
        val before = requireNotNull(registry.frameFor(live))
        assertTrue(before.text.length in 2 until live.text.length)

        val restored = live.text + "历史补文"
        val merged = live.copy(text = restored + "实时续写".repeat(30),
            presentation = StreamPresentationMetadata(LIVE, 3, snapshotTextLength = restored.length))
        // 注册器只收到合并后的 LIVE，跳过中间的 SNAPSHOT 修订。
        registry.prepare(listOf(merged), true)
        registry.accept(listOf(merged), true, 36_000_000)
        val baseline = requireNotNull(registry.frameFor(merged))
        assertEquals(before.text, baseline.text)
        assertEquals(before.end, baseline.start)
        assertEquals(baseline.start, baseline.end)
        assertTrue(baseline.active)
        assertTrue(baseline.liveSourceRanges.isEmpty())
        assertFalse(registry.consumeHaptic(before.batchId))
        assertFalse(registry.consumeHaptic(baseline.batchId))
        assertTrue(registry.hasPending)

        var time = 36L
        while (registry.frame!!.end <= restored.length && time < 4000) {
            assertFalse(registry.frame!!.hapticEligible)
            time += 16
            registry.advance(time * 1_000_000L)
        }
        val advanced = requireNotNull(registry.frameFor(merged))
        assertTrue(advanced.text.length in (restored.length + 1) until merged.text.length)
        assertEquals(listOf(restored.length until advanced.end), advanced.liveSourceRanges)
        assertTrue(registry.consumeHaptic(advanced.batchId))
        assertFalse(registry.consumeHaptic(advanced.batchId))

        val next = merged.copy(text = merged.text + "更新", presentation = merged.presentation!!.copy(revision = 4))
        registry.accept(listOf(next), true, (time + 1) * 1_000_000)
        assertEquals(advanced, registry.frameFor(next))
        registry.advance((time + 36) * 1_000_000)
        assertEquals(advanced.end, registry.frameFor(next)?.start)
    }

    @Test fun 相同修订只改变终态仍然排空并移除光标() {
        val registry = StreamingPresentationRegistry(emptyList())
        val streaming = reply(text = "字".repeat(150))
        registry.accept(listOf(streaming), true, 0)
        val completed = streaming.copy(isStreaming = false)
        registry.accept(listOf(completed), true, 1_000_000)
        for (tick in 1L..75L) registry.advance(tick * 20_000_000)
        assertEquals(completed.text, registry.frameFor(completed)?.text)
        assertFalse(registry.frameFor(completed)!!.active)
        assertFalse(registry.hasPending)
    }

    @Test fun 占位升级真实消息保留进度并接受宿主修订域() {
        val registry = StreamingPresentationRegistry(emptyList())
        val placeholder = reply(key = "stream_client", text = "字".repeat(150), revision = 40, placeholder = true)
        registry.accept(listOf(placeholder), true, 0)
        registry.advance(34_000_000)
        val before = registry.frame!!.text
        val native = placeholder.copy(key = "native_reply", localPlaceholder = false,
            presentation = StreamPresentationMetadata(LIVE, 1))
        assertEquals(before, registry.frameFor(native)?.text)
        registry.accept(listOf(native), true, 35_000_000)
        assertEquals(before, registry.frameFor(native)?.text)
        assertTrue(registry.hasPending)
        val next = native.copy(text = native.text + "后续", presentation = StreamPresentationMetadata(LIVE, 2))
        registry.accept(listOf(next), true, 36_000_000)
        registry.advance(300_000_000)
        assertTrue(registry.frameFor(next)!!.text.length > before.length)
    }

    @Test fun 占位升级时正式回复修正旧文字必须替换旧帧并收起光标() {
        val registry = StreamingPresentationRegistry(emptyList())
        val provisional = reply(key = "remote-stream:attempt", text = "旧提议", revision = 40)
        registry.prepare(listOf(provisional), true)
        registry.accept(listOf(provisional), true, 0)
        repeat(12) { registry.advance((it + 1) * 30_000_000L) }
        val archived = provisional.copy(key = "host", text = "已经更正的回答", isStreaming = false,
            presentation = StreamPresentationMetadata(LIVE, 3))
        registry.prepare(listOf(archived), true)
        registry.accept(listOf(archived), true, 400_000_000L)
        val shown = registry.frameFor(archived)
        assertEquals(archived.text, shown?.text ?: archived.text)
        assertFalse(shown?.active == true)
        assertFalse(shown?.hapticEligible == true)
        assertFalse(registry.hasPending)
    }

    @Test fun 正文原键补齐真实轮次时沿用已经显示的字() {
        val registry = StreamingPresentationRegistry(emptyList())
        val provisional = reply(text = "字".repeat(150)).copy(generationId = "request:one")
        registry.accept(listOf(provisional), true, 0)
        registry.advance(34_000_000)
        val before = registry.frameFor(provisional)

        val confirmed = provisional.copy(generationId = "host-turn", isStreaming = false)
        registry.prepare(listOf(confirmed), true)
        assertEquals(before, registry.frameFor(confirmed))
        registry.accept(listOf(confirmed), true, 35_000_000)
        assertEquals(confirmed.text, registry.frameFor(confirmed)?.text)
        assertFalse(registry.hasPending)
    }

    @Test fun 两个真实消息即使generation和正文相同也不继承进度() {
        val registry = StreamingPresentationRegistry(emptyList())
        val first = reply(key = "real_first", text = "字".repeat(150))
        registry.accept(listOf(first), true, 0)
        registry.advance(34_000_000)
        val next = first.copy(key = "real_second")
        registry.accept(listOf(first, next), true, 35_000_000)
        assertEquals("字", registry.frameFor(next)?.text)
        assertNull(registry.frameFor(first))
    }

    @Test fun 收到末ZWJ后不空转直到字符续接或终态() {
        val registry = StreamingPresentationRegistry(emptyList())
        val prefix = reply(text = "👩‍")
        registry.accept(listOf(prefix), true, 0)
        assertEquals("", registry.frameFor(prefix)?.text)
        assertFalse(registry.hasPending)
        val complete = prefix.copy(text = "👩‍💻", presentation = StreamPresentationMetadata(LIVE, 2))
        registry.accept(listOf(complete), true, 1)
        assertTrue(registry.hasPending)
        registry.advance(34_000_000)
        assertEquals("👩‍💻", registry.frameFor(complete)?.text)
        assertFalse(registry.hasPending)
    }

    @Test fun 同一可见批次重复回调不会重复触觉且旧批次不能补震() {
        val registry = StreamingPresentationRegistry(emptyList())
        val incoming = reply(text = "字".repeat(150))
        registry.accept(listOf(incoming), true, 0)
        val batch = registry.frame!!.batchId
        assertTrue(registry.consumeHaptic(batch))
        assertFalse(registry.consumeHaptic(batch))
        registry.advance(34_000_000)
        val nextBatch = registry.frame!!.batchId
        assertFalse(registry.consumeHaptic(batch))
        assertTrue(registry.consumeHaptic(nextBatch))
        assertFalse(registry.consumeHaptic(nextBatch))
        assertEquals(registry.frame!!.end - registry.frame!!.start, registry.frame!!.advancedGraphemes)
    }

    @Test fun 组件销毁清理帧并拒绝迟到触觉回调() {
        val registry = StreamingPresentationRegistry(emptyList())
        val incoming = reply(text = "字".repeat(150))
        registry.accept(listOf(incoming), true, 0)
        val batch = registry.frame!!.batchId
        registry.close()
        registry.advance(100_000_000)
        assertNull(registry.frame)
        assertFalse(registry.hasPending)
        assertFalse(registry.consumeHaptic(batch))
    }

    private fun reply(
        key: String = "reply", text: String, revision: Long = 1,
        origin: StreamPresentationOrigin = LIVE, placeholder: Boolean = false,
    ) = TimelineEntry(key, "assistant", text, false, 1, false, null,
        isStreaming = true, generationId = "gen", clientMessageId = ClientMessageId("assistant_client"),
        localPlaceholder = placeholder, presentation = StreamPresentationMetadata(origin, revision))
}
