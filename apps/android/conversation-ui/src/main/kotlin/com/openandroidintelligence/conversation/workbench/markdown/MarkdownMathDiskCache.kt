package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val MATH_DISK_CACHE_MAGIC = 0x4F4D5448 // "OMTH"
private const val MATH_DISK_CACHE_FORMAT_VERSION = 1
private const val MATH_DISK_CACHE_HEADER_BYTES = 16
private const val MATH_DISK_CACHE_SCHEMA_TAG = "katex-0.16.22-v1"
private const val MATH_DISK_CACHE_FILE_EXT = ".omath"
private const val MAX_DISK_DISPLAY_WIDTH_PX = 16_384
private const val MAX_DISK_DISPLAY_HEIGHT_PX = 4_096
private const val MAX_SINGLE_DISK_ENTRY_BYTES = 4L * 1024L * 1024L
private const val DEFAULT_MAX_DISK_ENTRIES = 1024
private const val DEFAULT_MAX_DISK_BYTES = 32L * 1024L * 1024L
private const val TOUCH_THROTTLE_MS = 60_000L
private const val STALE_TEMP_FILE_AGE_MS = 5L * 60_000L
private const val PRUNE_CHECK_INTERVAL = 16

/** 磁盘持久层返回的已渲染公式结果（位图 + 精确物理展示尺寸）。 */
internal data class PersistedMathBitmap(
    val bitmap: ImageBitmap,
    val displaySize: IntSize,
)

/** 数学公式磁盘持久缓存边界：供跨会话重载、冷启动与多进程（主进程/数字助手）复用已渲染结果。 */
internal interface MathFormulaDiskCache {
    fun hasKey(key: MarkdownMathRenderKey): Boolean = false
    fun mayContain(key: MarkdownMathRenderKey): Boolean = true
    fun invalidateIndexIfDirectoryChanged(): Boolean = false
    fun warmIndex() = Unit
    fun read(key: MarkdownMathRenderKey): PersistedMathBitmap?
    fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize)
    fun clear()
}

/** 计算稳定且无碰撞的磁盘缓存文件名哈希（含 KaTeX 版本、展示模式、字号、前景色与屏幕密度）。 */
internal fun mathDiskCacheKeyHash(key: MarkdownMathRenderKey): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val payload = buildString(key.latex.length + 64) {
        append(MATH_DISK_CACHE_SCHEMA_TAG).append('\u0000')
        append(key.displayMode).append('\u0000')
        append(key.fontSizePx).append('\u0000')
        append(key.textColorArgb).append('\u0000')
        append(key.densityScalePercent).append('\u0000')
        append(key.latex)
    }
    val bytes = digest.digest(payload.toByteArray(Charsets.UTF_8))
    val chars = CharArray(bytes.size * 2)
    val hex = "0123456789abcdef"
    for (i in bytes.indices) {
        val value = bytes[i].toInt() and 0xFF
        chars[i * 2] = hex[value ushr 4]
        chars[i * 2 + 1] = hex[value and 0x0F]
    }
    return String(chars)
}

/**
 * 基于应用缓存目录的原子磁盘公式缓存：
 * - 单公式单文件（16 字节二进制头 + 无损 PNG），采用临时文件 + `renameTo` 原子提交，
 *   主进程与数字助手 `:assistant` 进程并发读写安全无锁竞争；
 * - 损坏/截断文件自动清理并返回 null，由上层无感重渲；
 * - 超过条数或字节双上限时按最近使用时间（`lastModified`）LRU 淘汰；
 * - `hasKey` 仅查询内存索引，严禁在主线程产生磁盘 I/O。
 */
internal class FileMathFormulaDiskCache(
    private val directory: File,
    private val maxEntries: Int = DEFAULT_MAX_DISK_ENTRIES,
    private val maxBytes: Long = DEFAULT_MAX_DISK_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onError: (String, Throwable) -> Unit = { event, failure ->
        Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    },
) : MathFormulaDiskCache {

    private val knownKeys = ConcurrentHashMap.newKeySet<String>()
    private val indexWarmed = AtomicBoolean(false)
    private val warmingInFlight = AtomicBoolean(false)
    private val tempSeq = AtomicLong(0L)
    private val writesSincePrune = AtomicInteger(0)
    private val clearEpoch = AtomicLong(0L)

    @Volatile
    private var lastScannedDirMtime: Long = 0L

    init {
        if (!directory.exists()) {
            indexWarmed.set(true)
            lastScannedDirMtime = 0L
        }
    }

    override fun hasKey(key: MarkdownMathRenderKey): Boolean =
        knownKeys.contains(mathDiskCacheKeyHash(key))

    override fun mayContain(key: MarkdownMathRenderKey): Boolean =
        knownKeys.contains(mathDiskCacheKeyHash(key)) || !indexWarmed.get()

    override fun invalidateIndexIfDirectoryChanged(): Boolean {
        val currentMtime = if (directory.isDirectory) directory.lastModified() else 0L
        if (currentMtime == lastScannedDirMtime) return false
        indexWarmed.set(false)
        return true
    }

    override fun warmIndex() {
        if (indexWarmed.get() || !warmingInFlight.compareAndSet(false, true)) return
        try {
            guardDiskIo("DISK_CACHE_WARM_INDEX_FAILED", fallback = Unit) {
                val mtimeBefore = if (directory.isDirectory) directory.lastModified() else 0L
                if (directory.isDirectory) scanDirectoryEntries(clockMs())
                lastScannedDirMtime = mtimeBefore
                indexWarmed.set(true)
            }
        } finally {
            warmingInFlight.set(false)
        }
    }

    private fun scanDirectoryEntries(now: Long) {
        directory.listFiles()?.forEach { file ->
            if (file.name.endsWith(MATH_DISK_CACHE_FILE_EXT) && file.isFile) {
                knownKeys.add(file.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT))
            } else if (file.name.endsWith(".tmp") && now - file.lastModified() > STALE_TEMP_FILE_AGE_MS) {
                file.delete()
            }
        }
    }

    override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
        val hash = mathDiskCacheKeyHash(key)
        val file = File(directory, "$hash$MATH_DISK_CACHE_FILE_EXT")
        return guardDiskIo("DISK_CACHE_READ_FAILED", fallback = null) {
            if (!file.isFile) {
                knownKeys.remove(hash)
                return@guardDiskIo null
            }
            val parsed = decodePersistedFile(file)
            if (parsed == null) {
                file.delete()
                knownKeys.remove(hash)
                return@guardDiskIo null
            }
            knownKeys.add(hash)
            touchIfStale(file)
            parsed
        }
    }

    override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
        if (!isValidDisplaySize(displaySize)) return
        val epoch = clearEpoch.get()
        val hash = mathDiskCacheKeyHash(key)
        guardDiskIo("DISK_CACHE_WRITE_FAILED", fallback = Unit) {
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) return@guardDiskIo
            val payload = encodePersistedPayload(bitmap, displaySize) ?: return@guardDiskIo
            if (payload.size.toLong() > minOf(maxBytes, MAX_SINGLE_DISK_ENTRY_BYTES)) return@guardDiskIo
            if (clearEpoch.get() != epoch) return@guardDiskIo
            val target = File(directory, "$hash$MATH_DISK_CACHE_FILE_EXT")
            if (!writeAtomically(target, hash, payload)) return@guardDiskIo
            if (clearEpoch.get() != epoch) {
                target.delete()
                knownKeys.remove(hash)
                return@guardDiskIo
            }
            knownKeys.add(hash)
            lastScannedDirMtime = directory.lastModified()
            maybePruneOverflow()
        }
    }

    override fun clear() {
        clearEpoch.incrementAndGet()
        knownKeys.clear()
        guardDiskIo("DISK_CACHE_CLEAR_FAILED", fallback = Unit) {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(MATH_DISK_CACHE_FILE_EXT) || file.name.endsWith(".tmp"))) {
                    file.delete()
                }
            }
            lastScannedDirMtime = if (directory.isDirectory) directory.lastModified() else 0L
        }
        indexWarmed.set(true)
    }

    private fun decodePersistedFile(file: File): PersistedMathBitmap? {
        val length = file.length()
        if (length <= MATH_DISK_CACHE_HEADER_BYTES || length > MAX_SINGLE_DISK_ENTRY_BYTES) return null
        val bytes = file.readBytes()
        if (bytes.size <= MATH_DISK_CACHE_HEADER_BYTES) return null
        val header = parseHeader(bytes) ?: return null
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            MATH_DISK_CACHE_HEADER_BYTES,
            bytes.size - MATH_DISK_CACHE_HEADER_BYTES,
        ) ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }
        return PersistedMathBitmap(decoded.asImageBitmap(), header)
    }

    private fun parseHeader(bytes: ByteArray): IntSize? {
        val input = DataInputStream(bytes.inputStream(0, MATH_DISK_CACHE_HEADER_BYTES))
        val magic = input.readInt()
        val version = input.readInt()
        val displayWidth = input.readInt()
        val displayHeight = input.readInt()
        if (magic != MATH_DISK_CACHE_MAGIC || version != MATH_DISK_CACHE_FORMAT_VERSION) return null
        val size = IntSize(displayWidth, displayHeight)
        return if (isValidDisplaySize(size)) size else null
    }

    private fun encodePersistedPayload(bitmap: ImageBitmap, displaySize: IntSize): ByteArray? {
        val androidBitmap = bitmap.asAndroidBitmap()
        if (androidBitmap.isRecycled || androidBitmap.width <= 0 || androidBitmap.height <= 0) return null
        val out = ByteArrayOutputStream(4096)
        DataOutputStream(out).apply {
            writeInt(MATH_DISK_CACHE_MAGIC)
            writeInt(MATH_DISK_CACHE_FORMAT_VERSION)
            writeInt(displaySize.width)
            writeInt(displaySize.height)
            flush()
        }
        if (!androidBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return null
        return out.toByteArray()
    }

    private fun writeAtomically(target: File, hash: String, payload: ByteArray): Boolean {
        val temp = File(directory, "$hash.${Process.myPid()}.${tempSeq.incrementAndGet()}.tmp")
        var committed = false
        try {
            temp.outputStream().use { stream ->
                stream.write(payload)
                stream.flush()
            }
            temp.setLastModified(clockMs())
            committed = temp.renameTo(target)
            return committed
        } finally {
            if (!committed && temp.exists()) temp.delete()
        }
    }

    private fun touchIfStale(file: File) {
        val now = clockMs()
        if (now - file.lastModified() >= TOUCH_THROTTLE_MS) {
            file.setLastModified(now)
        }
    }

    private fun maybePruneOverflow() {
        val count = writesSincePrune.incrementAndGet()
        if (knownKeys.size <= maxEntries && count % PRUNE_CHECK_INTERVAL != 0) return
        val files = listPersistedFiles() ?: return
        val totalBytes = files.sumOf { it.length() }
        if (files.size <= maxEntries && totalBytes <= maxBytes) return
        evictOldestFiles(files, files.size, totalBytes)
    }

    private fun listPersistedFiles(): List<File>? =
        directory.listFiles()?.filter { it.isFile && it.name.endsWith(MATH_DISK_CACHE_FILE_EXT) }

    private fun evictOldestFiles(files: List<File>, initialCount: Int, initialBytes: Long) {
        var totalCount = initialCount
        var totalBytes = initialBytes
        for (candidate in files.sortedBy { it.lastModified() }) {
            if (totalCount <= maxEntries && totalBytes <= maxBytes) break
            val size = candidate.length()
            if (candidate.delete()) {
                knownKeys.remove(candidate.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT))
                totalCount--
                totalBytes -= size
            }
        }
    }

    private fun isValidDisplaySize(size: IntSize): Boolean =
        size.width in 1..MAX_DISK_DISPLAY_WIDTH_PX && size.height in 1..MAX_DISK_DISPLAY_HEIGHT_PX

    private inline fun <T> guardDiskIo(event: String, fallback: T, action: () -> T): T = try {
        action()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: IOException) {
        onError(event, failure)
        fallback
    } catch (failure: SecurityException) {
        onError(event, failure)
        fallback
    } catch (failure: IllegalStateException) {
        onError(event, failure)
        fallback
    } catch (failure: IllegalArgumentException) {
        onError(event, failure)
        fallback
    }
}

/**
 * 磁盘缓存读写并发协调器：
 * - 合并同 key 并发磁盘读取，单个调用方取消不影响其他等待者；
 * - 写入放到后台 IO 协程执行，不阻塞渲染队列；窗口销毁时不取消外部共享作用域。
 */
internal class MathDiskCacheBridge(
    private val diskCache: MathFormulaDiskCache,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    externalScope: CoroutineScope? = null,
) {
    private val ownsScope = externalScope == null
    private val scope: CoroutineScope = externalScope ?: CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()
    private val inFlightReads = HashMap<MarkdownMathRenderKey, CompletableDeferred<PersistedMathBitmap?>>()

    fun isPersisted(key: MarkdownMathRenderKey): Boolean = diskCache.hasKey(key)

    suspend fun readDedup(key: MarkdownMathRenderKey): PersistedMathBitmap? {
        if (!diskCache.mayContain(key)) return null
        val deferred = obtainOrStartRead(key)
        return deferred.await()
    }

    fun persistAsync(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
        scope.launch(ioDispatcher) {
            diskCache.write(key, bitmap, displaySize)
        }
    }

    fun closeIfOwned() {
        if (ownsScope) scope.cancel()
    }

    private fun obtainOrStartRead(key: MarkdownMathRenderKey): CompletableDeferred<PersistedMathBitmap?> {
        var shouldLaunch = false
        val deferred = synchronized(lock) {
            inFlightReads[key] ?: CompletableDeferred<PersistedMathBitmap?>().also { created ->
                inFlightReads[key] = created
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            scope.launch(ioDispatcher) {
                var result: PersistedMathBitmap? = null
                try {
                    result = diskCache.read(key)
                } finally {
                    synchronized(lock) { inFlightReads.remove(key, deferred) }
                    deferred.complete(result)
                }
            }
        }
        return deferred
    }
}
