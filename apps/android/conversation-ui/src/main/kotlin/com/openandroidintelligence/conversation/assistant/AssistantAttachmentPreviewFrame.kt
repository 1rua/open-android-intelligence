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
    private const val BUNDLE_OVERHEAD_BYTES = 128
    private const val PREVIEWS_KEY = "attachmentPreviews"

    internal fun select(
        state: AssistantStateDto,
        entries: List<TimelineEntry>,
        composerPreview: (String) -> ByteArray?,
    ): Map<String, ByteArray> {
        if (!state.sessionReady || state.sessionId.isNullOrBlank()) return emptyMap()
        val visibleIds = visibleImageIds(state)
        val candidates = sequence {
            for (draft in state.attachments) {
                if (draft.isImage) yield(draft.draftId to composerPreview(draft.draftId))
            }
            for (entry in entries.asReversed()) {
                for (attachment in entry.attachments) {
                    if (attachment.draftId in visibleIds) yield(attachment.draftId to attachment.previewBytes)
                }
            }
        }
        return bounded(candidates)
    }

    internal fun forVisibleRows(state: AssistantStateDto, previews: Map<String, ByteArray>): Map<String, ByteArray> {
        if (previews.isEmpty()) return emptyMap()
        val visible = visibleImageIds(state)
        return previews.filterKeys(visible::contains)
    }

    internal fun reservedJsonChars(previews: Map<String, ByteArray>, ids: Set<String>, availableChars: Int): Int {
        val candidates = previews.asSequence().filter { it.key in ids }.map { it.key to it.value }
        val fitting = bounded(candidates, availableChars * 2)
        if (fitting.isEmpty()) return 0
        val bytes = fitting.entries.sumOf { (id, thumbnail) -> cost(id, thumbnail) } + BUNDLE_OVERHEAD_BYTES
        return (bytes + 1) / 2
    }

    private fun visibleImageIds(state: AssistantStateDto): Set<String> =
        (state.attachments.asSequence() + state.timeline.asSequence().flatMap { it.attachments.asSequence() })
            .filter { it.isImage }.map { it.draftId }.toSet()

    internal fun write(body: Bundle, previews: Map<String, ByteArray>, availableBytes: Int) {
        if (previews.isEmpty() || availableBytes <= BUNDLE_OVERHEAD_BYTES) return
        val fitting = bounded(previews.asSequence().map { it.key to it.value }, availableBytes)
        if (fitting.isEmpty()) return
        body.putBundle(PREVIEWS_KEY, Bundle().apply {
            fitting.forEach { (id, bytes) -> putByteArray(id, bytes.copyOf()) }
        })
    }

    fun read(body: Bundle, visibleIds: Set<String>): Map<String, ByteArray> {
        val payload = body.getBundle(PREVIEWS_KEY) ?: return emptyMap()
        if (payload.size() > MAX_IMAGES) return emptyMap()
        return bounded(payload.keySet().asSequence().filter { it in visibleIds }.map { it to payload.getByteArray(it) })
    }

    private fun bounded(
        candidates: Sequence<Pair<String, ByteArray?>>, availableBytes: Int = MAX_FRAME_BYTES,
    ): Map<String, ByteArray> = buildMap {
        var remaining = availableBytes.coerceAtMost(MAX_FRAME_BYTES) - BUNDLE_OVERHEAD_BYTES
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
