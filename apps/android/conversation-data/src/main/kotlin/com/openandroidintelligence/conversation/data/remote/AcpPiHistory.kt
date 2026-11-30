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

    val source = message.at("source") ?: return this
    val allowedTypes = when {
        message.text("role") != role -> return this
        role == "user" && RemoteBodyVisibility.allowsUserBlock(message, inheritsHumanSource = false) -> setOf("text")
        role == "assistant" && source.text("kind") == "model" && source.text("provider") == "pi" &&
            RemoteBodyVisibility.allowsAssistantBody(message) -> setOf("text", "reasoning")
        else -> return this
    }
    val blocks = message.requiredArray("content")
    val bodySource = obj("kind" to source.requiredText("kind"))
    val updated = blocks.map { block ->
        if (block !is JsonValue.JObject || block.text("type") !in allowedTypes || RemoteBodyVisibility.isHidden(block) ||
            RemoteBodyVisibility.declaresBodySource(block) || block.at("source")?.let { it != JsonValue.JNull } == true) {
            return@map block
        }
        if (block.text("text") == null) throw RemoteSessionException("REMOTE_INVALID_RESPONSE")
        block.withField("source", bodySource)
    }
    if (updated == blocks) return this
    val updatedMessage = message.withField("content", JsonValue.JArray(updated))
    val updatedData = if (role == "user") updatedMessage else data.withField("message", updatedMessage)
    return objectValue().withField("event", event.withField("data", updatedData))
}

private fun JsonValue.JObject.withField(name: String, value: JsonValue) =
    JsonValue.JObject(fields.filterNot { it.first == name } + (name to value))
