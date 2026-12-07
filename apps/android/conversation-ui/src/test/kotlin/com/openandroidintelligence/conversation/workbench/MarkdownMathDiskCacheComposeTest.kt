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
import com.openandroidintelligence.conversation.state.TimelineEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun lateSizeIndexPreloadWaitsBeforeFirstVisibleLayoutForZeroHeightJump() {
        val blockGate = CompletableDeferred<MathRenderOutcome.Ready?>()
        val expectedBlockSize = IntSize(180, 120)
        val indexRevision = MutableStateFlow(0)
        val indexReady = MutableStateFlow(false)
        var indexLoaded = false
        val delayedIndexRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? =
                if (indexLoaded) expectedBlockSize else null
            override val sizeIndexRevision: StateFlow<Int> = indexRevision
            override val sizeIndexReady: StateFlow<Boolean> = indexReady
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
        // 索引尚未就绪时不应先以错误的 40dp 默认占位进入可见布局，也不得闪现源码
        compose.onAllNodesWithTag(MARKDOWN_MATH_BLOCK_TAG).assertCountEquals(0)
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()

        // 索引加载完毕后首个可见布局即直接对齐到精确逻辑高度（比较起点为首个可见布局）
        compose.runOnIdle {
            indexLoaded = true
            indexRevision.value = 1
            indexReady.value = true
        }
        compose.waitForIdle()
        val firstVisibleBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()

        blockGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(expectedBlockSize.width, expectedBlockSize.height), expectedBlockSize))
        compose.waitForIdle()
        val renderedBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()
        val firstVisibleHeight = firstVisibleBounds.bottom.value - firstVisibleBounds.top.value
        val renderedHeight = renderedBounds.bottom.value - renderedBounds.top.value
        assertEquals("从首个可见布局到最终位图渲染高度应完全一致零跳动", renderedHeight, firstVisibleHeight, 0.5f)
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
    }

    @Test
    fun evictedEntryFailureFallbackDoesNotKeepGiantStaleHeight() {
        val latex = "\\begin{pmatrix}1\\\\2\\end{pmatrix}"
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val firstDrivers = AtomicInteger(0)
            val firstRenders = AtomicInteger(0)
            var activeRenderer by mutableStateOf(
                createStubRenderer(FileMathFormulaDiskCache(cacheDir), persistScope, firstDrivers, firstRenders, IntSize(80, 2048)),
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
            compose.waitUntil(5_000) { cacheDir.listFiles()?.any { it.name.endsWith(".omath") } == true }

            // 预加载含 2048px 高度的尺寸索引，随后模拟另一进程淘汰 .omath 文件并让重渲失败
            val coldDisk = FileMathFormulaDiskCache(cacheDir)
            coldDisk.preloadSizeIndex()
            val entryFile = cacheDir.listFiles()!!.first { it.name.endsWith(".omath") }
            assertTrue(entryFile.delete())

            val failDrivers = AtomicInteger(0)
            val failRenders = AtomicInteger(0)
            val failingRenderer = createStubRenderer(coldDisk, persistScope, failDrivers, failRenders, resultSize = null)
            compose.runOnIdle { mounted = false }
            compose.waitForIdle()
            compose.runOnIdle {
                activeRenderer.dispose()
                activeRenderer = failingRenderer
                mounted = true
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag(MARKDOWN_MATH_FALLBACK_TAG).fetchSemanticsNodes().isNotEmpty()
            }
            val fallbackBounds = compose.onNodeWithTag(MARKDOWN_MATH_BLOCK_TAG).getUnclippedBoundsInRoot()
            val fallbackHeightDp = fallbackBounds.bottom.value - fallbackBounds.top.value
            assertTrue("失败回退高度不应沿用陈旧 2048px 高度留下大块空白，实际: ${fallbackHeightDp}dp", fallbackHeightDp < 160f)
            failingRenderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }

    @Test
    fun plainCurrencyHistoryMessageRemainsVisibleWhileSizeIndexPreloads() {
        val pendingIndexRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override val sizeIndexReady: StateFlow<Boolean> = MutableStateFlow(false)
            override val supportsDiskRestore: Boolean = true
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome = MathRenderOutcome.Unavailable
        }
        val currencyEntry = TimelineEntry(
            key = "currency-1",
            sender = "assistant",
            text = "Total: \$19.99",
            isUser = false,
            timestamp = 1_000L,
            pendingAcceptance = false,
            batchGroupId = null,
            isStreaming = false,
        )

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides pendingIndexRenderer) {
                    AssistantMessageContent(entry = currencyEntry)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Total: \$19.99", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun inlineMathWaitsForPerKeyHeaderSizeWhenGlobalIndexAlreadyReady() {
        val headerGate = CompletableDeferred<IntSize?>()
        val inlineGate = CompletableDeferred<MathRenderOutcome.Ready?>()
        val expectedInlineSize = IntSize(300, 30)
        val globalReadyButMissingEntryRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = null
            override val sizeIndexReady: StateFlow<Boolean> = MutableStateFlow(true)
            override val supportsDiskRestore: Boolean = true
            override suspend fun prepareDisplaySize(key: MarkdownMathRenderKey): IntSize? = headerGate.await()
            override suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? = inlineGate.await()
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome = MathRenderOutcome.Unavailable
        }

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides globalReadyButMissingEntryRenderer) {
                    MarkdownInlineText("结果 \$E=mc^2\$ 成立", defaultMarkdownColors())
                }
            }
        }
        compose.waitForIdle()
        // 全局索引已就绪但当前行内公式缺项，补查返回前不得以错误估算宽度先排版
        compose.onNodeWithText("结果 E=mc^2 成立", useUnmergedTree = true).assertDoesNotExist()

        headerGate.complete(expectedInlineSize)
        compose.waitForIdle()
        val firstVisibleLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("结果 E=mc^2 成立", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(firstVisibleLayouts) }
        val firstWidth = firstVisibleLayouts.single().placeholderRects.single()!!.width
        val firstLines = firstVisibleLayouts.single().lineCount

        inlineGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(expectedInlineSize.width, expectedInlineSize.height), expectedInlineSize))
        compose.waitForIdle()
        val finalLayouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("结果 E=mc^2 成立", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(finalLayouts) }
        assertEquals("行内公式从首个可见布局到最终位图的占位宽度必须完全一致", firstWidth, finalLayouts.single().placeholderRects.single()!!.width, 1f)
        assertEquals("行内公式从首个可见布局到最终位图的行数必须完全一致", firstLines, finalLayouts.single().lineCount)
        compose.onNodeWithTag(MARKDOWN_MATH_INLINE_TAG, useUnmergedTree = true).assertIsDisplayed()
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
