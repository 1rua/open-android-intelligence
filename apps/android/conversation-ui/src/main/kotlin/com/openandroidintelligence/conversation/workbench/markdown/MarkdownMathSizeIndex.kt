package com.openandroidintelligence.conversation.workbench

import android.os.Process
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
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

    fun clearMemory() {
        sizes.clear()
    }

    fun loadFromDisk(dir: File, withDirectoryLock: (File, () -> Boolean) -> Boolean) {
        guardSizeIndexIo("DISK_SIZE_INDEX_LOAD_FAILED") {
            val file = File(dir, SIZE_INDEX_FILENAME)
            repeat(2) { attempt ->
                if (!file.isFile) return@guardSizeIndexIo
                val beforeId = captureDiskFileIdentity(file, onError)
                val parsed = decodeEntries(file.readBytes())
                if (parsed != null) {
                    if (mergeLoadedEntries(parsed)) _revision.update { it + 1 }
                    return@guardSizeIndexIo
                }
                val replaced = cleanupCorruptIndexUnderLock(dir, file, beforeId, withDirectoryLock)
                if (replaced && attempt == 0) return@repeat
                return@guardSizeIndexIo
            }
        }
    }

    fun saveLocked(dir: File, activeHashes: Set<String>) {
        guardSizeIndexIo("DISK_SIZE_INDEX_SAVE_FAILED") {
            val target = File(dir, SIZE_INDEX_FILENAME)
            mergeExistingDiskEntriesLocked(target, activeHashes)
            sizes.keys.retainAll(activeHashes)
            val snapshot = sizes.entries.take(MAX_SIZE_INDEX_ENTRIES)
            val payload = encodeEntries(snapshot)
            val temp = writeTempDiskFile(dir, SIZE_INDEX_FILENAME, tempSeq.incrementAndGet(), payload)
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

    private fun mergeLoadedEntries(parsed: Map<String, IntSize>): Boolean {
        var added = false
        for ((hash, size) in parsed) {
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
        withDirectoryLock: (File, () -> Boolean) -> Boolean,
    ): Boolean {
        if (!dir.isDirectory) return false
        return withDirectoryLock(dir) {
            if (!file.isFile) return@withDirectoryLock false
            val lockedId = captureDiskFileIdentity(file, onError) ?: return@withDirectoryLock false
            if (beforeId == null || beforeId != lockedId) return@withDirectoryLock true
            deleteDiskFileIfExists(file, "DISK_SIZE_INDEX_CORRUPT_DELETE_FAILED", onError)
            false
        }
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
): File {
    val temp = File(dir, "$prefix.${Process.myPid()}.$seq.tmp")
    temp.outputStream().use { stream ->
        stream.write(payload)
        stream.flush()
    }
    if (lastModifiedMs != null) temp.setLastModified(lastModifiedMs)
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
