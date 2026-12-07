package com.openandroidintelligence.mobile.conversations

import android.util.Log
import com.openandroidintelligence.conversation.data.remote.CodexArchiveEvidence
import com.openandroidintelligence.conversation.model.LocalTimelineCorruptionException
import com.openandroidintelligence.conversation.ports.MessageBodyOrigin
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.TimelinePage
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue
import kotlinx.coroutines.CancellationException

private data class MirrorMessageVisibility(
    val retraction: Long,
    val contentRevision: Long,
    val deleted: Boolean,
) {
    fun activeRetraction(row: TimelineMessage?): Long? =
        retraction.takeIf { it >= 0L && it >= retractionVisibilityRevision(row, contentRevision) }
}

internal fun SqliteConversationRecords.readCodexArchiveEvidence(
    conversationId: String,
    messageIds: Set<String>,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): CodexArchiveEvidence {
    val retractions = mutableMapOf<String, Long>()
    val visibleRows = mutableMapOf<String, TimelineMessage>()
    val unavailableRows = mutableSetOf<String>()
    val previouslyRetracted = mutableSetOf<String>()
    for (messageId in messageIds) {
        try {
            val visibility = readMessageVisibility(conversationId, messageId)
            if (visibility.deleted) {
                unavailableRows += messageId
                continue
            }
            val row = readCandidateMessage(conversationId, messageId, decodeMessage)
            val activeRetraction = visibility.activeRetraction(row)
            if (activeRetraction != null) {
                retractions[messageId] = activeRetraction
                continue
            }
            visibleRows[messageId] = row?.codexArchiveBaseline(conversationId) ?: continue
            if (visibility.retraction >= 0L) previouslyRetracted += messageId
        } catch (failure: MirrorRecordCorruptionException) {
            unavailableRows += messageId
            Log.w("ConversationMirror", "Codex 归档候选行损坏，已隔离（${failure.javaClass.simpleName}）")
        }
    }
    return CodexArchiveEvidence(retractions, visibleRows, unavailableRows, previouslyRetracted)
}

internal fun SqliteConversationRecords.commitTimelineWithRecovery(
    conversationId: String,
    page: TimelinePage,
    allowCodexMirrorRecovery: Boolean,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
    persist: () -> TimelinePage,
): Pair<TimelinePage, Boolean> {
    if (!allowCodexMirrorRecovery || !page.hasCompleteHistory || page.nextCursor != null) return persist() to true
    return try {
        // 合并和保存都成功才提交，损坏时回滚本轮全部写入。
        transaction(persist) to true
    } catch (failure: MirrorRecordCorruptionException) {
        Log.w("ConversationMirror", "Codex 历史镜像落盘遇到损坏记录，转为本次远端只读展示（${failure.javaClass.simpleName}）")
        transaction { recoverCodexTimeline(conversationId, page, failure, decodeMessage) } to false
    }
}

internal fun SqliteConversationRecords.recoverCodexTimeline(
    conversationId: String,
    page: TimelinePage,
    failure: MirrorRecordCorruptionException,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): TimelinePage {
    if (read("deleted-conversation:$conversationId")?.decodeArchiveObject() != null) return page.copy(messages = emptyList())
    val messages = page.messages.mapNotNull { row ->
        try {
            verifyCodexTimelineRow(conversationId, page, row, decodeMessage)
        } catch (corruptRow: MirrorRecordCorruptionException) {
            Log.w("ConversationMirror", "Codex 只读历史候选行损坏，已隔离（${corruptRow.javaClass.simpleName}）")
            null
        }
    }
    if (page.turnFileChanges.isEmpty() && messages.none { it.parts.isNotEmpty() || it.hasExecutionSteps || it.hasReasoningSteps }) {
        throw LocalTimelineCorruptionException(failure)
    }
    return page.copy(messages = messages)
}

private fun SqliteConversationRecords.verifyCodexTimelineRow(
    conversationId: String,
    page: TimelinePage,
    row: TimelineMessage,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): TimelineMessage? {
    check(row.conversationId?.value?.let { it == conversationId } != false) { "MESSAGE_CONVERSATION_CONFLICT" }
    if (row.isDeleted || row.id in page.deletedMessageIds || row.bodyOrigin != MessageBodyOrigin.REMOTE_VISIBLE) return null
    val visibility = readMessageVisibility(conversationId, row.id)
    if (visibility.deleted) return null
    val previous = readCandidateMessage(conversationId, row.id, decodeMessage)
    if (previous?.isDeleted == true) return null
    val withdrawnRevision = maxOf(visibility.retraction, page.projectionRetractions[row.id] ?: -1L)
    if (row.bodyVisibilityRevision <= withdrawnRevision) return null
    val cachedRevision = retractionVisibilityRevision(previous, visibility.contentRevision)
    if (row.bodyVisibilityRevision < cachedRevision) return null
    return ContextInjectionFilter.projectMessage(row)
}

private fun SqliteConversationRecords.readCandidateMessage(
    conversationId: String,
    messageId: String,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): TimelineMessage? = readTimelineMessageRecord(conversationId, messageId)?.decodeArchiveObject()
    ?.decodeArchiveRow(conversationId, messageId, decodeMessage)

/** 缺记录沿用旧镜像默认值，存在的可见性字段必须可以核验。 */
private fun SqliteConversationRecords.readMessageVisibility(conversationId: String, messageId: String): MirrorMessageVisibility {
    val retraction = read("projection-retraction:$conversationId:$messageId")?.decodeArchiveObject()?.visibilityRevision() ?: -1L
    val content = read("event-revision:$conversationId:$messageId")?.decodeArchiveObject()
    val tombstoned = content?.visibilityFlag("tombstoned") == true
    val snapshotDeleted = content?.visibilityFlag("snapshotDeleted") == true
    return MirrorMessageVisibility(retraction, content?.visibilityRevision() ?: -1L, tombstoned || snapshotDeleted)
}

private fun ByteArray.decodeArchiveObject(): JsonValue.JObject = try {
    JsonFields.obj(Json.parse(decodeToString())) ?: throw MirrorRecordCorruptionException()
} catch (failure: JsonError) {
    throw MirrorRecordCorruptionException(failure)
} finally {
    fill(0)
}

private fun JsonValue.JObject.visibilityRevision(): Long =
    JsonFields.long(this, "revision") ?: throw MirrorRecordCorruptionException()

private fun JsonValue.JObject.visibilityFlag(field: String): Boolean = when (val value = JsonFields.field(this, field)) {
    null -> false
    is JsonValue.JBool -> value.value
    else -> throw MirrorRecordCorruptionException()
}

private fun JsonValue.JObject.decodeArchiveRow(
    conversationId: String,
    messageId: String,
    decodeMessage: (JsonValue.JObject) -> TimelineMessage,
): TimelineMessage {
    if (!matchesArchiveIdentity(conversationId, messageId)) throw MirrorRecordCorruptionException()
    return try {
        decodeMessage(this)
    } catch (failure: IllegalArgumentException) {
        throw MirrorRecordCorruptionException(failure)
    } catch (failure: IllegalStateException) {
        if (failure is CancellationException || failure.message != "MIRROR_CORRUPTED") throw failure
        throw MirrorRecordCorruptionException(failure)
    }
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
