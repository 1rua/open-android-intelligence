package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.ApprovalOptionStyle
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import org.json.JSONArray
import org.json.JSONObject

internal fun AssistantAccountDto.toJson(): JSONObject = JSONObject().apply {
    put("profileId", profileId)
    put("accountId", accountId)
    put("agentName", agentName)
}

internal fun AssistantNoticeDto.toJson(): JSONObject = JSONObject().apply {
    put("code", code)
    put("message", message)
}

internal fun AssistantHandoffDto.toJson(): JSONObject = JSONObject().apply {
    put("handoffId", handoffId)
    put("state", state)
    put("reason", reason)
    conversationId?.let { put("conversationId", it) }
    put("profileId", profileId)
    put("accountId", accountId)
    agentId?.let { put("agentId", it) }
    put("skippedAttachments", skippedAttachments)
}

internal fun JSONObject.toHandoffDto(): AssistantHandoffDto {
    val parsed = AssistantHandoffState.of(stringOrNull("state")) ?: AssistantHandoffState.PENDING
    return AssistantHandoffDto(
        // 未知状态按 PENDING 处理：调用方会继续等待并在超时后失败关闭，
        // 绝不把没读懂的字面量升格成一次成功的交接。
        handoffId = stringOrEmpty("handoffId"),
        state = parsed.wireValue,
        reason = stringOrEmpty("reason"),
        conversationId = stringOrNull("conversationId"),
        profileId = stringOrEmpty("profileId"),
        accountId = stringOrEmpty("accountId"),
        agentId = stringOrNull("agentId"),
        skippedAttachments = optInt("skippedAttachments", 0).coerceAtLeast(0),
    )
}

internal fun AssistantSendReceiptDto.toJson(): JSONObject = JSONObject().apply {
    put("requestId", requestId)
    clientMessageId?.let { put("clientMessageId", it) }
}

internal fun AssistantAppearanceDto.toJson(): JSONObject = JSONObject().apply {
    put("theme", theme)
    put("dynamicColor", dynamicColor)
    put("palette", palette)
    put("reduceMotion", reduceMotion)
    put("streamingHapticFeedback", streamingHapticFeedback)
}

internal fun AssistantAttachmentDto.toJson(): JSONObject = JSONObject().apply {
    put("draftId", draftId)
    put("filename", filename)
    put("mediaType", mediaType)
    put("isImage", isImage)
    put("localKey", localKey)
    put("localState", localState)
}

internal fun AssistantApprovalOptionDto.toJson(): JSONObject = JSONObject().apply {
    put("choice", choice)
    label?.let { put("label", it) }
    put("style", style)
}

internal fun AssistantApprovalDto.toJson(): JSONObject = JSONObject().apply {
    put("approvalId", approvalId)
    put("state", state)
    put("command", command)
    put("reason", reason)
    put("expiresAt", expiresAt)
    put("options", options.toJsonArray { option -> option.toJson() })
}

internal fun AssistantTimelineEntryDto.toJson(): JSONObject = JSONObject().apply {
    put("id", id)
    put("sender", sender)
    put("text", text)
    put("streaming", streaming)
    put("textTruncated", textTruncated)
    put("attachments", attachments.toJsonArray { attachment -> attachment.toJson() })
    put("executionSteps", executionSteps.toJsonArray { step -> step.toExecutionStepJson() })
    writeTimelineStatus(this@toJson)
    writePresentation(this@toJson)
    if (snapshotTextLength > 0) put("snapshotTextLength", snapshotTextLength)
    put("reasoning", reasoning.toJsonArray { block -> JSONObject().apply {
        put("id", block.id); put("text", block.text); put("bodyOffset", block.bodyOffset); put("complete", block.complete)
    } })
    if (timelineSteps.isNotEmpty()) put("timelineSteps", timelineSteps.toJsonArray { it.timelineStepJson() })
    orderSequence?.let { put("orderSequence", it) }
    historySequence?.let { put("historySequence", it) }
    replyPhase?.let { put("replyPhase", it) }
    if (failureDiagnostic) put("failureDiagnostic", true)
}

internal fun JSONObject.writeTimelineStatus(entry: AssistantTimelineEntryDto) = with(entry) {
    approval?.let { put("approval", it.toJson()) }
    messageStatus?.let { put("messageStatus", it) }
    submissionFailureCode?.let { put("submissionFailureCode", it) }
    clientMessageId?.let { put("clientMessageId", it) }
    put("localPlaceholder", localPlaceholder)
    generationId?.let { put("generationId", it) }
    if (executionFact) put("executionFact", true)
    executionGenerationState?.let { put("executionGenerationState", it) }
}

internal fun JSONObject.writePresentation(entry: AssistantTimelineEntryDto) = with(entry) {
    presentationOrigin?.let { put("presentationOrigin", it); put("presentationRevision", presentationRevision) }
    if (toolPresentationOrigins.isNotEmpty()) put("toolPresentationOrigins", JSONObject(toolPresentationOrigins))
}

internal fun AssistantTimelineStepDto.timelineStepJson() = JSONObject().apply {
    put("kind", this@timelineStepJson.kind)
    put("stepId", this@timelineStepJson.stepId)
    put("bodyOffset", this@timelineStepJson.bodyOffset)
    put("orderIndex", this@timelineStepJson.orderIndex)
    if (this@timelineStepJson.kind == "thinking") {
        put("text", this@timelineStepJson.text)
        put("complete", this@timelineStepJson.complete)
    }
    this@timelineStepJson.tool?.let { put("tool", it.toExecutionStepJson()) }
}

/** 测量与编码共用同一份序列化，预算不会和实际 payload 走偏。 */
internal fun encodeTimelineEntry(dto: AssistantTimelineEntryDto): String = dto.toJson().toString()

internal fun encodeTimelineArray(entries: List<AssistantTimelineEntryDto>): String =
    entries.toJsonArray { entry -> entry.toJson() }.toString()

internal fun <T> List<T>.toJsonArray(encode: (T) -> JSONObject): JSONArray = JSONArray().apply {
    forEach { put(encode(it)) }
}

internal fun JSONObject.toAccountDto(): AssistantAccountDto = AssistantAccountDto(
    profileId = stringOrEmpty("profileId"),
    accountId = stringOrEmpty("accountId"),
    agentName = stringOrEmpty("agentName"),
)

internal fun JSONObject.toNoticeDto(): AssistantNoticeDto = AssistantNoticeDto(
    code = stringOrEmpty("code"),
    message = stringOrEmpty("message"),
)

internal fun JSONObject.toAppearanceDto(): AssistantAppearanceDto = AssistantAppearanceDto(
    theme = stringOrEmpty("theme").ifBlank { THEME_SYSTEM },
    dynamicColor = optBoolean("dynamicColor", true),
    palette = stringOrEmpty("palette").ifBlank { DEFAULT_PALETTE },
    reduceMotion = optBoolean("reduceMotion", false),
    streamingHapticFeedback = optBoolean("streamingHapticFeedback", true),
)

internal fun JSONObject.toAttachmentDto(): AssistantAttachmentDto = AssistantAttachmentDto(
    draftId = stringOrEmpty("draftId"),
    filename = stringOrEmpty("filename"),
    mediaType = stringOrEmpty("mediaType"),
    isImage = optBoolean("isImage", false),
    localKey = stringOrEmpty("localKey"),
    localState = stringOrEmpty("localState").ifBlank { AttachmentLocalState.PENDING.name },
)

private fun JSONObject.toApprovalOptionDto(): AssistantApprovalOptionDto = AssistantApprovalOptionDto(
    choice = stringOrEmpty("choice").ifBlank { ApprovalChoice.UNKNOWN.wireValue },
    label = stringOrNull("label"),
    style = stringOrEmpty("style").ifBlank { ApprovalOptionStyle.NEUTRAL.wireValue },
)

private fun JSONObject.toApprovalDto(): AssistantApprovalDto = AssistantApprovalDto(
    approvalId = stringOrEmpty("approvalId"),
    state = stringOrEmpty("state").ifBlank { APPROVAL_WAITING },
    command = stringOrEmpty("command"),
    reason = stringOrEmpty("reason"),
    expiresAt = optLong("expiresAt", 0L),
    options = optJSONArray("options").objects().map { it.toApprovalOptionDto() },
)

internal fun JSONObject.toTimelineEntryDto(): AssistantTimelineEntryDto = AssistantTimelineEntryDto(
    id = stringOrEmpty("id"),
    sender = stringOrEmpty("sender"),
    text = stringOrEmpty("text"),
    streaming = optBoolean("streaming", false),
    textTruncated = optBoolean("textTruncated", false),
    attachments = optJSONArray("attachments").objects().map { it.toAttachmentDto() },
    executionSteps = optJSONArray("executionSteps").objects().map { it.toExecutionStepDto() },
    approval = optJSONObject("approval")?.toApprovalDto(),
    messageStatus = stringOrNull("messageStatus"),
    submissionFailureCode = stringOrNull("submissionFailureCode"),
    clientMessageId = stringOrNull("clientMessageId"),
    localPlaceholder = optBoolean("localPlaceholder", false),
    generationId = stringOrNull("generationId"),
    executionFact = optBoolean("executionFact", false),
    executionGenerationState = stringOrNull("executionGenerationState"),
    presentationOrigin = stringOrNull("presentationOrigin"),
    presentationRevision = optLong("presentationRevision", 0L),
    snapshotTextLength = optInt("snapshotTextLength", 0),
    toolPresentationOrigins = optJSONObject("toolPresentationOrigins")?.let { origins ->
        origins.keys().asSequence().mapNotNull { stepId -> origins.stringOrNull(stepId)?.let { stepId to it } }.toMap()
    }.orEmpty(),
    reasoning = readReasoning(),
    timelineSteps = readTimelineSteps(),
    orderSequence = if (has("orderSequence") && !isNull("orderSequence")) optLong("orderSequence") else null,
    historySequence = (opt("historySequence") as? Number)?.toLong(),
    replyPhase = stringOrNull("replyPhase"),
    failureDiagnostic = optBoolean("failureDiagnostic"),
)

internal fun JSONObject.readReasoning() = optJSONArray("reasoning").objects().mapNotNull { block ->
        val id = block.stringOrNull("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val offset = block.optInt("bodyOffset", -1).takeIf { it >= 0 } ?: return@mapNotNull null
        AssistantReasoningDto(id, block.stringOrEmpty("text"), offset, block.optBoolean("complete", false))
    }

internal fun JSONObject.readTimelineSteps() = optJSONArray("timelineSteps").objects().mapNotNull { item ->
        val kind = item.stringOrNull("kind") ?: return@mapNotNull null
        val stepId = item.stringOrNull("stepId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        val offset = item.optInt("bodyOffset", 0).coerceAtLeast(0)
        val orderIndex = item.optInt("orderIndex", 0)
        when (kind) {
            "thinking" -> AssistantTimelineStepDto(
                kind = kind,
                stepId = stepId,
                bodyOffset = offset,
                orderIndex = orderIndex,
                text = item.stringOrEmpty("text"),
                complete = item.optBoolean("complete", true),
            )
            "tool_call" -> item.optJSONObject("tool")?.toExecutionStepDto()?.let { toolDto ->
                AssistantTimelineStepDto(
                    kind = kind,
                    stepId = stepId,
                    bodyOffset = offset,
                    orderIndex = orderIndex,
                    tool = toolDto,
                )
            }
            else -> null
        }
    }

/**
 * `optString` 对 JSON `null` 返回字符串 "null"；这里统一折成空串，
 * 避免界面出现字面量 "null"。
 */
internal fun JSONObject.stringOrEmpty(key: String): String = stringOrNull(key).orEmpty()

internal fun JSONObject.stringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).takeUnless { it == "null" }
}

internal fun JSONArray?.objects(): List<JSONObject> {
    val array = this ?: return emptyList()
    return (0 until array.length()).mapNotNull { index -> array.optJSONObject(index) }
}
