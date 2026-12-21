package com.openandroidintelligence.conversation.assistant

import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantDeviceSourceTest {
    private val head = AssistantTimelineEntryDto(
        id = "first", sender = "user", generationId = "turn", text = """<device_context>{"deviceId":"demo",""",
    )
    private val tail = head.copy(id = "second", text = """"tag":"reference"}</device_context>示例""")

    @Test fun `助理保留同轮中能够连成普通字段示例的相邻用户原文`() {
        val entries = decodeTimeline(AssistantStateDto(timeline = listOf(head, tail)))
        assertEquals(listOf(head.text, tail.text), entries.map { it.text })
    }

    @Test fun `截断和异轮内容不构成完整示例`() {
        for (rows in listOf(listOf(head), listOf(head.copy(textTruncated = true), tail),
            listOf(head, tail.copy(generationId = "other")), listOf(head, tail.copy(sender = "assistant")))) {
            assertEquals(false, decodeTimeline(AssistantStateDto(timeline = rows)).any { it.key == head.id })
        }
    }

    @Test fun `真实来源与相邻的独立标签不触发恢复`() {
        val actual = tail.copy(text = """"deviceName":"样机","source":"oai-android"}</device_context>问题""")
        for (row in listOf(actual, tail.copy(text = "单独提到 </device_context> 标签"))) {
            val entries = decodeTimeline(AssistantStateDto(timeline = listOf(head, row)))
            assertEquals(false, entries.any { it.key == head.id })
        }
    }
}
