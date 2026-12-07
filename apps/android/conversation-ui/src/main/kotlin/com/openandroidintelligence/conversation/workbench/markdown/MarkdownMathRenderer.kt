package com.openandroidintelligence.conversation.workbench

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 完整渲染结果缓存键，区分公式、显示模式、字号、前景色与屏幕密度。 */
data class MarkdownMathRenderKey(
    val latex: String,
    val displayMode: Boolean,
    val fontSizePx: Int,
    val textColorArgb: Int,
    val densityScalePercent: Int,
)

/** 提交给共享公式渲染器的单次请求。 */
data class MathRenderRequest(
    val key: MarkdownMathRenderKey,
    val cssFontPx: Float,
    val density: Float,
)

/** 公式渲染结果：成功得到轻量位图与精确物理尺寸，失败则由界面静默回退原文。 */
sealed interface MathRenderOutcome {
    data class Ready(val bitmap: ImageBitmap, val size: IntSize) : MathRenderOutcome
    data object Unavailable : MathRenderOutcome
}

/** 数学公式渲染边界：默认由窗口级单一复用离屏 WebView 实现，测试可按边界注入替身。 */
interface MathFormulaRenderer {
    fun cached(key: MarkdownMathRenderKey): MathRenderOutcome?
    fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = null
    val sizeIndexRevision: StateFlow<Int>? get() = null
    val supportsDiskRestore: Boolean get() = false
    suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? = null
    suspend fun render(request: MathRenderRequest): MathRenderOutcome
    suspend fun renderAfterDiskMiss(request: MathRenderRequest): MathRenderOutcome = render(request)
}

val LocalMathFormulaRenderer = staticCompositionLocalOf<MathFormulaRenderer?> { null }

/** 平台级离屏排版驱动边界（生产侧为单实例复用 WebView）。 */
internal interface KaTeXOffscreenDriver {
    fun render(
        request: MathRenderRequest,
        onSuccess: (bitmap: ImageBitmap, size: IntSize) -> Unit,
        onFailure: (permanent: Boolean) -> Unit,
    ): () -> Unit

    fun dispose()
}

private const val DEFAULT_MAX_BITMAP_ENTRIES = 256
private const val DEFAULT_MAX_BITMAP_BYTES = 24L * 1024L * 1024L
private const val DEFAULT_MAX_UNAVAILABLE_ENTRIES = 64
private const val MAX_CONSECUTIVE_RENDER_PROCESS_CRASHES = 3
internal const val RENDER_PROCESS_CRASH_COOLDOWN_MS = 15_000L
internal const val DEFAULT_MATH_RENDER_TIMEOUT_MS = 4_000L

/**
 * 公式渲染结果 LRU 缓存：对成功位图按条数与像素字节双上限淘汰，对明确语法失败仅缓存轻量键。
 * 不主动调用 `recycle()`，避免 Compose 正在绘制帧引用已回收位图，交由运行时自然回收。
 */
class MarkdownMathBitmapCache(
    private val maxEntries: Int = DEFAULT_MAX_BITMAP_ENTRIES,
    private val maxBytes: Long = DEFAULT_MAX_BITMAP_BYTES,
    private val maxUnavailableEntries: Int = DEFAULT_MAX_UNAVAILABLE_ENTRIES,
) {
    private data class ReadyEntry(val outcome: MathRenderOutcome.Ready, val byteSize: Long)

    private val readyEntries = LinkedHashMap<MarkdownMathRenderKey, ReadyEntry>(32, 0.75f, true)
    private val unavailableEntries = LinkedHashMap<MarkdownMathRenderKey, Unit>(16, 0.75f, true)
    private var totalBytes: Long = 0L

    @Synchronized
    fun get(key: MarkdownMathRenderKey): MathRenderOutcome? {
        readyEntries[key]?.let { return it.outcome }
        if (unavailableEntries.containsKey(key)) return MathRenderOutcome.Unavailable
        return null
    }

    @Synchronized
    fun putReady(key: MarkdownMathRenderKey, bitmap: ImageBitmap, size: IntSize) {
        if (size.width <= 0 || size.height <= 0) return
        val bytes = bitmap.width.toLong() * bitmap.height.toLong() * 4L
        if (bytes <= 0L || bytes > maxBytes) return
        unavailableEntries.remove(key)
        readyEntries.remove(key)?.let { totalBytes -= it.byteSize }
        readyEntries[key] = ReadyEntry(MathRenderOutcome.Ready(bitmap, size), bytes)
        totalBytes += bytes
        evictOverflow()
    }

    @Synchronized
    fun putUnavailable(key: MarkdownMathRenderKey) {
        readyEntries.remove(key)?.let { totalBytes -= it.byteSize }
        unavailableEntries[key] = Unit
        while (unavailableEntries.size > maxUnavailableEntries) {
            val oldest = unavailableEntries.keys.firstOrNull() ?: return
            unavailableEntries.remove(oldest)
        }
    }

    @Synchronized
    fun clear() {
        readyEntries.clear()
        unavailableEntries.clear()
        totalBytes = 0L
    }

    private fun evictOverflow() {
        while (readyEntries.size > maxEntries || totalBytes > maxBytes) {
            val oldest = readyEntries.entries.firstOrNull() ?: return
            totalBytes -= oldest.value.byteSize
            readyEntries.remove(oldest.key)
        }
    }
}

/**
 * 窗口级串行共享公式渲染器：
 * - 懒创建并复用至多 1 个 [KaTeXOffscreenDriver]；
 * - 合并同 key 并发请求，避免重复排版；
 * - 驱动在忙碌或空闲态发生渲染进程退出时统一通过 `onInvalidated` 清空并按需重建；
 * - 仅缓存明确语法/策略失败，暂态抓图空白、引擎未就绪与进程退出均不污染跨窗口缓存。
 */
internal class QueuedMathFormulaRenderer(
    private val cache: MarkdownMathBitmapCache,
    private val driverFactory: (onInvalidated: (didCrash: Boolean) -> Unit) -> KaTeXOffscreenDriver?,
    private val timeoutMs: Long = DEFAULT_MATH_RENDER_TIMEOUT_MS,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    diskCache: MathFormulaDiskCache? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    persistScope: CoroutineScope? = null,
    private val driverDispatcher: CoroutineDispatcher? = null,
) : MathFormulaRenderer {

    private class PendingEntry(
        val request: MathRenderRequest,
        val started: CompletableDeferred<Unit> = CompletableDeferred(),
        val result: CompletableDeferred<MathRenderOutcome> = CompletableDeferred(),
        var waiters: Int = 0,
        var cancelDriver: (() -> Unit)? = null,
    )

    private val diskBridge: MathDiskCacheBridge? =
        diskCache?.let { MathDiskCacheBridge(it, ioDispatcher, persistScope) }
    private val lock = Any()
    private val queue = ArrayDeque<MarkdownMathRenderKey>()
    private val entries = LinkedHashMap<MarkdownMathRenderKey, PendingEntry>()
    private var activeEntry: PendingEntry? = null
    private var driver: KaTeXOffscreenDriver? = null
    private var driverGeneration = 0L
    private var driverUnavailable = false
    private var consecutiveCrashes = 0
    private var crashCooldownUntilMs = 0L
    private var disposed = false

    override fun cached(key: MarkdownMathRenderKey): MathRenderOutcome? = cache.get(key)

    override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? =
        (cache.get(key) as? MathRenderOutcome.Ready)?.size ?: diskBridge?.cachedDisplaySize(key)

    override val sizeIndexRevision: StateFlow<Int>? get() = diskBridge?.sizeIndexRevision

    override val supportsDiskRestore: Boolean get() = diskBridge != null

    override suspend fun restorePersisted(key: MarkdownMathRenderKey): MathRenderOutcome.Ready? {
        (cache.get(key) as? MathRenderOutcome.Ready)?.let { return it }
        val persisted = diskBridge?.readDedup(key) ?: return null
        cache.putReady(key, persisted.bitmap, persisted.displaySize)
        return MathRenderOutcome.Ready(persisted.bitmap, persisted.displaySize)
    }

    override suspend fun render(request: MathRenderRequest): MathRenderOutcome {
        cache.get(request.key)?.let { return it }
        restorePersisted(request.key)?.let { return it }
        return renderViaDriver(request)
    }

    override suspend fun renderAfterDiskMiss(request: MathRenderRequest): MathRenderOutcome {
        cache.get(request.key)?.let { return it }
        return renderViaDriver(request)
    }

    private suspend fun renderViaDriver(request: MathRenderRequest): MathRenderOutcome {
        val dispatcher = driverDispatcher
        return if (dispatcher != null) {
            withContext(dispatcher) { renderViaDriverInContext(request) }
        } else {
            renderViaDriverInContext(request)
        }
    }

    private suspend fun renderViaDriverInContext(request: MathRenderRequest): MathRenderOutcome {
        val entry = enqueueOrJoin(request) ?: return MathRenderOutcome.Unavailable
        return try {
            entry.started.await()
            val outcome = withTimeoutOrNull(timeoutMs) { entry.result.await() }
            if (outcome != null) {
                outcome
            } else {
                handleTimeout(entry)
                MathRenderOutcome.Unavailable
            }
        } finally {
            releaseWaiter(entry)
        }
    }

    fun dispose() {
        val driverToDispose: KaTeXOffscreenDriver?
        val toComplete: List<PendingEntry>
        synchronized(lock) {
            if (disposed) return
            disposed = true
            activeEntry?.cancelDriver?.invoke()
            activeEntry = null
            toComplete = entries.values.toList()
            entries.clear()
            queue.clear()
            driverToDispose = driver
            driver = null
        }
        toComplete.forEach { entry ->
            entry.started.complete(Unit)
            entry.result.complete(MathRenderOutcome.Unavailable)
        }
        disposeDriverSafely(driverToDispose, "DRIVER_DISPOSE_FAILED")
        diskBridge?.closeIfOwned()
    }

    private fun enqueueOrJoin(request: MathRenderRequest): PendingEntry? {
        var shouldStart = false
        val entry: PendingEntry
        synchronized(lock) {
            if (disposed || driverUnavailable || isInCrashCooldownLocked(clockMs())) return null
            val existing = entries[request.key]
            if (existing != null) {
                existing.waiters++
                return existing
            }
            entry = PendingEntry(request = request, waiters = 1)
            entries[request.key] = entry
            queue.addLast(request.key)
            shouldStart = activeEntry == null
        }
        if (shouldStart) pumpNext()
        return entry
    }

    private fun pumpNext() {
        val next = pollNextEntry() ?: return
        val activeDriver = ensureDriver()
        if (activeDriver == null) {
            failAllAsDriverUnavailable(next)
            return
        }
        next.started.complete(Unit)
        val cancel = invokeDriverRender(activeDriver, next)
        if (cancel == null) {
            completeActive(next, MathRenderOutcome.Unavailable)
            return
        }
        attachCancelOrAbort(next, cancel)
    }

    private fun invokeDriverRender(
        activeDriver: KaTeXOffscreenDriver,
        entry: PendingEntry,
    ): (() -> Unit)? = guardDriverAction("DRIVER_RENDER_FAILED", fallback = null) {
        activeDriver.render(
            request = entry.request,
            onSuccess = { bitmap, size ->
                synchronized(lock) { consecutiveCrashes = 0 }
                cache.putReady(entry.request.key, bitmap, size)
                diskBridge?.persistAsync(entry.request.key, bitmap, size)
                completeActive(entry, MathRenderOutcome.Ready(bitmap, size))
            },
            onFailure = { permanent ->
                if (permanent) cache.putUnavailable(entry.request.key)
                completeActive(entry, MathRenderOutcome.Unavailable)
            },
        )
    }

    private fun attachCancelOrAbort(entry: PendingEntry, cancel: () -> Unit) {
        val cancelledBeforeAssign = synchronized(lock) {
            when {
                entry.result.isCompleted -> false
                activeEntry === entry && entry.waiters > 0 && !disposed -> {
                    entry.cancelDriver = cancel
                    false
                }
                else -> true
            }
        }
        if (cancelledBeforeAssign) cancel()
    }

    /**
     * 统一处理渲染进程在忙碌态或空闲态退出：
     * - 系统低内存回收（`didCrash == false`）只释放旧驱动并按需重建，不计入崩溃熔断；
     * - 真实崩溃（`didCrash == true`）连续达到上限后进入短暂冷却避免死循环，冷却结束后自动恢复。
     */
    private fun handleDriverInvalidated(generation: Long, didCrash: Boolean) {
        var invalidatedDriver: KaTeXOffscreenDriver? = null
        var interruptedEntry: PendingEntry? = null
        var cooldownAborted: List<PendingEntry> = emptyList()
        var shouldPump = false
        synchronized(lock) {
            if (disposed || driverGeneration != generation) return
            invalidatedDriver = driver
            driver = null
            interruptedEntry = activeEntry
            if (interruptedEntry != null) {
                interruptedEntry!!.cancelDriver = null
                activeEntry = null
                entries.remove(interruptedEntry!!.request.key)
                if (didCrash && ++consecutiveCrashes >= MAX_CONSECUTIVE_RENDER_PROCESS_CRASHES) {
                    crashCooldownUntilMs = clockMs() + RENDER_PROCESS_CRASH_COOLDOWN_MS
                    cooldownAborted = drainPendingLocked()
                } else {
                    shouldPump = !disposed
                }
            }
        }
        disposeDriverSafely(invalidatedDriver, "INVALIDATED_DRIVER_DISPOSE_FAILED")
        interruptedEntry?.result?.complete(MathRenderOutcome.Unavailable)
        cooldownAborted.forEach { entry ->
            entry.started.complete(Unit)
            entry.result.complete(MathRenderOutcome.Unavailable)
        }
        if (shouldPump) pumpNext()
    }

    private fun isInCrashCooldownLocked(nowMs: Long): Boolean {
        if (crashCooldownUntilMs <= 0L) return false
        if (nowMs < crashCooldownUntilMs) return true
        crashCooldownUntilMs = 0L
        consecutiveCrashes = 0
        return false
    }

    private fun drainPendingLocked(): List<PendingEntry> {
        val pending = entries.values.toList()
        entries.clear()
        queue.clear()
        return pending
    }

    private fun pollNextEntry(): PendingEntry? = synchronized(lock) {
        if (disposed || activeEntry != null) return null
        while (queue.isNotEmpty()) {
            val nextKey = queue.removeFirst()
            val candidate = entries[nextKey] ?: continue
            if (candidate.waiters <= 0) {
                entries.remove(nextKey)
                continue
            }
            activeEntry = candidate
            return candidate
        }
        null
    }

    private fun ensureDriver(): KaTeXOffscreenDriver? {
        val generation = synchronized(lock) {
            if (disposed || driverUnavailable || isInCrashCooldownLocked(clockMs())) return null
            driver?.let { return it }
            ++driverGeneration
        }
        val created = guardDriverAction("DRIVER_FACTORY_FAILED", fallback = null) {
            driverFactory { didCrash -> handleDriverInvalidated(generation, didCrash) }
        }
        var shouldDisposeEarly = false
        val resolved = synchronized(lock) {
            if (disposed || driverGeneration != generation) {
                shouldDisposeEarly = created != null
                null
            } else if (created == null) {
                driverUnavailable = true
                null
            } else {
                driver = created
                created
            }
        }
        if (shouldDisposeEarly) disposeDriverSafely(created, "DISPOSED_EARLY_DRIVER_CLEANUP_FAILED")
        return resolved
    }

    private fun disposeDriverSafely(target: KaTeXOffscreenDriver?, event: String) {
        if (target == null) return
        guardDriverAction(event, fallback = Unit) { target.dispose() }
    }

    private inline fun <T> guardDriverAction(event: String, fallback: T, action: () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IllegalStateException) {
        onError(event, failure)
        fallback
    } catch (failure: IllegalArgumentException) {
        onError(event, failure)
        fallback
    } catch (failure: UnsupportedOperationException) {
        onError(event, failure)
        fallback
    } catch (failure: SecurityException) {
        onError(event, failure)
        fallback
    }

    private fun failAllAsDriverUnavailable(current: PendingEntry) {
        val pending: List<PendingEntry>
        synchronized(lock) {
            if (activeEntry === current) activeEntry = null
            pending = entries.values.toList()
            entries.clear()
            queue.clear()
        }
        current.started.complete(Unit)
        current.result.complete(MathRenderOutcome.Unavailable)
        pending.forEach { entry ->
            entry.started.complete(Unit)
            entry.result.complete(MathRenderOutcome.Unavailable)
        }
    }

    private fun completeActive(entry: PendingEntry, outcome: MathRenderOutcome) {
        val shouldPump = synchronized(lock) {
            if (activeEntry !== entry) return
            activeEntry = null
            entry.cancelDriver = null
            entries.remove(entry.request.key)
            !disposed
        }
        entry.result.complete(outcome)
        if (shouldPump) pumpNext()
    }

    private fun handleTimeout(entry: PendingEntry) {
        val cancel: (() -> Unit)?
        val shouldPump: Boolean
        synchronized(lock) {
            if (activeEntry !== entry) return
            cancel = entry.cancelDriver
            entry.cancelDriver = null
            activeEntry = null
            entries.remove(entry.request.key)
            shouldPump = !disposed
        }
        cancel?.invoke()
        entry.result.complete(MathRenderOutcome.Unavailable)
        if (shouldPump) pumpNext()
    }

    private fun releaseWaiter(entry: PendingEntry) {
        var cancel: (() -> Unit)? = null
        var shouldPump = false
        synchronized(lock) {
            entry.waiters = (entry.waiters - 1).coerceAtLeast(0)
            if (entry.waiters > 0 || entry.result.isCompleted) return
            if (activeEntry === entry) {
                cancel = entry.cancelDriver
                entry.cancelDriver = null
                activeEntry = null
                entries.remove(entry.request.key)
                shouldPump = !disposed
            } else {
                entries.remove(entry.request.key)
                queue.remove(entry.request.key)
            }
        }
        cancel?.invoke()
        if (shouldPump) pumpNext()
    }
}
