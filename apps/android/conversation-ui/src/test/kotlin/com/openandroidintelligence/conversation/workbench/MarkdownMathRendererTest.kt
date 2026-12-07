package com.openandroidintelligence.conversation.workbench

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Seam 3：共享离屏 KaTeX 渲染器、常驻壳 HTML、LRU 位图缓存与队列去重/取消契约测试。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MarkdownMathRendererTest {

    @Test
    fun hostHtmlUsesOnlyOfflineRelativeAssetsAndReusesSinglePageForInPlaceRender() {
        val html = buildKaTeXHostHtml()

        assertTrue("壳页面必须引用相对路径本地 CSS", html.contains("href=\"katex.min.css\""))
        assertTrue("壳页面必须引用相对路径本地 JS", html.contains("src=\"katex.min.js\""))
        assertFalse("不得引用 http 资源", html.contains("http://"))
        assertFalse("不得引用 https 资源", html.contains("https://"))
        assertFalse("不得硬编码绝对 file 路径", html.contains("file:///"))
        assertTrue("必须声明透明背景", html.contains("background:transparent"))
        assertTrue("壳页面必须提供离线公式排版脚本", html.contains("katex.render("))
        assertTrue("必须覆写 KaTeX 默认 1.21em 以保持正文 1:1 字号", html.contains("#math .katex{color:inherit;font-size:inherit;}"))
        assertTrue("必须拒绝不受信任的外部命令", html.contains("trust:function(){rejected=true;return false;}"))

        val syntaxErr = requireNotNull(parseMathHostMeasurement("\"0,0,0,0,1,1\""))
        assertTrue(syntaxErr.failed && syntaxErr.isPermanentFailure)
        val engineUnready = requireNotNull(parseMathHostMeasurement("\"0,0,0,0,2,1\""))
        assertTrue("KaTeX 引擎未就绪必须标记为暂态非永久失败", engineUnready.failed && !engineUnready.isPermanentFailure)

        val script = buildKaTeXRenderScript(
            latex = "\\frac{1}{2}</script>\"a\"\n\\\\",
            displayMode = true,
            cssFontPx = 16f,
            textColorArgb = 0xFF112233.toInt(),
        )
        assertTrue("注入的脚本标签必须转义", script.contains("\\u003c/script\\u003e"))
        assertTrue("引号与换行必须转义为安全 JS 字符串", script.contains("\\\"a\\\"") && script.contains("\\n"))
        assertTrue(script.contains("#112233"))
        assertTrue(script.contains("16px"))
        assertTrue(script.contains(",true,"))
    }

    @Test
    fun bitmapCacheSeparatesKeysByAppearanceAndEnforcesByteAndCountBudget() {
        val cache = MarkdownMathBitmapCache(maxEntries = 3, maxBytes = 1000L)
        val k1 = key("x^2", color = 0xFF000000.toInt())
        val k2 = key("x^2", color = 0xFFFFFFFF.toInt())
        val k3 = key("y^2")
        val k4 = key("z^2")

        val b1 = fakeBitmap(10, 10) // 400 bytes
        val b2 = fakeBitmap(10, 10) // 400 bytes
        val b3 = fakeBitmap(10, 10) // 400 bytes -> total 1200 > 1000, evicts k1

        cache.putReady(k1, b1, IntSize(10, 10))
        cache.putReady(k2, b2, IntSize(10, 10))
        assertEquals(MathRenderOutcome.Ready(b1, IntSize(10, 10)), cache.get(k1))
        assertEquals(MathRenderOutcome.Ready(b2, IntSize(10, 10)), cache.get(k2))

        // 访问 k1 使其成为最近使用，随后插入 k3 超出字节上限时应优先淘汰较久未用的 k2
        cache.get(k1)
        cache.putReady(k3, b3, IntSize(10, 10))
        assertNotNull("最近访问的 k1 应保留", cache.get(k1))
        assertNull("超出字节预算时应淘汰最久未用的 k2", cache.get(k2))
        assertNotNull(cache.get(k3))

        cache.putUnavailable(k4)
        assertEquals(MathRenderOutcome.Unavailable, cache.get(k4))
    }

    @Test
    fun queuedRendererCreatesSingleDriverForManyFormulasAndDeduplicatesSameKey() = runTest {
        val driver = FakeOffscreenDriver()
        var driverCreations = 0
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ ->
                driverCreations++
                driver
            },
            timeoutMs = 4_000L,
        )

        val keys = (1..12).map { key("f_$it(x)") } + listOf(key("f_1(x)"), key("f_2(x)"))
        val deferreds = keys.map { k ->
            async { renderer.render(MathRenderRequest(k, cssFontPx = 16f, density = 2f)) }
        }
        runCurrent()

        assertEquals("14 个公式请求（含重复）只能创建 1 个底层渲染驱动", 1, driverCreations)
        assertEquals("串行队列同一时刻只驱动 1 个公式渲染", 1, driver.activeTasks.size)

        while (driver.activeTasks.isNotEmpty()) {
            driver.completeNext(width = 40, height = 24)
            runCurrent()
        }

        val outcomes = deferreds.map { it.await() }
        assertEquals("12 个唯一公式只应渲染 12 次，重复公式自动合并", 12, driver.totalRenderCount)
        assertEquals(1, driverCreations)
        assertTrue(outcomes.all { it is MathRenderOutcome.Ready })
        assertSame(
            "重复公式应复用同一缓存图像对象",
            (outcomes[0] as MathRenderOutcome.Ready).bitmap,
            (outcomes[12] as MathRenderOutcome.Ready).bitmap,
        )

        // 二次请求命中缓存，不再触发底层渲染
        val cachedOutcome = renderer.render(MathRenderRequest(key("f_1(x)"), cssFontPx = 16f, density = 2f))
        assertSame((outcomes[0] as MathRenderOutcome.Ready).bitmap, (cachedOutcome as MathRenderOutcome.Ready).bitmap)
        assertEquals(12, driver.totalRenderCount)
    }

    @Test
    fun cancelledQueuedFormulaIsDroppedWithoutWastingRenderSlot() = runTest {
        val driver = FakeOffscreenDriver()
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ -> driver },
            timeoutMs = 4_000L,
        )

        val first = async { renderer.render(MathRenderRequest(key("a"), 16f, 2f)) }
        val stale = launch { renderer.render(MathRenderRequest(key("stale_streaming"), 16f, 2f)) }
        val third = async { renderer.render(MathRenderRequest(key("c"), 16f, 2f)) }
        runCurrent()

        stale.cancelAndJoin()
        driver.completeNext(30, 20) // finishes "a"
        runCurrent()
        driver.completeNext(50, 20) // should jump directly to "c"
        runCurrent()

        assertTrue(first.await() is MathRenderOutcome.Ready)
        assertTrue(third.await() is MathRenderOutcome.Ready)
        assertEquals(listOf("a", "c"), driver.renderedLatexHistory)
    }

    @Test
    fun failedOrTimedOutFormulaReturnsUnavailableWithoutBlockingNextFormula() = runTest {
        val driver = FakeOffscreenDriver()
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ -> driver },
            timeoutMs = 4_000L,
        )

        val bad = async { renderer.render(MathRenderRequest(key("\\invalid"), 16f, 2f)) }
        val stalled = async { renderer.render(MathRenderRequest(key("stalled"), 16f, 2f)) }
        val good = async { renderer.render(MathRenderRequest(key("y^2"), 16f, 2f)) }
        runCurrent()

        driver.failNext()
        runCurrent()
        assertEquals(MathRenderOutcome.Unavailable, bad.await())

        // 第二个任务卡住不回调，推进超时窗口后必须自动释放队列给第三个公式
        advanceTimeBy(4_100L)
        runCurrent()
        assertEquals(MathRenderOutcome.Unavailable, stalled.await())

        driver.completeNext(24, 18)
        runCurrent()
        val goodResult = good.await() as MathRenderOutcome.Ready
        assertEquals(IntSize(24, 18), goodResult.size)
    }

    @Test
    fun driverCreationFailureFallsBackImmediatelyWithoutRepeatedRetries() = runTest {
        var attempts = 0
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ ->
                attempts++
                null
            },
            timeoutMs = 4_000L,
        )

        assertEquals(MathRenderOutcome.Unavailable, renderer.render(MathRenderRequest(key("a"), 16f, 2f)))
        assertEquals(MathRenderOutcome.Unavailable, renderer.render(MathRenderRequest(key("b"), 16f, 2f)))
        assertEquals("驱动不可用后不得反复重试创建 WebView", 1, attempts)
    }

    @Test
    fun transientFailureIsNotCachedAndAllowsSubsequentRetry() = runTest {
        val driver = FakeOffscreenDriver()
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { _ -> driver },
            timeoutMs = 4_000L,
        )
        val req = MathRenderRequest(key("x+y"), 16f, 2f)

        val first = async { renderer.render(req) }
        runCurrent()
        driver.failNext(permanent = false)
        runCurrent()
        assertEquals(MathRenderOutcome.Unavailable, first.await())
        assertNull("暂态抓图失败不得写入永久失败缓存", renderer.cached(req.key))

        val second = async { renderer.render(req) }
        runCurrent()
        driver.completeNext(48, 22)
        runCurrent()
        val recovered = second.await() as MathRenderOutcome.Ready
        assertEquals(IntSize(48, 22), recovered.size)
    }

    @Test
    fun renderProcessExitDuringActiveOrIdleStateDisposesBrokenDriverAndRecovers() = runTest {
        val drivers = mutableListOf<FakeOffscreenDriver>()
        val invalidators = mutableListOf<(Boolean) -> Unit>()
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { onInvalidated ->
                invalidators += onInvalidated
                FakeOffscreenDriver().also { drivers += it }
            },
            timeoutMs = 4_000L,
        )

        // 忙碌态渲染进程退出：销毁旧驱动、不污染缓存并可重建
        val crashed = async { renderer.render(MathRenderRequest(key("a"), 16f, 2f)) }
        runCurrent()
        invalidators[0](true)
        runCurrent()
        assertEquals(MathRenderOutcome.Unavailable, crashed.await())
        assertTrue("渲染进程异常退出后必须销毁旧驱动", drivers[0].disposed)
        assertNull("渲染进程异常退出不得污染跨窗口失败缓存", renderer.cached(key("a")))

        // 重建后的第 2 个驱动正常渲染一次
        val second = async { renderer.render(MathRenderRequest(key("b"), 16f, 2f)) }
        runCurrent()
        assertEquals(2, drivers.size)
        drivers[1].completeNext(32, 20)
        runCurrent()
        assertTrue(second.await() is MathRenderOutcome.Ready)

        // 空闲态渲染进程被系统回收：释放旧驱动并在下次请求按需重建第 3 个驱动
        invalidators[1](false)
        runCurrent()
        assertTrue("空闲态退出后也必须销毁旧驱动", drivers[1].disposed)

        val afterIdleExit = async { renderer.render(MathRenderRequest(key("c"), 16f, 2f)) }
        runCurrent()
        assertEquals("空闲退出后后续请求应按需重建健康驱动", 3, drivers.size)
        drivers[2].completeNext(28, 18)
        runCurrent()
        assertTrue(afterIdleExit.await() is MathRenderOutcome.Ready)
    }

    @Test
    fun repeatedOsMemoryReclaimNeverTripsCrashCooldownWhileCrashStormRecoversAfterCooldown() = runTest {
        var nowMs = 1_000L
        val drivers = mutableListOf<FakeOffscreenDriver>()
        val invalidators = mutableListOf<(Boolean) -> Unit>()
        val renderer = QueuedMathFormulaRenderer(
            cache = MarkdownMathBitmapCache(),
            driverFactory = { onInvalidated ->
                invalidators += onInvalidated
                FakeOffscreenDriver().also { drivers += it }
            },
            timeoutMs = 4_000L,
            clockMs = { nowMs },
        )

        // 连续 4 次系统低内存回收（didCrash = false）不得永久停用渲染器
        repeat(4) { idx ->
            val job = async { renderer.render(MathRenderRequest(key("reclaim_$idx"), 16f, 2f)) }
            runCurrent()
            invalidators.last()(false)
            runCurrent()
            assertEquals(MathRenderOutcome.Unavailable, job.await())
        }
        val afterReclaim = async { renderer.render(MathRenderRequest(key("reclaim_ok"), 16f, 2f)) }
        runCurrent()
        assertEquals("系统回收后仍可创建第 5 个驱动继续渲染", 5, drivers.size)
        drivers.last().completeNext(30, 20)
        runCurrent()
        assertTrue(afterReclaim.await() is MathRenderOutcome.Ready)

        // 连续 3 次真实崩溃（didCrash = true）进入冷却期，避免死循环；冷却结束后自动恢复
        repeat(3) { idx ->
            val job = async { renderer.render(MathRenderRequest(key("crash_$idx"), 16f, 2f)) }
            runCurrent()
            invalidators.last()(true)
            runCurrent()
            assertEquals(MathRenderOutcome.Unavailable, job.await())
        }
        val countAtCooldown = drivers.size
        assertEquals(
            "冷却期内新请求应立即静默回退而不重复拉起 WebView",
            MathRenderOutcome.Unavailable,
            renderer.render(MathRenderRequest(key("during_cooldown"), 16f, 2f)),
        )
        assertEquals(countAtCooldown, drivers.size)

        nowMs += RENDER_PROCESS_CRASH_COOLDOWN_MS + 1L
        val recovered = async { renderer.render(MathRenderRequest(key("after_cooldown"), 16f, 2f)) }
        runCurrent()
        assertEquals("冷却期结束后窗口应自动恢复公式渲染", countAtCooldown + 1, drivers.size)
        drivers.last().completeNext(40, 24)
        runCurrent()
        assertTrue(recovered.await() is MathRenderOutcome.Ready)
    }

    @Test
    fun oversizedWideFormulaScalesCaptureBitmapWhilePreservingDisplaySize() {
        val normal = requireNotNull(computeMathCapturePlan(IntSize(600, 80)))
        assertEquals(IntSize(600, 80), normal.displaySize)
        assertEquals(IntSize(600, 80), normal.bitmapSize)
        assertEquals(1f, normal.scale, 0.001f)

        val wide = requireNotNull(computeMathCapturePlan(IntSize(6_000, 120)))
        assertEquals("超宽公式必须保留真实物理展示尺寸以支持横向滚动", IntSize(6_000, 120), wide.displaySize)
        assertTrue("抓图位图宽度受限于显存安全上限", wide.bitmapSize.width <= 4096)
        assertTrue("抓图位图尺寸必须为正", wide.bitmapSize.width > 0 && wide.bitmapSize.height > 0)
        assertTrue("超宽公式缩放因子必须小于 1", wide.scale < 1f)
    }

    private fun key(
        latex: String,
        displayMode: Boolean = false,
        fontSizePx: Int = 32,
        color: Int = 0xFF000000.toInt(),
    ) = MarkdownMathRenderKey(
        latex = latex,
        displayMode = displayMode,
        fontSizePx = fontSizePx,
        textColorArgb = color,
        densityScalePercent = 200,
    )

    private fun fakeBitmap(width: Int, height: Int): ImageBitmap = object : ImageBitmap {
        override val width: Int = width
        override val height: Int = height
        override val config = androidx.compose.ui.graphics.ImageBitmapConfig.Argb8888
        override val colorSpace = androidx.compose.ui.graphics.colorspace.ColorSpaces.Srgb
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

    private class FakeOffscreenDriver : KaTeXOffscreenDriver {
        data class PendingTask(
            val request: MathRenderRequest,
            val onSuccess: (ImageBitmap, IntSize) -> Unit,
            val onFailure: (Boolean) -> Unit,
            var cancelled: Boolean = false,
        )

        val activeTasks = ArrayDeque<PendingTask>()
        val renderedLatexHistory = mutableListOf<String>()
        var totalRenderCount = 0
            private set
        var disposed = false
            private set

        override fun render(
            request: MathRenderRequest,
            onSuccess: (ImageBitmap, IntSize) -> Unit,
            onFailure: (Boolean) -> Unit,
        ): () -> Unit {
            totalRenderCount++
            renderedLatexHistory += request.key.latex
            val task = PendingTask(request, onSuccess, onFailure)
            activeTasks.addLast(task)
            return {
                task.cancelled = true
                activeTasks.remove(task)
            }
        }

        fun completeNext(width: Int, height: Int) {
            val task = activeTasks.removeFirst()
            if (task.cancelled) return
            val bitmap = object : ImageBitmap {
                override val width: Int = width
                override val height: Int = height
                override val config = androidx.compose.ui.graphics.ImageBitmapConfig.Argb8888
                override val colorSpace = androidx.compose.ui.graphics.colorspace.ColorSpaces.Srgb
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
            task.onSuccess(bitmap, IntSize(width, height))
        }

        fun failNext(permanent: Boolean = true) {
            val task = activeTasks.removeFirst()
            if (!task.cancelled) task.onFailure(permanent)
        }

        override fun dispose() {
            disposed = true
            activeTasks.clear()
        }
    }
}
