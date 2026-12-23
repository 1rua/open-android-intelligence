package com.openandroidintelligence.conversation.assistant

import android.os.Bundle
import android.os.Message
import android.os.Parcel
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.state.TimelineEntry

/** 主进程已接纳的本地消息身份，空值表示该次发送未进入提交队列。 */
data class AssistantSendReceiptDto(val requestId: String, val clientMessageId: String? = null)

/** 状态 JSON 和 Messenger 信封使用同一整帧预算。 */
object AssistantStateFrames {
    // 单向 Binder 事务共享异步缓冲区，给事务头和同时投递的消息留出空间。
    const val MAX_MESSAGE_BYTES = 448 * 1024
    private const val FALLBACK_MESSAGE_BYTES = 192 * 1024
    private const val ENVELOPE_BYTES = 4096
    internal const val MAX_JSON_CHARS = (MAX_MESSAGE_BYTES - ENVELOPE_BYTES) / 2

    fun build(
        token: String,
        state: AssistantStateDto,
        entries: List<TimelineEntry>,
        protectedMessageId: String?,
        includePreviews: Boolean = true,
        composerPreview: (String) -> ByteArray? = { null },
    ): Message? {
        val recent = recentWindow(entries, protectedMessageId)
        val candidates = AssistantWireBudget.prepareTimelineEntries(recent, protectedMessageId)
            .map { it.toDto() }
        val prepared = AssistantWireBudget.applyFileChangesBudget(state.copy(timeline = candidates))
        val previews = if (includePreviews) AssistantAttachmentPreviewFrame.select(prepared, recent, composerPreview) else emptyMap()
        val projected = projectFrame(prepared, entries.size, protectedMessageId, previews)
        val visiblePreviews = AssistantAttachmentPreviewFrame.forVisibleRows(projected, previews)
        return messageWithinBudget(token, projected, MAX_MESSAGE_BYTES, visiblePreviews) ?: fallback(token, state, entries.isNotEmpty())
    }

    private fun recentWindow(entries: List<TimelineEntry>, protectedMessageId: String?): List<TimelineEntry> {
        val tail = entries.takeLast(AssistantWireBudget.MAX_ENTRIES)
        if (protectedMessageId == null || tail.any { it.key == protectedMessageId }) return tail
        val protected = entries.lastOrNull { it.key == protectedMessageId } ?: return tail
        return listOf(protected) + tail.drop(1)
    }

    private fun projectFrame(
        state: AssistantStateDto, originalRowCount: Int, protectedMessageId: String?, previews: Map<String, ByteArray>,
    ): AssistantStateDto {
        val base = fitBase(state.withoutProjectedContent(), MAX_JSON_CHARS)
        val selection = FrameSelection(state, MAX_JSON_CHARS - reservedLength(base))
        selection.retainRequiredRows(protectedMessageId)

        // 待答问卷与审批、实时正文共用优先额度，历史内容随后填充。
        val (activeQuestions, historicalQuestions) = state.agentQuestions.partition { !it.isHistorical() }
        val active = selection.retainQuestions(activeQuestions)
        selection.retainNewestRowAndImagePreviews(base.attachments, previews)
        selection.retainFileSummaries()
        selection.retainHistoryRows()
        selection.fillHistorySummaryPreviews()
        val historical = selection.retainQuestions(historicalQuestions)

        val selectedQuestionIds = (active.cards + historical.cards).mapTo(mutableSetOf()) { it.id }
        return base.copy(
            timeline = selection.timeline(),
            timelineTruncated = state.timelineTruncated || selection.rowCount < originalRowCount,
            turnFileChangesByGeneration = selection.fileSummaries(),
            agentQuestions = state.agentQuestions.filter { it.id in selectedQuestionIds },
            agentQuestionsTruncated = state.agentQuestionsTruncated || active.truncated || historical.truncated,
            bridgeContentOmitted = base.bridgeContentOmitted || selection.rowContentOmitted || selection.fileSummariesOmitted,
        )
    }

    private fun AssistantStateDto.withoutProjectedContent(): AssistantStateDto = copy(
        timeline = emptyList(), agentQuestions = emptyList(), turnFileChangesByGeneration = emptyMap(),
    )

    private fun AgentQuestionCard.isHistorical(): Boolean = when (state) {
        AgentQuestionState.ANSWERED,
        AgentQuestionState.CANCELLED,
        AgentQuestionState.CLOSED -> true

        else -> false
    }

    /** 系统繁忙导致发送超限时，保留身份和回执，最多补发一次小帧。 */
    fun fallback(token: String, state: AssistantStateDto, hasTimeline: Boolean): Message? {
        val reduced = state.withoutProjectedContent().copy(
            timelineTruncated = hasTimeline || state.timeline.isNotEmpty() || state.timelineTruncated,
            agentQuestionsTruncated = state.agentQuestions.isNotEmpty() || state.agentQuestionsTruncated,
            bridgeContentOmitted = true,
        )
        val maxChars = (FALLBACK_MESSAGE_BYTES - ENVELOPE_BYTES) / 2
        val base = fitBase(reduced, maxChars)
        val metadata = AssistantWireBudget.applyFileChangesBudget(state.copy(timeline = emptyList()), metadataOnly = true)
        val selection = FrameSelection(metadata, maxChars - reservedLength(base))
        selection.retainFileSummaries()
        return messageWithinBudget(token, base.copy(turnFileChangesByGeneration = selection.fileSummaries()), FALLBACK_MESSAGE_BYTES)
    }

    private fun fitBase(state: AssistantStateDto, maxChars: Int): AssistantStateDto {
        if (reservedLength(state) <= maxChars) return state
        val withoutReading = state.withoutReadingProgress()
        if (reservedLength(withoutReading) <= maxChars) return withoutReading
        val withoutLabels = withoutReading.copy(
            notice = null,
            account = state.account?.copy(agentName = ""),
            handoff = state.handoff?.copy(reason = ""),
            bridgeContentOmitted = true,
        )
        if (reservedLength(withoutLabels) <= maxChars) return withoutLabels
        val withoutAttachments = withoutLabels.copy(
            attachments = emptyList(),
            bridgeComposerOmitted = state.bridgeComposerOmitted || state.attachments.isNotEmpty(),
        )
        if (reservedLength(withoutAttachments) <= maxChars) return withoutAttachments
        val withoutComposer = withoutAttachments.copy(draft = "", bridgeComposerOmitted = true)
        if (reservedLength(withoutComposer) <= maxChars) return withoutComposer
        // 异常大的远端标识只能省略，禁止用截短的标识定位会话或交接。
        return withoutComposer.copy(account = null, activeThread = null, generationId = null,
            questionNavigationEpoch = null, handoff = null, sendReceipt = null)
    }

    private fun reservedLength(base: AssistantStateDto): Int = stateToJson(base.copy(
        timelineTruncated = false,
        agentQuestionsTruncated = true,
        bridgeContentOmitted = true,
    )).toString().length

    private fun messageWithinBudget(
        token: String, state: AssistantStateDto, limit: Int, previews: Map<String, ByteArray> = emptyMap(),
    ): Message? {
        val payload = stateToJson(state).toString()
        val remainingBytes = limit - ENVELOPE_BYTES - payload.length * 2
        if (remainingBytes < 0) return null
        val message = Message.obtain().apply {
            data = Bundle().apply {
                putInt("version", ASSISTANT_BRIDGE_VERSION)
                putString("token", token)
                putString("state", payload)
                AssistantAttachmentPreviewFrame.write(this, previews, remainingBytes)
            }
        }
        if (fits(message, limit)) return message
        message.recycle()
        return null
    }

    fun fits(message: Message, limit: Int = MAX_MESSAGE_BYTES): Boolean {
        val parcel = Parcel.obtain()
        return try {
            message.writeToParcel(parcel, 0)
            parcel.dataSize() <= limit
        } finally {
            parcel.recycle()
        }
    }
}

/** 按实际 JSON 字符数分配 Messenger 字符串额度，保留完整的会话与操作身份。 */
private class FrameSelection(
    state: AssistantStateDto,
    private var remaining: Int,
) {
    private val rows = state.timeline
    private val selected = arrayOfNulls<AssistantTimelineEntryDto>(rows.size)
    private val summaries = state.turnFileChangesByGeneration
    private val summaryPriority = state.fileChangeGenerationPriority().filter(summaries::containsKey)
    private val retainedSummaries = mutableMapOf<String, AssistantTurnFileChangeSummaryDto>()
    val rowCount get() = selected.count { it != null }
    var rowContentOmitted = false
        private set
    val fileSummariesOmitted get() = retainedSummaries.size != summaries.size || retainedSummaries.values.any { it.filesTruncated }

    fun timeline(): List<AssistantTimelineEntryDto> = selected.filterNotNull()

    fun fileSummaries(): Map<String, AssistantTurnFileChangeSummaryDto> = buildMap {
        summaries.keys.forEach { id -> retainedSummaries[id]?.let { put(id, it) } }
    }

    fun retainRequiredRows(protectedMessageId: String?) {
        val reverse = rows.indices.reversed()
        reverse.filter { rows[it].id == protectedMessageId || (it == rows.lastIndex && rows[it].streaming) }
            .forEach(::retainRequiredRow)
        reverse.filter { selected[it] == null && rows[it].approval?.isActionable() == true }
            .forEach(::retainRequiredRow)
    }

    /** 正在生成的回复与控制项先分配，再为最近的已发图片和草稿预留传输空间。 */
    fun retainNewestRowAndImagePreviews(drafts: List<AssistantAttachmentDto>, previews: Map<String, ByteArray>) {
        val imageIndex = rows.indexOfLast { row -> row.attachments.any { it.isImage && it.draftId in previews } }
        val newest = rows.lastIndex
        if (newest != imageIndex && selected[newest] == null) retainRow(newest)
        val image = rows.getOrNull(imageIndex)
        if (image != null && selected[imageIndex] == null) retainRecentImageRow(imageIndex, image, previews)
        val visibleIds = imagePreviewIds(drafts + selected.getOrNull(imageIndex)?.attachments.orEmpty())
        remaining -= AssistantAttachmentPreviewFrame.reservedJsonChars(previews, visibleIds, remaining)
    }

    private fun retainRecentImageRow(index: Int, row: AssistantTimelineEntryDto, previews: Map<String, ByteArray>) {
        val compact = row.compactImageBody()
        if (compact != null && preferCompactImageRow(row, compact, previews) && retainRow(index, compact)) {
            rowContentOmitted = true
            return
        }
        retainRow(index, row)
    }

    private fun preferCompactImageRow(
        row: AssistantTimelineEntryDto, compact: AssistantTimelineEntryDto, previews: Map<String, ByteArray>,
    ): Boolean {
        // 权威摘要标记也必须随行写入，先从两种正文共用的额度中扣除。
        val available = remaining - (row.generationId?.let(::rowAuthorityChars) ?: 0)
        val fullRemaining = available - rowChars(row)
        if (fullRemaining < 0) return true
        val ids = imagePreviewIds(row.attachments)
        val fullCount = AssistantAttachmentPreviewFrame.fittingPreviews(previews, ids, fullRemaining).size
        val compactCount = AssistantAttachmentPreviewFrame.fittingPreviews(previews, ids, available - rowChars(compact)).size
        // 只有已发图片获益时才裁正文，草稿缩略图使用选定正文之后的余量。
        return compactCount > fullCount
    }

    private fun imagePreviewIds(attachments: List<AssistantAttachmentDto>): Set<String> =
        attachments.filter { it.isImage }.mapTo(mutableSetOf()) { it.draftId }

    fun retainHistoryRows() {
        for (index in rows.indices.reversed()) {
            if (selected[index] == null && !retainRow(index)) break
        }
    }

    fun retainQuestions(cards: List<AgentQuestionCard>): AssistantQuestionProjection =
        budgetWholeQuestions(cards, remaining, String::length).also { remaining -= it.encodedSize }

    fun retainFileSummaries() {
        summaryPriority.forEachIndexed { index, id ->
            retainFileSummary(id, summaries.getValue(id), allowPartial = index == 0)
        }
    }

    fun fillHistorySummaryPreviews() {
        // 历史回复及其来源都放入帧后，再用余量补齐已经保留的权威摘要。
        for (id in summaryPriority.drop(1)) {
            val retained = retainedSummaries[id] ?: continue
            val original = summaries.getValue(id)
            if (retained.filesTruncated && retained != original) retainFileSummary(id, original, allowPartial = true)
        }
    }

    private fun retainFileSummary(id: String, summary: AssistantTurnFileChangeSummaryDto, allowPartial: Boolean) {
        val fits = { candidate: AssistantTurnFileChangeSummaryDto -> extraSummaryChars(id, candidate) <= remaining }
        val retained = if (allowPartial) fitSummaryPreview(summary, fits) else summary.takeIf(fits)
        retained?.let { putSummary(id, it) }
    }

    private fun fitSummaryPreview(
        summary: AssistantTurnFileChangeSummaryDto,
        fits: (AssistantTurnFileChangeSummaryDto) -> Boolean,
    ): AssistantTurnFileChangeSummaryDto? {
        val preview = fitFileChangeSummary(summary, fits) ?: return null
        if (preview.files.isNotEmpty() || summary.files.isEmpty()) return preview
        // 补丁放不下时也尽量保留文件路径，裁空仅用于连文件元数据都放不下的情况。
        val metadata = AssistantBridgeFileChangesBudget(metadataOnly = true).applyToSummary(summary)
        return fitFileChangeSummary(metadata, fits) ?: preview
    }

    private fun extraSummaryChars(id: String, summary: AssistantTurnFileChangeSummaryDto): Int {
        val size = summaryChars(id, summary)
        val previous = retainedSummaries[id]
        return when {
            previous != null -> size - summaryChars(id, previous)
            // 首份摘要需计入字段名，后续摘要只增加字段分隔符。
            retainedSummaries.isEmpty() -> size + "\"turnFileChangesByGeneration\":{},".length
            else -> size + 1
        }
    }

    private fun summaryChars(id: String, summary: AssistantTurnFileChangeSummaryDto): Int =
        checkNotNull(mapOf(id to summary).toFileChangeSummariesJson()).toString().length - 2

    private fun putSummary(id: String, summary: AssistantTurnFileChangeSummaryDto) {
        remaining -= extraSummaryChars(id, summary)
        retainedSummaries[id] = summary
    }

    private fun retainRequiredRow(index: Int) {
        val row = rows[index]
        if (retainRow(index, row)) return
        rowContentOmitted = true
        // 受保护的正文与待处理审批优先于附带的文件正文及元数据。
        val metadata = AssistantBridgeFileChangesBudget(metadataOnly = true).applyToEntry(row)
        if (metadata != row && retainRow(index, metadata)) return
        val withoutFiles = row.withoutToolFileChanges()
        if (withoutFiles != metadata && retainRow(index, withoutFiles)) return
        // 极限容量下舍弃 Diff 标记与工具文件，避免覆盖权威结果的回退。
        retainRow(index, withoutFiles, preserveFileAuthority = false)
    }

    private fun retainRow(
        index: Int,
        row: AssistantTimelineEntryDto = rows[index],
        preserveFileAuthority: Boolean = true,
    ): Boolean {
        val size = rowChars(row)
        val available = remaining - size
        if (available < 0) return false
        if (preserveFileAuthority && row.generationId?.let { !reserveRowAuthority(it, available) } == true) return false
        selected[index] = row
        remaining -= size
        return true
    }

    private fun rowAuthorityChars(id: String): Int = rowAuthorityMarker(id)?.let { extraSummaryChars(id, it) } ?: 0

    private fun reserveRowAuthority(id: String, available: Int): Boolean {
        val marker = rowAuthorityMarker(id) ?: return true
        if (extraSummaryChars(id, marker) > available) return false
        putSummary(id, marker)
        return true
    }

    private fun rowAuthorityMarker(id: String): AssistantTurnFileChangeSummaryDto? {
        if (id in retainedSummaries) return null
        val summary = summaries[id]?.takeIf { it.authoritativeTurnDiff } ?: return null
        // 权威摘要被裁空时也要随回复传递来源，防止回退到工具临时变更。
        return if (summary.files.isEmpty()) summary else summary.copy(files = emptyList(), filesTruncated = true)
    }
}

// 数组括号已计入基础帧，多留一个逗号的空间。
private fun rowChars(row: AssistantTimelineEntryDto): Int = row.toJson().toString().length + 1

/** 图片正文和缩略图不能同时放入帧时，保留附件原身份和现有截断提示。 */
private fun AssistantTimelineEntryDto.compactImageBody(): AssistantTimelineEntryDto? {
    if (streaming || approval != null || text.length <= TEXT_TRUNCATION_MARKER.length) return null
    return copy(text = TEXT_TRUNCATION_MARKER, textTruncated = true, snapshotTextLength = 0,
        reasoning = reasoning.map { it.copy(bodyOffset = 0) },
        timelineSteps = timelineSteps.map { it.copy(bodyOffset = 0) })
}

private fun AssistantTimelineEntryDto.withoutToolFileChanges(): AssistantTimelineEntryDto = copy(
    executionSteps = executionSteps.map { it.copy(fileChanges = emptyList()) },
    timelineSteps = timelineSteps.map { it.copy(tool = it.tool?.copy(fileChanges = emptyList())) },
)
