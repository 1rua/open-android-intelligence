package com.openandroidintelligence.conversation.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown `<details>` 深度边界回归测试（对应 PR #314 外部复审第 2 轮发现）：
 * 覆盖围栏工具块与 XML 工具块流式缩进一致性、多块公式共享行索引、跨标题反引号止界、
 * 折叠内围栏 `<tool_call>` 保护、围栏闭合相对缩进、行内公式标签保护、引用内流式半截标签与无引号斜杠属性值。
 */
class MarkdownDetailsBoundaryTest {

    @Test
    fun fencedToolCallAndXmlToolCallMatchBetweenFullAndStreamingTailIndent() {
        val fencedPrefix = "```tool:read\ncat demo.txt\n```\n\n"
        val fencedFull = "${fencedPrefix}    <details open>正文</details>"
        val fencedFullBlocks = MarkdownParser.parse(fencedFull)
        assertTrue(fencedFullBlocks[0] is TimelineBlock.ToolCallBlock)
        assertTrue("围栏工具块后的 4 空格缩进尾段在全量解析应保持普通段落", fencedFullBlocks[1] is TimelineBlock.Paragraph)
        val fencedCache = StreamingMarkdownCache()
        fencedCache.parse(fencedPrefix)
        assertEquals("围栏工具块后接 4 空格尾段时增量与全量必须一致", fencedFullBlocks, fencedCache.parse(fencedFull).blocks)

        val xmlPrefix = "<tool_call name=\"read\">cat demo.txt</tool_call>\n\n"
        val xmlFull = "${xmlPrefix}    <details open>正文</details>"
        val xmlFullBlocks = MarkdownParser.parse(xmlFull)
        val xmlCache = StreamingMarkdownCache()
        xmlCache.parse(xmlPrefix)
        assertEquals("XML 工具块后接尾段时增量与全量必须一致", xmlFullBlocks, xmlCache.parse(xmlFull).blocks)
    }

    @Test
    fun manyMathBlocksBeforeDetailsUseSharedLineIndexCleanly() {
        val manyMath = buildString {
            repeat(256) { index ->
                append("$\$x_").append(index).append("$$\n")
            }
            append("\n<details open>\n<summary>尾卡</summary>\n结果\n</details>")
        }
        val blocks = MarkdownParser.parse(manyMath)
        assertEquals(257, blocks.size)
        assertTrue(blocks.last() is TimelineBlock.DetailsBlock)
        assertEquals("尾卡", (blocks.last() as TimelineBlock.DetailsBlock).summary)
    }

    @Test
    fun unclosedBacktickStopsAtMarkdownHeadingBoundaryInBothDirections() {
        val beforeHeading = """
            正文有一个 `
            # 新章节
            <details open>
            这里有 `inline`
            </details>
        """.trimIndent()
        val blocks = MarkdownParser.parse(beforeHeading)
        assertTrue("未闭合反引号不得跨过 ATX 标题吞掉后续折叠块", blocks.any { it is TimelineBlock.DetailsBlock })

        val insideDetails = """
            <details open>
            <summary>卡内</summary>
            未闭合反引号 `
            </details>
            # 外部标题 `tick`
        """.trimIndent()
        val closedBlocks = MarkdownParser.parse(insideDetails)
        assertEquals(2, closedBlocks.size)
        val details = closedBlocks[0] as TimelineBlock.DetailsBlock
        assertTrue("外层折叠卡应正常闭合", details.isComplete)
        assertTrue("闭合后的标题不得被吸进折叠卡", closedBlocks[1] is TimelineBlock.Heading)
    }

    @Test
    fun fencedXmlToolCallInsideDetailsStaysLiteralCodeBlock() {
        val input = """
            <details open>
            <summary>示例</summary>
            ```xml
            <tool_call name="demo">example</tool_call>
            ```
            </details>
            外面
        """.trimIndent()
        val blocks = MarkdownParser.parse(input)
        assertEquals(2, blocks.size)
        val details = blocks[0] as TimelineBlock.DetailsBlock
        assertTrue(details.isComplete)
        assertEquals("示例", details.summary)
        assertEquals(
            listOf(TimelineBlock.CodeBlock("xml", "<tool_call name=\"demo\">example</tool_call>")),
            details.blocks,
        )
        assertEquals(TimelineBlock.Paragraph("外面"), blocks[1])
    }

    @Test
    fun fourSpaceIndentedTildeInsideZeroIndentFenceDoesNotCloseFenceEarly() {
        val input = """
            <details open>
            ~~~html
                ~~~
            </details>
            ~~~
            正文
            </details>
        """.trimIndent()
        val details = MarkdownParser.parse(input).single() as TimelineBlock.DetailsBlock
        assertTrue(details.isComplete)
        assertEquals(2, details.blocks.size)
        assertEquals(TimelineBlock.CodeBlock("html", "    ~~~\n</details>"), details.blocks[0])
        assertEquals(TimelineBlock.Paragraph("正文"), details.blocks[1])
    }

    @Test
    fun inlineMathContainingDetailsCloseTagDoesNotCloseOuterCard() {
        val input = "<details open>\n\\(\\text{</details>}\\)\n正文\n</details>"
        val details = MarkdownParser.parse(input).single() as TimelineBlock.DetailsBlock
        assertTrue(details.isComplete)
        val para = details.blocks.single() as TimelineBlock.Paragraph
        assertTrue(para.text.contains("\\(\\text{</details>}\\)"))
        assertTrue(para.text.contains("正文"))
    }

    @Test
    fun streamingPartialCloseInsideBlockquoteFenceIsPreservedVerbatim() {
        val input = "<details open>\n> ```html\n> </det"
        val details = MarkdownParser.parse(input).single() as TimelineBlock.DetailsBlock
        assertFalse(details.isComplete)
        val quote = details.blocks.single() as TimelineBlock.Blockquote
        assertEquals(listOf(TimelineBlock.CodeBlock("html", "</det")), quote.blocks)
    }

    @Test
    fun unquotedAttributeValueContainingSlashDoesNotTriggerOpenAttribute() {
        val unquoted = MarkdownParser.parse("<details data-x=a/open>正文</details>").single() as TimelineBlock.DetailsBlock
        val quoted = MarkdownParser.parse("<details data-x='a/open'>正文</details>").single() as TimelineBlock.DetailsBlock
        val realOpen = MarkdownParser.parse("<details data-x=a/b open>正文</details>").single() as TimelineBlock.DetailsBlock
        assertFalse("无引号属性值 a/open 中的 open 不得误判为展开属性", unquoted.isOpen)
        assertFalse(quoted.isOpen)
        assertTrue("独立 open 属性应保持默认展开", realOpen.isOpen)
    }
}
