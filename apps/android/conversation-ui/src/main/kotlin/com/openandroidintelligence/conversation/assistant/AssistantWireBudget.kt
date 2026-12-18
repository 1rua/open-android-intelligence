package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.state.TimelineEntry

/**
 * 时间线的线上预算。
 *
 * 规则顺序固定，便于两端得到同一结果：
 * 1. 流式尾条（最后一条且 `isStreaming=true`）永不截断正文、永不丢弃；
 * 2. 其余每条正文超过 [MAX_TEXT_CHARS] 时保留首尾并插入 [TEXT_TRUNCATION_MARKER]；
 * 3. 条目数超过 [MAX_ENTRIES] 时从最旧开始丢弃；
 * 4. 时间线 JSON 超过 [MAX_PAYLOAD_BYTES] 时继续从最旧开始丢弃，直到放得下；
 *    条目测量使用裁剪过文件正文的投影；整帧编码另有共享的文件正文预算。
 *    这是时间线的独立预算。Binder 整帧预算由 [AssistantStateFrames] 校验。
 *
 * 返回的布尔值表示**时间线条目是否被丢弃过**（即 `timelineTruncated` 的取值）；
 * 单条正文截断由该条自己的 `textTruncated` 标记，不会把整个时间线标成截断。
 */
object AssistantWireBudget {
    const val MAX_TEXT_CHARS = 32_000
    const val MAX_ENTRIES = 200
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_STATE_FRAME_BYTES = 512 * 1024
    const val MAX_RETRY_STATE_FRAME_BYTES = 128 * 1024
    const val MAX_FILE_CHANGE_DIFF_BYTES = 8 * 1024
    const val MAX_FRAME_FILE_CHANGES_BYTES = 48 * 1024

    /** 首尾保留比例：开头承载更多上下文，尾部保留最新结论。 */
    private const val HEAD_SHARE = 0.6

    class TimelineProjection internal constructor(
        val entries: List<TimelineEntry>,
        val truncated: Boolean,
        val byteSize: Long,
    )

    fun applyBudget(entries: List<TimelineEntry>, protectedMessageId: String? = null): Pair<List<TimelineEntry>, Boolean> =
        budgetTimeline(entries, protectedMessageId).let { it.entries to it.truncated }

    fun budgetTimeline(
        entries: List<TimelineEntry>,
        protectedMessageId: String?,
        maxPayloadBytes: Int = MAX_PAYLOAD_BYTES,
    ): TimelineProjection {
        if (entries.isEmpty()) return TimelineProjection(emptyList(), false, 2L)
        val lastIndex = entries.lastIndex
        val adjusted = prepareTimelineEntries(entries, protectedMessageId)

        // 先按条数封顶；保留最新条目，因此流式尾条必然留下。
        val protectedIndex = adjusted.indexOfFirst { it.key == protectedMessageId }.takeIf { it >= 0 } ?: lastIndex
        var start = minOf((adjusted.size - MAX_ENTRIES).coerceAtLeast(0), protectedIndex)
        var dropped = start > 0

        // 后缀字节和：每条的投影都是独立 JSON 对象，数组开销是分离符 + 方括号。
        val encoded = AssistantBridgeFileChangesBudget().applyToTimeline(adjusted.map { it.toDto() }).map { entry ->
            encodeTimelineEntry(entry).toByteArray(Charsets.UTF_8).size
        }
        val suffix = LongArray(adjusted.size + 1)
        for (index in adjusted.indices.reversed()) {
            suffix[index] = suffix[index + 1] + encoded[index]
        }
        fun timelineBytes(from: Int): Long {
            val count = adjusted.size - from
            if (count <= 0) return 2L // "[]"
            return 2L + (count - 1) + suffix[from]
        }

        // 至少留下最后一条：即使预算仍不够，也宁可超限也不返回空时间线。
        while (start < protectedIndex && timelineBytes(start) > maxPayloadBytes) {
            start += 1
            dropped = true
        }

        return TimelineProjection(adjusted.subList(start, adjusted.size).toList(), dropped, timelineBytes(start))
    }

    /** 复用首尾裁剪规则，并保留受保护的完整流式正文。 */
    internal fun prepareTimelineEntries(entries: List<TimelineEntry>, protectedMessageId: String?): List<TimelineEntry> =
        entries.mapIndexed { index, entry ->
            val streamingTail = index == entries.lastIndex && entry.isStreaming
            if (streamingTail || entry.key == protectedMessageId) entry else truncateTimelineEntry(entry)
        }

    private fun truncateTimelineEntry(entry: TimelineEntry): TimelineEntry {
        val original = entry.text
        return entry.copy(
            text = truncateText(original),
            presentation = entry.presentation?.let {
                it.copy(snapshotTextLength = rebaseTruncatedOffset(it.snapshotTextLength, original))
            },
            reasoning = entry.reasoning.map {
                it.copy(text = truncateText(it.text), bodyOffset = rebaseTruncatedOffset(it.bodyOffset, original))
            },
            timelineSteps = entry.timelineSteps.map { step ->
                val offset = rebaseTruncatedOffset(step.bodyOffset, original)
                when (step) {
                    is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep ->
                        step.copy(text = truncateText(step.text), bodyOffset = offset)
                    is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep ->
                        step.withBodyOffset(offset)
                }
            },
        )
    }

    /** 测量一组条目编码成时间线 JSON 的实际字节数；与 [applyBudget] 共用同一编码。 */
    fun timelinePayloadBytes(entries: List<TimelineEntry>): Int =
        encodeTimelineArray(AssistantBridgeFileChangesBudget().applyToTimeline(entries.map { it.toDto() }))
            .toByteArray(Charsets.UTF_8).size

    /** 整帧共用一份文件正文预算；再次发送时可只保留文件元数据。 */
    fun applyFileChangesBudget(state: AssistantStateDto, metadataOnly: Boolean = false): AssistantStateDto =
        AssistantBridgeFileChangesBudget(metadataOnly).applyToState(state)

    private data class TruncationCuts(val headEnd: Int, val tailStart: Int, val keep: Int)

    private fun computeTruncationCuts(text: String): TruncationCuts? {
        if (text.length <= MAX_TEXT_CHARS) return null
        val keep = (MAX_TEXT_CHARS - TEXT_TRUNCATION_MARKER.length).coerceAtLeast(1)
        val headLength = (keep * HEAD_SHARE).toInt()
        val tailLength = keep - headLength

        var headEnd = headLength.coerceIn(0, text.length)
        if (headEnd in 1 until text.length &&
            text[headEnd - 1].isHighSurrogate() && text[headEnd].isLowSurrogate()
        ) {
            headEnd -= 1
        }
        var tailStart = (text.length - tailLength).coerceIn(0, text.length)
        if (tailStart in 1 until text.length &&
            text[tailStart - 1].isHighSurrogate() && text[tailStart].isLowSurrogate()
        ) {
            tailStart += 1
        }
        return TruncationCuts(headEnd = headEnd, tailStart = tailStart, keep = keep)
    }

    /**
     * 首尾保留截断。
     *
     * 结果长度不超过 [MAX_TEXT_CHARS]；切点避开代理对，避免把 emoji 劈成半个字符。
     */
    private fun truncateText(text: String): String {
        val cuts = computeTruncationCuts(text) ?: return text
        if (cuts.tailStart <= cuts.headEnd) return text.take(cuts.keep)
        return text.substring(0, cuts.headEnd) + TEXT_TRUNCATION_MARKER + text.substring(cuts.tailStart)
    }

    /**
     * 将原始正文坐标系下的 `bodyOffset` 重映射到 [truncateText] 截断后的文本坐标系，
     * 防止落在被截除中段或尾部的步骤切入 [TEXT_TRUNCATION_MARKER] 内部。
     */
    private fun rebaseTruncatedOffset(offset: Int, originalText: String): Int {
        if (offset <= 0) return 0
        val cuts = computeTruncationCuts(originalText) ?: return offset.coerceIn(0, originalText.length)
        if (cuts.tailStart <= cuts.headEnd) return offset.coerceIn(0, cuts.keep)
        val clamped = offset.coerceIn(0, originalText.length)
        return when {
            clamped <= cuts.headEnd -> clamped
            clamped < cuts.tailStart -> cuts.headEnd + TEXT_TRUNCATION_MARKER.length
            else -> cuts.headEnd + TEXT_TRUNCATION_MARKER.length + (clamped - cuts.tailStart)
        }
    }
}
