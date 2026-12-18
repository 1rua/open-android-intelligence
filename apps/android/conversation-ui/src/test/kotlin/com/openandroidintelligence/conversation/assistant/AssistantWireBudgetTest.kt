package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantWireBudgetTest : AssistantBridgeProtocolFixture() {
    @Test fun 活跃回复终态超过三万二千字仍完整保留() {
        val text = "完整正文👩🏽‍💻".repeat(5_000)
        val entry = assistantEntry("active", text)
        val (budgeted, _) = AssistantWireBudget.applyBudget(listOf(entry), protectedMessageId = entry.key)
        assertEquals(text, budgeted.single().text)
        assertEquals(text, decodeTimeline(requireNotNull(decodeState(encodeState(
            AssistantStateDto(timeline = budgeted.map { it.toDto() }),
        )))).single().text)
    }

    @Test fun 保护正文后面存在工具事实时仍不被字节预算丢弃() {
        val active = assistantEntry("active", "字".repeat(300_000))
        val trailing = assistantEntry("step", "工具事实").copy(executionFact = true)
        val (budgeted, _) = AssistantWireBudget.applyBudget(listOf(active, trailing), protectedMessageId = "active")
        assertEquals(listOf("active", "step"), budgeted.map { it.key })
        assertEquals(active.text, budgeted.first().text)
    }

    @Test
    fun oversizedSingleEntryIsTruncatedHeadAndTailWithMarker() {
        val head = "H".repeat(20_000)
        val middle = "M".repeat(20_000)
        val tail = "T".repeat(20_000)
        val original = head + middle + tail

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(listOf(assistantEntry("m1", original)))

        assertFalse("单条正文截断不算时间线丢弃", truncated)
        assertEquals(1, budgeted.size)
        val text = budgeted.single().text
        assertTrue("长度应受 32k 上限约束", text.length <= AssistantWireBudget.MAX_TEXT_CHARS)
        assertTrue("应插入截断标记", text.contains(TEXT_TRUNCATION_MARKER))
        assertTrue("开头应保留", text.startsWith("H"))
        assertTrue("结尾应保留", text.endsWith("T"))
        assertFalse("中间部分应被移除", text.contains("M".repeat(20_000)))
        assertTrue(budgeted.single().toDto().textTruncated)
    }

    @Test
    fun textAtExactlyTheLimitIsNotTouched() {
        val text = "x".repeat(AssistantWireBudget.MAX_TEXT_CHARS)
        val (budgeted, truncated) = AssistantWireBudget.applyBudget(listOf(assistantEntry("m1", text)))
        assertEquals(text, budgeted.single().text)
        assertFalse(truncated)
        assertFalse(budgeted.single().toDto().textTruncated)
    }

    @Test
    fun truncationNeverSplitsSurrogatePairs() {
        val emoji = "😀"
        val text = emoji.repeat(30_000)
        val (budgeted, _) = AssistantWireBudget.applyBudget(listOf(assistantEntry("m1", text)))
        val result = budgeted.single().text
        assertTrue(result.length <= AssistantWireBudget.MAX_TEXT_CHARS)
        for (index in result.indices) {
            if (result[index].isHighSurrogate()) {
                assertTrue("高代理必须紧跟低代理", index + 1 < result.length && result[index + 1].isLowSurrogate())
            }
            if (result[index].isLowSurrogate()) {
                assertTrue("低代理必须有前导高代理", index > 0 && result[index - 1].isHighSurrogate())
            }
        }
    }

    @Test
    fun totalPayloadBudgetDropsOldestEntriesUntilItFits() {
        val entries = (0 until 30).map { index -> assistantEntry("m$index", "x".repeat(50_000)) }

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(entries)

        assertTrue("总预算应触发丢弃", truncated)
        assertTrue(budgeted.size < entries.size)
        assertEquals("应保留最新条目", "m29", budgeted.last().key)
        assertFalse("应从最旧开始丢弃", budgeted.any { it.key == "m0" })
        assertEquals(
            "保留下来的条目必须连续且是原列表的后缀",
            entries.takeLast(budgeted.size).map { it.key },
            budgeted.map { it.key },
        )
        assertTrue(
            "截断后的时间线必须落在 512KB 内",
            AssistantWireBudget.timelinePayloadBytes(budgeted) <= AssistantWireBudget.MAX_PAYLOAD_BYTES,
        )
    }

    @Test
    fun entryCountIsCappedAtTwoHundred() {
        val entries = (0 until 250).map { index -> assistantEntry("m$index", "hi") }

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(entries)

        assertTrue(truncated)
        assertEquals(AssistantWireBudget.MAX_ENTRIES, budgeted.size)
        assertEquals("m249", budgeted.last().key)
        assertEquals("m50", budgeted.first().key)
    }

    @Test
    fun streamingTailIsNeverTruncatedNorDropped() {
        val hugeTail = "T".repeat(60_000)
        val entries = (0 until 20).map { index -> assistantEntry("m$index", "x".repeat(50_000)) } +
            assistantEntry("tail", hugeTail, streaming = true)

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(entries)

        assertTrue("前面的条目会被丢弃", truncated)
        val tail = budgeted.single { it.key == "tail" }
        assertEquals("流式尾条正文不得截断", hugeTail, tail.text)
        assertEquals("流式尾条必须留在最后", "tail", budgeted.last().key)
        assertFalse(tail.toDto().textTruncated)
    }

    @Test
    fun singleStreamingEntryIsLeftAlone() {
        val huge = "S".repeat(80_000)

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(listOf(assistantEntry("only", huge, streaming = true)))

        assertFalse(truncated)
        assertEquals(huge, budgeted.single().text)
    }

    @Test
    fun budgetWithinLimitsReportsNoTruncation() {
        val entries = (0 until 5).map { index -> assistantEntry("m$index", "短消息 $index") }

        val (budgeted, truncated) = AssistantWireBudget.applyBudget(entries)

        assertFalse(truncated)
        assertEquals(entries, budgeted)
        assertFalse(budgeted.any { it.toDto().textTruncated })
    }
}

abstract class AssistantBridgeProtocolFixture {
    internal fun assistantEntry(
        key: String,
        text: String,
        streaming: Boolean = false,
    ): TimelineEntry = TimelineEntry(
        key = key,
        sender = "assistant",
        text = text,
        isUser = false,
        timestamp = 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        isStreaming = streaming,
    )
}
