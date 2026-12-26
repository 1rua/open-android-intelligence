package com.openandroidintelligence.conversation.data.remote

import android.graphics.BitmapFactory
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

internal data class RemoteImageHeader(val mediaType: String, val width: Int, val height: Int)

private fun invalidDimensions(): Nothing = throw IOException("IMAGE_DIMENSIONS_INVALID")

/** 对齐宿主读取图片内在尺寸的规则。支持直接发送的格式无需分配整张位图。 */
internal fun imageHeader(open: () -> InputStream): RemoteImageHeader {
    val header = try {
        DataInputStream(open().buffered()).use { it.readImageHeader() }
    } catch (failure: EOFException) {
        throw IOException("IMAGE_FORMAT_UNSUPPORTED", failure)
    } ?: decodedHeader(open)
    if (minOf(header.width, header.height) <= 0) invalidDimensions()
    return header
}

private fun DataInputStream.readImageHeader(): RemoteImageHeader? = when (val first = read()) {
    0x89 -> pngHeader()
    0xff -> jpegHeader()
    'G'.code -> gifHeader()
    'R'.code -> webpHeader()
    -1 -> throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    else -> otherImage(first)
}

private fun DataInputStream.otherImage(first: Int): RemoteImageHeader? {
    val bmp = readUnsignedByte() == 'M'.code && first == 'B'.code
    if (bmp) return null
    readUnsignedShort()
    expect("ftyp")
    return null
}

/** HEIC、AVIF 和 BMP 等额外输入由设备的实际解码能力决定。 */
private fun decodedHeader(open: () -> InputStream): RemoteImageHeader {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    val type = bounds.outMimeType ?: throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    return RemoteImageHeader(type, bounds.outWidth, bounds.outHeight)
}

private fun DataInputStream.expect(text: String) {
    for (char in text) if (readUnsignedByte() != char.code) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
}

private fun DataInputStream.pngHeader(): RemoteImageHeader {
    expect("PNG\r\n\u001a\n")
    if (readInt() != 13) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    expect("IHDR")
    val header = RemoteImageHeader("image/png", readInt(), readInt())
    val depth = readUnsignedByte()
    val type = readUnsignedByte()
    val compression = readUnsignedByte()
    val filter = readUnsignedByte()
    val interlace = readUnsignedByte()
    if (!validPngDepth(type, depth) || compression != 0 || filter != 0 || interlace !in 0..1) {
        throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    }
    // 原图直发时统一核对各块的校验码。
    skipSegment(4)
    return header
}

private fun validPngDepth(type: Int, depth: Int): Boolean = when (type) {
    0 -> depth in listOf(1, 2, 4, 8, 16)
    2, 4, 6 -> depth == 8 || depth == 16
    3 -> depth in listOf(1, 2, 4, 8)
    else -> false
}

private fun DataInputStream.little16(): Int = readUnsignedByte() + (readUnsignedByte() shl 8)
private fun DataInputStream.little24(): Int = little16() + (readUnsignedByte() shl 16)

private fun DataInputStream.gifHeader(): RemoteImageHeader {
    expect("IF8")
    if (readUnsignedByte() !in listOf('7'.code, '9'.code)) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    expect("a")
    return RemoteImageHeader("image/gif", little16(), little16())
}

private fun DataInputStream.webpHeader(): RemoteImageHeader {
    expect("IFF")
    readInt()
    expect("WEBPVP8")
    val kind = readUnsignedByte()
    readInt()
    return when (kind) {
        'X'.code -> {
            readInt()
            RemoteImageHeader("image/webp", little24() + 1, little24() + 1)
        }
        ' '.code -> {
            little24()
            expect("\u009d\u0001*")
            RemoteImageHeader("image/webp", little16() and 0x3fff, little16() and 0x3fff)
        }
        'L'.code -> {
            expect("/")
            val bits = Integer.reverseBytes(readInt())
            RemoteImageHeader("image/webp", (bits and 0x3fff) + 1, ((bits ushr 14) and 0x3fff) + 1)
        }
        else -> throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    }
}

/** 跳过相机元数据段，读取第一个有效帧的宽高。 */
private fun DataInputStream.jpegHeader(): RemoteImageHeader {
    if (readUnsignedByte() != 0xd8) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    while (readUnsignedByte() == 0xff) {
        val marker = frameMarker()
        if (marker == 1 || marker in 0xd0..0xd7) continue
        val length = readUnsignedShort()
        if (length < 2) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
        if (marker in 0xc0..0xcf && marker !in listOf(0xc4, 0xc8, 0xcc)) {
            if (length < 8) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
            readUnsignedByte()
            val height = readUnsignedShort()
            val width = readUnsignedShort()
            skipSegment(length - 7)
            return RemoteImageHeader("image/jpeg", width, height)
        }
        skipSegment(length - 2)
    }
    invalidDimensions()
}

private fun DataInputStream.skipSegment(length: Int) {
    if (skipBytes(length) != length) throw EOFException()
}

private fun DataInputStream.frameMarker(): Int {
    var marker = readUnsignedByte()
    while (marker == 0xff) marker = readUnsignedByte()
    if (marker == 0xda || marker == 0xd9) invalidDimensions()
    return marker
}

/** 仅有尺寸头不能证明文件包含图像。检查数据段边界，无需完整解码高清原图。 */
internal fun RemoteImageHeader.requireImageData(bytes: ByteArray) {
    val data = java.nio.ByteBuffer.wrap(bytes)
    val valid = when (mediaType) {
        "image/png" -> data.hasPngFrame()
        "image/webp" -> data.order(java.nio.ByteOrder.LITTLE_ENDIAN).hasWebpFrame()
        "image/gif" -> data.hasGifFrame()
        "image/jpeg" -> bytes.hasJpegScan()
        else -> false
    }
    if (!valid) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
}

private fun java.nio.ByteBuffer.hasWebpFrame(): Boolean {
    if (limit() < 30 || getInt(4) !in 22..limit() - 8) return false
    limit(getInt(4) + 8)
    position(12)
    while (remaining() >= 8) {
        val tag = int
        val length = int
        if (length !in 0..remaining()) return false
        // VP8、VP8L 和 ANMF 分别承载有损、无损和动画数据。
        if (tag == 0x20385056) return length > 10
        if (tag == 0x4c385056) return length > 5
        if (tag == 0x464d4e41) return length > 16
        if (!advance(length + length % 2)) return false
    }
    return false
}

private fun java.nio.ByteBuffer.hasGifFrame(): Boolean {
    if (limit() < 10) return false
    position(10)
    if (!skipGifTable(screen = true)) return false
    while (hasRemaining()) {
        when (get().toInt()) {
            0x21 -> if (!advance(1) || !skipGifBlocks(allowEmpty = true)) return false
            0x2c -> return readGifImage()
            else -> return false
        }
    }
    return false
}

private fun java.nio.ByteBuffer.readGifImage(): Boolean =
    advance(8) && skipGifTable() && advance(1) && skipGifBlocks()

private fun java.nio.ByteBuffer.skipGifTable(screen: Boolean = false): Boolean {
    if (!hasRemaining()) return false
    val flags = get().toInt()
    val tableSize = if (flags and 0x80 != 0) 6 shl (flags and 7) else 0
    return advance(tableSize + if (screen) 2 else 0)
}

private fun java.nio.ByteBuffer.skipGifBlocks(allowEmpty: Boolean = false): Boolean {
    var data = allowEmpty
    while (hasRemaining()) {
        val size = get().toInt() and 255
        if (size == 0) return data
        if (!advance(size)) return false
        data = true
    }
    return false
}

private fun java.nio.ByteBuffer.advance(count: Int): Boolean {
    if (count > remaining()) return false
    position(position() + count)
    return true
}

/** 跳过元数据中的缩略图，验证扫描头长度和首段压缩像素，不能仅靠两个标记认定为有效。 */
private fun ByteArray.hasJpegScan(): Boolean {
    if (size < 2) return false
    val input = java.nio.ByteBuffer.wrap(this)
    input.position(2)
    while (input.remaining() >= 4) {
        if (input.get() != 0xff.toByte()) return false
        val marker = input.nextMarker()
        if (marker == 1 || marker in 0xd0..0xd7) continue
        val length = input.skipJpegSegment(marker) ?: return false
        if (marker == 0xda) return length >= 8 && input.hasScanData()
    }
    return false
}

private fun java.nio.ByteBuffer.skipJpegSegment(marker: Int): Int? {
    if (remaining() < 2 || marker == 0xd9) return null
    val length = short.toInt() and 0xffff
    return length.takeIf { it >= 2 && advance(it - 2) }
}

private fun java.nio.ByteBuffer.nextMarker(): Int {
    while (hasRemaining()) {
        val marker = get().toInt() and 255
        if (marker != 255) return marker
    }
    return -1
}

private fun java.nio.ByteBuffer.hasScanData(): Boolean {
    val firstByte = position()
    while (remaining() > 1) {
        if (get() != 0xff.toByte()) continue
        val markerOffset = position() - 1
        val marker = nextMarker()
        if (marker == 0xd9) return markerOffset > firstByte
        if (markerOffset == firstByte && marker != 0) return false
    }
    return false
}
