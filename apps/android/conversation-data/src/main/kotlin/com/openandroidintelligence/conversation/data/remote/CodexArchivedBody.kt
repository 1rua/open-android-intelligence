package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

private val codexUserArchiveSource = obj("kind" to "user")
private val codexAssistantArchiveSource = obj("kind" to "model")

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
    if (!RemoteBodyVisibility.allowsAssistantBody(this) || !RemoteBodyVisibility.allowsAssistantBody(message)) return null
    val updated = message.withPlainArchivedBodies(codexAssistantArchiveSource, allowReasoning = true)
    if (updated !== message) return replacingArchiveField("message", updated)
    return takeIf { message.hasArchiveAttachment { !RemoteBodyVisibility.hasAssistantBlockSource(it) } }
}

/** 旧 Host 的附件可由外层消息通过校验，即使正文没有发生改写也需要跟踪。 */
private fun JsonValue.hasArchiveAttachment(dependsOnArchive: (JsonValue) -> Boolean): Boolean =
    (array("content") ?: array("input").orEmpty()).any { block ->
        block.text("type") in ATTACHMENT_BLOCK_TYPES && !RemoteBodyVisibility.isHidden(block) && dependsOnArchive(block)
    }

private fun JsonValue.inheritsCodexUserAttachmentSource(): Boolean =
    at("attachment")?.nonBlankText("attachmentId") != null && RemoteBodyVisibility.sourceKind(this) != "user" &&
        RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = true)
