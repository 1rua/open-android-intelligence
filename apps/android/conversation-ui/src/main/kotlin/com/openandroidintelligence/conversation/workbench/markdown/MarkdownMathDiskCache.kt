package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.withLock

private const val MATH_DISK_CACHE_MAGIC = 0x4F4D5448 // "OMTH"
private const val MATH_DISK_CACHE_FORMAT_VERSION = 3
private const val MATH_DISK_CACHE_HEADER_PREFIX_BYTES = 20
private const val MATH_DISK_CACHE_HEADER_BYTES = 24
private const val MATH_DISK_CACHE_SCHEMA_TAG = "katex-0.16.22-v3"
private const val MATH_DISK_CACHE_FILE_EXT = ".omath"
private const val MATH_DISK_CACHE_LOCK_FILE = ".omath.lock"
private const val DEFAULT_MAX_DISK_ENTRIES = 1024
private const val DEFAULT_MAX_DISK_BYTES = 32L * 1024L * 1024L
private const val TOUCH_THROTTLE_MS = 60_000L
private const val STALE_TEMP_FILE_AGE_MS = 5L * 60_000L

/** 磁盘持久层返回的已渲染公式结果（位图 + 精确物理展示尺寸）。 */
internal data class PersistedMathBitmap(
    val bitmap: ImageBitmap,
    val displaySize: IntSize,
)

/** 数学公式磁盘持久缓存边界：供跨会话重载、冷启动与多进程（主进程/数字助手）复用已渲染结果。 */
internal interface MathFormulaDiskCache {
    val sizeIndexRevision: StateFlow<Int>? get() = null
    fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = null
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

private data class ParsedDiskHeader(
    val displaySize: IntSize,
    val payloadLength: Int,
)

/**
 * 基于应用缓存目录的原子磁盘公式缓存：
 * - 构造期与主线程零磁盘 I/O，所有目录解析与读写均由后台 `Dispatchers.IO` 触发；
 * - 单公式单文件（24 字节头 + 无损 PNG，CRC-32 覆盖尺寸头与 PNG 全载荷），临时文件 + 互斥提交，
 *   正常读路径完全无锁；坏文件清理与原子落盘共用跨线程/跨进程目录锁（`ReentrantLock` + `.omath.lock`），
 *   彻底消除并发替换 TOCTOU 与跨进程双上限估算漂移；
 * - 配套 `sizes.idx` 轻量尺寸索引侧文件，消除冷启动/重载首帧高度与换行跳动。
 */
internal class FileMathFormulaDiskCache(
    private val directoryProvider: () -> File,
    private val maxEntries: Int = DEFAULT_MAX_DISK_ENTRIES,
    private val maxBytes: Long = DEFAULT_MAX_DISK_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onError: (String, Throwable) -> Unit = { event, failure ->
        Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    },
) : MathFormulaDiskCache {

    constructor(
        directory: File,
        maxEntries: Int = DEFAULT_MAX_DISK_ENTRIES,
        maxBytes: Long = DEFAULT_MAX_DISK_BYTES,
        clockMs: () -> Long = { System.currentTimeMillis() },
        onError: (String, Throwable) -> Unit = { event, failure ->
            Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
        },
    ) : this({ directory }, maxEntries, maxBytes, clockMs, onError)

    private val tempSeq = AtomicLong(0L)
    private val clearEpoch = AtomicLong(0L)
    private val sizeIndex = MathDiskSizeIndex(onError)

    override val sizeIndexRevision: StateFlow<Int> get() = sizeIndex.revision

    override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? =
        sizeIndex.get(mathDiskCacheKeyHash(key))

    /** 后台预加载轻量 `sizes.idx` 尺寸索引，供冷启动首帧精确占位。 */
    fun preloadSizeIndex() {
        guardDiskIo("DISK_CACHE_PRELOAD_INDEX_FAILED", fallback = Unit) {
            sizeIndex.loadFromDisk(directoryProvider(), ::withDirectoryMutationLock)
        }
    }

    override fun read(key: MarkdownMathRenderKey): PersistedMathBitmap? {
        val hash = mathDiskCacheKeyHash(key)
        return guardDiskIo("DISK_CACHE_READ_FAILED", fallback = null) {
            val dir = directoryProvider()
            val file = File(dir, "$hash$MATH_DISK_CACHE_FILE_EXT")
            readWithLockedCorruptCleanup(dir, file, hash)
        }
    }

    override fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
        if (!isValidMathDisplaySize(displaySize)) return
        val epoch = clearEpoch.get()
        val hash = mathDiskCacheKeyHash(key)
        guardDiskIo("DISK_CACHE_WRITE_FAILED", fallback = Unit) {
            val dir = directoryProvider()
            if (!ensureDirectoryReady(dir)) return@guardDiskIo
            val payload = encodePersistedPayload(bitmap, displaySize) ?: return@guardDiskIo
            if (payload.size.toLong() > maxBytes) return@guardDiskIo
            val temp = writeTempDiskFile(dir, hash, tempSeq.incrementAndGet(), payload, clockMs())
            commitTempFileLocked(dir, temp, hash, displaySize, payload.size.toLong(), epoch)
        }
    }

    override fun clear() {
        clearEpoch.incrementAndGet()
        sizeIndex.clearMemory()
        guardDiskIo("DISK_CACHE_CLEAR_FAILED", fallback = Unit) {
            val dir = directoryProvider()
            if (!dir.isDirectory) return@guardDiskIo
            withDirectoryMutationLock(dir) {
                val entries = dir.listFiles()
                if (entries == null) {
                    onError("DISK_CACHE_LIST_FAILED", IOException("Failed to list cache directory: ${dir.name}"))
                } else {
                    entries.forEach { file ->
                        if (file.isFile && (file.name.endsWith(MATH_DISK_CACHE_FILE_EXT) || file.name.endsWith(".tmp"))) {
                            deleteDiskFileIfExists(file, "DISK_CACHE_CLEAR_DELETE_FAILED", onError)
                        }
                    }
                }
                sizeIndex.deleteFileLocked(dir)
            }
        }
    }

    private fun readWithLockedCorruptCleanup(dir: File, file: File, hash: String): PersistedMathBitmap? {
        repeat(2) { attempt ->
            if (!file.isFile) return null
            val beforeId = captureDiskFileIdentity(file, onError)
            val parsed = decodePersistedFile(file)
            if (parsed != null) {
                sizeIndex.put(hash, parsed.displaySize)
                touchIfStale(file)
                return parsed
            }
            val replaced = cleanupCorruptUnderLock(dir, file, beforeId)
            if (replaced && attempt == 0) return@repeat
            return null
        }
        return null
    }

    private fun cleanupCorruptUnderLock(dir: File, file: File, beforeId: DiskFileIdentity?): Boolean {
        if (!dir.isDirectory) return false
        return withDirectoryMutationLock(dir) {
            if (!file.isFile) return@withDirectoryMutationLock false
            val lockedId = captureDiskFileIdentity(file, onError) ?: return@withDirectoryMutationLock false
            if (beforeId == null || beforeId != lockedId) {
                // 读前缺失文件身份或另一线程/进程已在等锁期间换入新文件：严禁误删，交由调用方重试解码一次。
                return@withDirectoryMutationLock true
            }
            deleteDiskFileIfExists(file, "DISK_CACHE_CORRUPT_DELETE_FAILED", onError)
            false
        }
    }

    private fun commitTempFileLocked(
        dir: File,
        temp: File,
        hash: String,
        displaySize: IntSize,
        payloadBytes: Long,
        epoch: Long,
    ) {
        var committed = false
        try {
            withDirectoryMutationLock(dir) {
                val targetName = "$hash$MATH_DISK_CACHE_FILE_EXT"
                var activeHashes: MutableSet<String>? = null
                committed = commitPreparedTempFile(
                    temp = temp,
                    target = File(dir, targetName),
                    renameEvent = "DISK_CACHE_RENAME_FAILED",
                    tempDeleteEvent = "DISK_CACHE_TEMP_DELETE_FAILED",
                    onError = onError,
                ) {
                    if (clearEpoch.get() != epoch) return@commitPreparedTempFile false
                    // 先在锁内腾出条数与字节双上限再原子发布，确保任意时刻进程退出都不会留下超额条目。
                    activeHashes = pruneForIncomingLocked(dir, targetName, payloadBytes)
                    activeHashes != null
                }
                if (committed) {
                    sizeIndex.put(hash, displaySize)
                    sizeIndex.saveLocked(dir, activeHashes!!.apply { add(hash) })
                }
            }
        } finally {
            if (!committed) deleteDiskFileIfExists(temp, "DISK_CACHE_TEMP_DELETE_FAILED", onError)
        }
    }

    private fun ensureDirectoryReady(dir: File): Boolean {
        if (dir.isDirectory || dir.mkdirs() || dir.isDirectory) return true
        onError("DISK_CACHE_MKDIR_FAILED", IOException("Cannot create cache directory: ${dir.name}"))
        return false
    }

    private fun decodePersistedFile(file: File): PersistedMathBitmap? {
        val length = file.length()
        if (length <= MATH_DISK_CACHE_HEADER_BYTES || length > maxBytes) return null
        val bytes = file.readBytes()
        val header = parseAndVerifyPayload(bytes) ?: return null
        val decoded = BitmapFactory.decodeByteArray(bytes, MATH_DISK_CACHE_HEADER_BYTES, header.payloadLength)
            ?: return null
        if (decoded.width <= 0 || decoded.height <= 0) {
            decoded.recycle()
            return null
        }
        return PersistedMathBitmap(decoded.asImageBitmap(), header.displaySize)
    }

    private fun parseAndVerifyPayload(bytes: ByteArray): ParsedDiskHeader? {
        if (bytes.size <= MATH_DISK_CACHE_HEADER_BYTES) return null
        val input = DataInputStream(bytes.inputStream(0, MATH_DISK_CACHE_HEADER_BYTES))
        val magic = input.readInt()
        val version = input.readInt()
        val displayWidth = input.readInt()
        val displayHeight = input.readInt()
        val payloadLength = input.readInt()
        val expectedCrc = input.readInt()
        if (magic != MATH_DISK_CACHE_MAGIC || version != MATH_DISK_CACHE_FORMAT_VERSION) return null
        val size = IntSize(displayWidth, displayHeight)
        if (!isValidMathDisplaySize(size)) return null
        if (payloadLength <= 0 || bytes.size != MATH_DISK_CACHE_HEADER_BYTES + payloadLength) return null
        val actualCrc = computeCombinedCrc32(bytes, 0, MATH_DISK_CACHE_HEADER_PREFIX_BYTES, bytes, MATH_DISK_CACHE_HEADER_BYTES, payloadLength)
        if (actualCrc != expectedCrc) return null
        return ParsedDiskHeader(size, payloadLength)
    }

    private fun encodePersistedPayload(bitmap: ImageBitmap, displaySize: IntSize): ByteArray? {
        val androidBitmap = bitmap.asAndroidBitmap()
        if (androidBitmap.isRecycled || androidBitmap.width <= 0 || androidBitmap.height <= 0) {
            onError("DISK_CACHE_PNG_ENCODE_FAILED", IOException("Bitmap is recycled or empty"))
            return null
        }
        val pngOut = ByteArrayOutputStream(4096)
        if (!androidBitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)) {
            onError("DISK_CACHE_PNG_ENCODE_FAILED", IOException("Bitmap PNG compress returned false"))
            return null
        }
        val pngBytes = pngOut.toByteArray()
        if (pngBytes.isEmpty()) {
            onError("DISK_CACHE_PNG_ENCODE_FAILED", IOException("Bitmap PNG compress produced empty payload"))
            return null
        }
        val prefixOut = ByteArrayOutputStream(MATH_DISK_CACHE_HEADER_PREFIX_BYTES)
        DataOutputStream(prefixOut).apply {
            writeInt(MATH_DISK_CACHE_MAGIC)
            writeInt(MATH_DISK_CACHE_FORMAT_VERSION)
            writeInt(displaySize.width)
            writeInt(displaySize.height)
            writeInt(pngBytes.size)
            flush()
        }
        val prefixBytes = prefixOut.toByteArray()
        val crc32 = computeCombinedCrc32(prefixBytes, 0, prefixBytes.size, pngBytes, 0, pngBytes.size)
        val out = ByteArrayOutputStream(MATH_DISK_CACHE_HEADER_BYTES + pngBytes.size)
        out.write(prefixBytes)
        DataOutputStream(out).apply {
            writeInt(crc32)
            flush()
        }
        out.write(pngBytes)
        return out.toByteArray()
    }

    private fun computeCombinedCrc32(
        headerBytes: ByteArray,
        headerOffset: Int,
        headerLength: Int,
        bodyBytes: ByteArray,
        bodyOffset: Int,
        bodyLength: Int,
    ): Int {
        val crc = CRC32()
        crc.update(headerBytes, headerOffset, headerLength)
        crc.update(bodyBytes, bodyOffset, bodyLength)
        return crc.value.toInt()
    }

    private fun touchIfStale(file: File) {
        val now = clockMs()
        if (now - file.lastModified() >= TOUCH_THROTTLE_MS) {
            file.setLastModified(now)
        }
    }

    private fun fitsIncomingQuota(otherCount: Int, otherBytes: Long, incomingBytes: Long): Boolean =
        otherCount + 1 <= maxEntries && otherBytes + incomingBytes <= maxBytes

    private fun evictFileLocked(candidate: File): Long {
        val size = candidate.length()
        if (candidate.delete() || !candidate.exists()) return size
        onError("DISK_CACHE_EVICT_DELETE_FAILED", IOException("Failed to evict cache file: ${candidate.name}"))
        return -1L
    }

    private fun pruneForIncomingLocked(dir: File, targetName: String, incomingBytes: Long): MutableSet<String>? {
        if (maxEntries <= 0 || incomingBytes > maxBytes) return null
        val files = scanAndCleanTemps(dir, clockMs()) ?: return null
        val others = files.filter { it.name != targetName }
        var otherCount = others.size
        var otherBytes = others.sumOf { it.length() }
        val remaining = others.mapTo(HashSet(others.size + 1)) { it.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT) }
        for (candidate in others.sortedBy { it.lastModified() }) {
            if (fitsIncomingQuota(otherCount, otherBytes, incomingBytes)) break
            val freed = evictFileLocked(candidate)
            if (freed >= 0L) {
                remaining.remove(candidate.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT))
                otherCount--
                otherBytes -= freed
            }
        }
        if (!fitsIncomingQuota(otherCount, otherBytes, incomingBytes)) {
            onError("DISK_CACHE_QUOTA_ENFORCE_FAILED", IOException("Unable to enforce disk cache quota"))
            return null
        }
        return remaining
    }

    private fun scanAndCleanTemps(dir: File, now: Long): List<File>? {
        val entries = dir.listFiles()
        if (entries == null) {
            onError("DISK_CACHE_LIST_FAILED", IOException("Failed to list cache directory: ${dir.name}"))
            return null
        }
        val persisted = ArrayList<File>(entries.size)
        for (file in entries) {
            if (!file.isFile) continue
            if (file.name.endsWith(MATH_DISK_CACHE_FILE_EXT)) {
                persisted.add(file)
            } else if (file.name.endsWith(".tmp") && now - file.lastModified() > STALE_TEMP_FILE_AGE_MS) {
                deleteDiskFileIfExists(file, "DISK_CACHE_STALE_TEMP_DELETE_FAILED", onError)
            }
        }
        return persisted
    }

    private fun <T> withDirectoryMutationLock(dir: File, action: () -> T): T {
        val key = try {
            dir.canonicalPath
        } catch (failure: IOException) {
            onError("DISK_CACHE_CANONICAL_PATH_FAILED", failure)
            dir.absolutePath
        }
        val jvmLock = directoryLocks.computeIfAbsent(key) { ReentrantLock() }
        return jvmLock.withLock {
            val lockFile = File(dir, MATH_DISK_CACHE_LOCK_FILE)
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use { action() }
            }
        }
    }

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

    private companion object {
        val directoryLocks = ConcurrentHashMap<String, ReentrantLock>()
    }
}

/**
 * 磁盘缓存读写并发协调器：
 * - 合并同 key 并发磁盘读取，单个调用方取消不影响其他等待者；
 * - 通过 `job.invokeOnCompletion` 与 `closeIfOwned` 及时完结等待句柄，避免作用域取消导致挂起；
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
    private var closed = false

    val sizeIndexRevision: StateFlow<Int>? get() = diskCache.sizeIndexRevision

    fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = diskCache.cachedDisplaySize(key)

    suspend fun readDedup(key: MarkdownMathRenderKey): PersistedMathBitmap? =
        obtainOrStartRead(key).await()

    fun persistAsync(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
        if (synchronized(lock) { closed }) return
        scope.launch(ioDispatcher) {
            diskCache.write(key, bitmap, displaySize)
        }
    }

    fun closeIfOwned() {
        val pending = synchronized(lock) {
            closed = true
            inFlightReads.values.toList().also { inFlightReads.clear() }
        }
        pending.forEach { it.complete(null) }
        if (ownsScope) scope.cancel()
    }

    private fun obtainOrStartRead(key: MarkdownMathRenderKey): CompletableDeferred<PersistedMathBitmap?> {
        var shouldLaunch = false
        val deferred = synchronized(lock) {
            if (closed) return CompletableDeferred<PersistedMathBitmap?>().apply { complete(null) }
            inFlightReads[key] ?: CompletableDeferred<PersistedMathBitmap?>().also { created ->
                inFlightReads[key] = created
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            val job = scope.launch(ioDispatcher) {
                deferred.complete(diskCache.read(key))
            }
            job.invokeOnCompletion {
                synchronized(lock) { inFlightReads.remove(key, deferred) }
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        return deferred
    }
}
