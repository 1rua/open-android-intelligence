package com.openandroidintelligence.mobile.assistant

import android.content.ContentResolver
import android.graphics.ImageDecoder
import android.net.Uri
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentPreviewFrame
import com.openandroidintelligence.conversation.assistant.AssistantThumbnailEncoder
import com.openandroidintelligence.conversation.ports.LocalAttachmentSelection
import java.nio.ByteBuffer

/** 复用系统解码器的方向修正与采样，只把适合状态帧的缩略图交给附件流程。 */
internal object AssistantImageThumbnail {
    fun fromScreen(bytes: ByteArray): ByteArray? = AssistantThumbnailEncoder.encode(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))

    fun forPickedFile(resolver: ContentResolver, uri: Uri, selection: LocalAttachmentSelection): ByteArray? {
        if (!selection.mediaType.startsWith("image/", ignoreCase = true)) return null
        val existing = selection.previewBytes?.takeIf { it.isNotEmpty() }
        if (existing != null && existing.size in 1..AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) return existing
        return if (existing == null) AssistantThumbnailEncoder.encode(ImageDecoder.createSource(resolver, uri)) else fromScreen(existing)
    }
}
