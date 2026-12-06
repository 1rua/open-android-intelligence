package com.openandroidintelligence.conversation.assistant

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.Log
import androidx.annotation.WorkerThread
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 助手图片预览的统一编码器。按尺寸采样，并检查压缩后的实际字节数。 */
object AssistantThumbnailEncoder {
    private const val MAX_EDGE = 512

    @WorkerThread
    fun encode(source: ImageDecoder.Source): ByteArray? {
        val bitmap = try {
            ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > MAX_EDGE) {
                    val scale = MAX_EDGE.toFloat() / longest
                    decoder.setTargetSize((scale * info.size.width).toInt().coerceAtLeast(1),
                        (scale * info.size.height).toInt().coerceAtLeast(1))
                }
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } catch (failure: IOException) {
            Log.w("AssistantBridge", "无法解码附件缩略图", failure)
            return null
        } catch (failure: IllegalArgumentException) {
            Log.w("AssistantBridge", "附件缩略图的解码参数无效", failure)
            return null
        } catch (failure: SecurityException) {
            Log.w("AssistantBridge", "附件缩略图缺少读取权限", failure)
            return null
        }
        return try { compress(bitmap) } finally { bitmap.recycle() }
    }

    private fun compress(source: Bitmap): ByteArray? {
        var bitmap = source
        val format = if (source.hasAlpha()) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.JPEG
        try {
            repeat(6) {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(format, 76, output)) return null
                val bytes = output.toByteArray()
                if (bytes.size <= AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) return bytes
                bytes.fill(0)
                val width = (bitmap.width * 3 / 4).coerceAtLeast(1)
                val height = (bitmap.height * 3 / 4).coerceAtLeast(1)
                val next = Bitmap.createScaledBitmap(bitmap, width, height, true)
                if (next === bitmap) return null
                if (bitmap !== source) bitmap.recycle()
                bitmap = next
            }
            return null
        } finally {
            if (bitmap !== source) bitmap.recycle()
        }
    }
}
