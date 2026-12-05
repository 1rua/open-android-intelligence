package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

/** Pi 的 Host 回放只在消息外层标注来源，按当前会话确认后补到正文块。 */
internal fun List<JsonValue>.withPiHistorySources(sessionId: String): List<JsonValue> {
    val messagePrefix = acpFoldedHistoryIdPrefix("pi", sessionId)
    return map { record -> record.objectValue().withPiHistorySource(messagePrefix) }
}

private fun JsonValue.JObject.withPiHistorySource(messagePrefix: String): JsonValue.JObject {
    if (!isPiDurableRecord()) return this
    val event = requiredPiHistoryObject("event")
    val role = event.piHistoryRole()
    val sequence = event.piHistorySequence(hasMessage = role != null)
    if (role == null) return this
    val data = event.requiredPiHistoryObject("data")
    val message = if (role == "user") data else data.requiredPiHistoryObject("message")
    validatePiHistoryId(message.requiredText("id"), messagePrefix, sequence)
    if (message.text("role") != role || listOf(this, event, data, message).any { RemoteBodyVisibility.isHidden(it) }) return this
    val updatedMessage = message.withPiArchiveBody(role)
    if (updatedMessage === message) return this
    val updatedData = if (role == "user") updatedMessage else data.withField("message", updatedMessage)
    return withField("event", event.withField("data", updatedData))
}

/** 旧版 ACP 原始通知和有类型的扩展记录仍走现有投影。 */
private fun JsonValue.JObject.isPiDurableRecord(): Boolean {
    val type = nonBlankText("type")
    if (type == null && nonBlankText("method") == null) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    return type == "event"
}

private fun JsonValue.piHistoryRole(): String? = when (requiredText("type")) {
    "user/message" -> "user"
    "assistant/message" -> "assistant"
    else -> null
}

private fun validatePiHistoryId(id: String, messagePrefix: String, sequence: Long?) {
    if (sequence == null || sequence < 0 || !id.hasAcpFoldedHistoryId(messagePrefix)) {
        throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    }
}

/** 正文和工具回放共用这些数值字段，扩展事件仍可省略字段。 */
private fun JsonValue.piHistorySequence(hasMessage: Boolean): Long? {
    at("data")?.piHistoryLong("turn")
    val time = piHistoryLong("time")
    if (hasMessage && at("time") != null && time == null) {
        throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    }
    return piHistoryLong("seq")
}

private fun JsonValue.piHistoryLong(field: String): Long? = try {
    number(field)
} catch (invalid: ArithmeticException) {
    throw RemoteSessionException("REMOTE_INVALID_RESPONSE").apply { initCause(invalid) }
}

private fun JsonValue.JObject.withPiArchiveBody(role: String): JsonValue.JObject {
    val source = at("source")?.takeUnless { it == JsonValue.JNull } ?: return withPiBodySource(role, null)
    val kind = source.objectValue().text("kind") ?: return this
    val verified = if (role == "user") {
        RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = false)
    } else {
        kind == "model" && source.text("provider") == "pi" && RemoteBodyVisibility.allowsAssistantBody(this)
    }
    return if (verified) withPiBodySource(role, kind) else this
}

private fun JsonValue.JObject.withPiBodySource(role: String, sourceKind: String?): JsonValue.JObject {
    val blocks = requiredArray("content")
    val bodySource = sourceKind?.let { obj("kind" to it) }
    val updated = blocks.map { value ->
        val block = value.objectValue()
        if (!block.isVisiblePiBody(role)) return@map block
        if (block.text("text") == null) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        val source = block.at("source")
        if (RemoteBodyVisibility.declaresBodySource(block) || (source != null && source != JsonValue.JNull)) return@map block
        block.withField("source", bodySource ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE"))
    }
    return if (updated == blocks) this else withField("content", JsonValue.JArray(updated))
}

private fun JsonValue.isVisiblePiBody(role: String): Boolean {
    val type = text("type")
    return if (role == "user") {
        type == "text" && RemoteBodyVisibility.allowsUserBlock(this, inheritsHumanSource = true)
    } else {
        (type == "text" || type == "reasoning") && RemoteBodyVisibility.allowsAssistantBody(this)
    }
}

private fun JsonValue.JObject.requiredPiHistoryObject(field: String): JsonValue.JObject =
    at(field)?.objectValue() ?: throw RemoteSessionException("REMOTE_INVALID_RESPONSE")

private fun JsonValue.JObject.withField(name: String, value: JsonValue) =
    JsonValue.JObject(fields.filterNot { it.first == name } + (name to value))
