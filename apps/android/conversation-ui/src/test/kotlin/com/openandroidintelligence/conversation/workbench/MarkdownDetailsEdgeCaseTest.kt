package com.openandroidintelligence.conversation.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown `<details>` / `<summary>` 折叠块边界与流式增量一致性回归测试。
 * 覆盖：折叠块前置同缩进列表保级、闭合折叠块后 4 空格缩进全量/增量一致、超长跨行行内代码隔离、
 * `~~~` 波浪号围栏隔离、流式半截开标签 `<deta` 防外露以及引用块内 `</details>` 不误闭外层。
 */
class MarkdownDetailsEdgeCaseTest {

    @Test
    fun uniformlyIndentedListBeforeDetailsKeepsSiblingLevels() {
        val input = "  - 第一项\n  - 第二项\n<details>\n<summary>折叠</summary>\n正文\n</details>"

        val blocks = MarkdownParser.parse(input)

        assertEquals(2, blocks.size)
        val listBlock = blocks[0] as TimelineBlock.ListBlock
        assertEquals(
            listOf(
                MarkdownListItem("第一项", level = 0),
                MarkdownListItem("第二项", level = 0),
            ),
            listBlock.items,
        )
        val details = blocks[1] as TimelineBlock.DetailsBlock
        assertEquals("折叠", details.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("正文")), details.blocks)
    }

    @Test
    fun fourSpaceIndentedDetailsAfterClosedCardMatchesBetweenFullAndStreamingParse() {
        val full = "<details>\n<summary>首卡</summary>\n内容\n</details>\n\n    <details>\n    <summary>缩进文本</summary>\n    正文\n    </details>"

        val fullBlocks = MarkdownParser.parse(full)
        assertEquals(2, fullBlocks.size)
        assertTrue(fullBlocks[0] is TimelineBlock.DetailsBlock)
        assertTrue("4 空格缩进的尾段在全量解析中应保持普通段落", fullBlocks[1] is TimelineBlock.Paragraph)

        val cache = StreamingMarkdownCache()
        val firstStep = "<details>\n<summary>首卡</summary>\n内容\n</details>\n\n"
        cache.parse(firstStep)
        val incremental = cache.parse(full)

        assertEquals("流式增量解析与全量解析必须产出完全一致的块结构", fullBlocks, incremental.blocks)
    }

    @Test
    fun longMultiLineInlineCodeSpanOver4096CharsProtectsDetailsTags() {
        val filler = "a".repeat(4_500)
        val input = "前文 `$filler\n<details>\n<summary>代码内标题</summary>\n内容\n</details>` 结尾"

        val blocks = MarkdownParser.parse(input)

        assertTrue("超过 4096 字符的跨行行内代码内不得被解析为折叠卡", blocks.none { it is TimelineBlock.DetailsBlock })
        assertEquals(1, blocks.size)
        assertTrue(blocks[0] is TimelineBlock.Paragraph)
    }

    @Test
    fun streamingPartialDetailsOpenPrefixDoesNotExposeRawTag() {
        val partialPrefixes = listOf("<d", "<de", "<det", "<deta", "<detai", "<detail", "<details")
        for (prefix in partialPrefixes) {
            val blocks = MarkdownParser.parse("引导语\n$prefix")
            assertEquals("半截前缀 $prefix 不得外露为原始文本", 2, blocks.size)
            assertEquals(TimelineBlock.Paragraph("引导语"), blocks[0])
            val details = blocks[1] as TimelineBlock.DetailsBlock
            assertFalse(details.isComplete)
            assertEquals(null, details.summary)
            assertTrue(details.blocks.isEmpty())
        }

        // 非 `<details` 前缀或带空格断词的半截标签不应误判为折叠块
        assertTrue(MarkdownParser.parse("<div").none { it is TimelineBlock.DetailsBlock })
        assertTrue(MarkdownParser.parse("<deta ").none { it is TimelineBlock.DetailsBlock })
        assertTrue(MarkdownParser.parse("```html\n<deta").none { it is TimelineBlock.DetailsBlock })
    }

    @Test
    fun tildeFencedCodeBlockProtectsDetailsTags() {
        val input = """
            ~~~html
            <details>
            <summary>波浪围栏内</summary>
            正文
            </details>
            ~~~
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertTrue("~~~ 波浪号围栏内的 <details> 不得解析为折叠卡", blocks.none { it is TimelineBlock.DetailsBlock })
    }

    @Test
    fun blockquoteNestedDetailsAndUnclosedFenceInsideOuterDetailsDoNotCloseOuterCard() {
        val nestedInQuote = """
            <details>
            <summary>外层</summary>
            > <details>
            > <summary>引用内折叠</summary>
            > 引用正文
            > </details>
            外层后续正文
            </details>
        """.trimIndent()

        val nestedBlocks = MarkdownParser.parse(nestedInQuote)
        assertEquals("引用内闭合标签不得提前截断外层折叠块", 1, nestedBlocks.size)
        val outer = nestedBlocks.single() as TimelineBlock.DetailsBlock
        assertTrue(outer.isComplete)
        assertEquals("外层", outer.summary)
        assertEquals(2, outer.blocks.size)
        val quote = outer.blocks[0] as TimelineBlock.Blockquote
        val innerDetails = quote.blocks.single() as TimelineBlock.DetailsBlock
        assertEquals("引用内折叠", innerDetails.summary)
        assertEquals(listOf(TimelineBlock.Paragraph("引用正文")), innerDetails.blocks)
        assertEquals(TimelineBlock.Paragraph("外层后续正文"), outer.blocks[1])

        val fenceInQuote = """
            <details>
            <summary>外层带引用围栏</summary>
            > ```html
            > </details>
            外层续文
            </details>
        """.trimIndent()

        val fenceBlocks = MarkdownParser.parse(fenceInQuote)
        assertEquals("引用内未闭合围栏中的 </details> 不得提前闭合外层折叠块", 1, fenceBlocks.size)
        val outerFence = fenceBlocks.single() as TimelineBlock.DetailsBlock
        assertTrue(outerFence.isComplete)
        assertEquals(2, outerFence.blocks.size)
        assertTrue(outerFence.blocks[0] is TimelineBlock.Blockquote)
        assertEquals(TimelineBlock.Paragraph("外层续文"), outerFence.blocks[1])
    }

    @Test
    fun blockMathBoundaryProtectsDetailsTagsOutsideAndInsideDetails() {
        val topMath = """
            $$
            \text{Example:
            <details>
            }
            $$

            结论
        """.trimIndent()
        val topBlocks = MarkdownParser.parse(topMath)
        assertEquals(2, topBlocks.size)
        assertTrue("块级公式不得被内部 <details> 切断", topBlocks[0] is TimelineBlock.MathBlock)
        assertEquals(TimelineBlock.Paragraph("结论"), topBlocks[1])

        val mathInDetails = """
            <details>
            <summary>含公式折叠</summary>
            $$
            \text{</details>}
            $$
            公式后正文
            </details>
        """.trimIndent()
        val nestedBlocks = MarkdownParser.parse(mathInDetails)
        assertEquals("公式内字面 </details> 不得提前闭合外层折叠卡", 1, nestedBlocks.size)
        val details = nestedBlocks.single() as TimelineBlock.DetailsBlock
        assertTrue(details.isComplete)
        assertEquals(2, details.blocks.size)
        assertTrue(details.blocks[0] is TimelineBlock.MathBlock)
        assertEquals(TimelineBlock.Paragraph("公式后正文"), details.blocks[1])
    }

    @Test
    fun codeBlockThenDetailsThenFourSpaceTailMatchesFullAndStreamingParse() {
        val prefix = "```kotlin\nval x = 1\n```\n\n<details>\n<summary>卡一</summary>\n正文\n</details>\n\n"
        val full = "${prefix}    <details>\n    尾部正文\n    </details>"

        val fullBlocks = MarkdownParser.parse(full)
        assertEquals(3, fullBlocks.size)
        assertTrue(fullBlocks[0] is TimelineBlock.CodeBlock)
        assertTrue(fullBlocks[1] is TimelineBlock.DetailsBlock)
        assertTrue("全量解析中 4 空格缩进尾段应保持段落", fullBlocks[2] is TimelineBlock.Paragraph)

        val cache = StreamingMarkdownCache()
        cache.parse(prefix)
        val incremental = cache.parse(full)
        assertEquals("代码块后接折叠块与 4 空格尾段时，增量与全量必须一致", fullBlocks, incremental.blocks)
    }

    @Test
    fun tildeAndSpacePrefixedInfoCodeFencesRenderLiteralCodeInsideDetails() {
        val tildeInput = """
            <details open>
            <summary>波浪围栏代码块</summary>
            ~~~text
            # 字面标题
            **字面正文**
            </details>
            ~~~
            围栏后正文
            </details>
        """.trimIndent()
        val tildeDetails = MarkdownParser.parse(tildeInput).single() as TimelineBlock.DetailsBlock
        assertEquals(2, tildeDetails.blocks.size)
        assertEquals(
            TimelineBlock.CodeBlock("text", "# 字面标题\n**字面正文**\n</details>"),
            tildeDetails.blocks[0],
        )
        assertEquals(TimelineBlock.Paragraph("围栏后正文"), tildeDetails.blocks[1])

        val spaceInfoInput = """
            <details open>
            <summary>空格语言标记围栏</summary>
            ``` text
            # 字面标题
            </details>
            ```
            后续正文
            </details>
        """.trimIndent()
        val spaceDetails = MarkdownParser.parse(spaceInfoInput).single() as TimelineBlock.DetailsBlock
        assertEquals(2, spaceDetails.blocks.size)
        assertEquals(TimelineBlock.CodeBlock("text", "# 字面标题\n</details>"), spaceDetails.blocks[0])
        assertEquals(TimelineBlock.Paragraph("后续正文"), spaceDetails.blocks[1])
    }

    @Test
    fun escapedBackticksDoNotSwallowDetailsWhileDoubleBackslashBackticksDo() {
        val escaped = "前文 \\`\n<details open>\n<summary>查看</summary>\n正文\n</details>\n后文 \\`"
        val escapedBlocks = MarkdownParser.parse(escaped)
        assertEquals("转义反引号不得吞掉合法折叠块", 3, escapedBlocks.size)
        assertTrue(escapedBlocks[1] is TimelineBlock.DetailsBlock)
        assertEquals("查看", (escapedBlocks[1] as TimelineBlock.DetailsBlock).summary)

        val realCodeSpan = "前文 \\\\`\n<details open>\n<summary>查看</summary>\n正文\n</details>\n后文 `"
        val codeSpanBlocks = MarkdownParser.parse(realCodeSpan)
        assertTrue("偶数反斜杠后的真反引号代码段应继续保护内部标签", codeSpanBlocks.none { it is TimelineBlock.DetailsBlock })
    }
}
