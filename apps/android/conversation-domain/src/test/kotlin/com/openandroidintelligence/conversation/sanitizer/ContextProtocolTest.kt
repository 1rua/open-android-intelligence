package com.openandroidintelligence.conversation.sanitizer

import com.openandroidintelligence.conversation.model.MessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextProtocolTest : ContextSanitizerFixture() {
    @Test
    fun `用户消息中段独立行严格标签与分块注入精准剥离且不误杀行内讨论`() {
        val midStandaloneUser = "请帮我分析这张日志截图\n<system-reminder>\n自动附加上下文\n</system-reminder>\n./attachments/crash.png"
        assertEquals(
            "请帮我分析这张日志截图\n./attachments/crash.png",
            ContextInjectionFilter.sanitizeText(midStandaloneUser, role = ContextInjectionFilter.SenderRole.USER),
        )

        // 行内自然语言讨论严格标签不得误杀
        val inlineDiscuss = "请问 <system-reminder>demo</system-reminder> 在提示词里起什么作用？"
        assertEquals(
            inlineDiscuss,
            ContextInjectionFilter.sanitizeText(inlineDiscuss, role = ContextInjectionFilter.SenderRole.USER),
        )

        // 多分块场景：用户正文 + 独立系统提醒分块 + 附件路径分块（保留相邻合法文本间的换行分隔）
        val multiPart = ContextInjectionFilter.sanitizeParts(
            parts = listOf(
                MessagePart.Text("请帮我看看这个报错"),
                MessagePart.Text("<system-reminder>internal context</system-reminder>"),
                MessagePart.Text("\n./attachments/log.txt"),
            ),
            role = ContextInjectionFilter.SenderRole.USER,
            streaming = false,
        )
        assertEquals(
            "请帮我看看这个报错\n./attachments/log.txt",
            multiPart.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value },
        )

        val multiLineTrailingNewline = ContextInjectionFilter.sanitizeParts(
            parts = listOf(
                MessagePart.Text("第一行\n"),
                MessagePart.Text("<system-reminder>internal context</system-reminder>"),
                MessagePart.Text("第二行"),
            ),
            role = ContextInjectionFilter.SenderRole.USER,
            streaming = false,
        )
        assertEquals(
            "第一行\n第二行",
            multiLineTrailingNewline.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value },
        )
    }

    @Test
    fun `协议来源与块类型和条目类型判定覆盖所有注入类别`() {
        assertTrue(ContextInjectionFilter.isInjectedSourceKind("hook"))
        assertTrue(ContextInjectionFilter.isInjectedSourceKind("compaction"))
        assertTrue(ContextInjectionFilter.isInjectedSourceKind("schedule"))
        assertTrue(ContextInjectionFilter.isInjectedSourceKind("system_auto"))
        assertFalse(ContextInjectionFilter.isInjectedSourceKind("user"))
        assertFalse(ContextInjectionFilter.isInjectedSourceKind("rpc"))
        assertFalse(ContextInjectionFilter.isInjectedSourceKind("client"))

        assertTrue(ContextInjectionFilter.isHiddenContentBlockType("system_reminder"))
        assertTrue(ContextInjectionFilter.isHiddenContentBlockType("hook-prompt"))
        assertFalse(ContextInjectionFilter.isHiddenContentBlockType("text"))

        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("hookPrompt"))
        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("contextCompaction"))
        assertFalse(ContextInjectionFilter.isHiddenProtocolItemType("commandExecution"))

        for (toolMsgType in listOf("toolresult", "function_response", "functionresponse", "function_call_output", "functioncalloutput")) {
            assertNull(
                "messageType=$toolMsgType 应作为内部结果消息被过滤",
                ContextInjectionFilter.projectMessage(msg(id = "tr-$toolMsgType", sender = "user", text = "raw output", messageType = toolMsgType)),
            )
        }
    }

    @Test
    fun `antml通配标签与带属性多词标签和AGENTS纯Markdown正文与跨块代码围栏保护均准确生效`() {
        // 1. antml:* / antml_* 及真实 Agent 注入标签（ide_opened_file / subagent_notification / turn_aborted / local-command-stderr 等）
        val agentTags = listOf(
            "<antml:cite>doc-1</antml:cite>",
            "<antml_thinking_instructions>hidden</antml_thinking_instructions>",
            "<ide_opened_file>/repo/Main.kt</ide_opened_file>",
            "<ide_selection>line 1-10</ide_selection>",
            "<subagent_notification>worker done</subagent_notification>",
            "<turn_aborted>interrupted</turn_aborted>",
            "<fast_mode_info>fast</fast_mode_info>",
            "<local-command-stderr>warn</local-command-stderr>",
            "<mcp_instructions>use mcp</mcp_instructions>",
            "<personality_spec>concise</personality_spec>",
            "<permissions instructions scope=\"workspace\">strict sandbox</permissions instructions>",
        ).joinToString("\n") + "\n\n真正的问题内容"
        assertEquals(
            "真正的问题内容",
            ContextInjectionFilter.sanitizeText(agentTags, role = ContextInjectionFilter.SenderRole.USER),
        )

        verifyTrailingTagsAndContinuation()

        // 4. AGENTS.md 纯 Markdown 规则段落（紧跟空行后以列表/标题书写）完整剥离，且不误伤直接跟用户正文
        val agentsMarkdownRules = "# AGENTS.md instructions for /repo/app\n\n## Rules\n- Always run unit tests\n- Use relative paths\n\n修复构建脚本"
        assertEquals(
            "修复构建脚本",
            ContextInjectionFilter.sanitizeText(agentsMarkdownRules, role = ContextInjectionFilter.SenderRole.USER),
        )
        val agentsDirectQuestion = "# AGENTS.md instructions for /repo/app\n\n修复构建脚本"
        assertEquals(
            "修复构建脚本",
            ContextInjectionFilter.sanitizeText(agentsDirectQuestion, role = ContextInjectionFilter.SenderRole.USER),
        )

        verifySplitCodeFence()
    }

    private fun verifySplitCodeFence() {
        // 5. 多分块文本中围栏代码块跨分块切分时，严禁误剥代码块内的 <system-reminder>
        val splitFencedCode = ContextInjectionFilter.sanitizeParts(
            parts = listOf(
                MessagePart.Text("示例：\n```xml\n"),
                MessagePart.Text("<system-reminder>example inside fence</system-reminder>"),
                MessagePart.Text("\n```"),
            ),
            role = ContextInjectionFilter.SenderRole.ASSISTANT,
            streaming = false,
        )
        assertEquals(
            "示例：\n```xml\n<system-reminder>example inside fence</system-reminder>\n```",
            splitFencedCode.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value },
        )
    }

    private fun verifyTrailingTagsAndContinuation() {
        // 2. 尾部带多词标签的剥离
        val trailingMultiWord = "真实回答正文\n\n<permissions instructions>\nsandbox policy\n</permissions instructions>"
        assertEquals(
            "真实回答正文",
            ContextInjectionFilter.sanitizeText(trailingMultiWord, role = ContextInjectionFilter.SenderRole.ASSISTANT),
        )

        // 3. 带前导空白且无冒号的 Claude 续接摘要前缀
        val colonlessContinuation = "\nThis session is being continued from a previous conversation that ran out of context.\n\n继续定位崩溃"
        assertEquals(
            "继续定位崩溃",
            ContextInjectionFilter.sanitizeText(colonlessContinuation, role = ContextInjectionFilter.SenderRole.USER),
        )
    }

    @Test
    fun `保留用户消息里的普通XML示例同时剥离确有注入特征的tools上下文信封`() {
        val ordinaryXmlExample = "<tools><tool>calculator</tool></tools>\n\n请解释这段 XML"
        assertEquals(
            ordinaryXmlExample,
            ContextInjectionFilter.sanitizeText(ordinaryXmlExample, role = ContextInjectionFilter.SenderRole.USER),
        )
        val projectedXml = ContextInjectionFilter.projectMessage(msg(id = "u-xml", sender = "user", text = ordinaryXmlExample))
        assertNotNull(projectedXml)
        assertEquals(ordinaryXmlExample, textOf(projectedXml!!))

        val ordinaryMemoryXml = "<memory><item>alpha</item></memory>\n\n帮我转成 JSON"
        assertEquals(
            ordinaryMemoryXml,
            ContextInjectionFilter.sanitizeText(ordinaryMemoryXml, role = ContextInjectionFilter.SenderRole.USER),
        )

        // 对照：显式系统注入属性、Markdown/TOOLS.md 指令信封与 JSON Schema 工具声明仍可靠剥离。
        val attrInjectedTools = "<tools source=\"system\"><tool>bash</tool></tools>\n\n请解释这段 XML"
        assertEquals(
            "请解释这段 XML",
            ContextInjectionFilter.sanitizeText(attrInjectedTools, role = ContextInjectionFilter.SenderRole.USER),
        )

        val markdownInjectedTools = "<tools>\n# TOOLS.md\nYou have access to the following tools:\n- read_file\n</tools>\n\n请解释这段 XML"
        assertEquals(
            "请解释这段 XML",
            ContextInjectionFilter.sanitizeText(markdownInjectedTools, role = ContextInjectionFilter.SenderRole.USER),
        )

        val schemaInjectedTools = "<tools>\n{\"type\":\"function\",\"function\":{\"name\":\"bash\",\"parameters\":{\"type\":\"object\",\"properties\":{}}}}\n</tools>\n\n帮我看下报错"
        assertEquals(
            "帮我看下报错",
            ContextInjectionFilter.sanitizeText(schemaInjectedTools, role = ContextInjectionFilter.SenderRole.USER),
        )

        val hostPrefix = "<environment_context><cwd>/repo</cwd></environment_context>\n"
        val chainedInjectedTools = hostPrefix + attrInjectedTools
        assertEquals(
            "请解释这段 XML",
            ContextInjectionFilter.sanitizeText(chainedInjectedTools, role = ContextInjectionFilter.SenderRole.USER),
        )
        val projectedWithPrefix = ContextInjectionFilter.projectMessage(
            msg(id = "u-xml-with-host-prefix", sender = "user", text = hostPrefix + ordinaryXmlExample),
        )
        assertNotNull(projectedWithPrefix)
        assertEquals(ordinaryXmlExample, textOf(projectedWithPrefix!!))
    }

    @Test
    fun `Codex历史内部条目名称与sanitizeTitleText完整标题保留及注入剥离均生效`() {
        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("codex.compaction"))
        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("codex.hookPrompt"))
        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("contextCompaction"))
        assertTrue(ContextInjectionFilter.isHiddenProtocolItemType("hookPrompt"))
        assertFalse(ContextInjectionFilter.isHiddenProtocolItemType("commandExecution"))
        assertFalse(ContextInjectionFilter.isHiddenProtocolItemType("read_file"))

        val longTitle172 = "会话标题  前缀-" + "长".repeat(156) + "-完整尾部72"
        assertEquals(172, longTitle172.length)
        assertEquals("sanitizeSummaryText 仍按 160 字截断摘要", 160, ContextInjectionFilter.sanitizeSummaryText(longTitle172).length)
        assertEquals("版本 复盘 补记", ContextInjectionFilter.sanitizeSummaryText("版本  复盘\n\n补记"))
        assertEquals("sanitizeTitleText 必须完整保留 172 字标题及连续空格", longTitle172, ContextInjectionFilter.sanitizeTitleText(longTitle172))

        val injectedLongTitle = "<environment_context><cwd>/app</cwd></environment_context>\n$longTitle172"
        assertEquals(
            "含注入信封的长标题应剥离注入并完整保留剩余 172 字正文",
            longTitle172,
            ContextInjectionFilter.sanitizeTitleText(injectedLongTitle),
        )
        assertEquals("", ContextInjectionFilter.sanitizeTitleText("<system-reminder>only internal</system-reminder>"))
    }
}
