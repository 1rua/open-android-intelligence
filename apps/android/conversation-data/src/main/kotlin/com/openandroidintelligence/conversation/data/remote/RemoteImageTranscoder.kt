package com.openandroidintelligence.conversation.data.remote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.sqrt

/** 选图和恢复历史附件共用同一份校验。返回实际文件字节和对应的媒体类型。 */
fun prepareSelectedImage(open: () -> InputStream): Pair<ByteArray, String> =
    prepareRemoteImage(RemoteImageLimits(), open).let { it.bytes to it.mediaType }

internal class PreparedImage(val bytes: ByteArray, val mediaType: String, val original: Boolean)

internal fun prepareRemoteImage(
    limits: RemoteImageLimits, open: () -> InputStream,
): PreparedImage {
    if (!limits.supportsImages) throw IOException("IMAGE_ATTACHMENT_UNSUPPORTED")
    if (limits.maxImageDimension == 0 || limits.maxImagePixels == 0) throw IOException("IMAGE_DIMENSIONS_INVALID")
    val maxBytes = minOf(limits.maxImageBytes.toLong(), limits.maxMessageImageBytes).toInt()
    if (maxBytes <= 0) throw IOException("IMAGE_TOO_LARGE")
    val header = imageHeader(open)
    limits.readOriginal(open, header, maxBytes)?.let { return PreparedImage(it, header.mediaType, original = true) }
    val (bytes, type) = limits.transcode(open, header, maxBytes)
    return PreparedImage(bytes, type, original = false)
}

private fun RemoteImageLimits.readOriginal(
    open: () -> InputStream, header: RemoteImageHeader, maxBytes: Int,
): ByteArray? {
    if (header.mediaType !in mediaTypes || !fits(header.width, header.height)) return null
    val bytes = open().use { it.readWithin(maxBytes) } ?: return null
    if (imageHeader { bytes.inputStream() } != header) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    header.requireImageData(bytes)
    return bytes
}

private fun RemoteImageLimits.fits(width: Int, height: Int): Boolean =
    maxOf(width, height) <= maxImageDimension && width.toLong() * height <= maxImagePixels

/** 读取到首个超限字节即停止，避免将大文件整个载入内存。 */
private fun InputStream.readWithin(maxBytes: Int): ByteArray? {
    val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
        if (count == -1) return output.toByteArray()
        if (output.size() + count > maxBytes) return null
        output.write(buffer, 0, count)
    }
}

private fun RemoteImageLimits.transcode(
    open: () -> InputStream, header: RemoteImageHeader, maxBytes: Int,
): Pair<ByteArray, String> {
    val formats = listOf("image/webp", "image/jpeg", "image/png").filter { it in mediaTypes }
    if (formats.isEmpty()) throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(header) }
    var bitmap = open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("IMAGE_FORMAT_UNSUPPORTED")
    try {
        if (!fits(bitmap.width, bitmap.height)) bitmap = bitmap.shrink(scaleFor(bitmap.width, bitmap.height))
        while (true) {
            bitmap.encodeImage(formats, maxBytes)?.let { return it }
            if (maxOf(bitmap.width, bitmap.height) == 1) throw IOException("IMAGE_TOO_LARGE")
            bitmap = bitmap.shrink(0.75)
        }
    } finally {
        bitmap.recycle()
    }
}

/** 先限制解码内存，再按实际解码尺寸等比缩小。 */
private fun RemoteImageLimits.sampleSize(header: RemoteImageHeader): Int {
    val scale = scaleFor(header.width, header.height)
    val safePixels = RemoteImageLimits().maxImagePixels
    var sample = 1
    while (sample < (1 shl 30)) {
        val width = (header.width - 1) / sample + 1
        val height = (header.height - 1) / sample + 1
        // 下一档采样若低于目标分辨率，留给精确缩放，除非这次解码会超出安全像素上限。
        if (width.toLong() * height <= safePixels && scale * sample * 2 > 1) break
        sample *= 2
    }
    return sample
}

private fun RemoteImageLimits.scaleFor(width: Int, height: Int) = minOf(
    minOf(maxImageDimension, maxImagePixels).toDouble() / maxOf(width, height),
    sqrt(maxImagePixels.toDouble() / width / height),
)

private fun Bitmap.shrink(scale: Double): Bitmap {
    val target = Bitmap.createScaledBitmap(
        this, (width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), true,
    )
    if (target !== this) recycle()
    return target
}

private fun Bitmap.encodeImage(formats: List<String>, maxBytes: Int): Pair<ByteArray, String>? {
    for (type in formats) {
        val output = encodeAs(type, maxBytes) ?: continue
        return if (output.size() <= maxBytes) output.toByteArray() to type else null
    }
    throw IOException("IMAGE_FORMAT_UNSUPPORTED")
}

private fun Bitmap.encodeAs(type: String, maxBytes: Int): ByteArrayOutputStream? {
    val format = when (type) {
        "image/png" -> Bitmap.CompressFormat.PNG
        "image/jpeg" -> Bitmap.CompressFormat.JPEG
        else -> webpFormat()
    }
    val output = ByteArrayOutputStream()
    val qualities = if (type == "image/png") listOf(100) else listOf(92, 85, 75, 60, 45)
    for (quality in qualities) {
        output.reset()
        // 编码器拒绝当前格式时尝试下一种允许的格式，丢弃部分输出。
        if (!compress(format, quality, output) || output.size() == 0) return null
        if (output.size() <= maxBytes) break
    }
    return output
}

@Suppress("DEPRECATION")
private fun webpFormat(): Bitmap.CompressFormat =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
