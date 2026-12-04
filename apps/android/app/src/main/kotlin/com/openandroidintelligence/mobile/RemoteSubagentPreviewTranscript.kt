package com.openandroidintelligence.mobile

import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter.SenderRole
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

/** 合并指定子会话的历史与实时正文，过滤不可展示的记录。 */
internal class RemoteSubagentPreviewTranscript(private val sessionId: String) {
    private val messages = linkedMapOf<String, String>()
    private var attemptId: String? = null
    private var chunkIndex: Long? = null
    private val streamed = StringBuilder()

    fun lines(): List<String> = (messages.values + streamingText()).flatMap { text -> text.lines().filter(String::isNotBlank) }

    fun accept(value: JsonValue): Boolean {
        val record = JsonFields.obj(value) ?: return false
        if (hidden(record) || JsonFields.string(record, "sessionId")?.let { it != sessionId } == true) return false
        return when (JsonFields.string(record, "type")) {
            "snapshot" -> acceptSnapshot(record)
            "assistant-stream" -> acceptDelta(child(record, "frame") ?: return false)
            else -> acceptMessage(child(record, "event") ?: record)
        }
    }

    private fun acceptSnapshot(record: JsonValue.JObject): Boolean {
        var changed = false
        for (entry in JsonFields.objects(record, "records")) {
            if (accept(entry)) changed = true
        }
        return changed
    }

    private fun acceptMessage(event: JsonValue.JObject): Boolean {
        val data = child(event, "data") ?: return false
        val message = child(data, "message") ?: data
        val role = messageRole(event) ?: return false
        val id = messageKey(event, message) ?: return false
        if (hiddenMessage(event, data, message)) return messages.remove(id) != null
        if (!hasDisplayableSource(role, data, message)) return false
        val text = ContextInjectionFilter.sanitizeText(messageBody(message), role)
        if (text.isBlank()) return false
        val clearedDelta = clearConfirmedDelta(role, text)
        return messages.put(id, text) != text || clearedDelta
    }

    private fun messageRole(event: JsonValue.JObject): SenderRole? = when (JsonFields.string(event, "type")) {
        "user/message" -> SenderRole.USER
        "assistant/message" -> SenderRole.ASSISTANT
        else -> null
    }

    private fun messageKey(event: JsonValue.JObject, message: JsonValue.JObject): String? =
        JsonFields.string(message, "id")?.let { "message:$it" } ?: JsonFields.long(event, "seq")?.let { "record:$it" }

    private fun hiddenMessage(event: JsonValue.JObject, data: JsonValue.JObject, message: JsonValue.JObject): Boolean =
        hidden(event) || hidden(data) || hidden(message)

    private fun hasDisplayableSource(role: SenderRole, data: JsonValue.JObject, message: JsonValue.JObject): Boolean {
        val source = child(message, "source") ?: child(data, "source")
        return role != SenderRole.USER || JsonFields.string(source, "kind") == "user"
    }

    private fun messageBody(message: JsonValue.JObject): String = JsonFields.objects(message, "content")
        .filterNot(::hidden)
        .mapNotNull { block -> JsonFields.string(block, "text")?.takeIf { JsonFields.string(block, "type") == "text" } }
        .joinToString("")
        .ifEmpty { JsonFields.string(message, "text").orEmpty() }

    private fun clearConfirmedDelta(role: SenderRole, text: String): Boolean {
        if (role != SenderRole.ASSISTANT || streamed.isEmpty() || !text.startsWith(streamingText())) return false
        streamed.clear()
        return true
    }

    private fun streamingText(): String = ContextInjectionFilter.sanitizeText(streamed.toString(), streaming = true)

    private fun acceptDelta(frame: JsonValue.JObject): Boolean {
        val attempt = JsonFields.string(frame, "attemptId") ?: return false
        if (hidden(frame)) return false
        return when (JsonFields.string(frame, "type")) {
            "start" -> startAttempt(attempt)
            "chunk" -> acceptChunk(frame, attempt)
            else -> false
        }
    }

    private fun startAttempt(attempt: String): Boolean {
        if (attempt == attemptId) return false
        attemptId = attempt
        chunkIndex = null
        streamed.clear()
        return true
    }

    private fun acceptChunk(frame: JsonValue.JObject, attempt: String): Boolean {
        if (attempt != attemptId) return false
        val index = JsonFields.long(frame, "index")
        val previous = chunkIndex
        if (index != null && previous != null && index <= previous) return false
        val text = textDelta(frame) ?: return false
        chunkIndex = index ?: previous
        streamed.append(text)
        return true
    }

    private fun textDelta(frame: JsonValue.JObject): String? {
        val chunk = child(frame, "chunk") ?: return null
        if (hidden(chunk) || JsonFields.string(chunk, "type") != "text-delta") return null
        return JsonFields.string(chunk, "text") ?: JsonFields.string(chunk, "delta")
    }

    private fun child(value: JsonValue.JObject, key: String): JsonValue.JObject? = JsonFields.obj(JsonFields.field(value, key))

    private fun hidden(value: JsonValue.JObject): Boolean =
        listOfNotNull(value, child(value, "metadata"), child(value, "_meta")).any(::hiddenFields)

    private fun hiddenFields(value: JsonValue.JObject): Boolean =
        hiddenFlags.any { JsonFields.bool(value, it) == true } ||
            ContextInjectionFilter.isHiddenVisibility(JsonFields.string(value, "visibility")) ||
            ContextInjectionFilter.isInjectedSourceKind(JsonFields.string(child(value, "source"), "kind")) ||
            ContextInjectionFilter.isHiddenContentBlockType(JsonFields.string(value, "type"))

    private companion object {
        val hiddenFlags = listOf("hidden", "isHidden", "internal", "isInternal", "isMeta", "ephemeral", "injected", "modelOnly", "contextOnly")
    }
}
