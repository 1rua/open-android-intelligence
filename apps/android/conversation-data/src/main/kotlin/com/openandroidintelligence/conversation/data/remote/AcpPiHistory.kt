package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.gateway.schema.JsonValue

/** Pi 的 Host 回放只在消息外层标注来源，按当前会话确认后补到正文块。 */
internal fun List<JsonValue>.withPiHistorySources(sessionId: String): List<JsonValue> {
    val messagePrefix = "pi-history:${sessionId.removePrefix("pi:")}:"
    return map { record -> record.withPiHistorySource(messagePrefix) }
}

private fun JsonValue.withPiHistorySource(messagePrefix: String): JsonValue {
    if (text("type") != "event") return this
    val event = at("event") as? JsonValue.JObject ?: return this
    val role = when (event.text("type")) {
        "user/message" -> "user"
        "assistant/message" -> "assistant"
        else -> return this
    }
    val data = event.at("data") as? JsonValue.JObject ?: return this
    val message = if (role == "user") data else (data.at("message") as? JsonValue.JObject ?: return this)
    val id = message.text("id") ?: return this
    if (!id.startsWith("pi-history:")) return this
    val sequence = (event.at("seq") as? JsonValue.JNumber)?.raw?.toLongOrNull()
    if (sequence == null || sequence < 0 || id != "$messagePrefix$sequence") {
        throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
    }

    if (message.text("role") != role || listOf(this, event, data, message).any { RemoteBodyVisibility.isHidden(it) }) return this
    val source = message.at("source")
    val sourceKind = when {
        source == null || source == JsonValue.JNull -> null
        source !is JsonValue.JObject -> throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        role == "user" && RemoteBodyVisibility.allowsUserBlock(message, inheritsHumanSource = false) -> "user"
        role == "assistant" && source.text("kind") == "model" && source.text("provider") == "pi" &&
            RemoteBodyVisibility.allowsAssistantBody(message) -> "model"
        else -> return this
    }
    val updatedMessage = message.withPiBodySource(role, sourceKind)
    if (updatedMessage === message) return this
    val updatedData = if (role == "user") updatedMessage else data.withField("message", updatedMessage)
    return objectValue().withField("event", event.withField("data", updatedData))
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

private fun JsonValue.JObject.withField(name: String, value: JsonValue) =
    JsonValue.JObject(fields.filterNot { it.first == name } + (name to value))
