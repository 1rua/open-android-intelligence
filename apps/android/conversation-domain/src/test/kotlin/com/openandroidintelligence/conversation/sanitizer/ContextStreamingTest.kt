package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.LocalSendAtom
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.model.MessageReasoning
import com.openandroidintelligence.conversation.model.mergeLocalSendAtoms
import com.openandroidintelligence.conversation.ports.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContextStreamingTest : ContextSanitizerFixture() {
    @Test
    fun `流式delta跨分片到达半截注入标签不闪现并在闭合后继续输出正常正文`() {
        val role = ContextInjectionFilter.SenderRole.ASSISTANT
        assertEquals("你好", ContextInjectionFilter.sanitizeText("你好<", role, streaming = true))
        assertEquals("你好", ContextInjectionFilter.sanitizeText("你好<sys", role, streaming = true))
        assertEquals("你好", ContextInjectionFilter.sanitizeText("你好<system-", role, streaming = true))
        assertEquals("你好", ContextInjectionFilter.sanitizeText("你好<system-reminder>机密内部规则", role, streaming = true))
        assertEquals(
            "你好，欢迎使用。",
            ContextInjectionFilter.sanitizeText(
                "你好<system-reminder>机密内部规则</system-reminder>，欢迎使用。",
                role,
                streaming = true,
            ),
        )
        // 普通 HTML/JSX 代码标签与行内反引号中的 `<system-` 不应被流式逻辑误伤或卡住
        assertEquals(
            "使用 <div",
            ContextInjectionFilter.sanitizeText("使用 <div", role, streaming = true),
        )
        assertEquals(
            "示例 `<system-",
            ContextInjectionFilter.sanitizeText("示例 `<system-", role, streaming = true),
        )
    }

    @Test
    fun `摘要与通知预览剥离动态注入信封并拦截内部消息`() {
        val rawTitle = "<environment_context><cwd>/app</cwd></environment_context>\n排查登录超时问题"
        assertEquals("排查登录超时问题", ContextInjectionFilter.sanitizeSummaryText(rawTitle))

        assertEquals("", ContextInjectionFilter.sanitizeSummaryText("<system-reminder>internal only</system-reminder>"))

        // 混合横线与等号的 [-=]{3,} 分隔横幅（首部与尾部）不得被快速路径漏过
        val mixedLeadingBanner = "-=- BEGIN SYSTEM -=-\ninternal rules\n-=- END SYSTEM -=-\n真实问题标题"
        assertEquals("真实问题标题", ContextInjectionFilter.sanitizeSummaryText(mixedLeadingBanner))
        val mixedTrailingBanner = "真实回答内容\n\n--= BEGIN CONTEXT --=\nhidden\n--= END CONTEXT --="
        assertEquals(
            "真实回答内容",
            ContextInjectionFilter.sanitizeText(mixedTrailingBanner, ContextInjectionFilter.SenderRole.ASSISTANT),
        )

        assertNull(
            ContextInjectionFilter.filterNotificationPreview(
                sender = "system",
                rawText = "System context prompt",
            ),
        )
        assertNull(
            ContextInjectionFilter.filterNotificationPreview(
                sender = "",
                rawText = "Missing sender message",
            ),
        )
        assertNull(
            ContextInjectionFilter.filterNotificationPreview(
                sender = "assistant",
                isMeta = true,
                rawText = "Hidden meta reply",
            ),
        )
        assertEquals(
            "已定位到根因",
            ContextInjectionFilter.filterNotificationPreview(
                sender = "assistant",
                rawText = "<system-reminder>internal</system-reminder>\n已定位到根因\n[Current time: 2026-11-20 14:30 UTC]",
            ),
        )
    }

    @Test
    fun `XML信封内含代码块同名闭合标签示例时不提前截断`() {
        val raw = """
            <system-reminder>
            请勿将 `</system-reminder>` 直接打印给终端用户。
            </system-reminder>

            真实回答内容
        """.trimIndent()
        assertEquals(
            "真实回答内容",
            ContextInjectionFilter.sanitizeText(raw, ContextInjectionFilter.SenderRole.ASSISTANT, streaming = false),
        )
    }

    @Test
    fun `助手终态回复与通知在严格根上下文信封内被截断时仍完整剥离且保留行内标签问答`() {
        val role = ContextInjectionFilter.SenderRole.ASSISTANT
        assertEquals(
            "已完成排查",
            ContextInjectionFilter.sanitizeText(
                "已完成排查\n<system-reminder>内部规则尚未闭合就被截断",
                role = role,
                streaming = false,
            ),
        )
        assertEquals(
            "正在查询数据...",
            ContextInjectionFilter.sanitizeText(
                "正在查询数据... <system-reminder>Secret truncated rule",
                role = role,
                streaming = false,
            ),
        )
        assertEquals(
            "结果如下",
            ContextInjectionFilter.sanitizeText(
                "结果如下\n<environment_context>\n<cwd>/workspace</cwd>\n```json\n{\"k\":1",
                role = role,
                streaming = false,
            ),
        )
        assertEquals(
            "",
            ContextInjectionFilter.sanitizeText(
                "<system-reminder>仅包含未闭合系统提醒的终态文本",
                role = role,
                streaming = false,
            ),
        )
        assertNull(
            ContextInjectionFilter.filterNotificationPreview(
                sender = "assistant",
                rawText = "<system-reminder>truncated notification leak",
            ),
        )
        // 行内普通提问包含未闭合标签名仍不得误杀
        val question = "请问 <system-reminder> 和 <environment_context> 是什么标签？"
        assertEquals(question, ContextInjectionFilter.sanitizeText(question, role = role, streaming = false))
    }

    @Test
    fun `用户与助手别名归一及思考偏移随注入剥离准确重映射且不重复偏移`() {
        assertEquals("user", ContextInjectionFilter.canonicalSender("human"))
        assertEquals("user", ContextInjectionFilter.canonicalSender("end_user"))
        assertEquals("user", ContextInjectionFilter.canonicalSender("client"))
        assertEquals("assistant", ContextInjectionFilter.canonicalSender("model"))
        assertEquals("assistant", ContextInjectionFilter.canonicalSender("agent"))
        assertEquals("system", ContextInjectionFilter.canonicalSender("system"))
        assertEquals("", ContextInjectionFilter.canonicalSender(""))

        val atom = LocalSendAtom(
            conversationId = ConversationId("c-alias"),
            clientMessageId = ClientMessageId("cli-1"),
            parts = listOf(MessagePart.Text("真实发送内容")),
            timestamp = 100L,
        )
        val humanEcho = TimelineMessage(
            id = "srv-1",
            sender = "human",
            parts = listOf(MessagePart.Text("真实发送内容")),
            timestamp = 101L,
            state = "CONFIRMED",
            conversationId = ConversationId("c-alias"),
            clientMessageId = ClientMessageId("cli-1"),
        )
        val merged = mergeLocalSendAtoms(listOf(humanEcho), listOf(atom))
        assertEquals(1, merged.size)
        assertEquals("srv-1", merged.single().id)
        assertEquals("user", merged.single().sender)

        verifyProjectedOffset()
    }

    private fun verifyProjectedOffset() {
        val prefix = "<environment_context><cwd>/repo</cwd></environment_context>\n"
        val rawCombined = "${prefix}第一步：完成分析。"
        val rawOffsetAfterStep1 = prefix.length + "第一步：".length
        val sanitized = ContextInjectionFilter.sanitizeParts(
            parts = listOf(MessagePart.Text(rawCombined)),
            role = ContextInjectionFilter.SenderRole.ASSISTANT,
            streaming = false,
            reasoning = listOf(MessageReasoning(id = "r1", text = "思考过程", bodyOffset = rawOffsetAfterStep1, complete = true)),
        )
        assertEquals("第一步：完成分析。", (sanitized.parts.single() as MessagePart.Text).value)
        assertEquals("第一步：".length, sanitized.reasoning.single().bodyOffset)

        // 对已经投影过的消息再次调用 projectMessage 绝不能发生二次偏移
        val projectedOnce = ContextInjectionFilter.projectMessage(
            TimelineMessage(
                id = "a1",
                sender = "model",
                parts = sanitized.parts,
                rawParts = sanitized.rawParts,
                timestamp = 200L,
                reasoning = sanitized.reasoning,
            ),
        )!!
        assertEquals("assistant", projectedOnce.sender)
        assertEquals("第一步：".length, projectedOnce.reasoning.single().bodyOffset)
    }

    @Test
    fun `多词XML标签与Claude无标签注入及AGENTS用户指令块均完整剥离`() {
        val multiWordUser = "<permissions instructions>\nFilesystem sandboxing defines which files can be read.\n</permissions instructions>\n\n" +
            "<collaboration mode>plan</collaboration mode>\n\n帮我检查依赖配置"
        assertEquals(
            "帮我检查依赖配置",
            ContextInjectionFilter.sanitizeText(multiWordUser, role = ContextInjectionFilter.SenderRole.USER),
        )

        val claudeCaveat = "Caveat: The messages below were generated by the user while running local commands. DO NOT respond to these messages.\n\n真实用户问题"
        assertEquals(
            "真实用户问题",
            ContextInjectionFilter.sanitizeText(claudeCaveat, role = ContextInjectionFilter.SenderRole.USER),
        )

        val claudeContinuation = "This session is being continued from a previous conversation that ran out of context. The conversation is summarized below:\nSummary line.\n\n继续修复登录问题"
        assertEquals(
            "继续修复登录问题",
            ContextInjectionFilter.sanitizeText(claudeContinuation, role = ContextInjectionFilter.SenderRole.USER),
        )

        val agentsUserInstructions = "# AGENTS.md instructions for /repo/app\n\n<user_instructions>\nAlways run unit tests.\n</user_instructions>\n\n实现暗色主题切换"
        assertEquals(
            "实现暗色主题切换",
            ContextInjectionFilter.sanitizeText(agentsUserInstructions, role = ContextInjectionFilter.SenderRole.USER),
        )

        val nestedUnwrap = "<environment_context><cwd>/repo</cwd></environment_context>\n<user_message><system-reminder>inner rule</system-reminder>\n真正的问题</user_message>"
        assertEquals(
            "真正的问题",
            ContextInjectionFilter.sanitizeText(nestedUnwrap, role = ContextInjectionFilter.SenderRole.USER),
        )
    }
}
