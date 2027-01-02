package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.ConversationFolder
import com.openandroidintelligence.conversation.ports.ConversationOrganization
import com.openandroidintelligence.conversation.ports.ConversationSortMode
import com.openandroidintelligence.conversation.ports.ConversationSummary
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.ports.StreamAttemptPosition
import com.openandroidintelligence.gateway.remote.question.withConfirmedReplyFrom
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

private fun str(o: JsonValue.JObject, key: String) = JsonFields.string(o,key) ?: error("MIRROR_CORRUPTED")

internal fun bodyOrigin(o: JsonValue.JObject): MessageBodyOrigin =
    JsonFields.string(o,"bodyOrigin")?.let { name -> MessageBodyOrigin.entries.firstOrNull { it.name == name } }
        ?: MessageBodyOrigin.UNVERIFIED

internal fun parts(value: List<MessagePart>) = value.map { p -> when(p) {
    is MessagePart.Text -> mapOf("type" to "text","text" to p.value)
    is MessagePart.Attachment -> mapOf("type" to "attachment","id" to p.draftId.value,"name" to p.filename,"mediaType" to p.mediaType,
        "sizeBytes" to p.sizeBytes,"sha256" to p.sha256)
    is MessagePart.Command -> mapOf("type" to "command","text" to p.rawText,"catalogVersion" to p.catalogVersion?.value)
} }
internal fun decodeParts(o: JsonValue.JObject, key: String = "parts") = JsonFields.objects(o, key).map { p -> when(str(p,"type")) {
    "text" -> MessagePart.Text(str(p,"text"))
    "attachment" -> MessagePart.Attachment(AttachmentDraftId(str(p,"id")),str(p,"name"),str(p,"mediaType"),
        JsonFields.long(p,"sizeBytes"),JsonFields.string(p,"sha256"))
    "command" -> MessagePart.Command(str(p,"text"),JsonFields.string(p,"catalogVersion")?.let(::CatalogVersion))
    else -> error("MIRROR_CORRUPTED")
} }
internal fun encodeExecutionStep(step: NativeExecutionStep): Map<String, Any?> = mapOf(
    "stepId" to step.stepId, "eventId" to step.eventId, "toolName" to step.toolName,
    "arguments" to step.arguments, "output" to step.output, "status" to step.status.name,
    "revision" to step.revision, "sourceMessageId" to step.sourceMessageId,
    "occurredAt" to step.occurredAt, "orderSequence" to step.orderSequence,
    "fileChanges" to step.fileChanges.map(::encodeFileChange),
)
internal fun decodeExecutionStep(step: JsonValue.JObject) = NativeExecutionStep(
    str(step, "stepId"), str(step, "eventId"), str(step, "toolName"), str(step, "arguments"),
    JsonFields.string(step, "output"),
    NativeExecutionStatus.valueOf(str(step, "status")),
    JsonFields.long(step, "revision") ?: 0L,
    JsonFields.string(step, "sourceMessageId"),
    JsonFields.long(step, "occurredAt"),
    JsonFields.long(step, "orderSequence"),
    fileChanges = JsonFields.objects(step, "fileChanges").map(::decodeFileChange),
)
internal fun message(m: TimelineMessage): Map<String,Any?> = mapOf("id" to m.id,"sender" to m.sender,"parts" to parts(m.parts),
    "timestamp" to m.timestamp,"state" to m.state,"conversationId" to m.conversationId?.value,"errorCode" to m.errorCode,
    "batchId" to m.batchId,"clientMessageId" to m.clientMessageId?.value,"localSubmissionFailure" to m.localSubmissionFailure,
    "contentRevision" to m.contentRevision,"generationId" to m.generationId,"localPlaceholder" to m.localPlaceholder,
    "isMeta" to m.isMeta,"visibility" to m.visibility,"messageType" to m.messageType,
    "rawParts" to m.rawParts?.let(::parts),
    "reasoning" to m.reasoning.map { mapOf("id" to it.id, "text" to it.text, "bodyOffset" to it.bodyOffset, "complete" to it.complete) },
    "executionSteps" to m.executionSteps.map(::encodeExecutionStep),
    "timelineSteps" to m.timelineSteps.map { step -> when (step) {
        is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep -> mapOf(
            "kind" to "thinking", "stepId" to step.stepId, "text" to step.text,
            "bodyOffset" to step.bodyOffset, "complete" to step.complete, "orderIndex" to step.orderIndex,
        )
        is com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep -> mapOf(
            "kind" to "tool_call", "bodyOffset" to step.bodyOffset, "orderIndex" to step.orderIndex,
            "step" to encodeExecutionStep(step.step),
        )
    } },
    "archiveRequestIds" to m.archiveRequestIds.takeIf { it.isNotEmpty() }?.toList(),
    "olderHistoryOnly" to m.olderHistoryOnly, "sentAfterSequence" to m.sentAfterSequence,
    "localOrderSource" to m.localOrderSource,
    "orderSequence" to m.orderSequence,"bodyOrigin" to m.bodyOrigin.name,"hasUnverifiedBody" to m.hasUnverifiedBody,
    "verifiedBodyRevision" to m.verifiedBodyRevision,"failure" to m.failure?.let(::encodeFailure),
    "hasHiddenBodyBlocks" to m.hasHiddenBodyBlocks,
    "executionPrefixIds" to m.executionPrefixIds.takeIf { it.isNotEmpty() },
    "streamAttempt" to m.streamAttemptPosition?.let { mapOf("turn" to it.turn, "step" to it.step,
        "start" to it.startedAfterSequence, "attemptId" to it.attemptId, "blockKeys" to it.blockKeys.toList()) },
    "replyPhase" to m.replyPhase.name, "historySequence" to m.historySequence, "endsExecutionSegment" to m.endsExecutionSegment)
internal fun decodeMessage(o: JsonValue.JObject) = TimelineMessage(str(o,"id"),str(o,"sender"),decodeParts(o),
    JsonFields.long(o,"timestamp") ?: 0L,str(o,"state"),JsonFields.string(o,"conversationId")?.let(::ConversationId),
    JsonFields.string(o,"errorCode"),JsonFields.string(o,"batchId"),JsonFields.string(o,"clientMessageId")?.let(::ClientMessageId),
    JsonFields.string(o,"localSubmissionFailure"),JsonFields.long(o,"contentRevision"),JsonFields.string(o,"generationId"),
    localPlaceholder=JsonFields.bool(o,"localPlaceholder") ?: false,
    executionPrefixIds=JsonFields.strings(o, "executionPrefixIds"),
    streamAttemptPosition=decodeStreamAttempt(JsonFields.obj(JsonFields.field(o, "streamAttempt"))),
    reasoning=JsonFields.objects(o,"reasoning").map(::decodeReasoning),
    isMeta=JsonFields.bool(o,"isMeta") ?: false,
    visibility=JsonFields.string(o,"visibility"),
    messageType=JsonFields.string(o,"messageType"),
    rawParts=(JsonFields.field(o, "rawParts") as? JsonValue.JArray)?.let { decodeParts(o, "rawParts") },
    executionSteps=JsonFields.objects(o,"executionSteps").map(::decodeExecutionStep),
    timelineSteps=JsonFields.objects(o,"timelineSteps").mapNotNull(::decodeTimelineStep),
    archiveRequestIds = JsonFields.strings(o, "archiveRequestIds").toSet(),
    olderHistoryOnly = JsonFields.bool(o, "olderHistoryOnly") == true,
    sentAfterSequence = JsonFields.long(o, "sentAfterSequence"),
    localOrderSource = JsonFields.string(o, "localOrderSource"),
    orderSequence=JsonFields.long(o,"orderSequence"),bodyOrigin=bodyOrigin(o),
    hasUnverifiedBody=JsonFields.bool(o,"hasUnverifiedBody") == true,
    verifiedBodyRevision=JsonFields.long(o,"verifiedBodyRevision"),failure=decodeFailure(o),
    hasHiddenBodyBlocks=JsonFields.bool(o,"hasHiddenBodyBlocks") == true,
    replyPhase=ReplyPhase.entries.firstOrNull { it.name == JsonFields.string(o,"replyPhase") } ?: ReplyPhase.UNKNOWN,
    historySequence=JsonFields.long(o,"historySequence"), endsExecutionSegment=JsonFields.bool(o,"endsExecutionSegment") == true)

private fun decodeReasoning(block: JsonValue.JObject) = MessageReasoning(
    str(block,"id"), str(block,"text"), JsonFields.int(block,"bodyOffset") ?: error("MIRROR_CORRUPTED"),
    JsonFields.bool(block,"complete") ?: error("MIRROR_CORRUPTED"),
)

private fun decodeTimelineStep(item: JsonValue.JObject): ExecutionTimelineStep? = when (JsonFields.string(item,"kind")) {
        "thinking" -> com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ThinkingStep(
            stepId = str(item,"stepId"),
            text = str(item,"text"),
            bodyOffset = JsonFields.int(item,"bodyOffset") ?: 0,
            complete = JsonFields.bool(item,"complete") ?: true,
            orderIndex = JsonFields.int(item,"orderIndex") ?: 0,
        )
        "tool_call" -> (JsonFields.field(item,"step") as? JsonValue.JObject)?.let { step ->
            com.openandroidintelligence.conversation.model.ExecutionTimelineStep.ToolCallStep(
                step = decodeExecutionStep(step),
                bodyOffset = JsonFields.int(item,"bodyOffset") ?: 0,
                orderIndex = JsonFields.int(item,"orderIndex") ?: 0,
            )
        }
        else -> null
}

internal fun encodeThread(t: ConversationSummary) = mapOf("id" to t.id.value,"title" to t.title,"updatedAt" to t.updatedAt,"archived" to t.archived)
internal fun decodeThread(o: JsonValue.JObject) = ConversationSummary(ConversationId(str(o,"id")),str(o,"title"),JsonFields.long(o,"updatedAt") ?: 0L,JsonFields.bool(o,"archived") ?: false)
internal fun encodeOrganization(value: ConversationOrganization) = mapOf("revision" to value.revision,"sortMode" to value.sortMode.wireValue,
    "customOrder" to value.customOrder,"folders" to value.folders.map { mapOf("folderId" to it.folderId,"name" to it.name) },"assignments" to value.assignments)
internal fun decodeOrganization(value: JsonValue.JObject) = ConversationOrganization(
    JsonFields.long(value,"revision") ?: 0L,
    ConversationSortMode.entries.firstOrNull { it.wireValue == JsonFields.string(value,"sortMode") } ?: error("MIRROR_CORRUPTED"),
    JsonFields.strings(value,"customOrder"),JsonFields.objects(value,"folders").map { ConversationFolder(str(it,"folderId"),str(it,"name")) },
    JsonFields.obj(JsonFields.field(value,"assignments"))?.fields.orEmpty().associate { (id,folder) -> id to ((folder as? JsonValue.JString)?.value ?: error("MIRROR_CORRUPTED")) })

internal fun SqliteConversationRecords.readTimelineRow(id: String, messageId: String): TimelineMessage? =
    readTimelineMessageRecord(id, messageId)?.let { bytes ->
        try {
            val row = decodeTimelineRow(bytes)
            check(row.id == messageId && row.conversationId?.value?.let { it == id } != false) { "MIRROR_SCOPE_MISMATCH" }
            row
        } finally {
            bytes.fill(0)
        }
    }

internal fun SqliteConversationRecords.retainLiveRows(id: String, liveIds: List<String>, page: TimelinePage): List<String> {
    val included = page.messages.mapTo(hashSetOf()) { it.id }
    return liveIds.filterNot { it in included || it in page.deletedMessageIds }.filter { readTimelineRow(id, it) != null }
}

/** 同一行的已确认终答和归档顺序在旧格式快照缺省时继续有效。 */
internal fun TimelineMessage.retainingTimelineEvidence(previous: TimelineMessage?): TimelineMessage {
    if (previous == null) return this
    return retainingReplyEvidence(previous).copy(
        historySequence = historySequence ?: previous.historySequence,
        localOrderSource = if (previous.orderSequence != null) previous.localOrderSource else localOrderSource,
        archiveRequestIds = archiveRequestIds.ifEmpty { previous.archiveRequestIds },
        sentAfterSequence = sentAfterSequence ?: previous.sentAfterSequence,
        orderSequence = previous.orderSequence ?: orderSequence)
}

internal fun TimelineMessage.addingOlderTimelineEvidence(previous: TimelineMessage): TimelineMessage =
    copy(replyPhase = previous.replyPhase.mergeEvidence(replyPhase),
        localOrderSource = if (orderSequence != null) localOrderSource else previous.localOrderSource,
        archiveRequestIds = archiveRequestIds.ifEmpty { previous.archiveRequestIds },
        sentAfterSequence = sentAfterSequence ?: previous.sentAfterSequence,
        historySequence = historySequence ?: previous.historySequence, orderSequence = orderSequence ?: previous.orderSequence)
        .retainingExecutionBoundary(previous)
        .addingConfirmedQuestionAnswers(previous)

/** 独立工具行使用兼容来源，仍须核对原消息、会话和原生轮次。 */
private fun TimelineMessage.matchesQuestionOwner(incoming: TimelineMessage) =
    id == incoming.id && conversationId == incoming.conversationId && !generationId.isNullOrBlank() &&
        generationId == incoming.generationId && sender == "assistant" && incoming.sender == sender

/** 旧页正文仍由本机版本保护。问答回执按原会话、轮次和调用身份补到两种步骤表示中。 */
internal fun TimelineMessage.addingConfirmedQuestionAnswers(incoming: TimelineMessage): TimelineMessage {
    if (!matchesQuestionOwner(incoming) || incoming.hasUnverifiedBody || incoming.hasHiddenBodyBlocks || incoming.isDeleted) return this
    val records = (incoming.executionSteps + incoming.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().map { it.step })
        .filter { it.toolName == "ask_user_question" }.distinct().groupBy { it.stepId }
    if (records.isEmpty()) return this
    fun complete(step: NativeExecutionStep) = records[step.stepId]?.singleOrNull()?.let(step::withConfirmedReplyFrom) ?: step
    return copy(
        executionSteps = executionSteps.map(::complete),
        timelineSteps = timelineSteps.map { if (it is ExecutionTimelineStep.ToolCallStep) it.copy(step = complete(it.step)) else it },
    )
}

private fun decodeTimelineRow(bytes: ByteArray): TimelineMessage =
    decodeMessage(JsonFields.obj(Json.parse(bytes.decodeToString())) ?: throw MirrorRecordCorruptionException())

private fun decodeStreamAttempt(value: JsonValue.JObject?): StreamAttemptPosition? {
    if (value == null) return null
    val turn = JsonFields.long(value, "turn") ?: return null
    val step = JsonFields.long(value, "step") ?: return null
    val start = JsonFields.long(value, "start") ?: return null
    return StreamAttemptPosition(turn, step, start, JsonFields.string(value, "attemptId"),
        JsonFields.strings(value, "blockKeys").toSet()).takeIf { turn > 0 && step > 0 && start >= 0 }
}
