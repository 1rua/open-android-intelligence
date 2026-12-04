package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.JsonValue

private val codexUserArchiveSource = obj("kind" to "user")
private val codexAssistantArchiveSource = obj("kind" to "model")
internal val ATTACHMENT_BLOCK_TYPES = setOf("image", "file")
internal val TEXT_BLOCK_TYPES = setOf("text", "input_text", "output_text")
internal val ASSISTANT_BODY_BLOCK_TYPES = TEXT_BLOCK_TYPES + setOf("reasoning", "thinking", "thought")

/** 只在 Codex 历史接口内，核对线程身份后补正文来源，并记录依赖归档兜底的行。 */
internal fun RemoteHistoryPage.withCodexArchiveBodies(result: JsonValue, sessionId: String): RemoteHistoryPage {
    val archiveId = result.at("header")?.text("id") ?: return this
    if (archiveId != "codex:$sessionId") throw RemoteSessionException("REMOTE_INVALID_HISTORY")
    val fallbackIndexes = mutableSetOf<Int>()
    val updated = records.mapIndexed { index, record ->
        val fallback = record.codexArchiveFallback() ?: return@mapIndexed record
        fallbackIndexes += index
        fallback
    }
    return copy(records = updated, codexArchiveFallbackIndexes = fallbackIndexes)
}

internal fun RemoteHistoryPage.codexArchiveFallbackMessageId(index: Int): String? {
    if (index !in codexArchiveFallbackIndexes) return null
    val data = records.getOrNull(index)?.at("event")?.at("data") ?: return null
    return (data.at("message") ?: data).nonBlankText("id")
}

private fun JsonValue.codexArchiveFallback(): JsonValue? {
    val record = this as? JsonValue.JObject ?: return null
    val event = record.at("event") as? JsonValue.JObject ?: return null
    if (!record.isCodexArchiveAppend(event)) return null
    val data = event.at("data") as? JsonValue.JObject ?: return null
    val updated = when (event.text("type")) {
        "user/message" -> data.codexUserArchiveFallback()
        "assistant/message" -> data.codexAssistantArchiveFallback()
        else -> null
    } ?: return null
    if (updated === data) return record
    return record.replacingArchiveField("event", event.replacingArchiveField("data", updated))
}

private fun JsonValue.isCodexArchiveAppend(event: JsonValue): Boolean =
    text("type") == "event" && event.text("surfaceOp") == "append" && (event.number("seq") ?: -1) >= 0 &&
        listOf(this, event).none { RemoteBodyVisibility.isHidden(it) || RemoteBodyVisibility.declaresBodySource(it) }

private fun JsonValue.JObject.codexUserArchiveFallback(): JsonValue.JObject? {
    if (at("message") != null || text("role") != "user" || nonBlankText("id") == null) return null
    if (!RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = false)) return null
    val updated = withPlainArchivedBodies(codexUserArchiveSource)
    return updated.takeIf { it !== this || hasArchiveAttachment(JsonValue::inheritsCodexUserAttachmentSource) }
}

private fun JsonValue.JObject.codexAssistantArchiveFallback(): JsonValue.JObject? {
    val message = at("message") as? JsonValue.JObject ?: return null
    if (message.text("role") != "assistant" || message.nonBlankText("id") == null) return null
    val source = message.at("source") ?: return null
    if (source.text("kind") != "model" || source.text("provider") != "codex") return null
    if (!allowsCodexItemBody(this, message)) return null
    val updated = message.withPlainArchivedBodies(codexAssistantArchiveSource, allowReasoning = true)
    if (updated !== message) return replacingArchiveField("message", updated)
    return takeIf { message.hasArchiveAttachment { !RemoteBodyVisibility.hasAssistantBlockSource(it) } }
}

/** 旧 Host 的附件可由外层消息通过校验，即使正文没有发生改写也需要跟踪。 */
private fun JsonValue.hasArchiveAttachment(dependsOnArchive: (JsonValue) -> Boolean): Boolean =
    archiveBlocks().any { block -> block.isVisibleArchiveAttachment() && dependsOnArchive(block) }

private fun JsonValue.inheritsCodexUserAttachmentSource(): Boolean =
    at("attachment")?.nonBlankText("attachmentId") != null && RemoteBodyVisibility.sourceKind(this) != "user" &&
        RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = true)

internal fun allowsCodexItemBody(envelope: JsonValue, item: JsonValue): Boolean =
    RemoteBodyVisibility.allowsAssistantBody(envelope) && RemoteBodyVisibility.allowsAssistantBody(item)

internal fun JsonValue.hasHiddenCodexArchiveBody(): Boolean =
    at("event")?.at("data")?.let { (it.at("message") ?: it).archiveBlocks() }.orEmpty().any {
        it.text("type") in ASSISTANT_BODY_BLOCK_TYPES && RemoteBodyVisibility.isHidden(it)
    }

/** 附件和工具已确认的行也可能从未确认正文。 */
internal fun TimelineMessage.lacksVerifiedCodexBody(): Boolean = hasUnverifiedBody && state != "STREAMING" &&
    (bodyVisibilityRevision == 0L || parts.codexBodyText().isBlank())

/** 为核对正文前缀，只读取所有可见正文块均通过来源校验的归档。 */
internal fun JsonValue.verifiedCodexArchiveText(): String {
    val message = at("event")?.at("data")?.at("message") ?: return ""
    val parts = mutableListOf<MessagePart.Text>()
    for (block in message.archiveBlocks()) {
        if (block.text("type") !in TEXT_BLOCK_TYPES || !RemoteBodyVisibility.allowsAssistantBody(block)) continue
        val text = block.text("text")?.takeIf(String::isNotEmpty) ?: continue
        if (!RemoteBodyVisibility.hasAssistantBlockSource(block)) return ""
        parts += MessagePart.Text(text)
    }
    return ContextInjectionFilter.sanitizeParts(parts).parts.codexBodyText()
}

private fun List<MessagePart>.codexBodyText(): String = filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

/** Codex 的归档序号和轮次号在本次快照内对应，完成记录必须在正文之后。 */
internal class CodexArchiveCompletion(private val history: RemoteHistoryPage) {
    private val completedTurns by lazy { history.records.mapNotNull { it.completedCodexTurn() }.toMap() }

    fun confirms(record: JsonValue, previous: TimelineMessage): Boolean {
        if (previous.generationId != null && previous.generationId == history.activeGenerationId) return false
        val event = record.at("event") ?: return false
        val turn = event.at("data")?.number("turn") ?: return false
        val seq = event.number("seq") ?: return false
        return completedTurns[turn]?.let { it > seq } == true
    }
}

private fun JsonValue.completedCodexTurn(): Pair<Long, Long>? {
    val event = at("event") ?: return null
    if (text("type") != "event" || event.text("type") != "turn/end") return null
    if (RemoteBodyVisibility.isHidden(this) || RemoteBodyVisibility.isHidden(event)) return null
    val data = event.at("data") ?: return null
    if (data.at("reason")?.text("kind") != "completed") return null
    val turn = data.number("turn") ?: return null
    val seq = event.number("seq") ?: return null
    return turn to seq
}

internal fun RemoteTimelineProjection.completeCodexArchiveStream(
    previous: TimelineMessage,
    record: JsonValue,
    completion: CodexArchiveCompletion,
): TimelineMessage? {
    if (previous.state != "STREAMING" || !completion.confirms(record, previous)) return null
    val prefix = previous.parts.codexBodyText()
    if (prefix.isBlank()) return null
    val body = record.verifiedCodexArchiveText()
    if (!body.startsWith(prefix)) return null
    // 在同一消息内补齐已核对的后缀，沿用实时身份和原有分段位置。
    val lastText = previous.parts.indexOfLast { it is MessagePart.Text }
    val parts = previous.parts.mapIndexed { index, part ->
        if (index == lastText && part is MessagePart.Text) MessagePart.Text(part.value + body.substring(prefix.length)) else part
    }
    return previous.copy(parts = parts, rawParts = null, state = "CONFIRMED", contentRevision = nextRevision(),
        hasUnverifiedBody = false, verifiedBodyRevision = null)
}

internal fun TimelineMessage.withPriorCodexAttachments(previous: TimelineMessage): TimelineMessage {
    val attachments = previous.parts.filterIsInstance<MessagePart.Attachment>()
    return copy(parts = parts.addArchiveAttachments(attachments), rawParts = rawParts?.addArchiveAttachments(attachments))
}

/** 在已核验的归档行中，只取普通历史同样允许展示的附件。 */
internal fun RemoteTimelineProjection.mergeCodexArchiveAttachments(
    row: TimelineMessage,
    record: JsonValue,
    mediaRead: Long?,
): TimelineMessage {
    val event = record.at("event") ?: return row
    val data = event.at("data") ?: return row
    val message = data.at("message") ?: data
    val isUser = event.text("type") == "user/message"
    val mediaRevision = RemoteMediaRevision(row.id, event.number("seq"), historical = true, historyRead = mediaRead)
    val blocks = message.archiveBlocks().filter { it.isVisibleArchiveAttachment() && (!isUser || it.isAllowedCodexUserAttachment()) }
    if (blocks.isEmpty()) return row
    val attachments = projectArchiveAttachments(blocks, row, mediaRevision)
    return row.copy(parts = row.parts.addArchiveAttachments(attachments), rawParts = row.rawParts?.addArchiveAttachments(attachments))
}

private fun List<MessagePart>.addArchiveAttachments(attachments: List<MessagePart.Attachment>): List<MessagePart> {
    val ids = mutableSetOf<AttachmentDraftId>()
    return (this + attachments).filter { it !is MessagePart.Attachment || ids.add(it.draftId) }
}

private fun JsonValue.archiveBlocks(): List<JsonValue> = array("content") ?: array("input").orEmpty()

private fun JsonValue.isVisibleArchiveAttachment(): Boolean =
    text("type") in ATTACHMENT_BLOCK_TYPES && !RemoteBodyVisibility.isHidden(this)

private fun JsonValue.isAllowedCodexUserAttachment(): Boolean =
    RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = at("attachment")?.nonBlankText("attachmentId") != null)
