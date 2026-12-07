package com.openandroidintelligence.conversation.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown `<details>` / `<summary>` 折叠块的解析边界与增量追踪契约测试。
 * 覆盖标准折叠、`<details open>`、无前置空行、跨行与省略 `<summary>`、完整嵌套 Markdown、
 * 多块与嵌套折叠块、流式未闭合与半截标签、代码块与行内代码隔离以及安全属性忽略。
 */
class MarkdownDetailsParserTest {

    @Test
    fun parsesScreenshotScenarioWithoutBlankLinesAndPreservesInlineCodeTag() {
        val input = """
            下面是折叠内容测试，请点击标题：
            <details>
            <summary>点击展开：折叠内容</summary>
            这里是折叠区域中的 **Markdown** 内容。
            - 第一项
            - 第二项
            </details>
            如果你看到的是 `<details>` 等原始标签，说明尚未渲染。
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(3, blocks.size)
        assertEquals(TimelineBlock.Paragraph("下面是折叠内容测试，请点击标题："), blocks[0])
        val details = blocks[1] as TimelineBlock.DetailsBlock
        assertEquals("点击展开：折叠内容", details.summary)
        assertFalse(details.isOpen)
        assertTrue(details.isComplete)
        assertEquals(
            listOf(
                TimelineBlock.Paragraph("这里是折叠区域中的 **Markdown** 内容。"),
                TimelineBlock.ListBlock(
                    listOf(
                        MarkdownListItem("第一项"),
                        MarkdownListItem("第二项"),
                    ),
                ),
            ),
            details.blocks,
        )
        assertEquals(
            TimelineBlock.Paragraph("如果你看到的是 `<details>` 等原始标签，说明尚未渲染。"),
            blocks[2],
        )
    }

    @Test
    fun parsesOpenAttributeVariantsAndIgnoresArbitraryHtmlAttributes() {
        val input = """
            <details open>
            <summary>默认展开一</summary>
            内容一
            </details>

            <DETAILS class="note" OPEN="open" onclick="alert(1)">
            <SUMMARY>默认展开二</SUMMARY>
            内容二
            </DETAILS>

            <details data-open="true" title="open">
            <summary>仍应折叠</summary>
            内容三
            </details>

            <details open="false">
            <summary>HTML布尔属性存在即展开</summary>
            内容四
            </details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(4, blocks.size)
        val first = blocks[0] as TimelineBlock.DetailsBlock
        val second = blocks[1] as TimelineBlock.DetailsBlock
        val third = blocks[2] as TimelineBlock.DetailsBlock
        val fourth = blocks[3] as TimelineBlock.DetailsBlock
        assertTrue(first.isOpen)
        assertTrue(second.isOpen)
        assertFalse(third.isOpen)
        assertTrue(fourth.isOpen)
        assertEquals("默认展开一", first.summary)
        assertEquals("默认展开二", second.summary)
        assertEquals("仍应折叠", third.summary)
        assertEquals("HTML布尔属性存在即展开", fourth.summary)
    }

    @Test
    fun parsesMultiLineSummaryAndSingleLineCompactDetails() {
        val input = """
            <details>
            <summary>
            第一行标题
            第二行标题
            </summary>
            正文内容
            </details>

            <details><summary>单行标题</summary>单行正文</details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(2, blocks.size)
        val multiLine = blocks[0] as TimelineBlock.DetailsBlock
        assertEquals("第一行标题 第二行标题", multiLine.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("正文内容")), multiLine.blocks)

        val compact = blocks[1] as TimelineBlock.DetailsBlock
        assertEquals("单行标题", compact.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("单行正文")), compact.blocks)
    }

    @Test
    fun omittedOrBlankSummaryProducesNullSummary() {
        val input = """
            <details>
            没有标题的正文
            </details>

            <details>
            <summary>   </summary>
            空白标题的正文
            </details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(2, blocks.size)
        val omitted = blocks[0] as TimelineBlock.DetailsBlock
        assertNull(omitted.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("没有标题的正文")), omitted.blocks)

        val blank = blocks[1] as TimelineBlock.DetailsBlock
        assertNull(blank.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("空白标题的正文")), blank.blocks)
    }

    @Test
    fun parsesRichNestedMarkdownInsideDetailsIncludingCodeQuoteAndMath() {
        val input = """
            <details>
            <summary>完整内容</summary>

            ### 子标题

            > 引用内容

            ```kotlin
            val tag = "</details>"
            ```

            \[ E = mc^2 \]

            关闭标签写作 `</details>` 不应提前闭合。
            </details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(1, blocks.size)
        val details = blocks[0] as TimelineBlock.DetailsBlock
        assertEquals("完整内容", details.summary)
        assertEquals(
            listOf(
                TimelineBlock.Heading(3, "子标题"),
                TimelineBlock.Blockquote(listOf(TimelineBlock.Paragraph("引用内容"))),
                TimelineBlock.CodeBlock("kotlin", "val tag = \"</details>\""),
                TimelineBlock.MathBlock("E = mc^2", isComplete = true),
                TimelineBlock.Paragraph("关闭标签写作 `</details>` 不应提前闭合。"),
            ),
            details.blocks,
        )
    }

    @Test
    fun parsesNestedDetailsBlocksAndCapsExcessiveNestingDepth() {
        val nested = """
            <details open>
            <summary>外层</summary>
            外层前文
            <details>
            <summary>内层</summary>
            内层正文
            </details>
            外层后文
            </details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(nested)

        assertEquals(1, blocks.size)
        val outer = blocks[0] as TimelineBlock.DetailsBlock
        assertTrue(outer.isOpen)
        assertEquals("外层", outer.summary)
        assertEquals(3, outer.blocks.size)
        assertEquals(TimelineBlock.Paragraph("外层前文"), outer.blocks[0])
        val inner = outer.blocks[1] as TimelineBlock.DetailsBlock
        assertFalse(inner.isOpen)
        assertEquals("内层", inner.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("内层正文")), inner.blocks)
        assertEquals(TimelineBlock.Paragraph("外层后文"), outer.blocks[2])

        // 超过深度上限时不抛出栈溢出，保留最深层正文
        val deep = "<details>\n<summary>层</summary>\n".repeat(20) + "深层正文" + "\n</details>".repeat(20)
        val deepBlocks = MarkdownParser.parse(deep)
        assertEquals(1, deepBlocks.size)
        assertTrue(deepBlocks[0] is TimelineBlock.DetailsBlock)
    }

    @Test
    fun keepsDetailsTagsLiteralInsideFencedCodeAndInlineCode() {
        val fenced = """
            ```html
            <details>
            <summary>代码里的示例</summary>
            不会被解析
            </details>
            ```

            `<details><summary>行内代码</summary>正文</details>`

            正文中提到 `<details>` 与 `</details>` 也原样保留。
        """.trimIndent()

        val blocks = MarkdownParser.parse(fenced)

        assertEquals(3, blocks.size)
        val code = blocks[0] as TimelineBlock.CodeBlock
        assertEquals("html", code.language)
        assertTrue(code.code.contains("<details>"))
        assertTrue(code.code.contains("</details>"))
        assertTrue(blocks[1] is TimelineBlock.Paragraph)
        assertTrue(blocks[2] is TimelineBlock.Paragraph)
    }

    @Test
    fun handlesStreamingUnclosedDetailsAndPartialTagsWithoutExposingRawMarkup() {
        val stage1 = MarkdownParser.parse("<details>")
        assertEquals(
            listOf(TimelineBlock.DetailsBlock(summary = null, blocks = emptyList(), isOpen = false, isComplete = false)),
            stage1,
        )

        val stage2 = MarkdownParser.parse("<details>\n<sum")
        assertEquals(
            listOf(TimelineBlock.DetailsBlock(summary = null, blocks = emptyList(), isOpen = false, isComplete = false)),
            stage2,
        )

        val stage3 = MarkdownParser.parse("<details>\n<summary>点击展")
        assertEquals(
            listOf(TimelineBlock.DetailsBlock(summary = "点击展", blocks = emptyList(), isOpen = false, isComplete = false)),
            stage3,
        )

        val stage4 = MarkdownParser.parse("<details>\n<summary>点击展开</sum")
        assertEquals(
            listOf(TimelineBlock.DetailsBlock(summary = "点击展开", blocks = emptyList(), isOpen = false, isComplete = false)),
            stage4,
        )

        val stage5 = MarkdownParser.parse("<details open>\n<summary>点击展开</summary>\n正在输出的正文\n</det")
        assertEquals(
            listOf(
                TimelineBlock.DetailsBlock(
                    summary = "点击展开",
                    blocks = listOf(TimelineBlock.Paragraph("正在输出的正文")),
                    isOpen = true,
                    isComplete = false,
                ),
            ),
            stage5,
        )
    }

    @Test
    fun doesNotStripPartialClosingTagInsideUnclosedFencedCodeInStreamingDetails() {
        val streaming = """
            <details open>
            <summary>代码流</summary>
            ```html
            </det
        """.trimIndent()

        val blocks = MarkdownParser.parse(streaming)

        assertEquals(1, blocks.size)
        val details = blocks[0] as TimelineBlock.DetailsBlock
        assertFalse(details.isComplete)
        assertEquals(listOf(TimelineBlock.CodeBlock("html", "</det")), details.blocks)
    }

    @Test
    fun streamingMarkdownCacheMatchesFullParseAndPreservesChildTraces() {
        val full = """
            前言段落

            <details>
            <summary>折叠标题</summary>

            折叠内段落 **加粗**

            - 列表项
            </details>

            尾段正文
        """.trimIndent()
        val cache = StreamingMarkdownCache()
        var lastDoc: StreamingMarkdownDocument? = null
        for (len in 1..full.length) {
            val prefix = full.substring(0, len)
            val incremental = cache.parse(prefix)
            val fresh = StreamingMarkdownCache().parse(prefix)
            assertEquals("前缀长度 $len 的增量解析结果应与全量解析一致", fresh.blocks, incremental.blocks)
            lastDoc = incremental
        }
        val doc = checkNotNull(lastDoc)
        val details = doc.blocks.filterIsInstance<TimelineBlock.DetailsBlock>().single()
        val detailsTrace = doc.trace.blocks[details]
        assertEquals("折叠标题", detailsTrace?.leaves?.singleOrNull()?.text)
        val innerParagraph = details.blocks.filterIsInstance<TimelineBlock.Paragraph>().single()
        assertEquals("折叠内段落 **加粗**", doc.trace.blocks[innerParagraph]?.source?.text)
    }

    @Test
    fun rejectsUnquotedAngleBracketInsideMalformedDetailsOpenTag() {
        val input = """
            <details 与 <summary> 都是标签名
            下一行正文不应被吞掉。
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.Paragraph)
        assertEquals(input, (blocks[0] as TimelineBlock.Paragraph).text)
    }

    @Test
    fun ignoresDetailsInsideMultiLineInlineCodeSpan() {
        val input = """
            这是一段跨行代码 `前文
            <details>
            <summary>不应解析</summary>
            </details>
            后文` 结束。
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.Paragraph)
        assertEquals(input, (blocks[0] as TimelineBlock.Paragraph).text)
    }

    @Test
    fun parsesIndentedNestedDetailsAndSingleLineNestedDetailsAfterSummary() {
        val indented = """
            <details>
              <summary>外层</summary>
                <details>
                  <summary>四空格内层</summary>
                  内层正文
                </details>
            </details>
        """.trimIndent()
        val indentedBlocks = MarkdownParser.parse(indented)
        assertEquals(1, indentedBlocks.size)
        val outerIndented = indentedBlocks[0] as TimelineBlock.DetailsBlock
        assertEquals("外层", outerIndented.summary)
        assertEquals(1, outerIndented.blocks.size)
        val innerIndented = outerIndented.blocks[0] as TimelineBlock.DetailsBlock
        assertEquals("四空格内层", innerIndented.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("内层正文")), innerIndented.blocks)

        val inlineNested = "<details><summary>外</summary><details><summary>内</summary>正文</details></details>"
        val inlineBlocks = MarkdownParser.parse(inlineNested)
        assertEquals(1, inlineBlocks.size)
        val outerInline = inlineBlocks[0] as TimelineBlock.DetailsBlock
        assertEquals("外", outerInline.summary)
        val innerInline = outerInline.blocks.single() as TimelineBlock.DetailsBlock
        assertEquals("内", innerInline.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("正文")), innerInline.blocks)
    }

    @Test
    fun capsAlternatingBlockquoteAndDetailsDepthAndHidesPartialStreamingOpenTag() {
        val alternating = buildString {
            repeat(12) { append("> <details>\n> <summary>层</summary>\n") }
            append("> 底部正文\n")
            repeat(12) { append("> </details>\n") }
        }
        val altBlocks = MarkdownParser.parse(alternating)
        assertTrue(altBlocks.isNotEmpty())

        val partialClosed = MarkdownParser.parse("前言\n<details")
        assertEquals(
            listOf(
                TimelineBlock.Paragraph("前言"),
                TimelineBlock.DetailsBlock(summary = null, blocks = emptyList(), isOpen = false, isComplete = false),
            ),
            partialClosed,
        )

        val partialOpen = MarkdownParser.parse("<details open")
        assertEquals(
            listOf(
                TimelineBlock.DetailsBlock(summary = null, blocks = emptyList(), isOpen = true, isComplete = false),
            ),
            partialOpen,
        )
    }

    @Test
    fun unclosedBackticksBeforeFenceDoNotExposeDetailsInsideFencedCode() {
        val input = """
            请勿漏写反引号 ```
            ```html
            <details>
            <summary>围栏示例</summary>
            </details>
            ```
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(2, blocks.size)
        assertEquals(TimelineBlock.Paragraph("请勿漏写反引号 ```"), blocks[0])
        val code = blocks[1] as TimelineBlock.CodeBlock
        assertEquals("html", code.language)
        assertTrue(code.code.contains("<details>"))
        assertTrue(code.code.contains("</details>"))
    }

    @Test
    fun uniformlyIndentedListAndFencedCodeInsideDetailsKeepProperLevelsAndClosing() {
        val input = """
            <details>
              <summary>缩进内容</summary>
              - 第一项
              - 第二项
                - 子项
            </details>

            <details>
                <summary>四空格围栏</summary>
                ```html
                </details>
                ```
            </details>
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(2, blocks.size)
        val listDetails = blocks[0] as TimelineBlock.DetailsBlock
        val listBlock = listDetails.blocks.single() as TimelineBlock.ListBlock
        assertEquals(
            listOf(
                MarkdownListItem("第一项", level = 0),
                MarkdownListItem("第二项", level = 0),
                MarkdownListItem("子项", level = 1),
            ),
            listBlock.items,
        )

        val codeDetails = blocks[1] as TimelineBlock.DetailsBlock
        assertEquals(listOf(TimelineBlock.CodeBlock("html", "</details>")), codeDetails.blocks)
    }
}
