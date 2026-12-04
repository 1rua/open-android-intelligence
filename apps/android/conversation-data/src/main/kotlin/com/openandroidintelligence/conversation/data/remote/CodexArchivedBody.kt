package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.AttachmentDraftId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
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
    val fallbackRecords = mutableMapOf<Int, JsonValue?>()
    val updated = records.mapIndexed { index, record ->
        val fallback = record.codexArchiveFallback() ?: return@mapIndexed record
        fallbackRecords[index] = record.independentlySourcedCodexArchive()
        fallback
    }
    return copy(records = updated, origin = RemoteHistoryOrigin.CODEX_SESSION_HISTORY, codexArchiveFallbackRecords = fallbackRecords)
}

internal fun RemoteHistoryPage.codexArchiveFallbackMessageId(index: Int): String? {
    if (index !in codexArchiveFallbackRecords) return null
    val data = records.getOrNull(index)?.at("event")?.at("data") ?: return null
    return (data.at("message") ?: data).nonBlankText("id")
}

/** 归档兜底受撤回限制时，仍可重放能够独立核验来源的正文和附件。 */
private fun JsonValue.independentlySourcedCodexArchive(): JsonValue? {
    val envelope = objectValue()
    val event = envelope.at("event")?.objectValue() ?: return null
    val data = event.at("data")?.objectValue() ?: return null
    val isUser = event.text("type") == "user/message"
    val message = if (isUser) data else data.at("message")?.objectValue() ?: return null
    val blocks = message.archiveBlocks().filter { it.isIndependentCodexBlock(isUser) }
    if (blocks.isEmpty()) return null
    val field = if (message.array("content") != null) "content" else "input"
    val body = message.replacingArchiveField(field, JsonValue.JArray(blocks))
    val projected = if (isUser) body else data.replacingArchiveField("message", body)
    return envelope.replacingArchiveField("event", event.replacingArchiveField("data", projected))
}

private fun JsonValue.isIndependentCodexBlock(isUser: Boolean): Boolean = when {
    text("type") in ASSISTANT_BODY_BLOCK_TYPES -> RemoteBodyVisibility.isHidden(this) || hasCodexBodySource(isUser)
    isVisibleArchiveAttachment() -> hasCodexBodySource(isUser)
    else -> false
}

private fun JsonValue.hasCodexBodySource(isUser: Boolean): Boolean = if (isUser) {
    RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = false)
} else RemoteBodyVisibility.hasAssistantBlockSource(this)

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
internal fun TimelineMessage.lacksVerifiedCodexBody(): Boolean {
    if (state == "STREAMING" || bodyOrigin != MessageBodyOrigin.REMOTE_VISIBLE) return false
    val hasNoText = parts.codexBodyText().isBlank()
    return if (sender == "user") hasNoText && parts.any { it is MessagePart.Attachment }
    else hasUnverifiedBody && (bodyVisibilityRevision == 0L || hasNoText)
}

/** 为核对正文前缀，只读取所有可见正文块均通过来源校验的归档。 */
internal fun JsonValue.verifiedCodexArchiveText(): String {
    val event = at("event") ?: return ""
    val data = event.at("data") ?: return ""
    val isUser = event.text("type") == "user/message"
    val message = if (isUser) data else data.at("message") ?: return ""
    val parts = message.verifiedCodexArchiveParts(isUser) ?: return ""
    val role = if (isUser) ContextInjectionFilter.SenderRole.USER else ContextInjectionFilter.SenderRole.ASSISTANT
    return ContextInjectionFilter.sanitizeParts(parts, role).parts.codexBodyText()
}

private fun JsonValue.verifiedCodexArchiveParts(isUser: Boolean): List<MessagePart.Text>? {
    val parts = mutableListOf<MessagePart.Text>()
    for (block in archiveBlocks()) {
        if (block.text("type") !in TEXT_BLOCK_TYPES || !block.allowsCodexArchiveText(isUser)) continue
        val text = block.text("text")?.takeIf(String::isNotEmpty) ?: continue
        if (!block.hasCodexBodySource(isUser)) return null
        parts += MessagePart.Text(text)
    }
    return parts
}

private fun JsonValue.allowsCodexArchiveText(isUser: Boolean): Boolean = if (isUser) {
    RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = true)
} else RemoteBodyVisibility.allowsAssistantBody(this)

private fun List<MessagePart>.codexBodyText(): String = filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

/** 宿主按序号连续切页，只有最早结束的轮次可能跨到更旧一页。 */
internal class CodexArchivePagination {
    private data class PageIdentity(val revision: Long, val cursor: String)
    private val turnsByNextCursor = LinkedHashMap<PageIdentity, Pair<Long, Long>>(16, 0.75f, true)

    fun completion(history: RemoteHistoryPage, requestCursor: String?): CodexArchiveCompletion? {
        if (history.origin != RemoteHistoryOrigin.CODEX_SESSION_HISTORY) return null
        val completedTurns = history.records.mapNotNull { it.completedCodexTurn() }.toMap().toMutableMap()
        history.revision?.let { rememberBoundaryTurn(it, requestCursor, history.nextCursor, completedTurns) }
        return CodexArchiveCompletion(history.activeGenerationId, completedTurns)
    }

    private fun rememberBoundaryTurn(revision: Long, cursor: String?, next: String?, turns: MutableMap<Long, Long>) {
        cursor?.let { turnsByNextCursor[PageIdentity(revision, it)] }?.let { (turn, end) -> turns.putIfAbsent(turn, end) }
        if (next == null) return
        val boundaryTurn = turns.minByOrNull { it.value } ?: return
        turnsByNextCursor[PageIdentity(revision, next)] = boundaryTurn.toPair()
        // 保留正在交错读取的页链，限制已放弃游标占用的内存。
        if (turnsByNextCursor.size > 32) turnsByNextCursor.remove(turnsByNextCursor.keys.first())
    }
}

/** 归档正文只能使用同轮且顺序在后的完成记录。 */
internal class CodexArchiveCompletion(
    private val activeGenerationId: String?,
    private val completedTurns: Map<Long, Long>,
) {
    fun confirms(record: JsonValue, previous: TimelineMessage): Boolean {
        if (previous.generationId != null && previous.generationId == activeGenerationId) return false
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
    completion: CodexArchiveCompletion?,
): TimelineMessage? {
    if (!previous.isCodexArchivePrefix() || completion?.confirms(record, previous) != true) return null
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

private fun TimelineMessage.isCodexArchivePrefix(): Boolean =
    state == "STREAMING" || (state == "CONFIRMED" && hasUnverifiedBody && verifiedBodyRevision != null)

/** 轮次可以先结束，消息的最终正文仍可能位于旧页。保留半句原有的可见性修订。 */
internal fun TimelineMessage.withCodexHistoricalPrefix(
    previous: TimelineMessage,
    backend: String,
    historical: Boolean,
    completed: Boolean,
): TimelineMessage {
    if (backend != "codex" || !historical || !completed || sender != "assistant") return this
    if (previous.parts.codexBodyText().isBlank()) return this
    return copy(hasUnverifiedBody = true, verifiedBodyRevision = previous.bodyVisibilityRevision)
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
