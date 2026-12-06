package com.openandroidintelligence.conversation.assistant

import android.os.Message
import android.os.Parcel
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.state.TimelineEntry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantAttachmentPreviewFrameTest {
    @Test
    fun composerAndNewestTimelineImagesShareTheMeasuredParcelBudget() {
        val thumbnail = ByteArray(AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) { 42 }
        val drafts = (1..10).map { AssistantAttachmentDto("draft-$it", "same.jpg", "image/jpeg", isImage = true) }
        val state = AssistantStateDto(sessionId = "session", sessionReady = true, attachments = drafts)
        val timelineThumbnail = byteArrayOf(10, 20, 30)
        val entry = timelineImage("remote-image", timelineThumbnail, text = "正文".repeat(18_000))
        val frame = requireNotNull(AssistantStateFrames.build("token", state, listOf(entry), entry.key) { thumbnail })
        val parcel = Parcel.obtain()
        try {
            frame.writeToParcel(parcel, 0)
            assertTrue(parcel.dataSize() <= AssistantStateFrames.MAX_MESSAGE_BYTES)
            parcel.setDataPosition(0)
            val received = Message.CREATOR.createFromParcel(parcel)
            val previews = AssistantAttachmentPreviewFrame.read(received.data, drafts.map { it.draftId }.toSet() + "remote-image")
            drafts.forEach { assertArrayEquals(thumbnail, previews[it.draftId]) }
            assertArrayEquals(timelineThumbnail, previews.getValue("remote-image"))
            received.recycle()
        } finally {
            parcel.recycle()
            frame.recycle()
        }
    }

    @Test
    fun twoFullMessagesKeepTheirSmallThumbnailsInOneFrame() {
        val previews = List(2 * MAX_COMPOSER_ATTACHMENTS) { index ->
            TimelineAttachment("remote-$index", "same.png", "image/png", ByteArray(4_096) { index.toByte() })
        }
        val rows = previews.chunked(MAX_COMPOSER_ATTACHMENTS).mapIndexed { index, images ->
            timelineImage("unused", byteArrayOf()).copy(key = "message-$index", attachments = images)
        }
        val ids = previews.mapTo(mutableSetOf()) { it.draftId }
        val shared = AssistantStateDto(sessionId = "session", sessionReady = true)
        val frame = requireNotNull(AssistantStateFrames.build("token", shared, rows, null))
        try {
            val actual = AssistantAttachmentPreviewFrame.read(frame.data, ids)
            assertEquals(ids, actual.keys)
            previews.forEach { assertArrayEquals(it.previewBytes, actual.getValue(it.draftId)) }
        } finally {
            frame.recycle()
        }
    }

    @Test
    fun imageHistoryOnlyUsesSpaceLeftAfterTheLiveReply() {
        val images = List(2 * MAX_COMPOSER_ATTACHMENTS) { index ->
            TimelineAttachment("remote-$index", "same.png", "image/png", ByteArray(6 * 1024) { 42 })
        }
        val history = images.chunked(MAX_COMPOSER_ATTACHMENTS).mapIndexed { index, attachments ->
            timelineImage("unused", byteArrayOf()).copy(key = "older-$index", attachments = attachments)
        }
        val reply = TimelineEntry("live", "assistant", "答".repeat(180_000), false, 2L, false, null, isStreaming = true)
        val state = AssistantStateDto(sessionId = "session", sessionReady = true)
        val frame = requireNotNull(AssistantStateFrames.build("token", state, history + reply, reply.key))
        try {
            val decoded = requireNotNull(decodeState(requireNotNull(frame.data.getString("state"))))
            assertEquals(reply.text, decoded.timeline.single { it.id == reply.key }.text)
            val previews = AssistantAttachmentPreviewFrame.read(frame.data, images.mapTo(mutableSetOf()) { it.draftId })
            assertTrue(previews.isNotEmpty() && previews.size < images.size)
            assertTrue(AssistantStateFrames.fits(frame))
        } finally {
            frame.recycle()
        }
    }

    @Test
    fun recentImageKeepsItsThumbnailWhenPlainHistoryFillsTheFrame() {
        val text = "答".repeat(AssistantWireBudget.MAX_TEXT_CHARS)
        val older = List(6) { index -> TimelineEntry("old-$index", "assistant", text, false, index.toLong(), false, null) }
        val thumbnail = ByteArray(AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) { 42 }
        val image = timelineImage("accepted-image", thumbnail, text)
        val live = TimelineEntry("live", "assistant", "新回复", false, 9L, false, null, isStreaming = true)
        val state = AssistantStateDto(sessionId = "session", sessionReady = true)
        val frame = requireNotNull(AssistantStateFrames.build("token", state, older + image + live, live.key))
        try {
            val decoded = requireNotNull(decodeState(requireNotNull(frame.data.getString("state"))))
            assertEquals(image.text, decoded.timeline.single { it.id == image.key }.text)
            assertEquals(live.text, decoded.timeline.last().text)
            assertTrue(decoded.timelineTruncated)
            val previews = AssistantAttachmentPreviewFrame.read(frame.data, setOf("accepted-image"))
            assertArrayEquals(thumbnail, previews["accepted-image"])
            assertTrue(AssistantStateFrames.fits(frame))
        } finally {
            frame.recycle()
        }
    }

    @Test
    fun unsharedFramesAndRawImageBytesAreOmitted() {
        val thumbnail = byteArrayOf(1, 2, 3)
        val oversized = ByteArray(AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES + 1)
        val attachment = timelineImage("image", thumbnail).attachments.single()
        val entry = timelineImage("image", thumbnail).copy(attachments = listOf(
            attachment.copy(originalBytes = oversized),
            TimelineAttachment("too-large", "large.png", "image/png", oversized),
            TimelineAttachment("document", "doc.txt", "text/plain", thumbnail),
        ))
        val shared = AssistantStateDto(sessionId = "session", sessionReady = true)
        val frame = requireNotNull(AssistantStateFrames.build("token", shared, listOf(entry), null))
        val previews = AssistantAttachmentPreviewFrame.read(frame.data, setOf("image", "too-large", "document"))
        assertArrayEquals(thumbnail, previews.getValue("image"))
        assertNull(previews["too-large"])
        assertNull(previews["document"])
        assertTrue(AssistantAttachmentPreviewFrame.read(frame.data, setOf("different-id")).isEmpty())

        val unshared = requireNotNull(AssistantStateFrames.build("token", shared.copy(sessionReady = false), listOf(entry), null))
        assertNull(unshared.data.getBundle("attachmentPreviews"))
        assertNull(AssistantStateFrames.fallback("token", shared, hasTimeline = true)?.data?.getBundle("attachmentPreviews"))
        frame.recycle()
        unshared.recycle()
    }

    private fun timelineImage(id: String, bytes: ByteArray, text: String = "图片") = TimelineEntry(
        key = "message", sender = "user", text = text, isUser = true, timestamp = 1L,
        pendingAcceptance = false, batchGroupId = null,
        attachments = listOf(TimelineAttachment(id, "same.jpg", "image/jpeg", bytes)),
    )
}
