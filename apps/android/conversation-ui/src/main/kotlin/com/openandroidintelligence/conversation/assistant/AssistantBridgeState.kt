package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.ComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.sanitizer.OaiDeviceContext
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.gateway.remote.protocol.isDeviceFieldExample
import org.json.JSONObject

/** 把状态编码为有整帧预算的 JSON。重试使用更小的预算并省略补丁正文。 */
fun encodeState(state: AssistantStateDto, protectedMessageId: String? = null, retry: Boolean = false): String =
    AssistantBridgeFrameBudget(retry, protectedMessageId).encode(state)

internal fun stateToJson(state: AssistantStateDto): JSONObject = JSONObject().apply {
    put("version", state.version)
    put("revision", state.revision)
    put("connected", state.connected)
    put("sessionReady", state.sessionReady)
    state.account?.let { put("account", it.toJson()) }
    state.sessionId?.let { put("sessionId", it) }
    put("generation", state.generation)
    state.generationId?.let { put("generationId", it) }
    put("composer", state.composer)
    put("creatingThread", state.creatingThread)
    put("draft", state.draft)
    state.activeThread?.let { put("activeThread", it) }
    writeInteractionState(state)
    put("timeline", state.timeline.toJsonArray { entry -> entry.toJson() })
    put("timelineTruncated", state.timelineTruncated)
    put("attachments", state.attachments.toJsonArray { attachment -> attachment.toJson() })
    state.attachmentSlotAvailable?.let { put("attachmentSlotAvailable", it) }
    writeStateDetails(state)
}

private fun JSONObject.writeInteractionState(state: AssistantStateDto) {
    state.questionNavigationEpoch?.let { put("questionNavigationEpoch", it) }
    if (state.sessionReady && state.activeThread != null) state.reading?.let { put("reading", it.toReadingJson()) }
    if (state.agentQuestions.isNotEmpty()) put("agentQuestions", state.agentQuestions.toJsonArray { it.toQuestionJson() })
    if (state.agentQuestionsTruncated) put("agentQuestionsTruncated", true)
    if (state.bridgeContentOmitted) put("bridgeContentOmitted", true)
    if (state.bridgeComposerOmitted) put("bridgeComposerOmitted", true)
    if (state.canRetryTimeline) put("canRetryTimeline", true)
}

private fun JSONObject.writeStateDetails(state: AssistantStateDto) {
    state.notice?.let { put("notice", it.toJson()) }
    put("appearance", state.appearance.toJson())
    state.handoff?.let { put("handoff", it.toJson()) }
    state.sendReceipt?.let { put("sendReceipt", it.toJson()) }
    state.turnFileChangesByGeneration.toFileChangeSummariesJson()?.let { put("turnFileChangesByGeneration", it) }
}

/**
 * 解析 JSON 状态。
 *
 * 根不是对象、版本不是 v2，或任何解析异常时返回 null；绝不返回一个"默认状态"
 * 来冒充成功解析。
 */
fun decodeState(payload: String): AssistantStateDto? = runCatching {
    val root = JSONObject(payload)
    // 未知版本整帧丢弃：调用方保留上一帧，而不是把新格式误读成旧字段。
    if (root.optInt("version", -1) != ASSISTANT_BRIDGE_VERSION) null else parseState(root)
}.getOrNull()

private fun parseState(root: JSONObject): AssistantStateDto = AssistantStateDto(
    version = ASSISTANT_BRIDGE_VERSION,
    revision = root.optLong("revision", 0L),
    connected = root.optBoolean("connected", false),
    account = root.optJSONObject("account")?.toAccountDto(),
    sessionId = root.stringOrNull("sessionId"),
    generation = root.stringOrEmpty("generation").ifBlank { GenerationState.IDLE.name },
    generationId = root.stringOrNull("generationId"),
    composer = root.stringOrEmpty("composer").ifBlank { ComposerState.EDITING.name },
    creatingThread = root.optBoolean("creatingThread", false),
    draft = root.stringOrEmpty("draft"),
    activeThread = root.stringOrNull("activeThread"),
    questionNavigationEpoch = (root.opt("questionNavigationEpoch") as? Number)?.toLong()?.takeIf { it >= 0L },
    reading = root.optJSONObject("reading")?.decodeReadingState(),
    agentQuestions = root.optJSONArray("agentQuestions").objects().mapNotNull { question ->
        runCatching { question.toQuestionCard() }.getOrNull()
    }.filter { it.conversationId == root.stringOrNull("activeThread") },
    agentQuestionsTruncated = root.optBoolean("agentQuestionsTruncated"),
    bridgeContentOmitted = root.optBoolean("bridgeContentOmitted"),
    bridgeComposerOmitted = root.optBoolean("bridgeComposerOmitted"),
    canRetryTimeline = root.optBoolean("canRetryTimeline"),
    timeline = root.optJSONArray("timeline").objects().map { it.toTimelineEntryDto() },
    timelineTruncated = root.optBoolean("timelineTruncated", false),
    attachments = root.optJSONArray("attachments").objects().map { it.toAttachmentDto() },
    attachmentSlotAvailable = root.opt("attachmentSlotAvailable") as? Boolean,
    notice = root.optJSONObject("notice")?.toNoticeDto(),
    appearance = root.optJSONObject("appearance")?.toAppearanceDto() ?: AssistantAppearanceDto(),
    handoff = root.optJSONObject("handoff")?.toHandoffDto(),
    sessionReady = root.optBoolean("sessionReady", root.optBoolean("connected", false)),
    sendReceipt = root.optJSONObject("sendReceipt")?.let { receipt ->
        receipt.stringOrNull("requestId")?.takeIf(String::isNotBlank)?.let { requestId ->
            AssistantSendReceiptDto(requestId, receipt.stringOrNull("clientMessageId"))
        }
    },
    turnFileChangesByGeneration = root.optJSONObject("turnFileChangesByGeneration").toTurnFileChangeSummaryDtos(),
)

/** 按原轮次身份还原文件变更，包括显式清空的权威摘要。 */
fun decodeTurnFileChanges(dto: AssistantStateDto): Map<String, TurnFileChangeSummary> =
    dto.turnFileChangesByGeneration.mapValues { (_, summary) -> summary.toTurnFileChangeSummary() }

/** 把状态里的时间线投影还原为界面使用的 [TimelineEntry]，并经过统一上下文过滤管线兜底。 */
fun decodeTimeline(dto: AssistantStateDto): List<TimelineEntry> =
    dto.timeline.mapIndexed { index, row ->
        val entry = row.toTimelineEntry()
        if (entry.text.isEmpty() && row.startsFieldExample(dto.timeline.getOrNull(index + 1))) entry.copy(text = row.text)
        else entry
    }.filterNot { entry ->
        val isLocalSynthetic = entry.approval != null || entry.systemThreadId != null || entry.executionFact
        ContextInjectionFilter.shouldDropMessage(
            text = entry.text,
            hasAttachments = entry.attachments.isNotEmpty(),
            hasSteps = entry.hasExecutionSteps,
            hasReasoning = entry.hasReasoningSteps,
            isMeta = false,
            sender = entry.sender,
            isLocalSyntheticHint = isLocalSynthetic,
        )
    }

/** 逐行兜底过滤时须保留主进程已判定的普通示例。预算截断、跨轮次和真实设备来源均不恢复。 */
private fun AssistantTimelineEntryDto.startsFieldExample(next: AssistantTimelineEntryDto?): Boolean {
    if (next == null || generationId == null || generationId != next.generationId) return false
    if (!wholeUserText() || !next.wholeUserText()) return false
    if (!ContextInjectionFilter.hasTruncatedOaiDeviceContext(text) || OaiDeviceContext.CLOSE !in next.text) return false
    return isDeviceFieldExample(text + next.text)
}

private fun AssistantTimelineEntryDto.wholeUserText() = sender == "user" && !streaming && !textTruncated
