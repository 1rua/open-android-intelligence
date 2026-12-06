package com.openandroidintelligence.conversation.assistant

import android.os.Bundle
import com.openandroidintelligence.conversation.model.MAX_COMPOSER_ATTACHMENTS
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 状态帧中的可选缩略图，按同一帧公布的附件 ID 定位。 */
object AssistantAttachmentPreviewFrame {
    const val MAX_THUMBNAIL_BYTES = 12 * 1024
    private const val MAX_FRAME_BYTES = 128 * 1024
    // 同一帧可以带两条满附件消息的小图，密集图片仍按字节预算裁剪。
    private const val MAX_IMAGES = MAX_COMPOSER_ATTACHMENTS * 2
    private const val MAX_ID_CHARS = 256
    private const val PREVIEWS_KEY = "attachmentPreviews"

    internal fun select(
        state: AssistantStateDto,
        entries: List<TimelineEntry>,
        composerPreview: (String) -> ByteArray?,
    ): Map<String, ByteArray> {
        if (!state.sessionReady || state.sessionId.isNullOrBlank()) return emptyMap()
        val candidates = sequence {
            for (draft in state.attachments) {
                if (draft.isImage) yield(draft.draftId to composerPreview(draft.draftId))
            }
            for (entry in entries.asReversed()) {
                for (attachment in entry.attachments) {
                    if (attachment.isImage) yield(attachment.draftId to attachment.previewBytes)
                }
            }
        }
        return bounded(candidates)
    }

    /** 和 JSON 共用一笔 Parcel 预算，计入 UTF-16 键、对齐与 Bundle 信封。 */
    internal fun reservedBytes(previews: Map<String, ByteArray>): Int =
        if (previews.isEmpty()) 0 else 128 + previews.entries.sumOf { cost(it.key, it.value) }

    internal fun write(body: Bundle, state: AssistantStateDto, previews: Map<String, ByteArray>) {
        if (previews.isEmpty()) return
        val visible = (state.attachments.asSequence() + state.timeline.asSequence().flatMap { it.attachments.asSequence() })
            .filter { it.isImage }.map { it.draftId }.toSet()
        val payload = Bundle()
        previews.forEach { (id, bytes) -> if (id in visible) payload.putByteArray(id, bytes.copyOf()) }
        if (!payload.isEmpty) body.putBundle(PREVIEWS_KEY, payload)
    }

    fun read(body: Bundle, visibleIds: Set<String>): Map<String, ByteArray> {
        val payload = body.getBundle(PREVIEWS_KEY) ?: return emptyMap()
        if (payload.size() > MAX_IMAGES) return emptyMap()
        return bounded(payload.keySet().asSequence().filter { it in visibleIds }.map { it to payload.getByteArray(it) })
    }

    private fun bounded(candidates: Sequence<Pair<String, ByteArray?>>): Map<String, ByteArray> = buildMap {
        var remaining = MAX_FRAME_BYTES - 128
        for ((id, bytes) in candidates) {
            if (size == MAX_IMAGES) break
            if (id in this) continue
            val thumbnail = bytes?.takeIf { fitsThumbnail(id, it) } ?: continue
            val cost = cost(id, thumbnail)
            if (cost > remaining) continue
            put(id, thumbnail)
            remaining -= cost
        }
    }

    private fun fitsThumbnail(id: String, bytes: ByteArray): Boolean =
        id.isNotBlank() && id.length <= MAX_ID_CHARS && bytes.size in 1..MAX_THUMBNAIL_BYTES

    private fun cost(id: String, bytes: ByteArray): Int = 32 + id.length * 2 + bytes.size
}
