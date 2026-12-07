package com.openandroidintelligence.conversation.workbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.CRC32

internal const val MATH_DISK_CACHE_MAGIC = 0x4F4D5448 // "OMTH"
internal const val MATH_DISK_CACHE_FORMAT_VERSION = 3
internal const val MATH_DISK_CACHE_HEADER_PREFIX_BYTES = 20
internal const val MATH_DISK_CACHE_HEADER_BYTES = 24
private const val MATH_DISK_CACHE_SCHEMA_TAG = "katex-0.16.22-v3"

internal data class ParsedDiskHeader(
    val displaySize: IntSize,
    val payloadLength: Int,
)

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

/** 仅读取 `.omath` 文件前 24 字节头，供 `sizes.idx` 缺项时微秒级补查物理展示尺寸。 */
internal fun readMathEntryHeaderDisplaySize(file: File, maxBytes: Long): IntSize? {
    if (!file.isFile) return null
    val fileLength = file.length()
    if (fileLength !in (MATH_DISK_CACHE_HEADER_BYTES + 1L)..maxBytes) return null
    val headerBytes = readExactHeaderBytes(file) ?: return null
    val input = DataInputStream(headerBytes.inputStream())
    val magic = input.readInt()
    val version = input.readInt()
    val size = IntSize(input.readInt(), input.readInt())
    val payloadLength = input.readInt()
    val validHeader = magic == MATH_DISK_CACHE_MAGIC && version == MATH_DISK_CACHE_FORMAT_VERSION
    val validPayload = payloadLength > 0 && fileLength == MATH_DISK_CACHE_HEADER_BYTES.toLong() + payloadLength.toLong()
    return if (validHeader && validPayload && isValidMathDisplaySize(size)) size else null
}

private fun readExactHeaderBytes(file: File): ByteArray? {
    val headerBytes = ByteArray(MATH_DISK_CACHE_HEADER_BYTES)
    file.inputStream().use { stream ->
        var offset = 0
        while (offset < headerBytes.size) {
            val read = stream.read(headerBytes, offset, headerBytes.size - offset)
            if (read <= 0) return null
            offset += read
        }
    }
    return headerBytes
}

/** 读取并校验 `.omath` 完整文件（24 字节头 + 头载联合 CRC-32 + 无损 PNG）。 */
internal fun decodePersistedMathFile(file: File, maxBytes: Long): PersistedMathBitmap? {
    val length = file.length()
    if (length <= MATH_DISK_CACHE_HEADER_BYTES || length > maxBytes) return null
    val bytes = file.readBytes()
    val header = parseAndVerifyMathPayload(bytes) ?: return null
    val decoded = BitmapFactory.decodeByteArray(bytes, MATH_DISK_CACHE_HEADER_BYTES, header.payloadLength)
        ?: return null
    if (decoded.width <= 0 || decoded.height <= 0) {
        decoded.recycle()
        return null
    }
    return PersistedMathBitmap(decoded.asImageBitmap(), header.displaySize)
}

/** 编码单个已渲染公式为 24 字节头 + 无损 PNG 字节载荷，失败时通过 [onError] 显式上报。 */
internal fun encodePersistedMathPayload(
    bitmap: ImageBitmap,
    displaySize: IntSize,
    onError: (String, Throwable) -> Unit,
): ByteArray? {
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
    val prefixBytes = encodeHeaderPrefix(displaySize, pngBytes.size)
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

private fun encodeHeaderPrefix(displaySize: IntSize, pngSize: Int): ByteArray {
    val prefixOut = ByteArrayOutputStream(MATH_DISK_CACHE_HEADER_PREFIX_BYTES)
    DataOutputStream(prefixOut).apply {
        writeInt(MATH_DISK_CACHE_MAGIC)
        writeInt(MATH_DISK_CACHE_FORMAT_VERSION)
        writeInt(displaySize.width)
        writeInt(displaySize.height)
        writeInt(pngSize)
        flush()
    }
    return prefixOut.toByteArray()
}

private fun parseAndVerifyMathPayload(bytes: ByteArray): ParsedDiskHeader? {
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
    val actualCrc = computeCombinedCrc32(
        bytes, 0, MATH_DISK_CACHE_HEADER_PREFIX_BYTES, bytes, MATH_DISK_CACHE_HEADER_BYTES, payloadLength,
    )
    if (actualCrc != expectedCrc) return null
    return ParsedDiskHeader(size, payloadLength)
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
