package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
 * LaTeX 公式二级持久缓存与会话重载免重渲回归测试。
 * 覆盖磁盘持久化读写与缩放尺寸还原、损坏文件自愈、容量/条数 LRU 淘汰、
 * 跨渲染器实例重载免建 WebView 驱动、并发读取去重以及 Compose 重挂载行为。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownMathDiskCacheTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("oai-math-disk-cache-test").toFile()
    }

    @After
    fun tearDown() {
        MarkdownMathSizeCache.clear()
        SharedKaTeXRendererRegistry.disposeAll()
        SharedKaTeXRendererRegistry.clearCache()
        cacheDir.deleteRecursively()
    }

    private fun testKey(
        latex: String = "E = mc^2",
        displayMode: Boolean = true,
        fontSizePx: Int = 48,
        textColorArgb: Int = AndroidColor.WHITE,
        densityScalePercent: Int = 300,
    ) = MarkdownMathRenderKey(latex, displayMode, fontSizePx, textColorArgb, densityScalePercent)

    private fun testRequest(key: MarkdownMathRenderKey = testKey()) =
        MathRenderRequest(key = key, cssFontPx = key.fontSizePx / 3f, density = 3f)

    private fun sampleImageBitmap(width: Int = 24, height: Int = 12, color: Int = AndroidColor.CYAN): ImageBitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(AndroidColor.TRANSPARENT)
        bmp.setPixel(width / 2, height / 2, color)
        return bmp.asImageBitmap()
    }

    @Test
    fun persistsBitmapAndLogicalDisplaySizeAcrossColdDiskCacheInstances() {
        val key = testKey("f'(\\xi)=\\frac{f(b)-f(a)}{b-a}")
        val logicalSize = IntSize(240, 80)
        val firstCache = FileMathFormulaDiskCache(cacheDir)
        firstCache.write(key, sampleImageBitmap(width = 120, height = 40), logicalSize)

        // 模拟冷重启或独立数字助手进程：创建全新 FileMathFormulaDiskCache 实例
        val coldCache = FileMathFormulaDiskCache(cacheDir)
        coldCache.warmIndex()
        assertTrue("暖索引后应识别已落盘公式键", coldCache.hasKey(key))

        val restored = coldCache.read(key)
        assertNotNull("应成功从磁盘恢复已渲染公式", restored)
        assertEquals("应保留超宽缩放前的精确物理展示尺寸", logicalSize, restored!!.displaySize)
        assertEquals(120, restored.bitmap.width)
        assertEquals(40, restored.bitmap.height)
        assertEquals(AndroidColor.CYAN, restored.bitmap.asAndroidBitmap().getPixel(60, 20))
        assertEquals(AndroidColor.TRANSPARENT, restored.bitmap.asAndroidBitmap().getPixel(0, 0))
    }

    @Test
    fun cacheKeyDistinguishesThemeColorModeFontSizeAndDensity() {
        val disk = FileMathFormulaDiskCache(cacheDir)
        val base = testKey()
        disk.write(base, sampleImageBitmap(), IntSize(24, 12))

        assertNotNull(disk.read(base))
        assertNull(disk.read(base.copy(latex = "a^2 + b^2 = c^2")))
        assertNull(disk.read(base.copy(displayMode = false)))
        assertNull(disk.read(base.copy(fontSizePx = 64)))
        assertNull(disk.read(base.copy(textColorArgb = AndroidColor.BLACK)))
        assertNull(disk.read(base.copy(densityScalePercent = 200)))
    }

    @Test
    fun corruptedDiskFileIsRemovedAndReturnsNullSafely() {
        val disk = FileMathFormulaDiskCache(cacheDir)
        val key = testKey("\\sum_{i=1}^{n} i")
        val target = File(cacheDir, "${mathDiskCacheKeyHash(key)}.omath")
        target.writeBytes("corrupted-not-a-valid-omath-file".toByteArray())

        assertNull("损坏缓存文件应安全返回 null", disk.read(key))
        assertFalse("损坏缓存文件应被自动清理", target.exists())
        assertFalse(disk.hasKey(key))
    }

    @Test
    fun enforcesMaxEntriesLruEviction() {
        var now = 1_000_000L
        val disk = FileMathFormulaDiskCache(cacheDir, maxEntries = 2, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val k1 = testKey("x_1")
        val k2 = testKey("x_2")
        val k3 = testKey("x_3")

        disk.write(k1, sampleImageBitmap(), IntSize(24, 12))
        now += 120_000L
        disk.write(k2, sampleImageBitmap(), IntSize(24, 12))
        now += 120_000L
        // 读取 k1 刷新最近使用时间，使 k2 成为最旧条目
        assertNotNull(disk.read(k1))
        now += 120_000L
        disk.write(k3, sampleImageBitmap(), IntSize(24, 12))

        assertNotNull("刚刷新过的 k1 应保留", disk.read(k1))
        assertNull("最久未使用的 k2 应被 LRU 淘汰", disk.read(k2))
        assertNotNull("最新写入的 k3 应保留", disk.read(k3))
    }

    private fun createStubRenderer(
        diskCache: MathFormulaDiskCache,
        dispatcher: CoroutineDispatcher,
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
        ioDispatcher = dispatcher,
        persistScope = persistScope,
    )

    private fun awaitRenderedMathNode() {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(MARKDOWN_MATH_RENDERED_TAG).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
    }

    @Test
    fun queuedRendererReusesPersistedDiskCacheAfterReloadWithoutCreatingWebViewDriver() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val persistScope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val request = testRequest()
            val expectedSize = IntSize(160, 48)
            val firstDrivers = AtomicInteger(0)
            val firstRenders = AtomicInteger(0)
            val firstRenderer = createStubRenderer(
                FileMathFormulaDiskCache(cacheDir), dispatcher, persistScope, firstDrivers, firstRenders, expectedSize,
            )

            assertTrue(firstRenderer.render(request) is MathRenderOutcome.Ready)
            assertEquals(1, firstDrivers.get())
            assertEquals(1, firstRenders.get())
            advanceUntilIdle()
            firstRenderer.dispose()

            // 模拟重新加载会话/重启进程：L1 内存缓存为空，全新渲染器挂载同一磁盘缓存目录
            val secondDrivers = AtomicInteger(0)
            val secondRenders = AtomicInteger(0)
            val reloadedDisk = FileMathFormulaDiskCache(cacheDir).apply { warmIndex() }
            val reloadedRenderer = createStubRenderer(
                reloadedDisk, dispatcher, persistScope, secondDrivers, secondRenders, resultSize = null,
            )

            assertTrue("重载前应知晓该公式已落盘", reloadedRenderer.isPersisted(request.key))
            val reloadedOutcome = reloadedRenderer.render(request)
            assertTrue("应直接命中磁盘缓存返回 Ready", reloadedOutcome is MathRenderOutcome.Ready)
            assertEquals(expectedSize, (reloadedOutcome as MathRenderOutcome.Ready).size)
            assertEquals("命中磁盘缓存时绝不应创建离屏 WebView 驱动", 0, secondDrivers.get())
            assertEquals("命中磁盘缓存时绝不应触发实时 KaTeX 重渲", 0, secondRenders.get())
            assertTrue("磁盘恢复后应回填 L1 内存缓存供同步读取", reloadedRenderer.cached(request.key) is MathRenderOutcome.Ready)
            reloadedRenderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }

    @Test
    fun queuedRendererDeduplicatesConcurrentDiskReadsAndNeverPersistsFailures() = runBlocking {
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val readCount = AtomicInteger(0)
            val writeCount = AtomicInteger(0)
            val readStarted = CountDownLatch(1)
            val releaseRead = CountDownLatch(1)
            val bitmap = sampleImageBitmap()
            val spyDisk = object : MathFormulaDiskCache {
                override fun hasKey(key: MarkdownMathRenderKey): Boolean = key.latex == "cached"
                override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
                    if (key.latex != "cached") return null
                    readCount.incrementAndGet()
                    readStarted.countDown()
                    releaseRead.await(5, TimeUnit.SECONDS)
                    return PersistedMathBitmap(bitmap, IntSize(80, 24))
                }

                override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
                    writeCount.incrementAndGet()
                }

                override fun clear() = Unit
            }

            var driverCreations = 0
            val renderer = QueuedMathFormulaRenderer(
                cache = MarkdownMathBitmapCache(),
                driverFactory = {
                    driverCreations++
                    object : KaTeXOffscreenDriver {
                        override fun render(
                            request: MathRenderRequest,
                            onSuccess: (ImageBitmap, IntSize) -> Unit,
                            onFailure: (Boolean) -> Unit,
                        ): () -> Unit {
                            onFailure(true)
                            return {}
                        }

                        override fun dispose() = Unit
                    }
                },
                diskCache = spyDisk,
                ioDispatcher = Dispatchers.IO,
                persistScope = persistScope,
            )

            val cachedReq = testRequest(testKey("cached"))
            val first = async(Dispatchers.Default) { renderer.render(cachedReq) }
            assertTrue("首个磁盘读取应在后台启动", readStarted.await(5, TimeUnit.SECONDS))
            val second = async(Dispatchers.Default) { renderer.render(cachedReq) }
            // 让第二个并发请求进入同一 inFlightReads 等待槽
            Thread.sleep(40L)
            releaseRead.countDown()

            assertTrue(first.await() is MathRenderOutcome.Ready)
            assertTrue(second.await() is MathRenderOutcome.Ready)
            assertEquals("同 key 并发磁盘恢复应合并为单次读取", 1, readCount.get())
            assertEquals("命中磁盘缓存不应创建 WebView 驱动", 0, driverCreations)

            val failedReq = testRequest(testKey("\\invalid_cmd"))
            val failed = renderer.render(failedReq)
            assertEquals(MathRenderOutcome.Unavailable, failed)
            assertEquals("渲染失败绝不得写入磁盘持久缓存", 0, writeCount.get())
            renderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }

    @Test
    fun composeReloadSkipsRawLatexFallbackWhileRestoringPersistedFormula() {
        val restoreGate = CompletableDeferred<MathRenderOutcome>()
        val persistedRenderer = object : MathFormulaRenderer {
            override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = null
            override fun isPersisted(key: MarkdownMathRenderKey): Boolean = true
            override suspend fun render(request: MathRenderRequest): MathRenderOutcome = restoreGate.await()
        }

        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalMathFormulaRenderer provides persistedRenderer) {
                    MarkdownMathBlock(latex = "a^2 + b^2 = c^2", isStreaming = false, isComplete = true)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()

        restoreGate.complete(MathRenderOutcome.Ready(sampleImageBitmap(60, 24), IntSize(60, 24)))
        compose.waitForIdle()
        compose.onNodeWithTag(MARKDOWN_MATH_RENDERED_TAG).assertIsDisplayed()
        compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()
    }

    @Test
    fun composeReloadReusesPersistedFormulaWithoutLiveRerender() {
        val latex = "\\int_a^b f(x)\\,dx"
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val firstDrivers = AtomicInteger(0)
            val firstRenders = AtomicInteger(0)
            var activeRenderer by mutableStateOf(
                createStubRenderer(FileMathFormulaDiskCache(cacheDir), Dispatchers.IO, persistScope, firstDrivers, firstRenders),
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

            awaitRenderedMathNode()
            assertEquals("首次加载应仅渲染一次", 1, firstRenders.get())
            compose.waitUntil(5_000) { cacheDir.listFiles()?.any { it.name.endsWith(".omath") } == true }

            // 模拟卸载会话并冷重建渲染器（L1 清空，仅保留磁盘持久缓存）
            val reloadDrivers = AtomicInteger(0)
            val reloadRenders = AtomicInteger(0)
            val reloadedDisk = FileMathFormulaDiskCache(cacheDir).apply { warmIndex() }
            val reloadedRenderer = createStubRenderer(
                reloadedDisk, Dispatchers.IO, persistScope, reloadDrivers, reloadRenders, resultSize = null,
            )

            compose.runOnIdle { mounted = false }
            compose.waitForIdle()
            compose.runOnIdle {
                activeRenderer.dispose()
                activeRenderer = reloadedRenderer
                mounted = true
            }

            awaitRenderedMathNode()
            assertEquals("重载会话后不得再创建 WebView 驱动", 0, reloadDrivers.get())
            assertEquals("重载会话后不得再触发 WebView 实时渲染", 0, reloadRenders.get())
            compose.onNodeWithTag(MARKDOWN_MATH_FALLBACK_TAG).assertDoesNotExist()
            reloadedRenderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }
}
