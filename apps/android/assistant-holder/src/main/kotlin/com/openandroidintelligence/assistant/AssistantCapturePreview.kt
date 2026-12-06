package com.openandroidintelligence.assistant

import android.graphics.Bitmap
import com.openandroidintelligence.conversation.workbench.MAX_IMAGE_PREVIEW_DECODE_BYTES
import java.io.ByteArrayOutputStream

/** 拍照位图交给桥接前先保留预览，导入回执会把它绑定到实际草稿 ID。 */
internal fun encodeCapturePreview(
    source: Bitmap,
    maxEdge: Int = CAPTURE_PREVIEW_MAX_EDGE,
    quality: Int = CAPTURE_PREVIEW_QUALITY,
): ByteArray? = encodeLocalThumbnail(source, maxEdge, quality, Bitmap.CompressFormat.JPEG)

/** 大圈选的缩略图保留透明区域，附件原件独立以 PNG 发送。 */
internal fun encodeLargeSelectionPreview(source: Bitmap): ByteArray? =
    encodeLocalThumbnail(source, CAPTURE_PREVIEW_MAX_EDGE, CAPTURE_PREVIEW_QUALITY, Bitmap.CompressFormat.WEBP_LOSSY)

private fun encodeLocalThumbnail(
    source: Bitmap,
    maxEdge: Int,
    quality: Int,
    format: Bitmap.CompressFormat,
): ByteArray? {
    if (source.isRecycled || maxEdge <= 0) return null
    var bitmap = source
    try {
        bitmap = scalePreview(source, maxEdge)
        while (true) {
            val bytes = bitmap.encodePreview(format, quality) ?: return null
            if (bytes.size <= MAX_IMAGE_PREVIEW_DECODE_BYTES) return bytes
            bytes.fill(0)
            val edge = maxOf(bitmap.width, bitmap.height) * 3 / 4
            if (edge == 0) return null
            val smaller = scalePreview(bitmap, edge)
            if (bitmap !== source) bitmap.recycle()
            bitmap = smaller
        }
    } catch (failure: IllegalArgumentException) {
        AssistantDiagnostics.screenshot("thumbnail-encode-failed", failure.javaClass.simpleName)
        return null
    } finally {
        if (bitmap !== source) bitmap.recycle()
    }
}

private fun Bitmap.encodePreview(format: Bitmap.CompressFormat, quality: Int): ByteArray? =
    ByteArrayOutputStream().use { output ->
        if (compress(format, quality, output)) output.toByteArray() else null
    }

private fun scalePreview(bitmap: Bitmap, maxEdge: Int): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= maxEdge) return bitmap
    val ratio = maxEdge.toFloat() / longest
    return Bitmap.createScaledBitmap(
        bitmap,
        (bitmap.width * ratio).toInt().coerceAtLeast(1),
        (bitmap.height * ratio).toInt().coerceAtLeast(1),
        true,
    )
}

/** 拍照预览在本进程的临时键；主进程回传权威附件 ID 后由此改挂。 */
internal const val CAPTURE_PREVIEW_KEY = "assistant-capture-preview"

/** 拍照预览的 JPEG 质量与最长边。 */
internal const val CAPTURE_PREVIEW_QUALITY = 85
internal const val CAPTURE_PREVIEW_MAX_EDGE = 720
