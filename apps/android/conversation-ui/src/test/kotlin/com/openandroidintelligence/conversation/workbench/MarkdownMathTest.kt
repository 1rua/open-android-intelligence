package com.openandroidintelligence.conversation.workbench

import android.os.Looper
import android.view.View
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowWebView

/**
 * KaTeX HTML 构建、尺寸估算与缓存的纯 JVM 单测。
 *
 * 这一部分不依赖 Android 运行时，也不启动 WebView：只验证「喂给 WebView 的 HTML 是否
 * 安全、离线、颜色/字号/displayMode 正确」，以及缓存与估算这两个纯数据逻辑。
 */
class MarkdownMathTest {
    @Test fun 公式内容边界独立于居中满宽容器且支持滚动后的负坐标() {
        val centered = requireNotNull(parseMathMeasurement("\"320,32,320,32,0,150,3,20,25\""))
        assertEquals(androidx.compose.ui.geometry.Rect(150f, 3f, 170f, 28f), centered.contentBounds)
        val scrolled = requireNotNull(parseMathMeasurement("\"800,32,800,32,0,-400,3,600,25\""))
        assertEquals(200f, requireNotNull(scrolled.contentBounds).right)
        assertNull(requireNotNull(parseMathMeasurement("\"320,32,320,32,0\"" )).contentBounds)
        assertNull(requireNotNull(parseMathMeasurement("\"320,32,320,32,0,NaN,0,20,25\"" )).contentBounds)
        val html = buildKaTeXHtml("x", true, 16f, 0xFF000000.toInt())
        assertTrue(html.contains("querySelector('.katex-html')"))
        assertTrue("正文排版块从满宽外壳的直属子节点中选取", html.contains("glyph.children"))
        assertTrue("仅正文 base 参与末端测量，换行和编号不属于正文", html.contains("child.classList.contains('base')"))
        assertFalse("满宽外壳的右缘不能再作为公式末端", html.contains("content=glyph.getBoundingClientRect()"))
        assertTrue("无正文块时测量实际内容范围而非外壳", html.contains("range.selectNodeContents(glyph||target)"))
    }

    @Before
    fun clearCache() {
        MarkdownMathSizeCache.clear()
    }

    @Test
    fun buildKaTeXHtmlUsesOnlyRelativeOfflineAssets() {
        val html = buildKaTeXHtml(
            latex = "x^2",
            displayMode = false,
            fontSizePx = 16f,
            textColorArgb = 0xFF112233.toInt(),
        )

        assertTrue("必须引用相对路径的本地 CSS", html.contains("href=\"katex.min.css\""))
        assertTrue("必须引用相对路径的本地 JS", html.contains("src=\"katex.min.js\""))
        assertFalse("HTML 内不得出现 http 资源", html.contains("http://"))
        assertFalse("HTML 内不得出现 https 资源", html.contains("https://"))
        assertFalse("HTML 内不得出现绝对 file 路径", html.contains("file:///"))
        assertTrue("必须显式声明透明背景", html.contains("background:transparent"))
    }

    @Test
    fun buildKaTeXHtmlEncodesDisplayModeAndFontSize() {
        val inlineHtml = buildKaTeXHtml(
            latex = "x",
            displayMode = false,
            fontSizePx = 16f,
            textColorArgb = 0xFF000000.toInt(),
        )
        val blockHtml = buildKaTeXHtml(
            latex = "x",
            displayMode = true,
            fontSizePx = 18.5f,
            textColorArgb = 0xFF000000.toInt(),
        )

        assertTrue(inlineHtml.contains("displayMode:false"))
        assertFalse(inlineHtml.contains("displayMode:true"))
        assertTrue(inlineHtml.contains("font-size:16px"))

        assertTrue(blockHtml.contains("displayMode:true"))
        assertFalse(blockHtml.contains("displayMode:false"))
        assertTrue("小数像素字号不能被抹成整数", blockHtml.contains("font-size:18.5px"))
        assertTrue("块级公式用 min-width 撑满以便居中", blockHtml.contains("min-width:100%"))
        assertFalse("行内公式不应撑满整行", inlineHtml.contains("min-width:100%"))
    }

    @Test
    fun 公式错误由原生文字接管() {
        val html = buildKaTeXHtml(
            latex = "\\frac{1}{2}",
            displayMode = true,
            fontSizePx = 16f,
            textColorArgb = 0xFF112233.toInt(),
        )

        assertTrue("前景色必须来自调用方参数", html.contains("#112233"))
        assertTrue(html.contains("throwOnError:true"))
        assertTrue(html.contains("catch(e){fail();}"))
        assertTrue(html.contains("trust:function(){rejected=true;return false;}"))
        assertTrue(html.contains("if(rejected)fail();"))
        assertFalse(html.contains("errorColor:"))
        assertFalse(html.contains("id=\"fallback\""))
    }

    @Test
    fun buildKaTeXHtmlEscapesScriptInjection() {
        val latex = "\\frac{1}{2}</script>&amp;<script>alert('x')</script>"
        val html = buildKaTeXHtml(
            latex = latex,
            displayMode = false,
            fontSizePx = 16f,
            textColorArgb = 0xFF000000.toInt(),
        )

        // 页面自身有两个 script 标签（KaTeX + 引导脚本），LaTeX 里的注入不能新增任何标签。
        assertEquals("注入的 </script> 不能截断页面脚本", 2, Regex("</script>").findAll(html).count())
        assertEquals("注入的 <script> 不能新增脚本", 2, Regex("<script").findAll(html).count())
        assertFalse("注入的原始标签不得出现在 HTML 里", html.contains("<script>alert"))
        assertTrue("尖括号必须转成 JS 的 \\uXXXX 转义", html.contains("\\u003c/script\\u003e"))
        assertTrue("ampersand 也应转义", html.contains("\\u0026"))
    }

    @Test
    fun buildKaTeXHtmlEscapesQuotesBackslashesAndLineBreaks() {
        val latex = "\\text{\"a\"}\n\\\\"
        val html = buildKaTeXHtml(
            latex = latex,
            displayMode = false,
            fontSizePx = 16f,
            textColorArgb = 0xFF000000.toInt(),
        )

        assertTrue("反斜杠必须成对转义", html.contains("\\\\text{"))
        assertTrue("双引号必须转义", html.contains("\\\"a\\\""))
        assertTrue("换行必须转成 \\n 转义而不是真实换行", html.contains("\\n"))
    }

    @Test
    fun escapeJsStringLiteralHandlesControlAndLineSeparatorChars() {
        assertEquals("\"\\u003c/script\\u003e\"", escapeJsStringLiteral("</script>"))
        assertEquals("\"a\\\\b\"", escapeJsStringLiteral("a\\b"))
        assertEquals("\"line1\\nline2\"", escapeJsStringLiteral("line1\nline2"))
        assertEquals("\"q\\\"q\"", escapeJsStringLiteral("q\"q"))
        assertEquals("\"\\u2028\\u2029\"", escapeJsStringLiteral("\u2028\u2029"))
    }

    @Test
    fun argbToCssColorKeepsAlphaOnlyWhenNeeded() {
        assertEquals("#112233", argbToCssColor(0xFF112233.toInt()))
        assertEquals("#11223380", argbToCssColor(0x80112233.toInt()))
        assertEquals("#00000000", argbToCssColor(0x00000000))
    }

    @Test
    fun formatCssPxTrimsZerosAndRejectsIllegalValues() {
        assertEquals("16px", formatCssPx(16f))
        assertEquals("18.5px", formatCssPx(18.5f))
        assertEquals("非法字号回落到 16px", "16px", formatCssPx(Float.NaN))
        assertEquals("非正字号回落到 16px", "16px", formatCssPx(0f))
        assertEquals("超大字号要夹到上限", "512px", formatCssPx(4096f))
    }

    @Test
    fun cacheReturnsRecordedSizeAndIgnoresNonPositiveSizes() {
        val key = MarkdownMathKey(latex = "\\sqrt{2}", displayMode = false, fontSizePx = 32)
        assertNull(MarkdownMathSizeCache.size(key))

        MarkdownMathSizeCache.record(key, IntSize(120, 48))
        assertEquals(IntSize(120, 48), MarkdownMathSizeCache.size(key))

        // 非正尺寸是脏数据：既不能覆盖已有值，也不能在空缓存里留下 0 尺寸。
        MarkdownMathSizeCache.record(key, IntSize(0, 48))
        MarkdownMathSizeCache.record(key, IntSize(120, -1))
        assertEquals(IntSize(120, 48), MarkdownMathSizeCache.size(key))

        val untouched = MarkdownMathKey(latex = "x", displayMode = true, fontSizePx = 16)
        MarkdownMathSizeCache.record(untouched, IntSize(0, 0))
        assertNull(MarkdownMathSizeCache.size(untouched))
    }

    @Test
    fun cacheSeparatesKeysByLatexDisplayModeAndFontSize() {
        val inline = MarkdownMathKey(latex = "x^2", displayMode = false, fontSizePx = 32)
        val block = MarkdownMathKey(latex = "x^2", displayMode = true, fontSizePx = 32)
        val bigger = MarkdownMathKey(latex = "x^2", displayMode = false, fontSizePx = 48)
        val otherLatex = MarkdownMathKey(latex = "y^2", displayMode = false, fontSizePx = 32)

        MarkdownMathSizeCache.record(inline, IntSize(10, 20))
        MarkdownMathSizeCache.record(block, IntSize(30, 40))
        MarkdownMathSizeCache.record(bigger, IntSize(50, 60))
        MarkdownMathSizeCache.record(otherLatex, IntSize(70, 80))

        assertEquals(IntSize(10, 20), MarkdownMathSizeCache.size(inline))
        assertEquals(IntSize(30, 40), MarkdownMathSizeCache.size(block))
        assertEquals(IntSize(50, 60), MarkdownMathSizeCache.size(bigger))
        assertEquals(IntSize(70, 80), MarkdownMathSizeCache.size(otherLatex))
    }

    @Test
    fun cacheEvictsOldEntriesBeyondCapacity() {
        repeat(300) { index ->
            MarkdownMathSizeCache.record(
                MarkdownMathKey(latex = "x_$index", displayMode = false, fontSizePx = 32),
                IntSize(index + 1, index + 2),
            )
        }
        // 容量 256：最早的 44 条被淘汰，最新的必须还在。
        val newest = MarkdownMathKey(latex = "x_299", displayMode = false, fontSizePx = 32)
        assertEquals(IntSize(300, 301), MarkdownMathSizeCache.size(newest))
        assertNull(MarkdownMathSizeCache.size(MarkdownMathKey(latex = "x_0", displayMode = false, fontSizePx = 32)))
    }

    @Test
    fun estimateInlineSizeIsPositiveAndGrowsWithContentAndFontSize() {
        val singleGlyph = MarkdownMathSizeCache.estimateInlineSize("x", 16)
        val manyGlyphs = MarkdownMathSizeCache.estimateInlineSize("x+y+z+w", 16)
        val largeFont = MarkdownMathSizeCache.estimateInlineSize("x", 32)

        assertTrue("估算宽度必须为正", singleGlyph.width > 0)
        assertTrue("估算高度必须为正", singleGlyph.height > 0)
        assertTrue("字符越多估算越宽", manyGlyphs.width > singleGlyph.width)
        assertTrue("字号越大估算越高", largeFont.height > singleGlyph.height)
        assertTrue("字号越大估算越宽", largeFont.width > singleGlyph.width)
        assertNotEquals(singleGlyph, manyGlyphs)

        val empty = MarkdownMathSizeCache.estimateInlineSize("", 16)
        assertTrue("空公式也不能塌成 0 宽", empty.width > 0)
        assertTrue("空公式也不能塌成 0 高", empty.height > 0)

        val degenerate = MarkdownMathSizeCache.estimateInlineSize("x", 0)
        assertTrue("非法字号也不能产生 0 尺寸", degenerate.width > 0 && degenerate.height > 0)

        // 首帧估算不能超过 16sp 正文的 26sp 行高，否则会先撑高再回缩、产生可见跳动。
        val simple = MarkdownMathSizeCache.estimateInlineSize("E=mc^2", 16)
        assertTrue("简单行内公式的首帧高度不应超过 1.6em", simple.height <= 26)
    }

    @Test
    fun parseMathMeasurementReadsJavascriptPayload() {
        val measurement = parseMathMeasurement("\"120,48,200,60,0\"")
        assertEquals(IntSize(120, 48), measurement?.natural)
        assertEquals(IntSize(200, 60), measurement?.document)
        assertEquals(false, measurement?.failed)

        val failed = parseMathMeasurement("\"0,0,0,0,1\"")
        assertEquals(true, failed?.failed)

        assertNull("页面还没就绪时返回空串", parseMathMeasurement(""))
        assertNull("null 结果视为未测量", parseMathMeasurement("null"))
        assertNull("字段不足视为未测量", parseMathMeasurement("\"1,2\""))
        assertNull("非数字视为未测量", parseMathMeasurement("\"a,2,3,4,0\""))
        assertNull("null 输入", parseMathMeasurement(null))
    }
    @Test
    fun cacheEvictsLeastRecentlyUsedEntryNotOldestInserted() {
        MarkdownMathSizeCache.clear()
        fun key(index: Int) = MarkdownMathKey("x$index", displayMode = false, fontSizePx = 16)

        repeat(256) { index ->
            MarkdownMathSizeCache.record(key(index), IntSize(10 + index, 20))
        }
        // 读取最旧的条目，使其成为“最近使用”
        assertEquals(IntSize(10, 20), MarkdownMathSizeCache.size(key(0)))

        MarkdownMathSizeCache.record(key(256), IntSize(999, 999))

        assertEquals("被读取刷新过的旧条目应保留", IntSize(10, 20), MarkdownMathSizeCache.size(key(0)))
        assertNull("真正最久未使用的条目应被淘汰", MarkdownMathSizeCache.size(key(1)))
        assertEquals(IntSize(999, 999), MarkdownMathSizeCache.size(key(256)))
        MarkdownMathSizeCache.clear()
    }

}

/** Robolectric 不执行 WebView 的 JavaScript，此处验证不可用和测量超时的 Compose 兜底。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownMathComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun resetSharedRendererBefore() {
        MarkdownMathSizeCache.clear()
        SharedKaTeXRendererRegistry.clearCache()
    }

    @After
    fun resetSharedRendererAfter() {
        SharedKaTeXRendererRegistry.disposeAll()
        SharedKaTeXRendererRegistry.clearCache()
    }

    @Test
    fun 行间公式超时后只显示源码() {
        val latex = "\\int_0^1 x^2\\,\\mathrm{d}x"
        compose.mainClock.autoAdvance = false
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            MaterialTheme { MarkdownMathBlock(latex) }
        }
        等待公式测量超时(root)

        compose.onNodeWithText(latex, useUnmergedTree = true).assertExists()
        compose.onNodeWithText("公式渲染不可用", useUnmergedTree = true).assertDoesNotExist()
        assertTrue(compose.onAllNodesWithContentDescription("公式渲染不可用").fetchSemanticsNodes().isEmpty())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 行内公式超时后完整源码随窄窗口正文换行() {
        val latex = "E = mc^2 + \\frac{123456789}{987654321} + x^{2} + y^{2} + z^{2}"
        val paragraph = "质能关系是 $latex。"
        compose.mainClock.autoAdvance = false
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            MaterialTheme {
                MarkdownInlineText("质能关系是 \$${latex}\$。", defaultMarkdownColors(), modifier = Modifier.width(150.dp))
            }
        }
        等待公式测量超时(root)

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(paragraph, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertTrue("失败后公式范围应由正文绘制", layout.placeholderRects.isEmpty())
        assertTrue("公式源码进入正文排版后应完整换行", layout.lineCount > 1)
        assertEquals(paragraph.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertFalse(layout.hasVisualOverflow)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun 同段首个行内公式失败后第二个公式仍正常渲染且不挂载多WebView() {
        val markdown = "正文 \$x^2\$ 和 \$y^2\$ 结尾"
        val paragraph = "正文 x^2 和 y^2 结尾"
        val renderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome =
                if (request.key.latex == "x^2") {
                    MathRenderOutcome.Unavailable
                } else {
                    MathRenderOutcome.Ready(stubBitmap(24, 18), IntSize(24, 18))
                }
        }
        lateinit var root: View
        compose.setContent {
            root = LocalView.current
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    MarkdownInlineText(markdown, defaultMarkdownColors())
                }
            }
        }
        compose.waitForIdle()

        val layout = formulaParagraphLayout(paragraph)
        assertEquals(1, layout.layoutInput.placeholders.size)
        assertEquals(paragraph.indexOf("y^2"), layout.layoutInput.placeholders.single().start)
        assertTrue(requireNotNull(layout.placeholderRects.single()).width > 0f)
        compose.onAllNodesWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertCountEquals(1)
        compose.runOnIdle {
            assertEquals(0, root.allViews.filterIsInstance<WebView>().count())
        }
    }

    private fun stubBitmap(width: Int, height: Int): ImageBitmap = object : ImageBitmap {
        override val width: Int = width
        override val height: Int = height
        override val config = ImageBitmapConfig.Argb8888
        override val colorSpace = ColorSpaces.Srgb
        override val hasAlpha: Boolean = true
        override fun readPixels(
            buffer: IntArray,
            startX: Int,
            startY: Int,
            width: Int,
            height: Int,
            bufferOffset: Int,
            stride: Int,
        ) = Unit
        override fun prepareToDraw() = Unit
    }

    private fun formulaParagraphLayout(paragraph: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(paragraph, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    private fun 等待公式测量超时(root: View) {
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeByFrame()
            root.rootView.allViews.filterIsInstance<WebView>().any()
        }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(4_100L)
        compose.mainClock.advanceTimeByFrame()
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    @Config(shadows = [UnavailableMathWebViewShadow::class])
    fun WebView创建失败时直接显示块与行内公式源码() {
        val latex = "\\sqrt{2}"
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                Column {
                    MarkdownMathBlock(latex)
                    MarkdownInlineText("正文 \$x^2\$ 结尾", defaultMarkdownColors())
                }
            }
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag(MARKDOWN_MATH_FALLBACK_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()

        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertExists()
        compose.onNodeWithText(latex, useUnmergedTree = true).assertExists()
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("正文 x^2 结尾", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(layouts.single().placeholderRects.isEmpty())
        compose.onNodeWithText("公式渲染不可用", useUnmergedTree = true).assertDoesNotExist()
    }
}

// 替换 WebView 的平台边界，模拟设备无法创建公式渲染器。
@Implements(WebView::class)
class UnavailableMathWebViewShadow : ShadowWebView() {
    @Implementation
    override fun getSettings(): WebSettings = throw IllegalStateException("测试设备 WebView 不可用")
}
