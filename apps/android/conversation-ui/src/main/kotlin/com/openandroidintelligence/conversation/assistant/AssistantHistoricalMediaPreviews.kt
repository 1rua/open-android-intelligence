package com.openandroidintelligence.conversation.assistant

import android.graphics.ImageDecoder
import androidx.annotation.WorkerThread
import com.openandroidintelligence.conversation.ports.HistoricalMediaPort
import com.openandroidintelligence.conversation.workbench.MAX_IMAGE_PREVIEW_DECODE_BYTES
import java.nio.ByteBuffer

/** 助手读取归档预览时适配桥接预算。元数据、原件与归档写入继续交给历史存储。 */
class AssistantHistoricalMediaPreviews(private val archive: HistoricalMediaPort) : HistoricalMediaPort by archive {
    // 会话控制器在媒体 IO 调度器调用预览读取。
    @WorkerThread
    override fun preview(attachmentId: String): ByteArray? = fit(archive.preview(attachmentId))

    @WorkerThread
    override fun preview(conversationId: String, attachmentId: String): ByteArray? =
        fit(archive.preview(conversationId, attachmentId))

    private fun fit(bytes: ByteArray?): ByteArray? {
        val source = bytes?.takeIf { it.size in 1..MAX_IMAGE_PREVIEW_DECODE_BYTES } ?: return null
        if (source.size <= AssistantAttachmentPreviewFrame.MAX_THUMBNAIL_BYTES) return source
        return AssistantThumbnailEncoder.encode(ImageDecoder.createSource(ByteBuffer.wrap(source)))
    }
}
