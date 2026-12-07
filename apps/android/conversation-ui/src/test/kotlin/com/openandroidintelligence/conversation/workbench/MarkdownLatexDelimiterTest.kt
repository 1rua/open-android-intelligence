package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * LaTeX 标准定界符（`\[...\]` 与 `\(...\)`）的块级与行内解析契约测试。
 * 覆盖代码块隔离、转义保护、嵌套括号、流式未闭合与增量来源一致性。
 */
class MarkdownLatexDelimiterTest {

    private val colors = MarkdownColors(
        textColor = Color.White,
        boldColor = Color.White,
        italicColor = Color.Gray,
        codeColor = Color.Green,
        codeBackground = Color.Black,
        linkColor = Color.Blue,
    )

    @Test
    fun parseSingleLineBracketMathBlockExtractsLatexAndMarksComplete() {
        val input = """
            由拉格朗日中值定理：
            \[ f'(\xi)=\frac{f(b)-f(a)}{b-a}. \]
            证毕。
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(
                TimelineBlock.Paragraph("由拉格朗日中值定理："),
                TimelineBlock.MathBlock("f'(\\xi)=\\frac{f(b)-f(a)}{b-a}.", isComplete = true),
                TimelineBlock.Paragraph("证毕。"),
            ),
            blocks,
        )
    }

    @Test
    fun parseMultiLineBracketMathBlockPreservesInnerLines() {
        val input = """
            \[
            f'(\xi) = \frac{f(b) - f(a)}{b - a}
            \]
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(TimelineBlock.MathBlock("f'(\\xi) = \\frac{f(b) - f(a)}{b - a}", isComplete = true)),
            blocks,
        )
    }

    @Test
    fun parseUnclosedStreamingMathBlocksMarkIncomplete() {
        val bracketBlocks = MarkdownParser.parse("推导如下：\n\\[\n\\frac{f(b)-f(a)}{b-a}")
        val dollarBlocks = MarkdownParser.parse("推导如下：\n$$\n\\int_0^1 x^2 dx")

        val bracketMath = bracketBlocks[1] as TimelineBlock.MathBlock
        val dollarMath = dollarBlocks[1] as TimelineBlock.MathBlock
        assertEquals("\\frac{f(b)-f(a)}{b-a}", bracketMath.latex)
        assertFalse("流式未闭合的 \\[ 块级公式必须标记为未完成", bracketMath.isComplete)
        assertEquals("\\int_0^1 x^2 dx", dollarMath.latex)
        assertFalse("流式未闭合的 $$ 块级公式必须标记为未完成", dollarMath.isComplete)
    }

    @Test
    fun parseBracketMathInsideFencedCodeBlockRemainsCode() {
        val input = """
            ```tex
            \[
            E = mc^2
            \]
            \(f(x)\)
            ```
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        val code = blocks.single() as TimelineBlock.CodeBlock
        assertEquals("tex", code.language)
        assertTrue(code.code.contains("\\["))
        assertTrue(code.code.contains("\\(f(x)\\)"))
    }

    @Test
    fun parseEscapedBracketMarkdownLinkIsNotSwallowedAsMathBlock() {
        val input = "\\[官网](https://example.com)\n下一段普通文字"

        val blocks = MarkdownParser.parse(input)

        assertTrue("转义方括号链接不能被误判为块级公式", blocks.none { it is TimelineBlock.MathBlock })
        assertEquals(TimelineBlock.Paragraph(input), blocks.single())
    }

    @Test
    fun parseBracketMathDoesNotCloseOnLatexLinebreakFollowedByRightBracket() {
        val input = """
            \[
            a \\] + b
            \]
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(TimelineBlock.MathBlock("a \\\\] + b", isComplete = true)),
            blocks,
        )
    }

    @Test(timeout = 2_000)
    fun parseEmptyBracketMathDelimitersNeverHang() {
        listOf("\\[", "\\[\n", "\\[\n\n", "\\[\n\\]", "\\[\\]", "\\[   \\]").forEach { input ->
            val blocks = MarkdownParser.parse(input)
            assertTrue("空定界符必须安全推进游标：$input", blocks.isNotEmpty())
        }
    }

    @Test
    fun parseBracketMathWithTrailingTextFallsBackToParagraphWithoutSwallowingNextBlock() {
        val blocks = MarkdownParser.parse("\\[x^2\\] 结论\n# 标题")

        val paragraph = blocks.firstOrNull() as? TimelineBlock.Paragraph
        assertEquals("\\[x^2\\] 结论", paragraph?.text)
        assertTrue(blocks.any { it is TimelineBlock.Heading })
    }

    @Test
    fun parseBracketMathInsideBlockquoteAndStreamingCachePrefixesMatchFullParse() {
        val text = """
            > 引用中的公式：
            > \[
            > \xi \in (a, b)
            > \]

            \[
            f'(\xi) = \frac{f(b)-f(a)}{b-a}
            \]

            后续正文。
        """.trimIndent()

        val full = MarkdownParser.parse(text)
        val quote = full[0] as TimelineBlock.Blockquote
        assertEquals(TimelineBlock.MathBlock("\\xi \\in (a, b)", isComplete = true), quote.blocks[1])
        assertEquals(TimelineBlock.MathBlock("f'(\\xi) = \\frac{f(b)-f(a)}{b-a}", isComplete = true), full[1])

        val cache = StreamingMarkdownCache()
        for (offset in 0..text.length) {
            val prefix = text.substring(0, offset)
            assertEquals("原文偏移 $offset", MarkdownParser.parse(prefix), cache.parse(prefix).blocks)
        }
    }

    @Test
    fun inlineParenthesisMathSupportsNestedParensAndTrimmedSpaces() {
        val raw = "满足 \\(f(x)\\) 在 \\([a, b]\\) 连续，则存在 \\( \\xi \\in (a, b) \\)"

        val result = buildMarkdownInline(raw, colors)

        assertEquals(listOf("f(x)", "[a, b]", "\\xi \\in (a, b)"), result.inlineMath.map { it.latex })
        assertEquals("满足 f(x) 在 [a, b] 连续，则存在 \\xi \\in (a, b)", result.annotated.text)
    }

    @Test
    fun inlineBracketMathIsRecognizedWhenClosedOnSameParagraph() {
        val result = buildMarkdownInline("结论 \\[ f'(\\xi)=\\frac{f(b)-f(a)}{b-a}. \\] 成立", colors)

        assertEquals(listOf("f'(\\xi)=\\frac{f(b)-f(a)}{b-a}."), result.inlineMath.map { it.latex })
        assertEquals("结论 f'(\\xi)=\\frac{f(b)-f(a)}{b-a}. 成立", result.annotated.text)
    }

    @Test
    fun inlineBackslashMathDoesNotCloseOnDoubleBackslashBeforeParenOrBracket() {
        val parenResult = buildMarkdownInline("矩阵 \\(a \\\\) + b\\) 结束", colors)
        val bracketResult = buildMarkdownInline("矩阵 \\[a \\\\] + b\\] 结束", colors)

        assertEquals(listOf("a \\\\) + b"), parenResult.inlineMath.map { it.latex })
        assertEquals(listOf("a \\\\] + b"), bracketResult.inlineMath.map { it.latex })
    }

    @Test
    fun inlineCodeIsolatesBackslashMathDelimiters() {
        val result = buildMarkdownInline("示例 `\\(f(x)\\)` 与 `\\[a+b\\]` 保持代码", colors)

        assertTrue("行内代码里的 \\(...\\) 与 \\[...\\] 不得解析为公式", result.inlineMath.isEmpty())
        assertEquals("示例 \\(f(x)\\) 与 \\[a+b\\] 保持代码", result.annotated.text)
    }

    @Test
    fun ordinaryParensEscapesAndDoubleBackslashStayUnaffected() {
        val ordinary = buildMarkdownInline("普通括号 (f(x)) 和（中文括号）与 [a, b]", colors)
        assertTrue(ordinary.inlineMath.isEmpty())
        assertEquals("普通括号 (f(x)) 和（中文括号）与 [a, b]", ordinary.annotated.text)

        val unclosedOpen = buildMarkdownInline("孤立转义 \\(未闭合 以及 \\[未闭合", colors)
        assertTrue(unclosedOpen.inlineMath.isEmpty())
        assertEquals("孤立转义 (未闭合 以及 [未闭合", unclosedOpen.annotated.text)

        val strayClose = buildMarkdownInline("孤立右括号 \\) 与 \\]", colors)
        assertTrue(strayClose.inlineMath.isEmpty())
        assertEquals("孤立右括号 ) 与 ]", strayClose.annotated.text)

        val escapedBackslash = buildMarkdownInline("字面 \\\\(x\\\\) 与 \\\\[y\\\\]", colors)
        assertTrue("双反斜杠转义不得触发公式", escapedBackslash.inlineMath.isEmpty())
        assertEquals("字面 \\(x\\) 与 \\[y\\]", escapedBackslash.annotated.text)

        val empty = buildMarkdownInline("空公式 \\(\\) 与 \\(   \\) 与 \\[\\]", colors)
        assertTrue("空定界符不得产生公式", empty.inlineMath.isEmpty())
    }

    @Test
    fun emphasisSurroundingInlineMathIsNotBrokenByMultiplicationStar() {
        val result = buildMarkdownInline("这是 **核心结论 \\(a*b = c\\) 成立** 的证明", colors)

        assertEquals(listOf("a*b = c"), result.inlineMath.map { it.latex })
        assertEquals("这是 核心结论 a*b = c 成立 的证明", result.annotated.text)
        val boldStart = result.annotated.text.indexOf("核心结论")
        val boldEnd = result.annotated.text.indexOf("成立") + 2
        assertTrue(
            "粗体样式应完整包裹公式与后续文字",
            result.annotated.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold && it.start == boldStart && it.end == boldEnd
            },
        )
    }

    @Test
    fun inlineBackslashMathMaintainsExactSourceOffsetsForFollowingText() {
        val text = "前 \\( f(x) \\) 后 **新字**"

        val inline = buildMarkdownInline(text, colors)

        assertEquals(inline.annotated.length, inline.sourceOffsets.size)
        val span = inline.inlineMath.single()
        assertEquals("f(x)", inline.annotated.substring(span.start, span.end))
        assertEquals(text.indexOf("f(x)"), inline.sourceOffsets[span.start])
        assertEquals(text.indexOf('后'), inline.sourceOffsets[inline.annotated.text.indexOf('后')])
        assertEquals(text.indexOf('新'), inline.sourceOffsets[inline.annotated.text.indexOf('新')])
    }

    @Test
    fun parseClosedMultiLineBracketMathAllowsInternalBlankLines() {
        val input = """
            \[
            a = 1,

            b = 2
            \]
        """.trimIndent()

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(TimelineBlock.MathBlock("a = 1,\n\nb = 2", isComplete = true)),
            blocks,
        )
    }

    @Test
    fun parseMultiLineDollarMathPreservesInnerNonTrailingDoubleDollar() {
        val input = "$$\n\\verb|$$|\n$$"

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(TimelineBlock.MathBlock("\\verb|$$|", isComplete = true)),
            blocks,
        )
    }

    @Test
    fun parseUnclosedBracketMathDoesNotSwallowFollowingHeadingOrParagraphAfterBlankLine() {
        val withHeading = "\\[\n未闭合说明\n# 后续标题"
        val headingBlocks = MarkdownParser.parse(withHeading)
        assertTrue("未配对 \\[ 不得吞掉后续标题", headingBlocks.any { it == TimelineBlock.Heading(1, "后续标题") })
        assertTrue(headingBlocks.none { it is TimelineBlock.MathBlock })

        val withBlankParagraph = "\\[\n未闭合说明\n\n后续正常段落"
        val paragraphBlocks = MarkdownParser.parse(withBlankParagraph)
        assertTrue("未配对 \\[ 不得跨空行吞掉后续段落", paragraphBlocks.any { it == TimelineBlock.Paragraph("后续正常段落") })
        assertTrue(paragraphBlocks.none { it is TimelineBlock.MathBlock })
    }

    @Test
    fun parseEscapedBracketLinkFollowedByBracketMathOnSameLineDoesNotMergeIntoOneFormula() {
        val input = "\\[链接](https://example.com) \\[x\\]"

        val blocks = MarkdownParser.parse(input)
        val paragraph = blocks.single() as TimelineBlock.Paragraph
        val inline = buildMarkdownInline(paragraph.text, colors)

        assertEquals(listOf("x"), inline.inlineMath.map { it.latex })
        assertTrue("前面的转义方括号链接文本必须保留", inline.annotated.text.startsWith("[链接](https://example.com) "))
    }

    @Test
    fun parseHalfOpenIntervalInsideClosedBracketMathRemainsValid() {
        val blocks = MarkdownParser.parse("\\[ x \\in (a, b] \\]")

        assertEquals(
            listOf(TimelineBlock.MathBlock("x \\in (a, b]", isComplete = true)),
            blocks,
        )
    }

    @Test
    fun inlineBackslashMathDoesNotCloseOnDelimiterInsideInlineCodeSpan() {
        val result = buildMarkdownInline("\\(前缀 `代码 \\)` 后文", colors)

        assertTrue("行内代码里的 \\) 不能成为外层 \\( 的闭合符", result.inlineMath.isEmpty())
        assertEquals("(前缀 代码 \\) 后文", result.annotated.text)
    }

    @Test
    fun inlineBackslashMathDoesNotMergeStrayOpenWithFollowingFormula() {
        val result = buildMarkdownInline("\\(孤立 \\(x\\) 结束", colors)

        assertEquals(listOf("x"), result.inlineMath.map { it.latex })
        assertEquals("(孤立 x 结束", result.annotated.text)
    }

    @Test
    fun parseEscapedBracketLinkFollowedByHeadingAndLaterCloseDoesNotSwallowHeading() {
        val input = "\\[链接](https://example.com)\n# 章节标题\n后文 \\]"

        val blocks = MarkdownParser.parse(input)

        assertTrue("转义链接遇后文 \\] 不得吞掉中间标题", blocks.any { it == TimelineBlock.Heading(1, "章节标题") })
        assertTrue(blocks.none { it is TimelineBlock.MathBlock })
    }

    @Test
    fun parseUnclosedBracketMathDoesNotSwallowFollowingTaskList() {
        val input = "\\[\n未闭合说明\n- [ ] 待办任务\n- [x] 已完成"

        val blocks = MarkdownParser.parse(input)

        val list = blocks.filterIsInstance<TimelineBlock.ListBlock>().singleOrNull()
        assertTrue("未闭合 \\[ 后紧跟的任务列表必须完整保留", list != null && list.items.size == 2)
        assertTrue(blocks.none { it is TimelineBlock.MathBlock })
    }

    @Test
    fun parseClosedMultiLineBracketMathStillAllowsLeadingMinusLine() {
        val input = "\\[\na\n- b\n\\]"

        val blocks = MarkdownParser.parse(input)

        assertEquals(listOf(TimelineBlock.MathBlock("a\n- b", isComplete = true)), blocks)
    }

    @Test
    fun inlineBackslashMathDoesNotSwallowClosedInlineCodeSpan() {
        val result = buildMarkdownInline("\\(前缀 `code` 后文 \\)", colors)

        assertTrue("行内公式定界符不得跨越并吞并反引号代码段", result.inlineMath.isEmpty())
        assertEquals("(前缀 code 后文 )", result.annotated.text)
    }

    @Test
    fun parseMultiLineDollarMathAllowsTrailingCloseAfterInnerDoubleDollar() {
        val input = "$$\n\\verb|$$|$$"

        val blocks = MarkdownParser.parse(input)

        assertEquals(
            listOf(TimelineBlock.MathBlock("\\verb|$$|", isComplete = true)),
            blocks,
        )
    }

    @Test
    fun parseBracketMathDoesNotTruncateMultiLineOrSameLineInlineCodeSpan() {
        val multiLineCode = "\\[普通文字 `示例 \\]\n下一行`"
        val multiBlocks = MarkdownParser.parse(multiLineCode)
        assertTrue("跨行行内代码内的 \\] 不得被误判为块级公式闭合符", multiBlocks.none { it is TimelineBlock.MathBlock })
        val multiPara = multiBlocks.single() as TimelineBlock.Paragraph
        assertEquals(multiLineCode, multiPara.text)
        val multiInline = buildMarkdownInline(multiPara.text, colors)
        assertTrue(multiInline.inlineMath.isEmpty())
        assertEquals("[普通文字 示例 \\]\n下一行", multiInline.annotated.text)

        val sameLineCode = "\\[x `a` y\\]"
        val sameBlocks = MarkdownParser.parse(sameLineCode)
        assertTrue("包含闭合反引号代码段的 \\[...\\] 不得吞并代码段", sameBlocks.none { it is TimelineBlock.MathBlock })
    }

    @Test
    fun boldCurrencyIsNotBrokenAcrossEmphasisBoundaryByLaterDollar() {
        val result = buildMarkdownInline("**\$5** 和\$10", colors)

        assertTrue("粗体货币文本不得被跨粗体边界误判为行内公式", result.inlineMath.isEmpty())
        assertEquals("\$5 和\$10", result.annotated.text)
        assertTrue(
            "粗体样式必须完整包裹 \$5",
            result.annotated.spanStyles.any {
                it.item.fontWeight == FontWeight.Bold && it.start == 0 && it.end == 2
            },
        )
    }

    @Test
    fun escapedBracketLinkInListContinuationStaysInsideListItem() {
        val input = "- 安装说明\n  \\[链接](https://example.com)\n- 下一项"

        val blocks = MarkdownParser.parse(input)

        val list = blocks.single() as TimelineBlock.ListBlock
        assertEquals(2, list.items.size)
        assertTrue("列表缩进续行里的转义链接必须保留在同一列表项中", list.items[0].text.contains("\\[链接](https://example.com)"))
        val cache = StreamingMarkdownCache()
        for (offset in 0..input.length) {
            val prefix = input.substring(0, offset)
            assertEquals("列表续行流式偏移 $offset", MarkdownParser.parse(prefix), cache.parse(prefix).blocks)
        }
    }

    @Test
    fun resolveMathFallbackSourceOffsetsAlignsMultiLineTrailingSpaces() {
        val text = "这里是一段比公式更长的前置正文\n\n\\[\nx = 1  \ny = 2"
        val document = StreamingMarkdownCache().parse(text)
        val paragraph = document.blocks[0] as TimelineBlock.Paragraph
        val math = document.blocks[1] as TimelineBlock.MathBlock
        val paraEnd = document.trace.blocks[paragraph]!!.leaves.single().end
        val mathLeaf = document.trace.blocks[math]!!.leaves.single()

        val offsets = resolveMathFallbackSourceOffsets(math.latex, mathLeaf)

        assertEquals(math.latex.length, offsets.size)
        assertTrue("对齐后的公式末尾偏移必须大于前文段落末尾：$offsets vs $paraEnd", (offsets.maxOrNull() ?: -1) > paraEnd)
        assertEquals(text.lastIndex, offsets.last())
    }
}
