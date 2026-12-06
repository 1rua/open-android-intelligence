package com.openandroidintelligence.conversation.assistant

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.ports.HistoricalMediaMetadata
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.state.TimelineEntry
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantHistoricalMediaPreviewsTest {
    @Test
    fun anExistingArchivedPreviewAppearsInTheFirstAssistantFrame() = runBlocking {
        val source = archivedJpeg()
        val original = source.copyOf()
        assertTrue(source.size > AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES)
        val preview = withContext(Dispatchers.IO) {
            AssistantHistoricalMediaPreviews(Archive(source)).preview(THREAD_ID, IMAGE_ID)
        }
        val bytes = requireNotNull(preview)
        assertTrue(bytes.size <= AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES)
        assertArrayEquals(original, source)

        val projected = requireNotNull(firstFrame(bytes))
        assertArrayEquals(bytes, projected)
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(projected, 0, projected.size))
        assertTrue(maxOf(bitmap.width, bitmap.height) <= 512)
        bitmap.recycle()
    }

    @Test
    fun missingAndOversizedArchiveDataRemainAbsent() = runBlocking {
        withContext(Dispatchers.IO) {
            assertNull(AssistantHistoricalMediaPreviews(Archive(null)).preview(THREAD_ID, IMAGE_ID))
            val large = ByteArray(256 * 1024 + 1)
            assertNull(AssistantHistoricalMediaPreviews(Archive(large)).preview(THREAD_ID, IMAGE_ID))
        }
    }

    private fun firstFrame(bytes: ByteArray): ByteArray? {
        val image = TimelineAttachment(IMAGE_ID, "archive.jpg", "image/jpeg", bytes, localState = AttachmentLocalState.SAVED)
        val accepted = TimelineEntry("accepted-message", "user", "", true, 1L, false, null, attachments = listOf(image))
        val state = AssistantStateDto(sessionId = "session", activeThread = THREAD_ID, sessionReady = true)
        val message = requireNotNull(AssistantStateFrames.build("token", state, listOf(accepted), null))
        return try { AssistantAttachmentPreviewFrame.read(message.data, setOf(IMAGE_ID))[IMAGE_ID] }
        finally { message.recycle() }
    }

    private fun archivedJpeg(): ByteArray {
        val random = Random(303)
        val pixels = IntArray(512 * 512) { random.nextInt() or Color.BLACK }
        val bitmap = Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 70, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private class Archive(private val bytes: ByteArray?) : HistoricalMediaPort {
        override fun preview(conversationId: String, attachmentId: String): ByteArray? {
            assertFalse(Looper.getMainLooper().isCurrentThread)
            assertEquals(THREAD_ID, conversationId)
            return preview(attachmentId)
        }

        override fun preview(attachmentId: String): ByteArray? {
            assertEquals(IMAGE_ID, attachmentId)
            return bytes
        }

        override suspend fun metadata(conversationId: String, attachmentId: String) = error("测试仅提供已归档缩略图")
        override suspend fun retain(metadata: HistoricalMediaMetadata) = error("测试仅提供已归档缩略图")
        override fun isRetained(attachmentId: String) = true
        override fun remove(attachmentId: String) = error("测试仅提供已归档缩略图")
    }

    private companion object {
        const val THREAD_ID = "thread"
        const val IMAGE_ID = "archived-image"
    }
}
