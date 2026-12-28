package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.mobile.util.ContentResolverExtensions
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.BaseCursor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 核对合规图片直发、超限转码、损坏输入拒绝及非图片流的回归。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaCompressionTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    private fun registerTestImage(
        uriString: String,
        width: Int,
        height: Int,
        mimeType: String = "image/png",
    ): Uri {
        val uri = Uri.parse(uriString)
        // 生成真实位图字节流
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        val format = when {
            mimeType.contains("jpeg") || mimeType.contains("jpg") -> Bitmap.CompressFormat.JPEG
            else -> Bitmap.CompressFormat.PNG
        }
        check(bitmap.compress(format, 90, baos))
        val bytes = baos.toByteArray()
        bitmap.recycle()

        return registerBytes(uri, "test_image.${mimeType.substringAfter('/')}", bytes)
    }

    private fun registerBytes(uri: Uri, filename: String, bytes: ByteArray): Uri {
        val shadowResolver = Shadows.shadowOf(context.contentResolver)
        shadowResolver.registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        shadowResolver.setCursor(
            uri,
            object : BaseCursor() {
                override fun moveToFirst() = true
                override fun getColumnIndex(columnName: String) =
                    if (columnName == OpenableColumns.DISPLAY_NAME) 0 else -1
                override fun getString(columnIndex: Int) = filename
                override fun close() = Unit
            },
        )
        return uri
    }

    private fun assertOriginal(width: Int, height: Int, mime: String) {
        val resolver = context.contentResolver
        val uri = registerTestImage("content://test.picker/original", width, height, mime)
        val bytes = resolver.openInputStream(uri)!!.use { it.readBytes() }
        val (sent, mediaType) = ContentResolverExtensions.compressImageUri(resolver, uri)
        assertEquals(mime, mediaType)
        assertArrayEquals(bytes, sent)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(sent, 0, sent.size, bounds)
        assertEquals(width, bounds.outWidth)
        assertEquals(height, bounds.outHeight)
    }

    @Test fun `千万像素照片保留原始JPEG`() = assertOriginal(4000, 3000, "image/jpeg")
    @Test fun `超出旧长边上限的PNG仍保留原文件`() = assertOriginal(2560, 1440, "image/png")
    @Test fun `小图不放大`() = assertOriginal(800, 600, "image/png")
    @Test fun `横向全景图保留原始宽度上限`() = assertOriginal(8192, 100, "image/png")
    @Test fun `纵向全景图保留原始高度上限`() = assertOriginal(100, 8192, "image/png")

    @Test
    fun `空流及损坏的文件不能作为原图发送`() {
        val resolver = context.contentResolver
        for (name in listOf("invalid.jpg", "invalid.png", "empty.gif")) {
            val bytes = if (name == "empty.gif") byteArrayOf() else "NOT_A_VALID_IMAGE".toByteArray()
            val uri = registerBytes(Uri.parse("content://test.picker/$name"), name, bytes)
            val failure = assertThrows(IOException::class.java) { ContentResolverExtensions.resolveAttachment(resolver, uri) }
            assertEquals("IMAGE_FORMAT_UNSUPPORTED", failure.message)
        }
    }

    @Test
    fun `超四千万像素的照片自适应转码后保留高清尺寸`() {
        val uri = registerTestImage("content://test.picker/camera_48mp", 8000, 6000, "image/jpeg")
        val (bytes, mediaType) = ContentResolverExtensions.compressImageUri(context.contentResolver, uri)
        assertEquals("image/webp", mediaType)
        assertTrue(bytes.size in 1..24 * 1024 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals(mediaType, bounds.outMimeType)
        assertTrue(bounds.outWidth in 1921..8192)
        assertTrue(bounds.outWidth.toLong() * bounds.outHeight in 1..40_000_000L)
    }

    @Test
    fun `超出单边上限的窄图保持正尺寸并能重新解码`() {
        val uri = registerTestImage("content://test.picker/wide", 10000, 1)
        val selection = ContentResolverExtensions.resolveAttachment(context.contentResolver, uri)
        assertEquals("image/webp", selection.mediaType)
        val decoded = selection.contentSource.openStream().use { BitmapFactory.decodeStream(it) }!!
        assertEquals(8192, decoded.width)
        assertEquals(1, decoded.height)
        decoded.recycle()
    }

    @Test
    fun `选图保留原始JPEG并允许多次读取`() {
        val resolver = context.contentResolver
        val uri = registerTestImage("content://test.picker/photo_with_preview", 3000, 2000, "image/jpeg")
        val original = resolver.openInputStream(uri)!!.use { it.readBytes() }
        val selection = ContentResolverExtensions.resolveAttachment(resolver, uri)
        assertEquals("image/jpeg", selection.mediaType)
        repeat(2) {
            assertArrayEquals(original, selection.contentSource.openStream().use { it.readBytes() })
        }
    }

    @Test
    fun `文档保持媒体类型和文件内容`() {
        val bytes = "%PDF-1.4\n%fake-pdf".toByteArray()
        val uri = registerBytes(Uri.parse("content://test.picker/report_pdf"), "report.pdf", bytes)
        val selection = ContentResolverExtensions.resolveAttachment(context.contentResolver, uri)
        assertEquals("application/pdf", selection.mediaType)
        assertArrayEquals(bytes, selection.contentSource.openStream().use { it.readBytes() })
    }
}
