package com.openandroidintelligence.mobile.conversations

import android.util.Log
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal data class MirrorCodexArchiveRows(
    val rows: Map<String, TimelineMessage>,
    val unavailableRows: Set<String>,
)

internal fun SqliteConversationRecords.readCodexArchiveRows(
    conversationId: String,
    messageIds: Set<String>,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): MirrorCodexArchiveRows {
    val rows = mutableMapOf<String, TimelineMessage>()
    val unavailableRows = mutableSetOf<String>()
    for (messageId in messageIds) {
        val row = try {
            val bytes = readTimelineMessageRecord(conversationId, messageId) ?: continue
            decodeArchiveRow(bytes, conversationId, messageId, decodeMessage)
        } catch (failure: MirrorRecordAuthenticationException) {
            unavailableArchiveRow(failure)
        }
        if (row == null) {
            unavailableRows += messageId
        } else {
            rows[messageId] = row
        }
    }
    return MirrorCodexArchiveRows(rows, unavailableRows)
}

private fun decodeArchiveRow(
    bytes: ByteArray,
    conversationId: String,
    messageId: String,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): TimelineMessage? = try {
    JsonFields.obj(Json.parse(bytes.decodeToString()))
        ?.takeIf { it.matchesArchiveIdentity(conversationId, messageId) }
        ?.let(decodeMessage)
        ?: unavailableArchiveRow()
} catch (failure: IllegalArgumentException) {
    unavailableArchiveRow(failure)
} catch (failure: IllegalStateException) {
    if (failure.message != "MIRROR_CORRUPTED") throw failure
    unavailableArchiveRow(failure)
} finally {
    bytes.fill(0)
}

private fun JsonValue.JObject.matchesArchiveIdentity(conversationId: String, messageId: String): Boolean {
    if (JsonFields.string(this, "id") != messageId) return false
    // 缺省和空值保留旧镜像的回放行为。
    return when (val stored = JsonFields.field(this, "conversationId")) {
        null, JsonValue.JNull -> true
        is JsonValue.JString -> stored.value == conversationId
        else -> false
    }
}

private fun unavailableArchiveRow(failure: RuntimeException? = null): TimelineMessage? {
    // 诊断只记录异常类型或身份校验结果。
    val detail = failure?.javaClass?.simpleName ?: "MIRROR_ROW_INVALID"
    Log.w("ConversationMirror", "Codex 归档候选行损坏，已隔离（$detail）")
    return null
}
