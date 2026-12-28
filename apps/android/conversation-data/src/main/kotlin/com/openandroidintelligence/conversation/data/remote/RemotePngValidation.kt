package com.openandroidintelligence.conversation.data.remote

import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

private const val PLTE = 0x504c5445
private const val IDAT = 0x49444154
private const val IEND = 0x49454e44

/** 逐块校验后把连续的 IDAT 喂给同一条解压流，避免拼接压缩数据或分配整张位图。 */
internal fun ByteBuffer.hasPngFrame(): Boolean {
    if (limit() < 33 || !validChecksum(12, 13)) return false
    position(33)
    val pixels = PngPixels(this)
    return try {
        readPngChunks(pixels)
    } catch (failure: DataFormatException) {
        throw IOException("IMAGE_FORMAT_UNSUPPORTED", failure)
    } finally {
        pixels.close()
    }
}

private fun ByteBuffer.validChecksum(offset: Int, length: Int): Boolean {
    val crc = CRC32().apply { update(array(), offset, length + 4) }
    return crc.value.toInt() == getInt(offset + length + 4)
}

private fun ByteBuffer.readPngChunks(pixels: PngPixels): Boolean {
    val chunks = PngChunks(this, pixels)
    while (remaining() >= 12) {
        val length = int
        val tag = int
        if (length !in 0..remaining() - 4 || !validChecksum(position() - 4, length)) return false
        if (tag == IEND) return length == 0 && pixels.complete
        if (!chunks.accept(tag, length)) return false
        position(position() + length + 4)
    }
    return false
}

private class PngChunks(private val data: ByteBuffer, private val pixels: PngPixels) {
    private var palette = false
    private var started = false
    private var ended = false

    fun accept(tag: Int, length: Int): Boolean = when (tag) {
        PLTE -> (!started && !palette && data.validPalette(length)).also { palette = it }
        IDAT -> {
            started = true
            val indexed = data.get(25).toInt() == 3
            !ended && (!indexed || palette) && pixels.accept(data.array(), data.position(), length)
        }
        else -> {
            // 未知关键块不可跳过，附属块也不能把图像压缩流分成两段。
            ended = started
            tag and 0x20000000 != 0
        }
    }
}

private fun ByteBuffer.validPalette(length: Int): Boolean {
    val type = get(25).toInt()
    val colors = if (type == 3) 1 shl get(24).toInt() else 256
    return type != 0 && type != 4 && length in 3..colors * 3 && length % 3 == 0
}

/** 仅保留固定大小的输出窗口，超出预期像素行立即停止解压。 */
private class PngPixels(data: ByteBuffer) {
    private val rows = data.scanlineSizes().iterator()
    private val inflater = Inflater()
    private val buffer = ByteArray(16 * 1024)
    private var remaining = 0

    val complete get() = inflater.finished() && remaining == 0 && !rows.hasNext()

    fun accept(bytes: ByteArray, start: Int, length: Int): Boolean {
        inflater.setInput(bytes, start, length)
        while (!inflater.finished()) {
            val count = inflater.inflate(buffer)
            if (count == 0) return inflater.needsInput() && !inflater.needsDictionary()
            if (!consumeRows(count)) return false
        }
        return inflater.remaining == 0
    }

    private fun consumeRows(count: Int): Boolean {
        var offset = 0
        while (offset < count) {
            if (remaining == 0) {
                if (!rows.hasNext() || buffer[offset].toInt() !in 0..4) return false
                remaining = rows.next()
                offset++
            }
            val consumed = minOf(remaining, count - offset)
            offset += consumed
            remaining -= consumed
        }
        return true
    }

    fun close() = inflater.end()
}

private data class Pass(val x: Int, val y: Int, val dx: Int, val dy: Int)

// PNG 的 Adam7 交错顺序，每一遍的首行和步长都由规范固定。
private val adam7 = listOf(
    Pass(0, 0, 8, 8), Pass(4, 0, 8, 8), Pass(0, 4, 4, 8), Pass(2, 0, 4, 4),
    Pass(0, 2, 2, 4), Pass(1, 0, 2, 2), Pass(0, 1, 1, 2),
)

private fun ByteBuffer.sampleCount() = when (get(25).toInt()) {
    2 -> 3
    4 -> 2
    6 -> 4
    else -> 1
}

private fun ByteBuffer.scanlineSizes(): Sequence<Int> = sequence {
    val width = getInt(16)
    val height = getInt(20)
    val bits = get(24).toInt() * sampleCount()
    val passes = if (get(28).toInt() == 0) listOf(Pass(0, 0, 1, 1)) else adam7
    for (pass in passes) {
        if (pass.x >= width || pass.y >= height) continue
        val columns = (width - 1 - pass.x) / pass.dx + 1
        val stride = (columns * bits + 7) / 8
        for (row in pass.y until height step pass.dy) yield(stride)
    }
}
