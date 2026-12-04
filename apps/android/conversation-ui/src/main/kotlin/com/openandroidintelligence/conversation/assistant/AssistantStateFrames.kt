package com.openandroidintelligence.conversation.assistant

import android.os.Bundle
import android.os.Message
import android.os.Parcel
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.AgentQuestionState
import com.openandroidintelligence.conversation.state.TimelineEntry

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
    ): Message? {
        val candidates = AssistantWireBudget.prepareTimelineEntries(recentWindow(entries, protectedMessageId), protectedMessageId)
            .map { it.toDto() }
        val prepared = AssistantWireBudget.applyFileChangesBudget(state.copy(timeline = candidates))
        val projected = projectFrame(prepared, entries.size, protectedMessageId)
        return messageWithinBudget(token, projected, MAX_MESSAGE_BYTES) ?: fallback(token, state, entries.isNotEmpty())
    }

    private fun recentWindow(entries: List<TimelineEntry>, protectedMessageId: String?): List<TimelineEntry> {
        val tail = entries.takeLast(AssistantWireBudget.MAX_ENTRIES)
        if (protectedMessageId == null || tail.any { it.key == protectedMessageId }) return tail
        val protected = entries.lastOrNull { it.key == protectedMessageId } ?: return tail
        return listOf(protected) + tail.drop(1)
    }

    private fun projectFrame(state: AssistantStateDto, originalRowCount: Int, protectedMessageId: String?): AssistantStateDto {
        val base = fitBase(state.withoutProjectedContent(), MAX_JSON_CHARS)
        val selection = FrameSelection(state.timeline, MAX_JSON_CHARS - reservedLength(base))
        selection.retainRequiredRows(protectedMessageId)

        // 待答问卷与审批、实时正文共用优先额度，历史内容随后填充。
        val (activeQuestions, historicalQuestions) = state.agentQuestions.partition { !it.isHistorical() }
        val active = selection.retainQuestions(activeQuestions)
        selection.retainNewestRow()
        selection.retainFileSummaries(state)
        selection.retainHistoryRows()
        val historical = selection.retainQuestions(historicalQuestions)

        val selectedQuestionIds = (active.cards + historical.cards).mapTo(mutableSetOf()) { it.id }
        return base.copy(
            timeline = selection.timeline(),
            timelineTruncated = state.timelineTruncated || selection.rowCount < originalRowCount,
            turnFileChangesByGeneration = selection.fileSummaries,
            agentQuestions = state.agentQuestions.filter { it.id in selectedQuestionIds },
            agentQuestionsTruncated = state.agentQuestionsTruncated || active.truncated || historical.truncated,
            bridgeContentOmitted = base.bridgeContentOmitted || selection.requiredOmitted || selection.fileSummariesOmitted,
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
        val selection = FrameSelection(emptyList(), maxChars - reservedLength(base))
        selection.retainFileSummaries(metadata)
        return messageWithinBudget(token, base.copy(turnFileChangesByGeneration = selection.fileSummaries), FALLBACK_MESSAGE_BYTES)
    }

    private fun fitBase(state: AssistantStateDto, maxChars: Int): AssistantStateDto {
        if (reservedLength(state) <= maxChars) return state
        val withoutLabels = state.copy(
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

    private fun messageWithinBudget(token: String, state: AssistantStateDto, limit: Int): Message? {
        val payload = stateToJson(state).toString()
        if (payload.length > (limit - ENVELOPE_BYTES) / 2) return null
        val message = Message.obtain().apply {
            data = Bundle().apply {
                putInt("version", ASSISTANT_BRIDGE_VERSION)
                putString("token", token)
                putString("state", payload)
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
    private val rows: List<AssistantTimelineEntryDto>,
    private var remaining: Int,
) {
    private val selected = BooleanArray(rows.size)
    val rowCount get() = selected.count { it }
    val fileSummaries = linkedMapOf<String, AssistantTurnFileChangeSummaryDto>()
    var requiredOmitted = false
        private set
    var fileSummariesOmitted = false
        private set

    fun timeline(): List<AssistantTimelineEntryDto> = rows.filterIndexed { index, _ -> selected[index] }

    fun retainRequiredRows(protectedMessageId: String?) {
        val reverse = rows.indices.reversed()
        reverse.filter { rows[it].id == protectedMessageId || (it == rows.lastIndex && rows[it].streaming) }
            .forEach(::retainRequiredRow)
        reverse.filter { !selected[it] && rows[it].approval?.isActionable() == true }
            .forEach(::retainRequiredRow)
    }

    fun retainNewestRow() {
        if (rows.isNotEmpty() && !selected[rows.lastIndex]) retainRow(rows.lastIndex)
    }

    fun retainHistoryRows() {
        for (index in rows.indices.reversed()) {
            if (!selected[index] && !retainRow(index)) break
        }
    }

    fun retainQuestions(cards: List<AgentQuestionCard>): AssistantQuestionProjection =
        budgetWholeQuestions(cards, remaining, String::length).also { remaining -= it.encodedSize }

    fun retainFileSummaries(state: AssistantStateDto) {
        val summaries = state.turnFileChangesByGeneration
        val priority = state.fileChangeGenerationPriority().filter(summaries::containsKey)
        priority.forEachIndexed { index, id ->
            retainFileSummary(id, summaries.getValue(id), allowPartial = index == 0)
        }
    }

    private fun retainFileSummary(id: String, summary: AssistantTurnFileChangeSummaryDto, allowPartial: Boolean) {
        fun sizeOf(candidate: AssistantTurnFileChangeSummaryDto): Int {
            val json = checkNotNull(mapOf(id to candidate).toFileChangeSummariesJson()).toString()
            // 首份摘要需计入字段名，后续摘要只增加字段分隔符。
            return json.length - 2 + if (fileSummaries.isEmpty()) "\"turnFileChangesByGeneration\":{},".length else 1
        }
        val retained = if (allowPartial) fitFileChangeSummary(summary) { sizeOf(it) <= remaining }
            else summary.takeIf { sizeOf(it) <= remaining }
        if (retained != null) {
            remaining -= sizeOf(retained)
            fileSummaries[id] = retained
        }
        if (retained == null || retained.filesTruncated) fileSummariesOmitted = true
    }

    private fun retainRequiredRow(index: Int) {
        if (!retainRow(index)) requiredOmitted = true
    }

    private fun retainRow(index: Int): Boolean {
        // 数组括号已计入基础帧，多留一个逗号的空间。
        val size = rows[index].toJson().toString().length + 1
        if (size > remaining) return false
        selected[index] = true
        remaining -= size
        return true
    }
}
