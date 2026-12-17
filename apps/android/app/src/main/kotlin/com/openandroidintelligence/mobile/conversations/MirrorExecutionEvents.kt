package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.ConversationId
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.ExecutionStepsUpdated
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

/** 按轮次写入执行事实，分页只读取关联的记录正文。 */
internal class MirrorExecutionEvents(private val documents: SqliteConversationRecords) {
    private fun indexKey(id: String) = "execution-event-index:$id"
    private fun eventKey(id: String, generation: String) = "execution-event:$id:$generation"

    fun hasEvents(id: String): Boolean = documents.read(indexKey(id))?.let { bytes ->
        bytes.fill(0)
        true
    } ?: false

    fun save(event: ExecutionStepsUpdated, recentCandidate: Boolean = true) {
        if (!event.isValid()) return
        val id = event.conversationId.value
        val generation = event.generationId
        val previous = readEvent(id, generation)
        if (previous != null && promptConflicts(previous, event)) return
        val merged = mergeExecutionEvent(previous, event)
        if (merged != previous || recentCandidate) {
            val anchors = readIndex(id).associateByTo(linkedMapOf()) { it.generationId }
            val existing = anchors[generation]
            val anchor = merged.anchor(recentCandidate || existing?.recentCandidate == true)
            if (anchor != existing) {
                anchors[generation] = anchor
                write(indexKey(id), mapOf("turns" to anchors.values.map { it.encode() }))
            }
        }
        if (merged != previous) write(eventKey(id, generation), encodeEvent(merged))
    }

    fun readAll(id: String): List<ExecutionStepsUpdated> = readIndex(id).map { requireEvent(id, it.generationId) }

    fun readWindow(
        id: String, rows: List<TimelineMessage>, recent: Boolean, pageGenerations: Set<String>,
    ): List<ExecutionStepsUpdated> {
        val anchors = readIndex(id)
        if (anchors.isEmpty()) return emptyList()
        val match = ExecutionWindowAnchors(rows)
        val indexedIds by lazy { JsonFields.strings(documents.readTimelineIndex(id), "recordIndex").toHashSet() }
        return anchors.filter { anchor ->
            anchor.generationId in pageGenerations || match.matches(anchor) ||
                recent && anchor.recentCandidate && anchor.sourceIds.none { it in indexedIds }
        }.map { requireEvent(id, it.generationId) }
    }

    fun delete(id: String) {
        readIndex(id).forEach { documents.delete(eventKey(id, it.generationId)) }
        documents.delete(indexKey(id))
    }

    private fun readIndex(id: String): List<ExecutionAnchor> =
        JsonFields.objects(read(indexKey(id)), "turns").map(::decodeAnchor)

    private fun requireEvent(id: String, generation: String): ExecutionStepsUpdated =
        readEvent(id, generation) ?: throw MirrorRecordCorruptionException()

    private fun readEvent(id: String, generation: String): ExecutionStepsUpdated? =
        read(eventKey(id, generation))?.let { decodeEvent(ConversationId(id), generation, it) }

    private fun read(key: String): JsonValue.JObject? = documents.read(key)?.let { bytes ->
        try {
            JsonFields.obj(Json.parse(bytes.decodeToString())) ?: throw MirrorRecordCorruptionException()
        } finally {
            bytes.fill(0)
        }
    }

    private fun write(key: String, value: Map<String, Any?>) {
        val bytes = Json.canonical(Json.of(value)).toByteArray()
        try {
            documents.write(key, bytes)
        } finally {
            bytes.fill(0)
        }
    }
}

private fun ExecutionStepsUpdated.isValid(): Boolean =
    eventId.isNotBlank() && generationId.isNotBlank() && executionRevision >= 0 && steps.isNotEmpty() &&
        steps.all { it.stepId.isNotBlank() && it.eventId.isNotBlank() && it.revision >= 0 }

private fun promptConflicts(old: ExecutionStepsUpdated, new: ExecutionStepsUpdated): Boolean =
    identityConflicts(old.clientMessageId, new.clientMessageId) || identityConflicts(old.userMessageId, new.userMessageId)

private fun identityConflicts(old: String?, new: String?): Boolean =
    !old.isNullOrBlank() && !new.isNullOrBlank() && old != new

private fun mergeExecutionEvent(old: ExecutionStepsUpdated?, new: ExecutionStepsUpdated): ExecutionStepsUpdated {
    val base = old ?: new
    val steps = old?.steps.orEmpty().associateByTo(linkedMapOf()) { it.stepId }
    new.steps.forEach { incoming ->
        val key = ToolCallPairing.normalizeCallId(incoming.stepId) ?: incoming.stepId
        val previous = steps[key]
        if (previous != null || new.executionRevision >= base.executionRevision) {
            val normalized = if (key == incoming.stepId) incoming else incoming.copy(stepId = key)
            steps[key] = previous?.applyNewerSnapshot(normalized) ?: normalized
        }
    }
    return base.copy(
        executionRevision = maxOf(base.executionRevision, new.executionRevision),
        clientMessageId = base.clientMessageId?.takeIf(String::isNotBlank) ?: new.clientMessageId,
        userMessageId = base.userMessageId?.takeIf(String::isNotBlank) ?: new.userMessageId,
        steps = steps.values.toList(),
    )
}

private data class ExecutionAnchor(
    val generationId: String,
    val clientMessageId: String?,
    val sourceIds: Set<String>,
    val stepIds: Set<String>,
    val recentCandidate: Boolean,
) {
    fun encode(): Map<String, Any?> = mapOf("generationId" to generationId, "clientMessageId" to clientMessageId,
        "sourceIds" to sourceIds.toList(), "stepIds" to stepIds.toList(), "recentCandidate" to recentCandidate)
}

private class ExecutionWindowAnchors(rows: List<TimelineMessage>) {
    private val rowIds = rows.mapTo(hashSetOf()) { it.id }
    private val clientIds = rows.mapNotNullTo(hashSetOf()) { it.clientMessageId?.value }
    private val generationIds = rows.mapNotNullTo(hashSetOf()) { it.generationId }
    private val stepIds = rows.flatMapTo(hashSetOf()) { row ->
        row.executionSteps.map(NativeExecutionStep::stepId) + row.timelineSteps.map { it.stepId }
    }

    fun matches(anchor: ExecutionAnchor): Boolean =
        anchor.generationId in generationIds || anchor.clientMessageId in clientIds ||
            anchor.sourceIds.any(rowIds::contains) || anchor.stepIds.any(stepIds::contains)
}

private fun ExecutionStepsUpdated.anchor(recentCandidate: Boolean): ExecutionAnchor = ExecutionAnchor(
    generationId, clientMessageId,
    (steps.mapNotNull { it.sourceMessageId } + listOfNotNull(userMessageId)).toSet(),
    steps.mapTo(hashSetOf()) { it.stepId },
    recentCandidate,
)

private fun decodeAnchor(value: JsonValue.JObject): ExecutionAnchor = ExecutionAnchor(
    requireString(value, "generationId"), JsonFields.string(value, "clientMessageId"),
    JsonFields.strings(value, "sourceIds").toSet(), JsonFields.strings(value, "stepIds").toSet(),
    JsonFields.bool(value, "recentCandidate") == true,
)

private fun encodeEvent(event: ExecutionStepsUpdated): Map<String, Any?> = mapOf(
    "eventId" to event.eventId, "occurredAt" to event.occurredAt, "executionRevision" to event.executionRevision,
    "clientMessageId" to event.clientMessageId, "userMessageId" to event.userMessageId,
    "steps" to event.steps.map(::encodeExecutionStep),
)

private fun decodeEvent(id: ConversationId, generation: String, value: JsonValue.JObject): ExecutionStepsUpdated =
    ExecutionStepsUpdated(
        requireString(value, "eventId"), JsonFields.long(value, "occurredAt") ?: 0L,
        id, generation, JsonFields.long(value, "executionRevision") ?: throw MirrorRecordCorruptionException(),
        JsonFields.objects(value, "steps").map(::decodeExecutionStep),
        JsonFields.string(value, "clientMessageId"), JsonFields.string(value, "userMessageId"),
    )

private fun requireString(value: JsonValue.JObject, key: String) =
    JsonFields.string(value, key) ?: throw MirrorRecordCorruptionException()
