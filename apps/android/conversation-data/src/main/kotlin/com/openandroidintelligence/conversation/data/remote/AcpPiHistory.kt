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

    if (message.text("role") != role) return this
    val source = message.at("source")
    if (source == null || source == JsonValue.JNull) {
        if (!RemoteBodyVisibility.isHidden(message) && message.requiredArray("content").any { block ->
            block.isUnmarkedPiBody(role)
        }) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        return this
    }
    val sourceKind = when {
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

private fun JsonValue.JObject.withPiBodySource(role: String, sourceKind: String): JsonValue.JObject {
    val blocks = requiredArray("content")
    val bodySource = obj("kind" to sourceKind)
    val updated = blocks.map { block ->
        if (block !is JsonValue.JObject || !block.isUnmarkedPiBody(role)) return@map block
        if (block.text("text") == null) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        block.withField("source", bodySource)
    }
    return if (updated == blocks) this else withField("content", JsonValue.JArray(updated))
}

private fun JsonValue.isUnmarkedPiBody(role: String): Boolean {
    val type = text("type")
    val isBody = type == "text" || (role == "assistant" && type == "reasoning")
    val source = at("source")
    return isBody && !RemoteBodyVisibility.isHidden(this) && !RemoteBodyVisibility.declaresBodySource(this) &&
        (source == null || source == JsonValue.JNull)
}

private fun JsonValue.JObject.withField(name: String, value: JsonValue) =
    JsonValue.JObject(fields.filterNot { it.first == name } + (name to value))
