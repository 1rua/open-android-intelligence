package com.openandroidintelligence.conversation.assistant

import org.json.JSONException

// 为 Messenger 消息头、Bundle 键、固定长度的客户端令牌等预留空间。
private const val ENVELOPE_BYTES = 1024
// Parcel 字符串带 4 字节长度、2 字节终止符，另外最多需要 3 字节对齐。
private const val PARCEL_STRING_OVERHEAD = 4 + 2 + 3

internal class AssistantBridgeFrameBudget(private val retry: Boolean, private val protectedMessageId: String?) {
    private val maxBytes = if (retry) AssistantWireBudget.MAX_RETRY_STATE_FRAME_BYTES else AssistantWireBudget.MAX_STATE_FRAME_BYTES

    fun encode(state: AssistantStateDto): String {
        val budgeted = AssistantWireBudget.applyFileChangesBudget(state, metadataOnly = retry)
        encodeIfFits(budgeted)?.let { return it }
        val metadata = if (retry) budgeted else AssistantWireBudget.applyFileChangesBudget(budgeted, metadataOnly = true)
        return encodeIfFits(metadata) ?: encodeRecentHistory(metadata)
    }

    private fun encodeIfFits(state: AssistantStateDto): String? {
        val json = stateToJson(state).toString()
        val bytes = json.length.toLong() * Char.SIZE_BYTES + PARCEL_STRING_OVERHEAD + ENVELOPE_BYTES
        return json.takeIf { bytes < maxBytes }
    }

    private fun encodeRecentHistory(state: AssistantStateDto): String {
        val shell = state.copy(timeline = emptyList(), turnFileChangesByGeneration = emptyMap())
        val core = fitCore(shell)
        val anchored = state.latestSummaryId()?.let { id ->
            keepLatestSummary(core, id, state.turnFileChangesByGeneration.getValue(id))
        } ?: core
        val pinnedIndex = state.timeline.indexOfLast { it.id == protectedMessageId }.takeIf { it >= 0 }
            ?: state.timeline.lastIndex
        val pinned = state.timeline.getOrNull(pinnedIndex)?.let { fitPinnedEntry(anchored, it) }
        val remaining = state.recentParts(anchored.turnFileChangesByGeneration.keys, pinnedIndex.takeIf { pinned != null })
        return checkNotNull(largestFittingPrefix(remaining.size) { count ->
            encodeIfFits(state.withRecentParts(anchored, remaining.take(count), pinnedIndex, pinned))
        })
    }

    private fun fitCore(shell: AssistantStateDto): AssistantStateDto {
        if (encodeIfFits(shell) != null) return shell
        val withoutReading = shell.withoutReadingProgress()
        if (encodeIfFits(withoutReading) != null) return withoutReading
        val compact = withoutReading.copy(notice = null, handoff = shell.handoff?.copy(reason = ""))
        if (encodeIfFits(compact) != null) return compact
        // 草稿和会话身份必须保持原样。核心状态也超限时由发送方跳过整帧。
        throw JSONException("ASSISTANT_STATE_CORE_TOO_LARGE")
    }

    private fun keepLatestSummary(
        core: AssistantStateDto,
        id: String,
        summary: AssistantTurnFileChangeSummaryDto,
    ): AssistantStateDto {
        val retained = fitFileChangeSummary(summary) { candidate ->
            encodeIfFits(core.withSummary(id, candidate)) != null
        } ?: return core
        return core.withSummary(id, retained)
    }

    private fun fitPinnedEntry(core: AssistantStateDto, row: AssistantTimelineEntryDto): AssistantTimelineEntryDto? {
        fun fits(candidate: AssistantTimelineEntryDto): Boolean = encodeIfFits(core.copy(timeline = listOf(candidate))) != null
        if (fits(row)) return row
        val withoutFileMetadata = row.withoutFileMetadata()
        if (fits(withoutFileMetadata)) return withoutFileMetadata
        val compact = row.copy(
            attachments = emptyList(), executionSteps = emptyList(), reasoning = emptyList(), timelineSteps = emptyList(),
            toolPresentationOrigins = emptyMap(),
        )
        if (fits(compact)) return compact
        return largestFittingPrefix(minOf(row.text.length, maxBytes / Char.SIZE_BYTES)) { length ->
            val end = if (row.text.getOrNull(length)?.isLowSurrogate() == true &&
                row.text.getOrNull(length - 1)?.isHighSurrogate() == true
            ) length - 1 else length
            compact.copy(text = row.text.take(end), textTruncated = true, snapshotTextLength = 0).takeIf(::fits)
        }
    }
}

private fun AssistantTimelineEntryDto.withoutFileMetadata(): AssistantTimelineEntryDto = copy(
    executionSteps = executionSteps.map { it.copy(fileChanges = emptyList()) },
    timelineSteps = timelineSteps.map { it.copy(tool = it.tool?.copy(fileChanges = emptyList())) },
)

private fun AssistantStateDto.withSummary(id: String, summary: AssistantTurnFileChangeSummaryDto): AssistantStateDto =
    copy(
        turnFileChangesByGeneration = turnFileChangesByGeneration + (id to summary),
        bridgeContentOmitted = bridgeContentOmitted || summary.filesTruncated,
    )

private fun AssistantStateDto.latestSummaryId(): String? =
    fileChangeGenerationPriority().firstOrNull(turnFileChangesByGeneration::containsKey)

/** 保留摘要来源，仅标记文件列表不完整。 */
internal fun fitFileChangeSummary(
    summary: AssistantTurnFileChangeSummaryDto,
    fits: (AssistantTurnFileChangeSummaryDto) -> Boolean,
): AssistantTurnFileChangeSummaryDto? {
    if (fits(summary)) return summary
    return largestFittingPrefix(summary.files.lastIndex) { count ->
        summary.copy(files = summary.files.take(count), filesTruncated = true).takeIf(fits)
    }
}

private sealed interface HistoryPart {
    data class Row(val index: Int) : HistoryPart
    data class Summary(val generationId: String) : HistoryPart
}

private fun AssistantStateDto.recentParts(reserved: Set<String>, pinnedIndex: Int?): List<HistoryPart> = buildList {
    val seen = reserved.toMutableSet()
    for (index in timeline.indices.reversed()) {
        val id = timeline[index].generationId
        if (id != null && id in turnFileChangesByGeneration && seen.add(id)) add(HistoryPart.Summary(id))
        if (index != pinnedIndex) add(HistoryPart.Row(index))
    }
    // 时间线窗口外的历史按写入顺序倒序处理。
    turnFileChangesByGeneration.keys.toList().asReversed().forEach { id ->
        if (seen.add(id)) add(HistoryPart.Summary(id))
    }
}

private fun AssistantStateDto.withRecentParts(
    core: AssistantStateDto,
    parts: List<HistoryPart>,
    pinnedIndex: Int,
    pinned: AssistantTimelineEntryDto?,
): AssistantStateDto {
    val rows = sortedMapOf<Int, AssistantTimelineEntryDto>()
    if (pinned != null) rows[pinnedIndex] = pinned
    val summaries = core.turnFileChangesByGeneration.toMutableMap()
    for (part in parts) {
        when (part) {
            is HistoryPart.Row -> rows[part.index] = timeline[part.index]
            is HistoryPart.Summary -> summaries[part.generationId] = turnFileChangesByGeneration.getValue(part.generationId)
        }
    }
    return core.copy(
        timeline = rows.values.toList(),
        timelineTruncated = timelineTruncated || rows.size < timeline.size,
        turnFileChangesByGeneration = summaries,
        bridgeContentOmitted = core.bridgeContentOmitted || summaries != turnFileChangesByGeneration,
    )
}

private fun <T : Any> largestFittingPrefix(size: Int, minimum: Int = 0, fit: (Int) -> T?): T? {
    var first = minimum
    var last = size
    var best: T? = null
    while (first <= last) {
        val middle = first + (last - first) / 2
        val candidate = fit(middle)
        if (candidate == null) {
            last = middle - 1
        } else {
            best = candidate
            first = middle + 1
        }
    }
    return best
}
