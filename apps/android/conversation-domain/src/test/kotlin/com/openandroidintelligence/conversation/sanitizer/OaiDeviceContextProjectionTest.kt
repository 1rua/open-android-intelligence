package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OaiDeviceContextProjectionTest {
    @Test fun `设备来源剥离后保留原始用户标签与标题且思考偏移不丢失`() {
        val prefixes = listOf("$deviceContext\n\n", "<environment_context><cwd>/repo</cwd></environment_context>\n$deviceContext\n\n")
        for (prefix in prefixes) {
            for (original in listOf("<user_input>原文</user_input>", "# User Message\n原文")) {
                val cleaned = ContextInjectionFilter.sanitizeParts(
                    parts = listOf(MessagePart.Text(prefix + original)),
                    role = SenderRole.USER,
                    reasoning = listOf(MessageReasoning("r1", "思考", prefix.length + original.length, true)),
                )
                assertEquals(listOf(MessagePart.Text(original)), cleaned.parts)
                assertEquals(original.length, cleaned.reasoning.single().bodyOffset)
            }
        }
    }

    @Test fun `设备来源截断也不会出现在会话名称摘要和通知里`() {
        val truncated = "<device_context>{\"deviceId\":\"client\",\"deviceName\":\"手机"
        assertEquals("", ContextInjectionFilter.sanitizeTitleText(truncated))
        assertEquals("", ContextInjectionFilter.sanitizeSummaryText(truncated))
        assertEquals("", ContextInjectionFilter.sanitizeNotificationPreview(truncated))
        assertNull(ContextInjectionFilter.filterNotificationPreview(sender = "assistant", rawText = truncated))
        assertEquals("已完成检查", ContextInjectionFilter.sanitizeTitleText("已完成检查\n$truncated"))
        val example = "<device_context> 这个标签表示什么？"
        assertEquals(example, ContextInjectionFilter.sanitizeTitleText(example))
    }

    @Test fun `只有 OAI 的完整来源结构才触发保持原稿规则`() {
        val escapedName = "<device_context>{\"source\":\"oai-android\",\"deviceName\":\"名称\\u003e\\\"\",\"deviceId\":\"client\"}</device_context>"
        assertTrue(ContextInjectionFilter.hasLeadingOaiDeviceContext(escapedName))
        val otherSource = "<device_context>{\"source\":\"other\",\"deviceName\":\"手机\",\"deviceId\":\"client\"}</device_context>"
        assertFalse(ContextInjectionFilter.hasLeadingOaiDeviceContext(otherSource))
        val wrapped = "$otherSource\n<user_input>实际问题</user_input>"
        assertEquals("实际问题", ContextInjectionFilter.sanitizeText(wrapped, SenderRole.USER))
    }

    @Test fun `正常设备信封的所有非空未闭合前缀都等待收齐且无关输入立即放行`() {
        for (end in 1 until deviceContext.length) {
            assertTrue(ContextInjectionFilter.hasIncompleteOaiDeviceContext(deviceContext.substring(0, end)))
        }
        assertFalse(ContextInjectionFilter.hasIncompleteOaiDeviceContext(deviceContext))
        assertFalse(ContextInjectionFilter.hasIncompleteOaiDeviceContext("<demo>"))
        assertFalse(ContextInjectionFilter.hasIncompleteOaiDeviceContext("<device_context>{\"other\":"))
        assertFalse(ContextInjectionFilter.hasIncompleteOaiDeviceContext("<device_context>{\"source\":\"another-provider\""))
    }

    private companion object {
        const val deviceContext = "<device_context>{\"deviceId\":\"client\",\"deviceName\":\"手机\",\"source\":\"oai-android\"}</device_context>"
    }
}
