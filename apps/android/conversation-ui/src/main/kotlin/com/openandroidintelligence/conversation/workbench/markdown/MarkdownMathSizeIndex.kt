package com.openandroidintelligence.conversation.workbench

import android.os.Process
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

private const val SIZE_INDEX_MAGIC = 0x4F4D535A // "OMSZ"
private const val SIZE_INDEX_VERSION = 1
private const val SIZE_INDEX_FILENAME = "sizes.idx"
private const val HASH_HEX_LENGTH = 64
private const val SIZE_INDEX_ENTRY_BYTES = HASH_HEX_LENGTH + 8
private const val SIZE_INDEX_HEADER_BYTES = 12
private const val SIZE_INDEX_FOOTER_BYTES = 4
private const val MAX_SIZE_INDEX_ENTRIES = 2048

/** 磁盘文件身份快照，用于锁外解码失败后在目录锁下确认目标文件未被并发替换。 */
internal data class DiskFileIdentity(
    val fileKey: Any?,
    val size: Long,
    val lastModifiedMs: Long,
)

/**
 * 轻量级持久化逻辑尺寸索引（`sizes.idx`）：
 * - 在后台 `Dispatchers.IO` 一次性预加载已落盘公式的 `(displayWidth, displayHeight)` 至内存，并通过 [revision] 通知界面重组；
 * - 主线程仅做 O(1) 内存表查表，消除冷启动/会话重载恢复期块级高度与行内换行的跳动；
 * - 全文件受 CRC-32 校验，损坏清理须在跨进程目录锁下比对文件身份，保存时合并磁盘上另一进程的活跃条目。
 */
internal class MathDiskSizeIndex(
    private val onError: (String, Throwable) -> Unit,
) {
    private val sizes = ConcurrentHashMap<String, IntSize>()
    private val tempSeq = AtomicLong(0L)
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision

    fun get(hash: String): IntSize? = sizes[hash]

    fun put(hash: String, size: IntSize) {
        if (isValidMathDisplaySize(size)) sizes[hash] = size
    }

    fun putIfMissingAndNotify(hash: String, size: IntSize): Boolean {
        if (!isValidMathDisplaySize(size)) return false
        val inserted = sizes.putIfAbsent(hash, size) == null
        if (inserted) _revision.update { it + 1 }
        return inserted
    }

    fun remove(hash: String): Boolean {
        val removed = sizes.remove(hash) != null
        if (removed) _revision.update { it + 1 }
        return removed
    }

    fun clearMemory() {
        sizes.clear()
        _revision.update { it + 1 }
    }

    fun loadFromDisk(
        dir: File,
        liveHashes: Set<String>?,
        tryWithDirectoryLock: (File, () -> Boolean) -> Boolean?,
    ) {
        guardSizeIndexIo("DISK_SIZE_INDEX_LOAD_FAILED") {
            val file = File(dir, SIZE_INDEX_FILENAME)
            repeat(2) { attempt ->
                if (!file.isFile) return@guardSizeIndexIo
                val beforeId = captureDiskFileIdentity(file, onError)
                val parsed = decodeEntries(file.readBytes())
                if (parsed != null) {
                    if (mergeLoadedEntries(parsed, liveHashes)) _revision.update { it + 1 }
                    return@guardSizeIndexIo
                }
                val replaced = cleanupCorruptIndexUnderLock(dir, file, beforeId, tryWithDirectoryLock)
                if (replaced && attempt == 0) return@repeat
                return@guardSizeIndexIo
            }
        }
    }

    fun removePersistedEntryLocked(dir: File, hash: String) {
        guardSizeIndexIo("DISK_SIZE_INDEX_REMOVE_FAILED") {
            val target = File(dir, SIZE_INDEX_FILENAME)
            if (!target.isFile) return@guardSizeIndexIo
            val existing = decodeEntries(target.readBytes()) ?: return@guardSizeIndexIo
            if (hash !in existing) return@guardSizeIndexIo
            val updated = HashMap(existing).apply { remove(hash) }
            val payload = encodeEntries(updated.entries.take(MAX_SIZE_INDEX_ENTRIES))
            val temp = writeTempDiskFile(dir, SIZE_INDEX_FILENAME, tempSeq.incrementAndGet(), payload, onError = onError)
            commitPreparedTempFile(
                temp = temp,
                target = target,
                renameEvent = "DISK_SIZE_INDEX_RENAME_FAILED",
                tempDeleteEvent = "DISK_SIZE_INDEX_TEMP_DELETE_FAILED",
                onError = onError,
            )
        }
    }

    fun saveLocked(dir: File, activeHashes: Set<String>) {
        guardSizeIndexIo("DISK_SIZE_INDEX_SAVE_FAILED") {
            val target = File(dir, SIZE_INDEX_FILENAME)
            mergeExistingDiskEntriesLocked(target, activeHashes)
            sizes.keys.retainAll(activeHashes)
            val snapshot = sizes.entries.take(MAX_SIZE_INDEX_ENTRIES)
            val payload = encodeEntries(snapshot)
            val temp = writeTempDiskFile(dir, SIZE_INDEX_FILENAME, tempSeq.incrementAndGet(), payload, onError = onError)
            commitPreparedTempFile(
                temp = temp,
                target = target,
                renameEvent = "DISK_SIZE_INDEX_RENAME_FAILED",
                tempDeleteEvent = "DISK_SIZE_INDEX_TEMP_DELETE_FAILED",
                onError = onError,
            )
        }
    }

    fun deleteFileLocked(dir: File) {
        guardSizeIndexIo("DISK_SIZE_INDEX_DELETE_FAILED") {
            deleteDiskFileIfExists(File(dir, SIZE_INDEX_FILENAME), "DISK_SIZE_INDEX_DELETE_FAILED", onError)
        }
    }

    private fun mergeLoadedEntries(parsed: Map<String, IntSize>, liveHashes: Set<String>?): Boolean {
        var added = false
        for ((hash, size) in parsed) {
            if (liveHashes != null && hash !in liveHashes) continue
            if (sizes.putIfAbsent(hash, size) == null) added = true
        }
        return added
    }

    private fun mergeExistingDiskEntriesLocked(target: File, activeHashes: Set<String>) {
        if (!target.isFile) return
        val existing = decodeEntries(target.readBytes()) ?: return
        // 保留另一进程写入且仍存活于共享缓存目录的条目尺寸，避免本进程整表写回时丢失跨进程索引。
        for ((hash, size) in existing) {
            if (hash in activeHashes) sizes.putIfAbsent(hash, size)
        }
    }

    private fun cleanupCorruptIndexUnderLock(
        dir: File,
        file: File,
        beforeId: DiskFileIdentity?,
        tryWithDirectoryLock: (File, () -> Boolean) -> Boolean?,
    ): Boolean {
        if (!dir.isDirectory) return false
        return tryWithDirectoryLock(dir) {
            if (!file.isFile) return@tryWithDirectoryLock false
            val lockedId = captureDiskFileIdentity(file, onError) ?: return@tryWithDirectoryLock false
            if (beforeId == null || beforeId != lockedId) return@tryWithDirectoryLock true
            deleteDiskFileIfExists(file, "DISK_SIZE_INDEX_CORRUPT_DELETE_FAILED", onError)
            false
        } ?: false
    }

    private fun encodeEntries(entries: List<Map.Entry<String, IntSize>>): ByteArray {
        val valid = entries.filter { it.key.length == HASH_HEX_LENGTH && isValidMathDisplaySize(it.value) }
        val body = ByteArrayOutputStream(SIZE_INDEX_HEADER_BYTES + valid.size * SIZE_INDEX_ENTRY_BYTES + SIZE_INDEX_FOOTER_BYTES)
        DataOutputStream(body).apply {
            writeInt(SIZE_INDEX_MAGIC)
            writeInt(SIZE_INDEX_VERSION)
            writeInt(valid.size)
            for ((hash, size) in valid) {
                write(hash.toByteArray(Charsets.US_ASCII))
                writeInt(size.width)
                writeInt(size.height)
            }
            flush()
        }
        val content = body.toByteArray()
        val crc = CRC32().apply { update(content) }.value.toInt()
        DataOutputStream(body).apply {
            writeInt(crc)
            flush()
        }
        return body.toByteArray()
    }

    private fun decodeEntries(bytes: ByteArray): Map<String, IntSize>? {
        if (bytes.size < SIZE_INDEX_HEADER_BYTES + SIZE_INDEX_FOOTER_BYTES) return null
        val contentLen = bytes.size - SIZE_INDEX_FOOTER_BYTES
        val expectedCrc = DataInputStream(bytes.inputStream(contentLen, SIZE_INDEX_FOOTER_BYTES)).readInt()
        val actualCrc = CRC32().apply { update(bytes, 0, contentLen) }.value.toInt()
        if (actualCrc != expectedCrc) return null
        val input = DataInputStream(bytes.inputStream(0, contentLen))
        if (input.readInt() != SIZE_INDEX_MAGIC || input.readInt() != SIZE_INDEX_VERSION) return null
        val count = input.readInt()
        if (count !in 0..MAX_SIZE_INDEX_ENTRIES) return null
        if (contentLen != SIZE_INDEX_HEADER_BYTES + count * SIZE_INDEX_ENTRY_BYTES) return null
        val result = HashMap<String, IntSize>(count)
        val hashBuf = ByteArray(HASH_HEX_LENGTH)
        repeat(count) {
            input.readFully(hashBuf)
            val width = input.readInt()
            val height = input.readInt()
            val size = IntSize(width, height)
            if (isValidMathDisplaySize(size)) {
                result[String(hashBuf, Charsets.US_ASCII)] = size
            }
        }
        return result
    }

    private inline fun guardSizeIndexIo(event: String, action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            onError(event, failure)
        } catch (failure: SecurityException) {
            onError(event, failure)
        }
    }
}

/**
 * 磁盘缓存读写并发协调器：
 * - 合并同 key 并发磁盘读取，单个调用方取消不影响其他等待者；
 * - 通过 `job.invokeOnCompletion` 与 `closeIfOwned` 关闭态拦截及时完结等待句柄，避免作用域取消或关闭后挂起；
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
    private val inFlightHeaderReads = HashMap<MarkdownMathRenderKey, CompletableDeferred<IntSize?>>()
    private var closed = false

    val sizeIndexRevision: StateFlow<Int>? get() = diskCache.sizeIndexRevision
    val sizeIndexReady: StateFlow<Boolean>? get() = diskCache.sizeIndexReady

    fun cachedDisplaySize(key: MarkdownMathRenderKey): IntSize? = diskCache.cachedDisplaySize(key)

    suspend fun prepareDisplaySize(key: MarkdownMathRenderKey, timeoutMs: Long): IntSize? {
        diskCache.cachedDisplaySize(key)?.let { return it }
        val deferred = obtainOrStartHeaderRead(key)
        // 外层只挂起在可取消的 deferred.await() 上，底层阻塞读头解耦到后台协程，确保严格遵守超时上限。
        return withContext(ioDispatcher) {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        }
    }

    suspend fun awaitSizeIndexReady(timeoutMs: Long): Boolean {
        val flow = diskCache.sizeIndexReady ?: return true
        if (flow.value || synchronized(lock) { closed }) return true
        return withContext(ioDispatcher) {
            withTimeoutOrNull(timeoutMs) { flow.first { it } } ?: false
        }
    }

    suspend fun readDedup(key: MarkdownMathRenderKey): PersistedMathBitmap? =
        obtainOrStartRead(key).await()

    fun persistAsync(key: MarkdownMathRenderKey, bitmap: ImageBitmap, displaySize: IntSize) {
        if (synchronized(lock) { closed }) return
        scope.launch(ioDispatcher) {
            diskCache.write(key, bitmap, displaySize)
        }
    }

    fun closeIfOwned() {
        val pendingReads: List<CompletableDeferred<PersistedMathBitmap?>>
        val pendingHeaders: List<CompletableDeferred<IntSize?>>
        synchronized(lock) {
            closed = true
            pendingReads = inFlightReads.values.toList().also { inFlightReads.clear() }
            pendingHeaders = inFlightHeaderReads.values.toList().also { inFlightHeaderReads.clear() }
        }
        pendingReads.forEach { it.complete(null) }
        pendingHeaders.forEach { it.complete(null) }
        if (ownsScope) scope.cancel()
    }

    private fun obtainOrStartHeaderRead(key: MarkdownMathRenderKey): CompletableDeferred<IntSize?> {
        var shouldLaunch = false
        val deferred = synchronized(lock) {
            if (closed) return CompletableDeferred<IntSize?>().apply { complete(null) }
            inFlightHeaderReads[key] ?: CompletableDeferred<IntSize?>().also { created ->
                inFlightHeaderReads[key] = created
                shouldLaunch = true
            }
        }
        if (shouldLaunch) {
            val job = scope.launch(ioDispatcher) {
                deferred.complete(diskCache.readDisplaySizeHeader(key))
            }
            job.invokeOnCompletion {
                synchronized(lock) { inFlightHeaderReads.remove(key, deferred) }
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }
        return deferred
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

internal fun captureDiskFileIdentity(file: File, onError: (String, Throwable) -> Unit): DiskFileIdentity? = try {
    val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
    DiskFileIdentity(attrs.fileKey(), attrs.size(), attrs.lastModifiedTime().toMillis())
} catch (failure: IOException) {
    if (file.isFile) {
        onError("DISK_CACHE_STAT_FAILED", failure)
        DiskFileIdentity(null, file.length(), file.lastModified())
    } else {
        null
    }
}

internal fun readFileLastModifiedMs(file: File, onError: (String, Throwable) -> Unit): Long = try {
    Files.getLastModifiedTime(file.toPath()).toMillis()
} catch (failure: IOException) {
    if (file.exists()) onError("DISK_CACHE_MTIME_READ_FAILED", failure)
    file.lastModified()
}

internal fun writeFileLastModifiedMs(file: File, timeMs: Long, onError: (String, Throwable) -> Unit) {
    try {
        Files.setLastModifiedTime(file.toPath(), FileTime.fromMillis(timeMs))
    } catch (failure: IOException) {
        if (!file.setLastModified(timeMs)) {
            onError("DISK_CACHE_TOUCH_FAILED", failure)
        }
    }
}

internal fun deleteDiskFileIfExists(file: File, event: String, onError: (String, Throwable) -> Unit) {
    if (file.exists() && !file.delete() && file.exists()) {
        onError(event, IOException("Failed to delete cache file: ${file.name}"))
    }
}

internal fun writeTempDiskFile(
    dir: File,
    prefix: String,
    seq: Long,
    payload: ByteArray,
    lastModifiedMs: Long? = null,
    onError: (String, Throwable) -> Unit,
): File {
    val temp = File(dir, "$prefix.${Process.myPid()}.$seq.tmp")
    temp.outputStream().use { stream ->
        stream.write(payload)
        stream.flush()
    }
    if (lastModifiedMs != null) writeFileLastModifiedMs(temp, lastModifiedMs, onError)
    return temp
}

internal fun commitPreparedTempFile(
    temp: File,
    target: File,
    renameEvent: String,
    tempDeleteEvent: String,
    onError: (String, Throwable) -> Unit,
    prepareCommit: () -> Boolean = { true },
): Boolean {
    var committed = false
    try {
        if (!prepareCommit()) return false
        committed = temp.renameTo(target)
        if (!committed) {
            onError(renameEvent, IOException("Atomic rename failed for ${target.name}"))
        }
        return committed
    } finally {
        if (!committed) deleteDiskFileIfExists(temp, tempDeleteEvent, onError)
    }
}

internal fun isValidMathDisplaySize(size: IntSize): Boolean =
    size.width in 1..MAX_MATH_DISPLAY_WIDTH_PX && size.height in 1..MAX_MATH_DISPLAY_HEIGHT_PX

private const val DEFAULT_MAX_BITMAP_ENTRIES = 256
private const val DEFAULT_MAX_BITMAP_BYTES = 24L * 1024L * 1024L
private const val DEFAULT_MAX_UNAVAILABLE_ENTRIES = 64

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
