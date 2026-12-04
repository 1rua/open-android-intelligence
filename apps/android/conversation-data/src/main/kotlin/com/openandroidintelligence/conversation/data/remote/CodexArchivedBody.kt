package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

private val codexUserArchiveSource = obj("kind" to "user")
private val codexAssistantArchiveSource = obj("kind" to "model")

/** 只在 Codex 历史接口内，按已核对的线程及消息身份继承归档正文来源。 */
internal fun RemoteHistoryPage.withCodexArchiveBodies(result: JsonValue, sessionId: String): RemoteHistoryPage {
    val archiveId = result.at("header")?.text("id") ?: return this
    if (archiveId != "codex:$sessionId") throw RemoteSessionException("REMOTE_INVALID_HISTORY")
    val inheritedIndexes = mutableSetOf<Int>()
    val updated = records.mapIndexed { index, record ->
        val normalized = record.withCodexArchiveBody()
        if (normalized !== record) inheritedIndexes += index
        normalized
    }
    return copy(records = updated, inheritedCodexBodyIndexes = inheritedIndexes)
}

internal fun RemoteHistoryPage.inheritedCodexBodyMessageId(index: Int): String? {
    if (index !in inheritedCodexBodyIndexes) return null
    val data = records.getOrNull(index)?.at("event")?.at("data") ?: return null
    return (data.at("message") ?: data).nonBlankText("id")
}

private fun JsonValue.withCodexArchiveBody(): JsonValue {
    val record = this as? JsonValue.JObject ?: return this
    val event = record.at("event") as? JsonValue.JObject ?: return this
    if (!record.isCodexArchiveAppend(event)) return this
    val data = event.at("data") as? JsonValue.JObject ?: return this
    val updated = when (event.text("type")) {
        "user/message" -> data.withCodexUserArchiveBody()
        "assistant/message" -> data.withCodexAssistantArchiveBody()
        else -> data
    }
    if (updated === data) return this
    return record.replacingArchiveField("event", event.replacingArchiveField("data", updated))
}

private fun JsonValue.isCodexArchiveAppend(event: JsonValue): Boolean =
    text("type") == "event" && event.text("surfaceOp") == "append" && (event.number("seq") ?: -1) >= 0 &&
        listOf(this, event).none { RemoteBodyVisibility.isHidden(it) || RemoteBodyVisibility.declaresBodySource(it) }

private fun JsonValue.JObject.withCodexUserArchiveBody(): JsonValue.JObject {
    if (at("message") != null || text("role") != "user" || nonBlankText("id") == null) return this
    if (!RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = false)) return this
    return withPlainArchivedBodies(codexUserArchiveSource)
}

private fun JsonValue.JObject.withCodexAssistantArchiveBody(): JsonValue.JObject {
    val message = at("message") as? JsonValue.JObject ?: return this
    if (message.text("role") != "assistant" || message.nonBlankText("id") == null) return this
    val source = message.at("source") ?: return this
    if (source.text("kind") != "model" || source.text("provider") != "codex") return this
    if (!RemoteBodyVisibility.allowsAssistantBody(this) || !RemoteBodyVisibility.allowsAssistantBody(message)) return this
    val updated = message.withPlainArchivedBodies(codexAssistantArchiveSource, allowReasoning = true)
    return if (updated === message) this else replacingArchiveField("message", updated)
}
