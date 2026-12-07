package com.openandroidintelligence.conversation.workbench

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Seam 4：Compose 流式输出与多公式端到端行为测试。
 * 验证未闭合公式不提前触发渲染、流式不反复重建 WebView、多公式共享单一渲染器，以及失败静默回退原文。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownMathStreamingComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun setUp() {
        MarkdownMathSizeCache.clear()
        SharedKaTeXRendererRegistry.clearCache()
    }

    @After
    fun tearDown() {
        SharedKaTeXRendererRegistry.disposeAll()
        SharedKaTeXRendererRegistry.clearCache()
    }

    @Test
    fun streamingUnclosedBlockMathDefersRenderUntilClosedWithoutRebuildingWebView() {
        val driver = RecordingOffscreenDriver()
        var driverCreations = 0
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ ->
                driverCreations++
                driver
            },
        )
        val rawMarkdown = mutableStateOf("推导：\n\\[\nf'(\\xi)")
        val streaming = mutableStateOf(true)
        lateinit var root: View

        compose.setContent {
            root = LocalView.current
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    val blocks = MarkdownParser.parse(rawMarkdown.value)
                    MarkdownDocumentView(blocks = blocks, isStreaming = streaming.value)
                }
            }
        }

        // 流式逐段增长，公式尚未闭合：绝不创建渲染驱动，也不提交 KaTeX 渲染
        val partialSteps = listOf(
            "推导：\n\\[\nf'(\\xi) = ",
            "推导：\n\\[\nf'(\\xi) = \\frac{f(b)",
            "推导：\n\\[\nf'(\\xi) = \\frac{f(b)-f(a)}{b-a}",
        )
        partialSteps.forEach { partial ->
            compose.runOnIdle { rawMarkdown.value = partial }
            compose.waitForIdle()
            assertEquals("未闭合公式流式增量期间不得创建渲染驱动", 0, driverCreations)
            assertEquals("未闭合公式流式增量期间不得触发公式渲染", 0, driver.renderedLatex.size)
            compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertExists()
        }

        // 公式闭合后触发 1 次渲染并切换为渲染图像
        compose.runOnIdle {
            rawMarkdown.value = "推导：\n\\[\nf'(\\xi) = \\frac{f(b)-f(a)}{b-a}\n\\]"
            streaming.value = false
        }
        compose.waitForIdle()

        assertEquals("闭合后应仅创建 1 次共享驱动", 1, driverCreations)
        assertEquals(listOf("f'(\\xi) = \\frac{f(b)-f(a)}{b-a}"), driver.renderedLatex)
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertExists()
        compose.runOnIdle {
            assertEquals("注入渲染器时视图树不应挂载公式 WebView", 0, root.rootView.allViews.filterIsInstance<WebView>().count())
        }
    }

    @Test
    fun messageWithManyLatexFormulasSharesSingleOffscreenRendererWithoutMountingManyWebViews() {
        val driver = RecordingOffscreenDriver()
        var driverCreations = 0
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ ->
                driverCreations++
                driver
            },
        )
        val markdown = """
            设 \(f(x)\) 在 \([a, b]\) 上连续，在 \((a, b)\) 内可导，则存在 \(\xi \in (a, b)\) 使 \(f'(\xi)\) 满足：

            \[ f'(\xi) = \frac{f(b) - f(a)}{b - a}. \]

            重复引用 \(f(x)\) 与 \(\xi \in (a, b)\)，以及 \(g(x)\)、\(h(x)\)、\(a < \xi < b\) 与：

            \[ \int_a^b f'(x)\,dx = f(b) - f(a) \]
        """.trimIndent()
        lateinit var root: View

        compose.setContent {
            root = LocalView.current
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    MarkdownDocumentView(blocks = MarkdownParser.parse(markdown), isStreaming = false)
                }
            }
        }
        compose.waitForIdle()

        assertEquals("整条含 12 个公式的消息只能创建 1 次底层渲染驱动", 1, driverCreations)
        assertEquals("12 个公式含 2 个重复行内公式，应命中缓存/合并仅渲染 10 个唯一公式", 10, driver.renderedLatex.size)
        compose.onAllNodesWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertCountEquals(10)
        compose.onAllNodesWithTag(MARKDOWN_MATH_RENDERED_TAG, useUnmergedTree = true).assertCountEquals(2)
        compose.runOnIdle {
            assertEquals("Compose 视图树中不得为每个公式挂载独立 WebView", 0, root.allViews.filterIsInstance<WebView>().count())
        }
    }

    @Test
    fun rapidStreamingUpdatesToClosedBlockMathAreDebouncedIntoSingleRender() {
        val driver = RecordingOffscreenDriver()
        var driverCreations = 0
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ ->
                driverCreations++
                driver
            },
        )
        val latex = mutableStateOf("x")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    MarkdownMathBlock(latex = latex.value, isStreaming = true, isComplete = true)
                }
            }
        }
        listOf("x + 1", "x + 1 + 2", "x + 1 + 2 + 3").forEach { next ->
            compose.mainClock.advanceTimeBy(40L)
            compose.runOnIdle { latex.value = next }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        assertEquals("防抖窗口内高频变化不应立即触发渲染", 0, driver.renderedLatex.size)

        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()

        assertEquals("防抖稳定后只应创建 1 次驱动", 1, driverCreations)
        assertEquals("高频更新合并为最终一次渲染", listOf("x + 1 + 2 + 3"), driver.renderedLatex)
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertExists()
    }

    @Test
    fun defaultAndroidRendererMountsAtMostOneSharedWebViewForManyFormulas() {
        val markdown = "多项公式：\\(f(x)\\)、\\(g(x)\\)、\\(h(x)\\)、\\(a+b\\)、\\(c+d\\) 与：\n\n\\[ E = mc^2 \\]"
        lateinit var root: View
        compose.mainClock.autoAdvance = false
        compose.setContent {
            root = LocalView.current
            MaterialTheme {
                MarkdownDocumentView(blocks = MarkdownParser.parse(markdown), isStreaming = false)
            }
        }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeByFrame()
            root.rootView.allViews.filterIsInstance<WebView>().any()
        }
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()

        compose.runOnIdle {
            val webViewCount = root.rootView.allViews.filterIsInstance<WebView>().count()
            assertEquals("整窗口多公式应精确复用 1 个共享离屏 WebView", 1, webViewCount)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowBlockMathIsHorizontallyCenteredAndCursorBoundsTrackFormulaEdge() {
        val driver = RecordingOffscreenDriver(widthPx = 60, heightPx = 30)
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ -> driver },
        )
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    MarkdownMathBlock(
                        latex = "x^2",
                        modifier = Modifier.width(320.dp),
                    )
                }
            }
        }
        compose.waitForIdle()

        val blockBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).fetchSemanticsNode().boundsInRoot
        val imageBounds = compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).fetchSemanticsNode().boundsInRoot
        val expectedCenterLeft = blockBounds.left + (blockBounds.width - imageBounds.width) / 2f
        assertTrue(
            "窄块级公式必须居中，实际 left=${imageBounds.left}，期望约 $expectedCenterLeft",
            kotlin.math.abs(imageBounds.left - expectedCenterLeft) <= 2f,
        )

        val centeredCursorBounds = computeBlockMathContentBounds(320f, IntSize(60, 30), scrollOffsetPx = 0f)
        assertEquals(130f, centeredCursorBounds.left, 0.5f)
        assertEquals(190f, centeredCursorBounds.right, 0.5f)

        val scrolledCursorBounds = computeBlockMathContentBounds(320f, IntSize(800, 30), scrollOffsetPx = 250f)
        assertEquals(-250f, scrolledCursorBounds.left, 0.5f)
        assertEquals(550f, scrolledCursorBounds.right, 0.5f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unclosedStreamingBlockMathCursorTracksFallbackTextEndInsteadOfContainerRightEdge() {
        val markdown = "推导：\n\\[\nx+1"
        val document = StreamingMarkdownCache().parse(markdown)
        val presentation = StreamingTextPresentation(
            batchId = 1L,
            sourceRevealStart = 0,
            sourceRevealEnd = markdown.length,
            active = true,
            reduceMotion = true,
        )
        lateinit var decoration: StreamingDecorationState
        compose.setContent {
            MaterialTheme {
                StreamingMarkdownContainer(
                    sourceText = markdown,
                    presentation = presentation,
                    modifier = Modifier.width(320.dp),
                    document = document,
                ) {
                    decoration = requireNotNull(LocalStreamingDecoration.current)
                    MarkdownDocumentView(blocks = document.blocks, isStreaming = true)
                }
            }
        }
        compose.waitForIdle()

        val blockBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).fetchSemanticsNode().boundsInRoot
        val cursorTarget = requireNotNull(decoration.target())
        assertTrue(
            "未闭合块级公式光标应紧跟短文本末尾而非容器右缘：cursorX=${cursorTarget.first.x}, blockWidth=${blockBounds.width}",
            cursorTarget.first.x > 0f && cursorTarget.first.x < blockBounds.width * 0.5f,
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun multiLineUnclosedMathWithTrailingSpacesKeepsStreamingCursorOnMathNotEarlierParagraph() {
        val markdown = "这里是一段比公式更长的前置正文内容\n\n\\[\nx = 1  \ny = 2"
        val document = StreamingMarkdownCache().parse(markdown)
        val presentation = StreamingTextPresentation(
            batchId = 1L,
            sourceRevealStart = 0,
            sourceRevealEnd = markdown.length,
            active = true,
            reduceMotion = true,
        )
        lateinit var decoration: StreamingDecorationState
        compose.setContent {
            MaterialTheme {
                StreamingMarkdownContainer(
                    sourceText = markdown,
                    presentation = presentation,
                    modifier = Modifier.width(320.dp),
                    document = document,
                ) {
                    decoration = requireNotNull(LocalStreamingDecoration.current)
                    MarkdownDocumentView(blocks = document.blocks, isStreaming = true)
                }
            }
        }
        compose.waitForIdle()

        val mathBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).fetchSemanticsNode().boundsInRoot
        val cursorTarget = requireNotNull(decoration.target())
        assertTrue(
            "含行尾空格的多行公式回退光标必须停留在公式块纵坐标内：cursorY=${cursorTarget.first.y}, mathTop=${mathBounds.top}",
            cursorTarget.first.y >= mathBounds.top - 2f,
        )
    }

    @Test
    fun realAndroidDriverRenderProcessGoneReturnsTrueDisposesWebViewAndNotifiesInvalidation() {
        lateinit var root: ViewGroup
        compose.setContent {
            root = LocalView.current.rootView as ViewGroup
            MaterialTheme {}
        }
        compose.waitForIdle()

        var invalidated = 0
        var lastDidCrash = false
        val driver = compose.runOnIdle {
            AndroidKaTeXWebViewDriver(root) { didCrash ->
                invalidated++
                lastDidCrash = didCrash
            }
        }
        val webView = compose.runOnIdle { root.allViews.filterIsInstance<WebView>().single() }
        val request = MathRenderRequest(
            key = MarkdownMathRenderKey("x^2", displayMode = false, fontSizePx = 32, textColorArgb = 0xFF000000.toInt(), densityScalePercent = 200),
            cssFontPx = 16f,
            density = 2f,
        )
        compose.runOnIdle {
            driver.render(request, onSuccess = { _, _ -> }, onFailure = { _ -> })
        }

        val handled = compose.runOnIdle {
            val detail = object : RenderProcessGoneDetail() {
                override fun didCrash(): Boolean = true
                override fun rendererPriorityAtExit(): Int = 0
            }
            webView.webViewClient.onRenderProcessGone(webView, detail)
        }
        assertTrue("onRenderProcessGone 必须返回 true 避免宿主进程被系统终止", handled)
        assertEquals("忙碌态渲染进程退出必须触发 onInvalidated 以便上层重建驱动", 1, invalidated)
        assertTrue("应透传 RenderProcessGoneDetail.didCrash 标志", lastDidCrash)
        compose.runOnIdle {
            assertTrue("崩溃后的旧 WebView 必须已销毁", shadowOf(webView).wasDestroyCalled())
            assertEquals("旧离屏宿主必须从窗口移除", 0, root.allViews.filterIsInstance<WebView>().count())
        }
        assertNotNull(driver)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstInlineFormulaFailureFallsBackSilentlyWhileSecondFormulaRendersNormally() {
        val driver = RecordingOffscreenDriver(failingLatex = setOf("\\bad"))
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ -> driver },
        )
        val markdown = "正文 \\(\\bad\\) 和 \\(y^2\\) 结尾"
        val expectedText = "正文 \\bad 和 y^2 结尾"

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides renderer) {
                    MarkdownInlineText(markdown, defaultMarkdownColors(), modifier = Modifier.width(240.dp))
                }
            }
        }
        compose.waitForIdle()

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(expectedText, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()

        assertEquals("只有成功的第二个公式占用内联图像占位", 1, layout.layoutInput.placeholders.size)
        assertEquals(expectedText.indexOf("y^2"), layout.layoutInput.placeholders.single().start)
        assertTrue(requireNotNull(layout.placeholderRects.single()).width > 0f)
        compose.onAllNodesWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("公式渲染不可用", useUnmergedTree = true).assertDoesNotExist()
        assertFalse(layout.hasVisualOverflow)
    }

    private class RecordingOffscreenDriver(
        private val failingLatex: Set<String> = emptySet(),
        private val widthPx: Int = 36,
        private val heightPx: Int = 22,
    ) : KaTeXOffscreenDriver {
        val renderedLatex = mutableListOf<String>()

        override fun render(
            request: MathRenderRequest,
            onSuccess: (ImageBitmap, IntSize) -> Unit,
            onFailure: (Boolean) -> Unit,
        ): () -> Unit {
            renderedLatex += request.key.latex
            if (request.key.latex in failingLatex) {
                onFailure(true)
            } else {
                onSuccess(fakeBitmap(widthPx, heightPx), IntSize(widthPx, heightPx))
            }
            return {}
        }

        override fun dispose() = Unit

        private fun fakeBitmap(width: Int, height: Int): ImageBitmap = object : ImageBitmap {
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
    }
}
