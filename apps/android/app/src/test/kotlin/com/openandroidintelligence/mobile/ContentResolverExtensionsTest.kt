package com.openandroidintelligence.mobile

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.openandroidintelligence.conversation.data.remote.*
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.remote.RemoteLocalIds
import com.openandroidintelligence.gateway.remote.rpc.*
import com.openandroidintelligence.gateway.schema.*
import com.openandroidintelligence.mobile.util.ContentResolverExtensions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.BaseCursor

private fun e2eObj(vararg fields: Pair<String, Any?>) = Json.of(linkedMapOf(*fields)) as JsonValue.JObject

internal class E2EAttachmentRecovery(var records: List<RecoveredAttachmentDraft> = emptyList()) : AttachmentDraftRecoveryStore {
    override fun load() = records
    override fun save(records: List<RecoveredAttachmentDraft>) { this.records = records }
}

internal class E2EAttachmentStaging(val files: MutableMap<String, ByteArray> = mutableMapOf()) : LocalAttachmentStagingStore {
    override fun stage(selection: LocalAttachmentSelection, onBytesStaged: (Long) -> Unit, isCancelled: () -> Boolean): StagedAttachmentContent {
        val bytes = selection.contentSource.openStream().use { it.readBytes() }
        val id = "staged_${files.size + 1}"
        files[id] = bytes
        return StagedAttachmentContent(id, bytes.size.toLong(), "hash_${files.size}")
    }
    override fun openStream(stagedId: String) = ByteArrayInputStream(files[stagedId] ?: error("FILE_NOT_FOUND: $stagedId"))
    override fun delete(stagedId: String) { files.remove(stagedId) }
    override fun cleanupExpired(nowMillis: Long, maxAgeMillis: Long) = Unit
    override fun cleanup() = Unit
}

internal class E2ERpcChannel(
    override val capabilities: Set<String> = emptySet(),
    private val imageLimits: JsonValue? = null,
) : RemoteRpcChannel {
    override val scope = RemoteRpcConnectionScope("https://remote.example", "account", "host", "client", "connection", 1)
    override val events = emptyFlow<RemoteRpcEvent>()
    val calls = mutableListOf<String>()
    override suspend fun invoke(method: String, params: JsonValue.JObject, requestId: String, timeoutMs: Long): JsonValue {
        calls += method
        check(method == "harness.remote.call" && JsonFields.string(params, "endpoint") == "session/projections")
        return e2eObj("values" to if (imageLimits == null) e2eObj() else e2eObj("imageLimits" to imageLimits))
    }
    override suspend fun close() = Unit
}

/** 真实 Android 解码器与图片暂存、提交入口之间的边界。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ContentResolverExtensionsTest {
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )

    private fun register(filename: String, bytes: ByteArray): Uri {
        val uri = Uri.parse("content://picker/$filename")
        val shadow = shadowOf(resolver)
        shadow.registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        shadow.setCursor(uri, object : BaseCursor() {
            override fun moveToFirst() = true
            override fun getColumnIndex(columnName: String) = if (columnName == OpenableColumns.DISPLAY_NAME) 0 else -1
            override fun getString(columnIndex: Int) = filename
            override fun close() = Unit
        })
        return uri
    }

    private suspend fun CoroutineScope.prompt(carrier: RemoteSessionCarrier, selection: LocalAttachmentSelection): JsonValue.JObject {
        val coordinator = RemoteAttachmentCoordinator(carrier, this, E2EAttachmentStaging(), E2EAttachmentRecovery())
        val draft = coordinator.prepare(selection)
        coordinator.observe(draft.id.value).first { it.state == AttachmentState.VERIFIED }
        return coordinator.promptContent(RemoteLocalIds.encode("session"), draft.id.value).single() as JsonValue.JObject
    }

    private fun harness(maxBytes: Int, types: List<String>): HarnessSessionCarrier {
        val limits = e2eObj(
            "maxImageBytes" to maxBytes, "maxImagesPerMessage" to 2, "maxMessageImageBytes" to 2048,
            "maxImagePixels" to 100, "maxImageDimension" to 12, "mediaTypes" to types,
        )
        return HarnessSessionCarrier(E2ERpcChannel(setOf("harness.remote.v3"), limits))
    }

    @Test
    fun `PNG 颜色类型非法时即使块校验码正确也在选图时拒绝`() {
        val invalid = changedPng(25, 1)
        assertNull(BitmapFactory.decodeByteArray(invalid, 0, invalid.size))
        assertUnsupportedPng(invalid)
    }

    @Test
    fun `PNG 位深组合压缩过滤交错字段和压缩内容都要合法`() {
        for ((index, value) in listOf(24 to 4, 26 to 1, 27 to 1, 28 to 2, 41 to 0)) {
            assertUnsupportedPng(changedPng(index, value))
        }
    }

    private fun changedPng(index: Int, value: Int) = png.copyOf().apply {
        this[index] = value.toByte()
        val offset = if (index < 29) 8 else 33
        val data = ByteBuffer.wrap(this)
        val size = data.getInt(offset) + 4
        val crc = CRC32().apply { update(data.array(), offset + 4, size) }
        data.putInt(offset + 4 + size, crc.value.toInt())
    }

    private fun assertUnsupportedPng(bytes: ByteArray) {
        val uri = register("corrupt.png", bytes)
        val error = assertThrows(IOException::class.java) { ContentResolverExtensions.resolveAttachment(resolver, uri) }
        assertEquals("IMAGE_FORMAT_UNSUPPORTED", error.message)
    }

    @Test
    fun `合法大尺寸 PNG 通过选图并原样进入发送载荷`() = runTest {
        val image = Bitmap.createBitmap(4096, 1024, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        } finally {
            image.recycle()
        }
        val original = output.toByteArray()
        val selected = ContentResolverExtensions.resolveAttachment(resolver, register("large.png", original))
        assertArrayEquals(original, selected.contentSource.openStream().use { it.readBytes() })
        val carrier = CodexSessionCarrier(E2ERpcChannel(setOf("codex.appserver.v1")))
        val block = backgroundScope.prompt(carrier, selected)
        assertArrayEquals(original, Base64.getDecoder().decode(JsonFields.string(block, "data")))
    }

    @Test
    fun `超限照片按 EXIF 方向旋转或镜像后发送并保持四角像素方向`() = runTest {
        // 从左上到右下按行读取四角，原图依次为红、绿、蓝、白。
        val corners = mapOf(6 to "BRWG", 8 to "GWRB", 3 to "WBGR", 2 to "GRWB",
            4 to "BWRG", 5 to "RBGW", 7 to "WGBR", 1 to "RGBW")
        for ((orientation, expected) in corners) {
            val uri = register("photo-$orientation.jpg", orientedPhoto(orientation))
            val selection = ContentResolverExtensions.resolveAttachment(resolver, uri)
            val block = backgroundScope.prompt(harness(1024, listOf("image/png")), selection)
            val bytes = Base64.getDecoder().decode(JsonFields.string(block, "data"))
            val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            try {
                assertEquals(if (orientation >= 5) 6 to 12 else 12 to 6, image.width to image.height)
                assertEquals(expected, image.corners())
            } finally {
                image.recycle()
            }
        }
    }

    private fun orientedPhoto(orientation: Int): ByteArray {
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)
        val pixels = IntArray(96 * 48) { colors[it / (96 * 24) * 2 + it % 96 / 48] }
        val bitmap = Bitmap.createBitmap(pixels, 96, 48, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, output))
        } finally {
            bitmap.recycle()
        }
        // 在 JPEG 起始标记后插入仅含方向标签的标准大端 EXIF 段。
        val exif = byteArrayOf(-1, -31, 0, 34) + "Exif".toByteArray() + byteArrayOf(
            0, 0, 77, 77, 0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0,
        )
        val jpeg = output.toByteArray()
        return jpeg.copyOf(2) + exif + jpeg.copyOfRange(2, jpeg.size)
    }

    private fun Bitmap.corners(): String = listOf(
        getPixel(0, 0), getPixel(width - 1, 0), getPixel(0, height - 1), getPixel(width - 1, height - 1),
    ).joinToString("") { color ->
        when {
            Color.red(color) > 200 && Color.blue(color) > 200 -> "W"
            Color.red(color) > 200 -> "R"
            Color.green(color) > 200 -> "G"
            Color.blue(color) > 200 -> "B"
            else -> "?"
        }
    }

    @Test
    fun `DSH按宿主允许的格式和尺寸转码且不放行超限产物`() = runTest {
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        val selection = ContentResolverExtensions.resolveAttachment(resolver, register("photo.png", output.toByteArray()))
        val block = backgroundScope.prompt(harness(1024, listOf("image/jpeg")), selection)
        val bytes = Base64.getDecoder().decode(JsonFields.string(block, "data"))
        assertTrue(bytes.size in 1..1024)
        assertEquals("image/jpeg", JsonFields.string(block, "mediaType"))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertTrue(bounds.outWidth in 1..12 && bounds.outHeight in 1..12)
        assertTrue(bounds.outWidth * bounds.outHeight <= 100)
        val failure = try {
            backgroundScope.prompt(harness(1, listOf("image/jpeg", "image/webp")), selection)
            error("不得放行超过一字节的图片")
        } catch (error: RemoteSessionException) {
            error
        }
        assertEquals("IMAGE_TOO_LARGE", failure.code)
    }

    @Test
    fun `无法解码的HEIC和AVIF不能原样冒充其它支持的格式`() {
        for (name in listOf("bad.heic", "bad.avif")) {
            val uri = register(name, "bad-image".toByteArray())
            val error = assertThrows(IOException::class.java) {
                ContentResolverExtensions.resolveAttachment(resolver, uri)
            }
            assertEquals("IMAGE_FORMAT_UNSUPPORTED", error.message)
        }
    }

    @Test
    fun `支持的WebP与GIF直发且以字节修正错误后缀`() {
        val inputs = mapOf(
            "image/webp" to "UklGRiQAAABXRUJQVlA4IBgAAAAwAQCdASoBAAEAAUAmJaQAA3AA/vz0AAA=",
            "image/gif" to "R0lGODdhAQABAIEAAP///wAAAAAAAAAAACwAAAAAAQABAAAIBAABBAQAOw==",
        )
        for ((mediaType, encoded) in inputs) {
            val original = Base64.getDecoder().decode(encoded)
            val selected = ContentResolverExtensions.resolveAttachment(resolver, register("image.png", original))
            assertEquals(mediaType, selected.mediaType)
            assertArrayEquals(original, selected.contentSource.openStream().use { it.readBytes() })
        }
    }

    @Test
    fun `可解码的BMP必须转成真实的合规图片`() {
        val bmp = Base64.getDecoder().decode("Qk06AAAAAAAAADYAAAAoAAAAAQAAAAEAAAABABgAAAAAAAQAAADEDgAAxA4AAAAAAAAAAAAA////AA==")
        val selected = ContentResolverExtensions.resolveAttachment(resolver, register("photo.bmp", bmp))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        selected.contentSource.openStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        assertEquals("image/webp", selected.mediaType)
        assertEquals(selected.mediaType, bounds.outMimeType)
        assertEquals(1, bounds.outWidth)
        assertEquals(1, bounds.outHeight)
    }

    @Test
    fun `同一张十二兆图片只在发送给ACP时转码`() = runTest {
        val bytes = png.copyOf(12 * 1024 * 1024)
        val selection = ContentResolverExtensions.resolveAttachment(resolver, register("original.png", bytes))
        val channel = E2ERpcChannel(setOf("harness.remote.v3", "agent.acp.v1", "agent.acp.hermes.v1", "codex.appserver.v1"))
        assertEquals("image/png", selection.mediaType)
        val acp = backgroundScope.prompt(AcpSessionCarrier(channel, "hermes"), selection)
        val encoded = Base64.getDecoder().decode(JsonFields.string(acp, "data"))
        assertTrue(encoded.size in 1..8 * 1024 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        assertEquals("image/webp", bounds.outMimeType)
        assertEquals(bounds.outMimeType, JsonFields.string(acp, "mimeType"))
        for (carrier in listOf(CodexSessionCarrier(channel), HarnessSessionCarrier(channel))) {
            val block = backgroundScope.prompt(carrier, selection)
            assertEquals("image/png", JsonFields.string(block, "mediaType"))
            assertArrayEquals(bytes, Base64.getDecoder().decode(JsonFields.string(block, "data")))
        }
    }
}
