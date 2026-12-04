package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage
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
    val ids = filterIsInstance<MessagePart.Attachment>().mapTo(mutableSetOf()) { it.draftId }
    return this + attachments.filter { ids.add(it.draftId) }
}

private fun JsonValue.archiveBlocks(): List<JsonValue> = array("content") ?: array("input").orEmpty()

private fun JsonValue.isVisibleArchiveAttachment(): Boolean =
    text("type") in ATTACHMENT_BLOCK_TYPES && !RemoteBodyVisibility.isHidden(this)

private fun JsonValue.isAllowedCodexUserAttachment(): Boolean =
    RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = at("attachment")?.nonBlankText("attachmentId") != null)
