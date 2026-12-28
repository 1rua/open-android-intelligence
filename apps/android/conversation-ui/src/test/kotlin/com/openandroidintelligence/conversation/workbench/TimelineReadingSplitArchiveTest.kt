package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.LIVE
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin.SNAPSHOT
import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.StreamPresentationMetadata
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.readingPrefixDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 验证归档将实时占位回复拆分为多条连续分段行时的已读进度承接与隔离。 */
class TimelineReadingSplitArchiveTest {

    @Test
    fun `单行归档仍按原有升级语义承接已读进度`() {
        val text = "完整的回复正文"
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = text, offset = text.length)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val archived = entry("msg-1", text, clientId = "c1")
        val prepared = reading.prepare(listOf(user("u1", "问"), archived))

        assertEquals(text.length, reading.visibleOffset(archived))
        assertNull(prepared.single { it.key == "msg-1" }.presentation?.resumeOffset)
    }

    @Test
    fun `拆分AB已全读完时两段均已读完且尾段绝不从零重播`() {
        val partA = "第一段回答。"
        val partB = "第二段补充说明。"
        val joined = partA + partB
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = joined, offset = joined.length)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-a", partA, clientId = "c1")
        val segB = entry("msg-b", partB, clientId = "c1")
        val prepared = reading.prepare(listOf(user("u1", "问"), segA, segB))

        assertEquals(partA.length, reading.visibleOffset(segA))
        assertEquals(partB.length, reading.visibleOffset(segB))
        assertNull(prepared.single { it.key == "msg-a" }.presentation?.resumeOffset)
        assertNull("尾段已全读完绝不能从 0 重播", prepared.single { it.key == "msg-b" }.presentation?.resumeOffset)
    }

    @Test
    fun `拆分AB读到尾段中间时首段已读完且尾段从对应局部位置接续`() {
        val partA = "第一段回答。"
        val partB = "第二段补充说明很长。"
        val joined = partA + partB
        val readInB = 4
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = joined, offset = partA.length + readInB)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-a", partA, clientId = "c1")
        val segB = entry("msg-b", partB, clientId = "c1")
        val prepared = reading.prepare(listOf(user("u1", "问"), segA, segB))

        assertEquals(partA.length, reading.visibleOffset(segA))
        assertEquals(readInB, reading.visibleOffset(segB))
        assertNull(prepared.single { it.key == "msg-a" }.presentation?.resumeOffset)
        assertEquals(readInB, prepared.single { it.key == "msg-b" }.presentation?.resumeOffset)
    }

    @Test
    fun `拆分正文摘要不匹配时视为正文更正不继承已读位置`() {
        val joined = "第一段回答。第二段补充说明。"
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = joined, offset = joined.length)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-a", "第一段改写。", clientId = "c1")
        val segB = entry("msg-b", "第二段补充说明。", clientId = "c1")
        val prepared = reading.prepare(listOf(user("u1", "问"), segA, segB))

        assertNull(reading.visibleOffset(segA))
        assertNull(reading.visibleOffset(segB))
        assertNull(prepared.single { it.key == "msg-b" }.presentation?.resumeOffset)
    }

    @Test
    fun `不同clientId的跨轮同文绝不继承已读位置`() {
        val partA = "第一段回答。"
        val partB = "第二段补充。"
        val joined = partA + partB
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = joined, offset = joined.length)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val round1A = entry("msg-1a", partA, clientId = "c1")
        val round2B = entry("msg-2b", partB, clientId = "c2")
        reading.prepare(listOf(user("u1", "问1"), round1A, user("u2", "问2"), round2B))

        assertNull(reading.visibleOffset(round2B))
    }

    @Test
    fun `相同clientId但被用户提问隔开的跨轮分段绝不合并承接`() {
        val partA = "第一段回答。"
        val partB = "第二段补充。"
        val joined = partA + partB
        val mark = placeholderMark("remote-stream:1", clientId = "c1", text = joined, offset = joined.length)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-a", partA, clientId = "c1")
        val segB = entry("msg-b", partB, clientId = "c1")
        reading.prepare(listOf(user("u1", "问1"), segA, user("u2", "问2"), segB))

        assertNull(reading.visibleOffset(segA))
        assertNull(reading.visibleOffset(segB))
    }

    @Test
    fun `重复字拆分读到第2字时两段可见偏移严格为1和1`() {
        val mark = placeholderMark("remote-stream:dup", clientId = "c1", text = "哈哈哈哈", offset = 2)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-dup-a", "哈", clientId = "c1")
        val segB = entry("msg-dup-b", "哈哈哈", clientId = "c1")
        val prepared = reading.prepare(listOf(user("u1", "问"), segA, segB))

        assertEquals(listOf(1, 1), listOf(reading.visibleOffset(segA), reading.visibleOffset(segB)))
        assertEquals(1, prepared.single { it.key == "msg-dup-b" }.presentation?.resumeOffset)
    }

    @Test
    fun `首段确认排版后再次准备时间线仍保留尾段续读偏移`() {
        val mark = placeholderMark("remote-stream:abc", clientId = "c1", text = "ABC", offset = 2)
        val reading = TimelineReadingPlayback(ConversationReadingProgress(listOf(mark))) { _, _ -> }
        val segA = entry("msg-abc-a", "A", clientId = "c1")
        val segB = entry("msg-abc-b", "BC", clientId = "c1")
        val rows = listOf(user("u1", "问"), segA, segB)
        reading.prepare(rows)
        reading.drawn(segA, 1)

        val reprised = reading.prepare(rows)
        assertEquals(1, reprised.single { it.key == "msg-abc-b" }.presentation?.resumeOffset)
        assertEquals(1, reading.visibleOffset(segB))
    }

    private fun placeholderMark(key: String, clientId: String, text: String, offset: Int) = ReplyReadingMark(
        key = key,
        generationId = "gen-1",
        clientId = clientId,
        offset = offset,
        prefixDigest = readingPrefixDigest(text, offset),
        placeholder = true,
    )

    private fun entry(key: String, text: String, clientId: String) = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 1L,
        pendingAcceptance = false,
        batchGroupId = null,
        clientMessageId = ClientMessageId(clientId),
        generationId = "gen-1",
        presentation = StreamPresentationMetadata(SNAPSHOT, 1),
    )

    private fun user(key: String, text: String) = TimelineEntry(
        key = key,
        sender = "user",
        text = text,
        isUser = true,
        timestamp = 1L,
        pendingAcceptance = false,
        batchGroupId = null,
        presentation = StreamPresentationMetadata(LIVE, 1),
    )
}
