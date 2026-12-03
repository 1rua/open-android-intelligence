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
        val original = state.copy(timeline = emptyList(), agentQuestions = emptyList())
        val base = fitBase(original, MAX_JSON_CHARS)
        var remaining = MAX_JSON_CHARS - reservedLength(base)
        val tail = entries.takeLast(AssistantWireBudget.MAX_ENTRIES)
        val olderProtected = if (protectedMessageId == null || tail.any { it.key == protectedMessageId }) null
            else entries.lastOrNull { it.key == protectedMessageId }
        val window = if (olderProtected == null) tail else listOf(olderProtected) + tail.drop(1)
        val candidates = AssistantWireBudget.prepareTimelineEntries(window, protectedMessageId).map { it.toDto() }
        val selected = BooleanArray(candidates.size)
        var requiredOmitted = false

        fun retain(index: Int): Boolean {
            // 数组括号已计入基础帧，多留一个逗号的空间。
            val size = candidates[index].toJson().toString().length
            if (size >= remaining) return false
            selected[index] = true
            remaining -= size + 1
            return true
        }

        // 完整保留实时正文及其终态快照。单条超限时只省略整条并显示提示。
        val protected = candidates.indices.filter { i ->
            candidates[i].id == protectedMessageId || (i == candidates.lastIndex && candidates[i].streaming)
        }
        for (index in protected.asReversed()) {
            if (!retain(index)) requiredOmitted = true
        }

        // 待处理审批与实时正文都应优先取得帧预算。
        for (index in candidates.indices.reversed()) {
            if (!selected[index] && candidates[index].approval?.isActionable() == true && !retain(index)) {
                requiredOmitted = true
            }
        }

        // 正在待答的问卷也属于当前操作，先保留；历史问卷只使用后续剩余预算。
        val (activeQuestions, historicalQuestions) = state.agentQuestions.partition { !it.isHistorical() }
        val activeQuestionsProjection = budgetWholeQuestions(activeQuestions, remaining, String::length)
        remaining -= activeQuestionsProjection.encodedSize
        for (index in candidates.indices.reversed()) {
            if (!selected[index] && !retain(index)) break
        }
        val historicalQuestionsProjection = budgetWholeQuestions(historicalQuestions, remaining, String::length)

        // 分组预算后按原顺序回填问卷，避免历史卡与待答卡在时间线中互换位置。
        val selectedQuestionIds = buildSet {
            activeQuestionsProjection.cards.forEach { add(it.id.value) }
            historicalQuestionsProjection.cards.forEach { add(it.id.value) }
        }
        val projectedQuestions = state.agentQuestions.filter { it.id.value in selectedQuestionIds }
        val timeline = candidates.filterIndexed { i, _ -> selected[i] }
        val projected = base.copy(
            timeline = timeline,
            timelineTruncated = state.timelineTruncated || timeline.size < entries.size,
            agentQuestions = projectedQuestions,
            agentQuestionsTruncated = state.agentQuestionsTruncated ||
                activeQuestionsProjection.truncated || historicalQuestionsProjection.truncated,
            bridgeContentOmitted = base.bridgeContentOmitted || requiredOmitted,
        )
        return messageWithinBudget(token, projected, MAX_MESSAGE_BYTES) ?: fallback(token, state, entries.isNotEmpty())
    }

    private fun AgentQuestionCard.isHistorical(): Boolean = when (state) {
        AgentQuestionState.ANSWERED,
        AgentQuestionState.CANCELLED,
        AgentQuestionState.CLOSED -> true

        else -> false
    }

    /** 系统繁忙导致发送超限时，保留身份和回执，最多补发一次小帧。 */
    fun fallback(token: String, state: AssistantStateDto, hasTimeline: Boolean): Message? {
        val reduced = state.copy(
            timeline = emptyList(),
            timelineTruncated = hasTimeline || state.timeline.isNotEmpty() || state.timelineTruncated,
            agentQuestions = emptyList(),
            agentQuestionsTruncated = state.agentQuestions.isNotEmpty() || state.agentQuestionsTruncated,
            bridgeContentOmitted = true,
        )
        val maxChars = (FALLBACK_MESSAGE_BYTES - ENVELOPE_BYTES) / 2
        return messageWithinBudget(token, fitBase(reduced, maxChars), FALLBACK_MESSAGE_BYTES)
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

    private fun reservedLength(base: AssistantStateDto): Int = encodeState(base.copy(
        timelineTruncated = false,
        agentQuestionsTruncated = true,
        bridgeContentOmitted = true,
    )).length

    private fun messageWithinBudget(token: String, state: AssistantStateDto, limit: Int): Message? {
        val payload = encodeState(state)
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
