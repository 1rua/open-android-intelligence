package com.openandroidintelligence.conversation.workbench

import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private const val MATH_DISK_CACHE_FILE_EXT = ".omath"
private const val MATH_DISK_CACHE_LOCK_FILE = ".omath.lock"
private const val DEFAULT_MAX_DISK_ENTRIES = 1024
private const val DEFAULT_MAX_DISK_BYTES = 32L * 1024L * 1024L
private const val STALE_TEMP_FILE_AGE_MS = 5L * 60_000L
private const val DEFERRED_CLEANUP_MAX_ATTEMPTS = 20
private const val DEFERRED_CLEANUP_RETRY_DELAY_MS = 100L

/** 磁盘持久层返回的已渲染公式结果（位图 + 精确物理展示尺寸）。 */
internal data class PersistedMathBitmap(
    val bitmap: ImageBitmap,
    val displaySize: IntSize,
)

/** 数学公式磁盘持久缓存边界：供跨会话重载、冷启动与多进程（主进程/数字助手）复用已渲染结果。 */
internal interface MathFormulaDiskCache {
    val sizeIndexRevision: StateFlow<Int>? get() = null
    val sizeIndexReady: StateFlow<Boolean>? get() = null
    fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = null
    fun readDisplaySizeHeader(key: MarkdownMathRenderKey): IntSize? = cachedDisplaySize(key)
    fun read(key: MarkdownMathRenderKey): PersistedMathBitmap?
    fun write(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize)
    fun clear()
}

/**
 * 基于应用缓存目录的原子磁盘公式缓存：
 * - 构造期与主线程零磁盘 I/O，所有目录解析与读写均由后台 `Dispatchers.IO` 触发；
 * - 单公式单文件（24 字节头 + 无损 PNG，CRC-32 覆盖尺寸头与 PNG 全载荷），正常读路径完全无锁；
 * - 坏文件清理优先非阻塞尝试跨进程目录锁，锁被他进程占用时不阻塞读路径而是转后台限时清理；
 * - 写盘在目录锁内先按条数与总字节双上限裁剪再原子发布，并维护跨进程可见的精确访问时间与 `sizes.idx` 尺寸索引。
 */
internal class FileMathFormulaDiskCache(
    private val directoryProvider: () -> File,
    private val maxEntries: Int = DEFAULT_MAX_DISK_ENTRIES,
    private val maxBytes: Long = DEFAULT_MAX_DISK_BYTES,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onError: (String, Throwable) -> Unit = { event, failure ->
        Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
    },
    private val deferredCleanupScope: CoroutineScope? = null,
) : MathFormulaDiskCache {

    constructor(
        directory: File,
        maxEntries: Int = DEFAULT_MAX_DISK_ENTRIES,
        maxBytes: Long = DEFAULT_MAX_DISK_BYTES,
        clockMs: () -> Long = { System.currentTimeMillis() },
        onError: (String, Throwable) -> Unit = { event, failure ->
            Log.w(KATEX_LOG_TAG, "$event:${failure.javaClass.simpleName}")
        },
        deferredCleanupScope: CoroutineScope? = null,
    ) : this({ directory }, maxEntries, maxBytes, clockMs, onError, deferredCleanupScope)

    private val tempSeq = AtomicLong(0L)
    private val clearEpoch = AtomicLong(0L)
    private val sizeIndex = MathDiskSizeIndex(onError)
    private val _sizeIndexReady = MutableStateFlow(false)

    override val sizeIndexRevision: StateFlow<Int> get() = sizeIndex.revision
    override val sizeIndexReady: StateFlow<Boolean> get() = _sizeIndexReady

    override fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? =
        sizeIndex.get(mathDiskCacheKeyHash(key))

    override fun readDisplaySizeHeader(key: MarkdownMathRenderKey): IntSize? {
        val hash = mathDiskCacheKeyHash(key)
        sizeIndex.get(hash)?.let { return it }
        return guardDiskIo("DISK_CACHE_HEADER_READ_FAILED", fallback = null) {
            val file = File(directoryProvider(), "$hash$MATH_DISK_CACHE_FILE_EXT")
            val size = readMathEntryHeaderDisplaySize(file, maxBytes) ?: return@guardDiskIo null
            sizeIndex.putIfMissingAndNotify(hash, size)
            size
        }
    }

    /** 后台预加载轻量 `sizes.idx` 尺寸索引：跳过已无对应 `.omath` 文件的陈旧记录，索引缺项时仅读 24 字节条目头补齐。 */
    fun preloadSizeIndex() {
        try {
            guardDiskIo("DISK_CACHE_PRELOAD_INDEX_FAILED", fallback = Unit) {
                val dir = directoryProvider()
                val liveFiles = listLiveCacheFiles(dir)
                val liveHashes = liveFiles.mapTo(HashSet(liveFiles.size)) { it.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT) }
                sizeIndex.loadFromDisk(dir, liveHashes, ::tryWithDirectoryMutationLock)
                liveFiles.forEach(::backfillSingleEntryHeader)
            }
        } finally {
            _sizeIndexReady.value = true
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
            val payload = encodePersistedMathPayload(bitmap, displaySize, onError) ?: return@guardDiskIo
            if (payload.size.toLong() > maxBytes) return@guardDiskIo
            val temp = writeTempDiskFile(dir, hash, tempSeq.incrementAndGet(), payload, clockMs(), onError)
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

    private fun listLiveCacheFiles(dir: File): List<File> {
        if (!dir.isDirectory) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        return entries.filter { it.isFile && it.name.endsWith(MATH_DISK_CACHE_FILE_EXT) }
    }

    private fun backfillSingleEntryHeader(file: File) {
        val hash = file.name.removeSuffix(MATH_DISK_CACHE_FILE_EXT)
        if (sizeIndex.get(hash) != null) return
        val headerSize = readMathEntryHeaderDisplaySize(file, maxBytes) ?: return
        sizeIndex.putIfMissingAndNotify(hash, headerSize)
    }

    private fun readWithLockedCorruptCleanup(dir: File, file: File, hash: String): PersistedMathBitmap? {
        repeat(2) { attempt ->
            if (!file.isFile) {
                sizeIndex.remove(hash)
                return null
            }
            val beforeId = captureDiskFileIdentity(file, onError)
            val parsed = decodePersistedMathFile(file, maxBytes)
            if (parsed != null) {
                sizeIndex.put(hash, parsed.displaySize)
                touchOnRead(file)
                return parsed
            }
            val replaced = cleanupCorruptUnderLock(dir, file, hash, beforeId)
            if (replaced && attempt == 0) return@repeat
            sizeIndex.remove(hash)
            return null
        }
        sizeIndex.remove(hash)
        return null
    }

    private fun cleanupCorruptUnderLock(dir: File, file: File, hash: String, beforeId: DiskFileIdentity?): Boolean {
        if (!dir.isDirectory) return false
        val lockedResult = tryWithDirectoryMutationLock(dir) {
            cleanupCorruptWhileLocked(dir, file, hash, beforeId)
        }
        if (lockedResult != null) return lockedResult
        // 目录锁正被另一进程/线程占用：不阻塞当前恢复读路径，改为后台限时尝试清理坏文件。
        scheduleDeferredCorruptCleanup(dir, file, hash, beforeId)
        return false
    }

    private fun cleanupCorruptWhileLocked(dir: File, file: File, hash: String, beforeId: DiskFileIdentity?): Boolean {
        if (!file.isFile) return false
        val lockedId = captureDiskFileIdentity(file, onError) ?: return false
        if (beforeId == null || beforeId != lockedId) {
            // 读前缺失文件身份或另一线程/进程已在等锁期间换入新文件：严禁误删，交由调用方重试解码一次。
            return true
        }
        deleteDiskFileIfExists(file, "DISK_CACHE_CORRUPT_DELETE_FAILED", onError)
        if (!file.exists()) {
            sizeIndex.remove(hash)
            sizeIndex.removePersistedEntryLocked(dir, hash)
        }
        return false
    }

    private fun scheduleDeferredCorruptCleanup(dir: File, file: File, hash: String, beforeId: DiskFileIdentity?) {
        val scope = deferredCleanupScope ?: return
        if (beforeId == null) return
        scope.launch(Dispatchers.IO) {
            repeat(DEFERRED_CLEANUP_MAX_ATTEMPTS) {
                delay(DEFERRED_CLEANUP_RETRY_DELAY_MS)
                if (!file.isFile) return@launch
                val handled = guardDiskIo("DISK_CACHE_DEFERRED_CLEANUP_FAILED", fallback = true) {
                    tryWithDirectoryMutationLock(dir) {
                        cleanupCorruptWhileLocked(dir, file, hash, beforeId)
                        true
                    } != null
                }
                if (handled) return@launch
            }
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

    private fun touchOnRead(file: File) {
        val now = clockMs()
        if (now > readFileLastModifiedMs(file, onError)) {
            writeFileLastModifiedMs(file, now, onError)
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
        for (candidate in others.sortedBy { readFileLastModifiedMs(it, onError) }) {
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
            } else if (file.name.endsWith(".tmp") && now - readFileLastModifiedMs(file, onError) > STALE_TEMP_FILE_AGE_MS) {
                deleteDiskFileIfExists(file, "DISK_CACHE_STALE_TEMP_DELETE_FAILED", onError)
            }
        }
        return persisted
    }

    private fun resolveDirectoryLock(dir: File): ReentrantLock {
        val key = try {
            dir.canonicalPath
        } catch (failure: IOException) {
            onError("DISK_CACHE_CANONICAL_PATH_FAILED", failure)
            dir.absolutePath
        }
        return directoryLocks.computeIfAbsent(key) { ReentrantLock() }
    }

    private fun <T> withDirectoryMutationLock(dir: File, action: () -> T): T {
        val jvmLock = resolveDirectoryLock(dir)
        return jvmLock.withLock {
            val lockFile = File(dir, MATH_DISK_CACHE_LOCK_FILE)
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use { action() }
            }
        }
    }

    private fun <T> tryWithDirectoryMutationLock(dir: File, action: () -> T): T? {
        val jvmLock = resolveDirectoryLock(dir)
        if (!jvmLock.tryLock()) return null
        return try {
            val lockFile = File(dir, MATH_DISK_CACHE_LOCK_FILE)
            RandomAccessFile(lockFile, "rw").use { raf ->
                val fileLock = tryAcquireFileLock(raf) ?: return null
                fileLock.use { action() }
            }
        } finally {
            jvmLock.unlock()
        }
    }

    private fun tryAcquireFileLock(raf: RandomAccessFile): FileLock? = try {
        raf.channel.tryLock()
    } catch (failure: OverlappingFileLockException) {
        onError("DISK_CACHE_LOCK_OVERLAP", failure)
        null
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
