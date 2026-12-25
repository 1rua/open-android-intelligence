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
    if (readInt() != 13) invalidDimensions()
    expect("IHDR")
    val header = RemoteImageHeader("image/png", readInt(), readInt())
    skipSegment(9)
    return header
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
