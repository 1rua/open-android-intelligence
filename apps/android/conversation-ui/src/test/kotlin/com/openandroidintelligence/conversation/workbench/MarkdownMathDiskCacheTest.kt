package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * LaTeX 公式二级磁盘持久缓存核心单元测试。
 * 覆盖：二进制头与无损 PNG 持久化、键隔离、截断/损坏文件 CRC-32 拒收与清理、
 * 条数与字节双上限 LRU 淘汰、写盘失败显式报错、跨进程新条目可见、
 * 作用域提前取消不挂起以及同键并发读去重。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MarkdownMathDiskCacheTest {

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
                        onFailure(true)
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

    @Test
    fun persistsBitmapAndLogicalDisplaySizeAcrossColdDiskCacheInstances() {
        val key = testKey("f'(\\xi)=\\frac{f(b)-f(a)}{b-a}")
        val logicalSize = IntSize(240, 80)
        val firstCache = FileMathFormulaDiskCache(cacheDir)
        firstCache.write(key, sampleImageBitmap(width = 120, height = 40), logicalSize)

        // 模拟冷重启或独立数字助手进程：创建全新 FileMathFormulaDiskCache 实例
        val coldCache = FileMathFormulaDiskCache(cacheDir)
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
    fun corruptedAndTruncatedPngFilesAreRejectedAndRemovedSafely() {
        val disk = FileMathFormulaDiskCache(cacheDir)
        val corruptKey = testKey("\\sum_{i=1}^{n} i")
        val corruptFile = File(cacheDir, "${mathDiskCacheKeyHash(corruptKey)}.omath")
        corruptFile.writeBytes("corrupted-not-a-valid-omath-file".toByteArray())
        assertNull("损坏缓存文件应安全返回 null", disk.read(corruptKey))
        assertFalse("损坏缓存文件应被自动清理", corruptFile.exists())

        // 截断尾部字节的 PNG 必须被长度与 CRC-32 头拒绝，不得返回半截位图
        val truncatedKey = testKey("\\int_0^1 x^3\\,dx")
        disk.write(truncatedKey, sampleImageBitmap(64, 32), IntSize(64, 32))
        val target = File(cacheDir, "${mathDiskCacheKeyHash(truncatedKey)}.omath")
        val fullBytes = target.readBytes()
        target.writeBytes(fullBytes.copyOf(fullBytes.size - 8))
        assertNull("截断的 PNG 文件必须被校验拒绝", disk.read(truncatedKey))
        assertFalse("截断的缓存文件应被自动删除", target.exists())

        // 篡改头部逻辑尺寸（即便仍在合法范围内）也必须被覆盖头+载荷的 CRC-32 拒绝
        val tamperedKey = testKey("\\sqrt{x^2+y^2}")
        disk.write(tamperedKey, sampleImageBitmap(48, 24), IntSize(48, 24))
        val tamperedFile = File(cacheDir, "${mathDiskCacheKeyHash(tamperedKey)}.omath")
        val tamperedBytes = tamperedFile.readBytes()
        tamperedBytes[11] = (tamperedBytes[11].toInt() xor 0x01).toByte()
        tamperedFile.writeBytes(tamperedBytes)
        assertNull("头部逻辑尺寸被篡改时必须被 CRC-32 拒绝", disk.read(tamperedKey))
        assertFalse("头部损坏文件应被自动删除", tamperedFile.exists())
    }

    @Test
    fun enforcesMaxEntriesAndMaxBytesLruEviction() {
        var now = 1_000_000L
        val disk = FileMathFormulaDiskCache(cacheDir, maxEntries = 2, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val k1 = testKey("x_1")
        val k2 = testKey("x_2")
        val k3 = testKey("x_3")
        disk.write(k1, sampleImageBitmap(), IntSize(24, 12))
        now += 120_000L
        disk.write(k2, sampleImageBitmap(), IntSize(24, 12))
        now += 120_000L
        assertNotNull(disk.read(k1))
        now += 120_000L
        disk.write(k3, sampleImageBitmap(), IntSize(24, 12))
        assertNotNull("刚刷新过的 k1 应保留", disk.read(k1))
        assertNull("最久未使用的 k2 应被 LRU 淘汰", disk.read(k2))
        assertNotNull("最新写入的 k3 应保留", disk.read(k3))

        // 即使条数远小于 PRUNE_CHECK_INTERVAL（16），超出 maxBytes 也必须立即淘汰
        val byteDir = Files.createTempDirectory("oai-math-bytes-test").toFile()
        try {
            val probe = FileMathFormulaDiskCache(byteDir)
            probe.write(k1, sampleImageBitmap(48, 24), IntSize(48, 24))
            val singleFileBytes = byteDir.listFiles()!!.first { it.name.endsWith(".omath") }.length()
            probe.clear()
            var byteClock = 2_000_000L
            val tightDisk = FileMathFormulaDiskCache(byteDir, maxEntries = 64, maxBytes = singleFileBytes + 32L, clockMs = { byteClock })
            tightDisk.write(k1, sampleImageBitmap(48, 24), IntSize(48, 24))
            byteClock += 120_000L
            tightDisk.write(k2, sampleImageBitmap(48, 24), IntSize(48, 24))
            assertNull("超出总字节上限时即使仅写 2 条也应立即淘汰旧条目", tightDisk.read(k1))
            assertNotNull("最新写入的 k2 应保留", tightDisk.read(k2))
        } finally {
            byteDir.deleteRecursively()
        }
    }

    @Test
    fun writeFailureReportsExplicitErrorInsteadOfSilentReturn() {
        val blockerFile = File(cacheDir, "not-a-directory").apply { writeText("file") }
        val errors = mutableListOf<String>()
        val brokenDisk = FileMathFormulaDiskCache(
            directory = File(blockerFile, "nested"),
            onError = { event, _ -> errors += event },
        )
        brokenDisk.write(testKey("x"), sampleImageBitmap(), IntSize(24, 12))
        assertTrue("无法建目录时必须通过 onError 显式上报错误", errors.contains("DISK_CACHE_MKDIR_FAILED"))
    }

    @Test
    fun crossProcessNewDiskEntryIsVisibleImmediatelyWithoutStaleNegativeIndex() {
        val mainProcessCache = FileMathFormulaDiskCache(cacheDir)
        val assistantProcessCache = FileMathFormulaDiskCache(cacheDir)
        val sharedKey = testKey("\\alpha + \\beta = \\gamma")

        // 主进程先读一次（未命中），随后数字助手进程落盘该公式
        assertNull(mainProcessCache.read(sharedKey))
        assistantProcessCache.write(sharedKey, sampleImageBitmap(32, 16), IntSize(32, 16))

        // 主进程再次读取必须立即命中，不能因过期负索引漏读
        val restored = mainProcessCache.read(sharedKey)
        assertNotNull("跨进程新落盘条目必须立即可见", restored)
        assertEquals(IntSize(32, 16), restored!!.displaySize)
    }

    @Test
    fun cancelledPersistScopeDoesNotHangDiskRead() = runBlocking {
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        val bridge = MathDiskCacheBridge(
            diskCache = FileMathFormulaDiskCache(cacheDir),
            ioDispatcher = Dispatchers.IO,
            externalScope = cancelledScope,
        )
        val result = withTimeout(2_000L) { bridge.readDedup(testKey("cancelled")) }
        assertNull("作用域已取消时读盘不得挂起，应安全返回 null", result)
    }

    @Test
    fun crossProcessQuotaAndPreloadedSizeIndexWorkAcrossIndependentInstances() {
        var now = 3_000_000L
        val mainDisk = FileMathFormulaDiskCache(cacheDir, maxEntries = 3, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val assistantDisk = FileMathFormulaDiskCache(cacheDir, maxEntries = 3, maxBytes = 10L * 1024L * 1024L, clockMs = { now })
        val keys = (1..4).map { testKey("cross_$it") }

        mainDisk.write(keys[0], sampleImageBitmap(32, 16), IntSize(120, 44))
        now += 60_000L
        assistantDisk.write(keys[1], sampleImageBitmap(32, 16), IntSize(160, 56))
        now += 60_000L
        mainDisk.write(keys[2], sampleImageBitmap(32, 16), IntSize(200, 68))
        now += 60_000L
        assistantDisk.write(keys[3], sampleImageBitmap(32, 16), IntSize(240, 80))

        val omathFiles = cacheDir.listFiles()?.filter { it.name.endsWith(".omath") }.orEmpty()
        assertEquals("双进程合计写入不得超过共享目录条数上限", 3, omathFiles.size)
        assertNull("最旧条目应被另一进程写入时按全局目录配额淘汰", mainDisk.read(keys[0]))

        val coldDisk = FileMathFormulaDiskCache(cacheDir)
        coldDisk.preloadSizeIndex()
        // 两进程交错写入且仍存活于目录中的条目都必须保留在 sizes.idx 中，不得被后写进程整表覆盖丢失
        assertNull("已被淘汰的最旧条目不应留在尺寸索引中", coldDisk.cachedDisplaySize(keys[0]))
        assertEquals("数字助手进程写入的存活条目尺寸应保留", IntSize(160, 56), coldDisk.cachedDisplaySize(keys[1]))
        assertEquals("主进程写入的存活条目尺寸应保留", IntSize(200, 68), coldDisk.cachedDisplaySize(keys[2]))
        assertEquals("末写条目尺寸应保留", IntSize(240, 80), coldDisk.cachedDisplaySize(keys[3]))
    }

    @Test
    fun closedBridgeWithSharedScopeRejectsSubsequentReadsAndWrites() = runBlocking {
        val sharedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val readCalls = AtomicInteger(0)
        val writeCalls = AtomicInteger(0)
        val spyDisk = object : MathFormulaDiskCache {
            override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
                readCalls.incrementAndGet()
                return PersistedMathBitmap(sampleImageBitmap(), IntSize(40, 20))
            }

            override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
                writeCalls.incrementAndGet()
            }

            override fun clear() = Unit
        }
        try {
            val bridge = MathDiskCacheBridge(spyDisk, Dispatchers.IO, externalScope = sharedScope)
            bridge.closeIfOwned()
            val result = withTimeout(1_000L) { bridge.readDedup(testKey("after_close")) }
            assertNull("关闭后的桥接器即使共用外部作用域也不得发起新读等待", result)
            bridge.persistAsync(testKey("after_close"), sampleImageBitmap(), IntSize(40, 20))
            sharedScope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
            assertEquals("关闭后不应再触发底层读盘", 0, readCalls.get())
            assertEquals("关闭后不应再触发底层写盘", 0, writeCalls.get())
        } finally {
            sharedScope.cancel()
        }
    }

    @Test
    fun corruptSizeIndexAndUnlistableDirReportErrorsSafely() {
        val errors = mutableListOf<String>()
        val disk = FileMathFormulaDiskCache(cacheDir, onError = { event, _ -> errors += event })
        val indexFile = File(cacheDir, "sizes.idx").apply { writeBytes("bad-size-index-payload".toByteArray()) }
        disk.preloadSizeIndex()
        assertFalse("损坏的 sizes.idx 应在目录锁校验后被清理", indexFile.exists())

        val key = testKey("\\pi r^2")
        disk.write(key, sampleImageBitmap(32, 16), IntSize(96, 36))
        val cold = FileMathFormulaDiskCache(cacheDir)
        cold.preloadSizeIndex()
        assertEquals("清理损坏索引后后续写入应自动重建有效 sizes.idx", IntSize(96, 36), cold.cachedDisplaySize(key))
        assertTrue("正常恢复流程不应上报索引错误", errors.isEmpty())

        // 当缓存目录被同名普通文件占住导致 listFiles 为 null 时，应显式上报错误而非静默成功
        val fakeDir = File(cacheDir, "not-dir-quota").apply { writeText("occupied") }
        val quotaErrors = mutableListOf<String>()
        val badDisk = FileMathFormulaDiskCache(fakeDir, onError = { event, _ -> quotaErrors += event })
        badDisk.write(key, sampleImageBitmap(32, 16), IntSize(96, 36))
        assertTrue("无法写入异常缓存目录时必须上报错误", quotaErrors.isNotEmpty())
    }

    @Test
    fun disposeUnblocksInFlightBlockedDiskReadImmediately() = runBlocking {
        val readStarted = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val slowDisk = object : MathFormulaDiskCache {
            override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
                readStarted.countDown()
                releaseRead.await(5, TimeUnit.SECONDS)
                return null
            }

            override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) = Unit
            override fun clear() = Unit
        }
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { null },
            diskCache = slowDisk,
            ioDispatcher = Dispatchers.IO,
        )
        try {
            val pending = async(Dispatchers.Default) { renderer.render(testRequest(testKey("slow_io"))) }
            assertTrue(readStarted.await(5, TimeUnit.SECONDS))
            renderer.dispose()
            val outcome = withTimeout(1_000L) { pending.await() }
            assertEquals("dispose 时进行中的阻塞读盘应立即释放调用方", MathRenderOutcome.Unavailable, outcome)
        } finally {
            releaseRead.countDown()
        }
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

            val secondDrivers = AtomicInteger(0)
            val secondRenders = AtomicInteger(0)
            val reloadedRenderer = createStubRenderer(
                FileMathFormulaDiskCache(cacheDir), dispatcher, persistScope, secondDrivers, secondRenders, resultSize = null,
            )

            val reloadedOutcome = reloadedRenderer.render(request)
            assertTrue("应直接命中磁盘缓存返回 Ready", reloadedOutcome is MathRenderOutcome.Ready)
            assertEquals(expectedSize, (reloadedOutcome as MathRenderOutcome.Ready).size)
            assertEquals("命中磁盘缓存时绝不应创建离屏 WebView 驱动", 0, secondDrivers.get())
            assertEquals("命中磁盘缓存时绝不应触发实时 KaTeX 重渲", 0, secondRenders.get())
            assertTrue("磁盘恢复后应回填 L1 内存缓存", reloadedRenderer.cached(request.key) is MathRenderOutcome.Ready)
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

            val drivers = AtomicInteger(0)
            val renders = AtomicInteger(0)
            val renderer = createStubRenderer(spyDisk, Dispatchers.IO, persistScope, drivers, renders, resultSize = null)
            val cachedReq = testRequest(testKey("cached"))

            val first = async(Dispatchers.Default) { renderer.render(cachedReq) }
            assertTrue("首个磁盘读取应在后台启动", readStarted.await(5, TimeUnit.SECONDS))
            // Unconfined 在当前线程同步执行至 obtainOrStartRead 后的 await 挂起点，确定性合并同一句柄
            val second = async(Dispatchers.Unconfined) { renderer.render(cachedReq) }
            releaseRead.countDown()

            assertTrue(first.await() is MathRenderOutcome.Ready)
            assertTrue(second.await() is MathRenderOutcome.Ready)
            assertEquals("同 key 并发磁盘恢复应合并为单次读取", 1, readCount.get())
            assertEquals("命中磁盘缓存不应创建 WebView 驱动", 0, drivers.get())

            assertEquals(MathRenderOutcome.Unavailable, renderer.render(testRequest(testKey("\\invalid_cmd"))))
            persistScope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
            assertEquals("渲染失败绝不得写入磁盘持久缓存", 0, writeCount.get())
            renderer.dispose()
        } finally {
            persistScope.cancel()
        }
    }
}
