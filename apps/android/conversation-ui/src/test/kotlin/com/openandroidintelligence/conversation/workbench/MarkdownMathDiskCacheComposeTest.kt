package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * LaTeX 公式持久缓存 Compose 端到端行为测试。
 * 覆盖：块级与行内公式从磁盘恢复期间不闪烁原始 LaTeX 源码、
 * 损坏磁盘缓存命中时仍保留流式防抖，以及会话卸载重挂载免创建 WebView 驱动。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownMathDiskCacheComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("oai-math-disk-compose-test").toFile()
    }

    @After
    fun tearDown() {
        MarkdownMathSizeCache.clear()
        SharedKaTeXRendererRegistry.disposeAll()
        SharedKaTeXRendererRegistry.clearCache()
        cacheDir.deleteRecursively()
    }

    private fun sampleImageBitmap(width: Int = 60, height: Int = 24): ImageBitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(AndroidColor.TRANSPARENT)
        bmp.setPixel(width / 2, height / 2, AndroidColor.CYAN)
        return bmp.asImageBitmap()
    }

    private fun createStubRenderer(
        diskCache: MathFormulaDiskCache,
        persistScope: CoroutineScope,
        driverCreations: AtomicInteger,
        renderCalls: AtomicInteger,
        resultSize: IntSize? = IntSize(80, 28),
    ): QueuedMathFormulaRenderer = QueuedMathFormulaRenderer(
        cache = MarkdownMathBitmapCache(),
        driverFactory = {
            driverCreations.incrementAndGet()
            object : KaTeXOffscreenDriver {
                override fun render(
                    request: MathRenderRequest,
                    onSuccess: (ImageBitmap, IntSize) -> Unit,
                    onFailure: (Boolean) -> Unit,
                ): () -> Unit {
                    renderCalls.incrementAndGet()
                    if (resultSize != null) {
                        onSuccess(sampleImageBitmap(40, 16), resultSize)
                    } else {
                        onFailure(false)
                    }
                    return {}
                }

                override fun dispose() = Unit
            }
        },
        diskCache = diskCache,
        ioDispatcher = Dispatchers.IO,
        persistScope = persistScope,
    )

    private fun awaitRenderedTag(tag: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun coldStartDiskRestoreSkipsRawLatexFlashForBothBlockAndInlineMath() {
        val blockGate = CompletableDeferred<MathRenderOutcome.Ready?>()
        val inlineGate = CompletableDeferred<MathRenderOutcome.Ready?>()
        val expectedBlockSize = IntSize(180, 96)
        val expectedInlineSize = IntSize(72, 30)
        val liveRenderCalls = AtomicInteger(0)
        val restoringRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize =
                if (key.displayMode) expectedBlockSize else expectedInlineSize
            override val supportsDiskRestore: Boolean = true
            override suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? =
                if (key.displayMode) blockGate.await() else inlineGate.await()

            override suspend fun render(request: MathRenderRequest): MathRenderOutcome {
                liveRenderCalls.incrementAndGet()
                return MathRenderOutcome.Unavailable
            }
        }

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides restoringRenderer) {
                    MarkdownMathBlock(latex = "a^2 + b^2 = c^2", isStreaming = false, isComplete = true)
                    MarkdownInlineText("结果 \$E=mc^2\$ 成立", defaultMarkdownColors())
                }
            }
        }
        compose.waitForIdle()
        val restoringBlockBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()
        // 行内公式磁盘恢复期必须以精确逻辑尺寸的空白占位符隐藏原文，而非闪现源码
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("结果 E=mc^2 成立", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals("行内公式恢复期应占用 1 个内联占位符而不闪现源码", 1, layouts.single().layoutInput.placeholders.size)
        val restoringInlineWidth = layouts.single().placeholderRects.single()!!.width
        compose.onAllNodesWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertCountEquals(0)

        blockGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(expectedBlockSize.width, expectedBlockSize.height), expectedBlockSize))
        inlineGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(expectedInlineSize.width, expectedInlineSize.height), expectedInlineSize))
        compose.waitForIdle()

        val renderedBlockBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()
        val restoringHeight = restoringBlockBounds.bottom.value - restoringBlockBounds.top.value
        val renderedHeight = renderedBlockBounds.bottom.value - renderedBlockBounds.top.value
        assertEquals("恢复前后块级高度应完全一致无跳动", restoringHeight, renderedHeight, 0.5f)
        val renderedLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("结果 E=mc^2 成立", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(renderedLayouts) }
        assertEquals("恢复前后行内占位宽度应完全一致无换行跳动", restoringInlineWidth, renderedLayouts.single().placeholderRects.single()!!.width, 1f)
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
        compose.onNodeWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()
        assertEquals("命中磁盘恢复时不应触发实时渲染", 0, liveRenderCalls.get())
    }

    @Test
    fun lateSizeIndexPreloadRecompositionSnapsPlaceholderHeightBeforeBitmapCompletes() {
        val blockGate = CompletableDeferred<MathRenderOutcome.Ready?>()
        val expectedBlockSize = IntSize(180, 120)
        val indexRevision = MutableStateFlow(0)
        var indexLoaded = false
        val delayedIndexRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? =
                if (indexLoaded) expectedBlockSize else null
            override val sizeIndexRevision: StateFlow<Int> = indexRevision
            override val supportsDiskRestore: Boolean = true
            override suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? = blockGate.await()
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome = MathRenderOutcome.Unavailable
        }

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides delayedIndexRenderer) {
                    MarkdownMathBlock(latex = "\\sum_{k=1}^{n} k^2", isStreaming = false, isComplete = true)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()

        // 模拟冷启动首帧之后后台 sizes.idx 才预加载完毕：位图未返回前即应重组对齐到精确逻辑高度
        compose.runOnIdle {
            indexLoaded = true
            indexRevision.value = 1
        }
        compose.waitForIdle()
        val snappedBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()

        blockGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(expectedBlockSize.width, expectedBlockSize.height), expectedBlockSize))
        compose.waitForIdle()
        val renderedBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()
        val snappedHeight = snappedBounds.bottom.value - snappedBounds.top.value
        val renderedHeight = renderedBounds.bottom.value - renderedBounds.top.value
        assertEquals("索引晚到触发重组后高度应与最终位图完全一致", renderedHeight, snappedHeight, 0.5f)
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
    }

    @Test
    fun corruptDiskCacheStillAppliesStreamingDebounceBeforeLiveRender() {
        val liveCalls = AtomicInteger(0)
        val corruptMissRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override val supportsDiskRestore: Boolean = true
            override suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? = null
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome {
                liveCalls.incrementAndGet()
                return MathRenderOutcome.Ready(sampleImageBitmap(), IntSize(60, 24))
            }
        }

        var latex by mutableStateOf("x")
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides corruptMissRenderer) {
                    MarkdownMathBlock(latex = latex, isStreaming = true, isComplete = true)
                }
            }
        }

        listOf("x + 1", "x + 1 + 2").forEach { next ->
            compose.mainClock.advanceTimeBy(40L)
            compose.runOnIdle { latex = next }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        assertEquals("磁盘未命中/损坏后仍必须遵守流式防抖窗口", 0, liveCalls.get())

        compose.mainClock.advanceTimeBy(200L)
        compose.waitForIdle()
        assertEquals("防抖结束后仅触发一次实时渲染", 1, liveCalls.get())
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
    }

    @Test
    fun composeReloadReusesPersistedFormulaWithoutLiveRerender() {
        val latex = "\\int_a^b f(x)\\,dx"
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val firstDrivers = AtomicInteger(0)
            val firstRenders = AtomicInteger(0)
            var activeRenderer by mutableStateOf(
                createStubRenderer(FileMathFormulaDiskCache(cacheDir), persistScope, firstDrivers, firstRenders),
            )
            var mounted by mutableStateOf(true)
            compose.setContent {
                MaterialTheme {
                    if (mounted) {
                        CompositionLocalProvider(LocalMathFormulaRenderer provides activeRenderer) {
                            MarkdownMathBlock(latex = latex, isStreaming = false, isComplete = true)
                        }
                    }
                }
            }

            awaitRenderedTag(MARKDOWN_MATH_RENDERED_TAG)
            assertEquals("首次加载应仅渲染一次", 1, firstRenders.get())
            compose.waitUntil(5_000) { cacheDir.listFiles()?.any { it.name.endsWith(".omath") } == true }

            val reloadDrivers = AtomicInteger(0)
            val reloadRenders = AtomicInteger(0)
            val reloadedRenderer = createStubRenderer(
                FileMathFormulaDiskCache(cacheDir), persistScope, reloadDrivers, reloadRenders, resultSize = null,
            )

            compose.runOnIdle { mounted = false }
            compose.waitForIdle()
            compose.runOnIdle {
                activeRenderer.dispose()
                activeRenderer = reloadedRenderer
                mounted = true
            }

            awaitRenderedTag(MARKDOWN_MATH_RENDERED_TAG)
            assertEquals("重载会话后不得再创建 WebView 驱动", 0, reloadDrivers.get())
            assertEquals("重载会话后不得再触发 WebView 实时渲染", 0, reloadRenders.get())
            compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()
            reloadedRenderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }
}
