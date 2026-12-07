package com.openandroidintelligence.conversation.workbench

import android.os.Process
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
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

/**
 * 轻量级持久化逻辑尺寸索引（`sizes.idx`）：
 * - 在后台 `Dispatchers.IO` 一次性预加载已落盘公式的 `(displayWidth, displayHeight)` 至内存；
 * - 主线程仅做 O(1) 内存表查表，消除冷启动/会话重载恢复期块级高度与行内换行的跳动；
 * - 全文件受 CRC-32 校验，损坏时安全忽略并由后续落盘重建。
 */
internal class MathDiskSizeIndex(
    private val onError: (String, Throwable) -> Unit,
) {
    private val sizes = ConcurrentHashMap<String, IntSize>()
    private val tempSeq = AtomicLong(0L)

    fun get(hash: String): IntSize? = sizes[hash]

    fun put(hash: String, size: IntSize) {
        if (isValidMathDisplaySize(size)) sizes[hash] = size
    }

    fun clearMemory() {
        sizes.clear()
    }

    fun loadFromDisk(dir: File) {
        guardSizeIndexIo("DISK_SIZE_INDEX_LOAD_FAILED") {
            val file = File(dir, SIZE_INDEX_FILENAME)
            if (!file.isFile) return@guardSizeIndexIo
            val bytes = file.readBytes()
            val parsed = decodeEntries(bytes)
            if (parsed == null) {
                file.delete()
                return@guardSizeIndexIo
            }
            sizes.putAll(parsed)
        }
    }

    fun saveLocked(dir: File, activeHashes: Set<String>) {
        sizes.keys.retainAll(activeHashes)
        guardSizeIndexIo("DISK_SIZE_INDEX_SAVE_FAILED") {
            val snapshot = sizes.entries.take(MAX_SIZE_INDEX_ENTRIES)
            val payload = encodeEntries(snapshot)
            val target = File(dir, SIZE_INDEX_FILENAME)
            val temp = File(dir, "$SIZE_INDEX_FILENAME.${Process.myPid()}.${tempSeq.incrementAndGet()}.tmp")
            var committed = false
            try {
                temp.outputStream().use { stream ->
                    stream.write(payload)
                    stream.flush()
                }
                committed = temp.renameTo(target)
                if (!committed) {
                    onError("DISK_SIZE_INDEX_RENAME_FAILED", IOException("Failed to rename size index"))
                }
            } finally {
                if (!committed && temp.exists()) temp.delete()
            }
        }
    }

    fun deleteFileLocked(dir: File) {
        guardSizeIndexIo("DISK_SIZE_INDEX_DELETE_FAILED") {
            val file = File(dir, SIZE_INDEX_FILENAME)
            if (file.exists() && !file.delete() && file.exists()) {
                onError("DISK_SIZE_INDEX_DELETE_FAILED", IOException("Failed to delete size index"))
            }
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

internal fun isValidMathDisplaySize(size: IntSize): Boolean =
    size.width in 1..MAX_MATH_DISPLAY_WIDTH_PX && size.height in 1..MAX_MATH_DISPLAY_HEIGHT_PX
