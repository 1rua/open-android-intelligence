package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ReplyPhase
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.SNAPSHOT
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchivedReplyReadingTest {
    @Test fun `同轮聚合回复全部读完后重开拆分的归档不重播终答`() {
        val previous = reply("remote-acp-stream:attempt", "正在检查。已检查。", 1).copy(localPlaceholder = true)
        // 与 ACP 归档样本一致，两条正式消息都只有同一轮次，没有单独的终答标记。
        val progress = reply("archive-progress", "正在检查。", 1)
        val answer = reply("archive-final", "已检查。", 2)
        val reading = reopen(previous, previous.text.length)
        val restored = reading.prepare(listOf(progress, answer))
        val registry = StreamingPresentationRegistry(restored).also { it.reading = reading }
        registry.prepare(restored, true)
        assertEquals("已检查。", registry.frameFor(restored.last())?.text ?: restored.last().text)
    }

    @Test fun `拆分聚合回复时排除先前独立阅读的正文并保留读到一半的终答`() {
        val earlier = reply("earlier", "先核对要求。", 1)
        val step = NativeExecutionStep("two", "ev", "read", "{}")
        val previous = reply("remote-acp-stream:attempt", "progressanswer", 4).copy(
            localPlaceholder = true,
            timelineSteps = listOf(ExecutionTimelineStep.ToolCallStep(step, 8)),
        )
        val progress = reply("archive-progress", "progress", 9)
        val tool = reply("history-tool:two", "", 10).copy(executionSteps = listOf(step))
        val answer = reply("archive-final", "answer", 12).copy(replyPhase = ReplyPhase.FINAL)
        val reading = reopen(previous, 11, earlier)
        val restored = reading.prepare(listOf(earlier, progress, tool, answer))
        val registry = StreamingPresentationRegistry(restored).also { it.reading = reading }
        registry.prepare(restored, true)
        assertEquals("ans", registry.frameFor(restored.last())?.text)
        assertEquals(8, reading.visibleOffset(progress))
        assertEquals(earlier.text.length, reading.visibleOffset(earlier))
        // 归档后的第一条先完成排版，不能让下一条已经核验的进度丢失。
        reading.drawn(progress, progress.text.length)
        assertEquals(3, reading.visibleOffset(answer))
    }

    @Test fun `恰好读完第一段时第二段从零开始`() {
        val previous = reply("remote-acp-stream:attempt", "progressanswer", 4).copy(localPlaceholder = true)
        val progress = reply("p", "progress", 9).copy(replyPhase = ReplyPhase.PROGRESS)
        val answer = reply("a", "answer", 12).copy(replyPhase = ReplyPhase.FINAL)
        val restored = reopen(previous, 8).prepare(listOf(progress, answer))
        assertEquals(0, restored.last().presentation?.resumeOffset)
    }

    @Test fun `过程和终答开头相同时只扣除已读的过程文字`() {
        val previous = reply("remote-acp-stream:attempt", "好。好。完成", 4).copy(localPlaceholder = true)
        val progress = reply("p", "好。", 4).copy(replyPhase = ReplyPhase.PROGRESS)
        val answer = reply("a", "好。完成", 5).copy(replyPhase = ReplyPhase.FINAL)
        val old = reply("old", "旧回答", 1).copy(generationId = "old")
        val question = reply("question", "本轮提问", 3).copy(isUser = true, sender = "user")
        val rows = listOf(question.copy(key = "old-question", generationId = "old"), old, question, progress, answer)
        val reading = reopen(previous, 2)
        val restored = reading.prepare(rows)
        assertEquals(0, restored.last().presentation?.resumeOffset)
        assertEquals(rows.map { it.key }, reading.visible(restored, false).map { it.key })
    }

    @Test fun `首段沿用原顺序号先完成排版也不影响终答续读`() {
        val previous = reply("remote-acp-stream:attempt", "先查。已完成", 4).copy(localPlaceholder = true)
        val progress = reply("p", "先查。", 4)
        val answer = reply("a", "已完成", 5)
        val reading = reopen(previous, 4)
        reading.prepare(listOf(progress, answer))
        assertEquals(1, reading.visibleOffset(answer))
        reading.drawn(progress, progress.text.length)
        assertEquals(1, reading.visibleOffset(answer))
    }

    @Test fun `跨轮同文或前文被修订时不继承聚合回复的阅读进度`() {
        val previous = reply("remote-acp-stream:attempt", "progressanswer", 4).copy(localPlaceholder = true)
        val progress = reply("p", "progress", 9)
        val answer = reply("a", "answer", 12)
        val question = reply("question", "下一轮", 10).copy(isUser = true, sender = "user")
        val another = "request:other"
        val archives = listOf(
            listOf(progress.copy(generationId = another), answer.copy(generationId = another)),
            listOf(progress, question, answer),
            listOf(progress.copy(endsExecutionSegment = true), answer),
            listOf(progress.copy(replyPhase = ReplyPhase.FINAL), answer),
            listOf(progress.copy(text = "Progress"), answer),
            listOf(previous, progress, answer),
        )
        archives.forEach { entries ->
            val reading = reopen(previous, 11)
            reading.prepare(entries)
            assertNull(reading.visibleOffset(entries.last()))
        }
    }

    private fun reopen(previous: TimelineEntry, offset: Int, earlier: TimelineEntry? = null): TimelineReadingPlayback {
        var saved: ConversationReadingProgress? = null
        val first = TimelineReadingPlayback(null) { progress, _ -> saved = progress }
        first.prepare(listOfNotNull(earlier, previous))
        if (earlier != null) first.drawn(earlier, earlier.text.length)
        first.drawn(previous, offset)
        first.flush()
        return TimelineReadingPlayback(requireNotNull(saved)) { _, _ -> }
    }

    private fun reply(key: String, text: String, order: Long) = TimelineEntry(
        key, "assistant", text, false, 0, false, null, generationId = "request:acp-local",
        presentation = StreamPresentationMetadata(SNAPSHOT, 1), orderSequence = order,
    )
}
