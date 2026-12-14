package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * LaTeX 磁盘缓存弹性与边界回归测试：
 * - 覆盖跨进程锁竞争不阻塞坏条目读、磁盘恢复独立超时上限、
 * - 淘汰/坏文件清理后失效占位尺寸、短间隔（1 秒）跨进程 LRU 顺序更新、
 * - 以及 `sizes.idx` 缺失时从 `.omath` 24 字节头补查逻辑尺寸。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownMathDiskCacheResilienceTest {

    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("oai-math-disk-resilience-test").toFile()
    }

    @After
    fun tearDown() {
        MarkdownMathSizeCache.clear()
        SharedKaTeXRendererRegistry.disposeAll()
        SharedKaTeXRendererRegistry.clearCache()
        cacheDir.deleteRecursively()
    }

    private fun testKey(latex: String) =
        MarkdownMathRenderKey(latex, displayMode = true, fontSizePx = 48, textColorArgb = AndroidColor.WHITE, densityScalePercent = 300)

    private fun sampleBitmap(width: Int = 32, height: Int = 16): ImageBitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(AndroidColor.TRANSPARENT)
        bmp.setPixel(width / 2, height / 2, AndroidColor.CYAN)
        return bmp.asImageBitmap()
    }

    @Test
    fun evictedOrCorruptEntryClearsStaleCachedDisplaySize() {
        val key = testKey("tall_matrix")
        val giantSize = IntSize(80, 2048)
        val writer = FileMathFormulaDiskCache(cacheDir)
        writer.write(key, sampleBitmap(), giantSize)

        val reader = FileMathFormulaDiskCache(cacheDir)
        reader.preloadSizeIndex()
        assertEquals("预加载后应命中逻辑尺寸", giantSize, reader.cachedDisplaySize(key))

        // 模拟另一进程淘汰该文件后，当前进程读盘确认缺失并立即清除内存里的陈旧尺寸
        val entryFile = File(cacheDir, "${mathDiskCacheKeyHash(key)}.omath")
        assertTrue(entryFile.delete())
        assertNull("磁盘缺失时 read 应返回 null", reader.read(key))
        assertNull("磁盘确认缺失后必须清除陈旧占位尺寸", reader.cachedDisplaySize(key))

        // 损坏文件被清理后也必须同步清除陈旧尺寸
        writer.write(key, sampleBitmap(), giantSize)
        val secondReader = FileMathFormulaDiskCache(cacheDir)
        secondReader.preloadSizeIndex()
        assertEquals(giantSize, secondReader.cachedDisplaySize(key))
        entryFile.writeBytes("corrupted-payload".toByteArray())
        assertNull(secondReader.read(key))
        assertFalse("损坏文件应被清理", entryFile.exists())
        assertNull("损坏文件清理后必须清除陈旧占位尺寸", secondReader.cachedDisplaySize(key))

        // 坏文件清理后冷重启新实例预热，绝不得重新载入已失效的 80x2048 尺寸
        val coldAfterCorrupt = FileMathFormulaDiskCache(cacheDir)
        coldAfterCorrupt.preloadSizeIndex()
        assertNull("坏条目清理后冷启预热不应恢复陈旧尺寸", coldAfterCorrupt.cachedDisplaySize(key))

        // 即使 .omath 被外部直接删除未更新 sizes.idx，下次冷启预热也必须跳过无对应文件的失效记录
        writer.write(key, sampleBitmap(), giantSize)
        assertTrue(entryFile.delete())
        val coldAfterExternalDelete = FileMathFormulaDiskCache(cacheDir)
        coldAfterExternalDelete.preloadSizeIndex()
        assertNull("外部删除 .omath 后冷启预热必须跳过无对应条目的索引记录", coldAfterExternalDelete.cachedDisplaySize(key))
    }

    @Test
    fun recentDiskHitUpdatesLruOrderAtShortOneSecondIntervalAcrossInstances() {
        var now = 10_000L
        val processA = FileMathFormulaDiskCache(cacheDir, maxEntries = 2, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val processB = FileMathFormulaDiskCache(cacheDir, maxEntries = 2, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val keyA = testKey("short_lru_A")
        val keyB = testKey("short_lru_B")
        val keyC = testKey("short_lru_C")

        processA.write(keyA, sampleBitmap(), IntSize(40, 20))
        now += 1_000L
        processB.write(keyB, sampleBitmap(), IntSize(40, 20))
        now += 1_000L
        // 仅间隔 1 秒再次读取 A，应刷新跨进程可见的访问时间而非被 60 秒节流跳过
        assertNotNull("应命中刚写入的 A", processB.read(keyA))
        now += 1_000L
        processA.write(keyC, sampleBitmap(), IntSize(40, 20))

        assertNotNull("1 秒前刚命中的 A 必须保留", processA.read(keyA))
        assertNull("更久未使用的 B 应被淘汰", processA.read(keyB))
        assertNotNull("最新写入的 C 必须保留", processA.read(keyC))
    }

    @Test
    fun missingSizeIndexBackfillsExactLogicalSizeFromEntryHeader() {
        val key = testKey("\\frac{a}{b}")
        val expectedSize = IntSize(210, 92)
        val writer = FileMathFormulaDiskCache(cacheDir)
        writer.write(key, sampleBitmap(64, 32), expectedSize)

        // 删除 sizes.idx 模拟索引丢失或跨进程尚未同步索引
        val indexFile = File(cacheDir, "sizes.idx")
        assertTrue(indexFile.delete())

        // 1) 单键按需 24 字节头补查
        val onDemandDisk = FileMathFormulaDiskCache(cacheDir)
        assertEquals("索引缺失时单键读 24 字节头应返回精确逻辑尺寸", expectedSize, onDemandDisk.readDisplaySizeHeader(key))
        assertEquals("补查后应回填内存尺寸表", expectedSize, onDemandDisk.cachedDisplaySize(key))

        // 2) 全量 preloadSizeIndex 缺项自动从 .omath 24 字节头补齐
        val coldDisk = FileMathFormulaDiskCache(cacheDir)
        coldDisk.preloadSizeIndex()
        assertTrue("预加载完成后 sizeIndexReady 应置为 true", coldDisk.sizeIndexReady.value)
        assertEquals("preloadSizeIndex 缺项时应从条目头补查到精确尺寸", expectedSize, coldDisk.cachedDisplaySize(key))
    }

    @Test
    fun diskRestoreRespectsIndependentTimeoutAndNonBlockingCorruptLockContention() = runBlocking {
        // 1) 独立恢复超时：慢读盘卡住时，应在远早于 4 秒驱动超时的 diskRestoreTimeoutMs 内退出并触发实时渲染
        val releaseSlowRead = CountDownLatch(1)
        val driverCalls = AtomicInteger(0)
        val slowDisk = object : MathFormulaDiskCache {
            override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
                releaseSlowRead.await(5, TimeUnit.SECONDS)
                return null
            }

            override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) = Unit
            override fun clear() = Unit
        }
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = {
                object : KaTeXOffscreenDriver {
                    override fun render(
                        request: MathRenderRequest,
                        onSuccess: (ImageBitmap, IntSize) -> Unit,
                        onFailure: (Boolean) -> Unit,
                    ): () -> Unit {
                        driverCalls.incrementAndGet()
                        onSuccess(sampleBitmap(), IntSize(64, 28))
                        return {}
                    }

                    override fun dispose() = Unit
                }
            },
            diskCache = slowDisk,
            ioDispatcher = Dispatchers.IO,
            diskRestoreTimeoutMs = 120L,
        )
        try {
            val key = testKey("slow_restore")
            val request = MathRenderRequest(key, cssFontPx = 16f, density = 3f)
            val outcome = withTimeout(1_500L) { renderer.render(request) }
            assertTrue("磁盘恢复超过独立等待上限后应自动转入实时渲染并成功返回", outcome is MathRenderOutcome.Ready)
            assertEquals("恢复超时后应立刻启动一次实时渲染", 1, driverCalls.get())
        } finally {
            releaseSlowRead.countDown()
            renderer.dispose()
        }

        // 2) 损坏条目清理遇跨进程目录锁占用时，read() 不阻塞，且锁释放后后台限时清理可删除坏文件
        val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lockFile = File(cacheDir, ".omath.lock")
        val corruptKey = testKey("locked_corrupt")
        val corruptFile = File(cacheDir, "${mathDiskCacheKeyHash(corruptKey)}.omath")
        corruptFile.writeBytes("corrupted-while-locked".toByteArray())
        val raf = RandomAccessFile(lockFile, "rw")
        val heldLock = raf.channel.lock()
        try {
            val disk = FileMathFormulaDiskCache(cacheDir, deferredCleanupScope = persistScope)
            val readOutcome = withTimeout(500L) { disk.read(corruptKey) }
            assertNull("目录锁被占用时坏条目读取不得阻塞，应立即返回 null", readOutcome)
            heldLock.release()
            raf.close()
            // 锁释放后，后台限时清理应在短时间内自动清掉该坏文件
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (corruptFile.exists() && System.nanoTime() < deadline) {
                Thread.sleep(25L)
            }
            assertFalse("锁释放后后台限时清理应自动删除损坏文件", corruptFile.exists())
        } finally {
            if (heldLock.isValid) heldLock.release()
            raf.close()
            persistScope.cancel()
        }
    }

    @Test
    fun blockedHeaderReadStillRespects150msPrepareDisplaySizeTimeout() = runBlocking {
        val headerStarted = CountDownLatch(1)
        val releaseHeader = CountDownLatch(1)
        val blockingHeaderDisk = object : MathFormulaDiskCache {
            override fun readDisplaySizeHeader(key: MarkdownMathRenderKey): IntSize? {
                headerStarted.countDown()
                releaseHeader.await(5, TimeUnit.SECONDS)
                return IntSize(120, 48)
            }

            override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? = null
            override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) = Unit
            override fun clear() = Unit
        }
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { null },
            diskCache = blockingHeaderDisk,
            ioDispatcher = Dispatchers.IO,
        )
        try {
            val startNanos = System.nanoTime()
            val prepared = withTimeout(500L) { renderer.prepareDisplaySize(testKey("blocked_header")) }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)
            assertTrue("后台读头任务应已启动", headerStarted.await(1, TimeUnit.SECONDS))
            assertNull("同步文件头读取卡住时应在 150ms 上限内取消等待返回 null", prepared)
            assertTrue("等待时长不应远超 150ms 上限，实际: ${elapsedMs}ms", elapsedMs < 450L)
        } finally {
            releaseHeader.countDown()
            renderer.dispose()
        }
    }
}
