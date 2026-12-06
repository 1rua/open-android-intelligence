package com.openandroidintelligence.mobile.assistant

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentPreviewFrame
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/** 复用系统解码器的方向修正与采样，只把适合状态帧的缩略图交给附件流程。 */
internal object AssistantImageThumbnail {
    private const val MAX_EDGE = 512

    fun fromScreen(bytes: ByteArray): ByteArray? = encode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))

    fun forPickedFile(resolver: ContentResolver, uri: Uri, selection: LocalAttachmentSelection): ByteArray? {
        if (!selection.mediaType.startsWith("image/", ignoreCase = true)) return null
        val existing = selection.previewBytes?.takeIf { it.isNotEmpty() }
        if (existing != null && existing.size in 1..AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) return existing
        return if (existing == null) encode(ImageDecoder.createSource(resolver, uri)) else fromScreen(existing)
    }

    private fun encode(source: ImageDecoder.Source): ByteArray? {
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
