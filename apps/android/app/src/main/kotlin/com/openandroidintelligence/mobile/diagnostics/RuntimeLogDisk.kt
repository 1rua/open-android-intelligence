package com.openandroidintelligence.mobile.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.BasicFileAttributes

// 文件操作由 RuntimeLogStore 在进程锁和文件锁内串行调用。
internal class RuntimeLogDisk(
    private val directory: File,
    private val syncDirectory: (File) -> Unit,
) {
    private val file = directory.resolve("runtime-log-v1.jsonl")
    private val temporary = directory.resolve("runtime-log-v1.tmp")

    fun append(records: List<RuntimeLogRecord>, sync: Boolean) {
        val incoming = records.joinToString(separator = "", transform = RuntimeLogCodec::encode).encodeToByteArray()
        val length = length()
        val overLimit = length + incoming.size > LIMIT_BYTES
        if (overLimit || !hasCompleteTail(length)) {
            replaceTail(read(length), incoming, if (overLimit) ROLL_TARGET_BYTES else LIMIT_BYTES)
            return
        }
        FileOutputStream(file, true).use { output ->
            output.write(incoming)
            if (sync) output.fd.sync()
        }
        if (sync && length == 0) syncDirectory(directory)
    }

    fun clear(onReplaced: () -> Unit) = replace(byteArrayOf(), 0, 0, byteArrayOf(), onReplaced)

    fun read(): ByteArray = read(length())

    fun decodeSnapshot(bytes: ByteArray): RuntimeLogSnapshot {
        val records = mutableListOf<RuntimeLogRecord>()
        var issue: RuntimeLogIssue? = null
        var start = 0
        bytes.forEachIndexed { index, byte ->
            if (byte == NEWLINE) {
                val record = RuntimeLogCodec.decode(bytes, start, index)
                if (record == null) issue = RuntimeLogIssue.PARTIAL_RECORD else records += record
                start = index + 1
            }
        }
        if (start < bytes.size) issue = RuntimeLogIssue.PARTIAL_RECORD
        return RuntimeLogSnapshot(records.toList(), issue)
    }

    // 尚未创建日志文件属于空日志。异常中的本地文件路径不对外提供。
    private fun length(): Int {
        val attributes = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
            .getOrElse { if (it is NoSuchFileException) return 0 else throw it }
        if (!attributes.isRegularFile || attributes.size() > LIMIT_BYTES) throw IOException("RUNTIME_LOG_INVALID_FILE")
        return attributes.size().toInt()
    }

    private fun hasCompleteTail(length: Int): Boolean {
        if (length == 0) return true
        return RandomAccessFile(file, "r").use { input ->
            input.seek(length.toLong() - 1)
            input.read() == NEWLINE.toInt()
        }
    }

    private fun read(length: Int): ByteArray {
        if (length == 0) return byteArrayOf()
        return ByteArray(length).also { bytes -> RandomAccessFile(file, "r").use { it.readFully(bytes) } }
    }

    private fun replaceTail(previous: ByteArray, incoming: ByteArray, targetBytes: Int) {
        val end = previous.lastIndexOf(NEWLINE) + 1
        val budget = targetBytes - incoming.size
        if (budget < 0) throw IOException("RUNTIME_LOG_BATCH_TOO_LARGE")
        val start = recordBoundary(previous, end, (end - budget).coerceAtLeast(0))
        replace(previous, start, end - start, incoming)
    }

    private fun recordBoundary(bytes: ByteArray, end: Int, offset: Int): Int {
        if (offset == 0 || offset == end || bytes[offset - 1] == NEWLINE) return offset
        var start = offset
        while (start < end && bytes[start] != NEWLINE) start++
        return minOf(start + 1, end)
    }

    private fun replace(
        previous: ByteArray, offset: Int, count: Int, incoming: ByteArray, onReplaced: (() -> Unit)? = null,
    ) {
        FileOutputStream(temporary).use { output ->
            output.write(previous, offset, count)
            output.write(incoming)
            output.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        onReplaced?.invoke()
        syncDirectory(directory)
    }

    private companion object {
        const val LIMIT_BYTES = 512 * 1024
        // 裁剪时留少量余量，文件达到上限后仍可连续追加多批。
        const val ROLL_TARGET_BYTES = 448 * 1024
        const val NEWLINE: Byte = 10
    }
}

/** 本地 JVM 使用目录文件描述符同步替换后的目录项。 */
internal fun syncLogDirectoryJvm(directory: File) {
    FileChannel.open(directory.toPath(), READ).use { it.force(true) }
}
