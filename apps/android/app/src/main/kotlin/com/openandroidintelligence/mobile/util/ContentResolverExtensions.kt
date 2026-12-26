package com.openandroidintelligence.mobile.util

import android.content.ContentResolver
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Size
import com.openandroidintelligence.conversation.data.remote.prepareSelectedImage
import com.openandroidintelligence.conversation.ports.AttachmentContentSource
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

object ContentResolverExtensions {
    private const val PREVIEW_MAX_BYTES = 256 * 1024
    private const val PREVIEW_MAX_DIMENSION = 512
    /** 文件保持可重复打开，图片选取时校验并保留符合本地限制的原始字节。 */
    fun resolveAttachment(contentResolver: ContentResolver, uri: Uri): LocalAttachmentSelection {
        var filename = "attachment_${System.currentTimeMillis()}"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex != -1) cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let { filename = it }
            }
        }

        val rawType = runCatching { contentResolver.getType(uri) }.getOrNull()?.takeIf { it.isNotBlank() }
        val originalMediaType = resolveMediaType(rawType, filename)
        val isImage = originalMediaType.startsWith("image/", ignoreCase = true)
        val previewBytes = if (isImage) {
            runCatching { loadBoundedPreview(contentResolver, uri) }.getOrNull()
        } else {
            null
        }
        val image = if (isImage) compressImageUri(contentResolver, uri) else null
        return LocalAttachmentSelection(
            filename = filename,
            mediaType = image?.second ?: originalMediaType,
            contentSource = AttachmentContentSource {
                image?.first?.let(::ByteArrayInputStream) ?: openAttachment(contentResolver, uri)
            },
            previewBytes = previewBytes,
        )
    }

    private fun openAttachment(contentResolver: ContentResolver, uri: Uri) = try {
        contentResolver.openInputStream(uri) ?: throw IOException("ATTACHMENT_READ_FAILED")
    } catch (cause: SecurityException) {
        throw IOException("ATTACHMENT_READ_FAILED", cause)
    } catch (cause: java.io.FileNotFoundException) {
        throw IOException("ATTACHMENT_READ_FAILED", cause)
    }

    fun compressImageUri(contentResolver: ContentResolver, uri: Uri): Pair<ByteArray, String> =
        prepareSelectedImage { openAttachment(contentResolver, uri) }

    private fun loadBoundedPreview(contentResolver: ContentResolver, uri: Uri): ByteArray? {
        val initial = contentResolver.loadThumbnail(
            uri,
            Size(PREVIEW_MAX_DIMENSION, PREVIEW_MAX_DIMENSION),
            null,
        )
        var bitmap = initial
        try {
            repeat(6) {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 72, output)) return null
                val bytes = output.toByteArray()
                if (bytes.size <= PREVIEW_MAX_BYTES) return bytes
                val width = (bitmap.width * 3 / 4).coerceAtLeast(64)
                val height = (bitmap.height * 3 / 4).coerceAtLeast(64)
                if (width == bitmap.width && height == bitmap.height) return null
                val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
                if (bitmap !== initial) bitmap.recycle()
                bitmap = scaled
            }
            return null
        } finally {
            if (bitmap !== initial) bitmap.recycle()
            initial.recycle()
        }
    }

    private val typesByExtension = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "avif" to "image/avif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "json" to "application/json",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "zip" to "application/zip",
    )

    internal fun resolveMediaType(providerType: String?, filename: String): String =
        providerType?.takeIf { it.isNotBlank() } ?: typesByExtension[filename.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
}
