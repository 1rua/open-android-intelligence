package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

private const val TURN_FILE_CHANGE_VERSION = "turn-file-change-version"

/** 沿用镜像的加密记录格式。调用方在同一事务内更新轮次记录、索引与快照。 */
internal class MirrorTurnFileChanges(private val documents: SqliteConversationRecords) {
    private enum class Source(val wireValue: String) { LIVE("live"), HISTORY("history") }

    private fun indexKey(conversationId: String) = "turn-file-change-index:$conversationId"
    private fun entryKey(conversationId: String, generationId: String) = "turn-file-change:$conversationId:$generationId"
    private fun generationIds(conversationId: String) = JsonFields.strings(readDocument(indexKey(conversationId)), "generationIds")

    fun reserveVersion(): Long {
        val previous = JsonFields.long(readDocument(TURN_FILE_CHANGE_VERSION), "value") ?: 0L
        val version = Math.addExact(previous, 1L)
        writeDocument(TURN_FILE_CHANGE_VERSION, mapOf("value" to version))
        return version
    }

    /** 空补丁也是有效快照。 */
    fun read(conversationId: String, requested: Set<String>? = null): Map<String, TurnFileChangeSummary> {
        val ids = requested ?: generationIds(conversationId)
        return ids.mapNotNull { id ->
            val value = readDocument(entryKey(conversationId, id))
            if (requested == null) checkNotNull(value) { "MIRROR_CORRUPTED" }
            value?.let { id to decodeSummary(it) }
        }.toMap()
    }

    private fun decodeSummary(value: JsonValue.JObject) = TurnFileChangeSummary(
            files = JsonFields.objects(value, "files").map(::decodeFileChange),
            totalAddedLines = JsonFields.int(value, "totalAddedLines"),
            totalRemovedLines = JsonFields.int(value, "totalRemovedLines"),
            authoritativeTurnDiff = true,
    )

    fun saveLive(event: VerifiedConversationEvent.TurnFileChangesUpdated) =
        save(event.conversationId.value, event.generationId, event.summary, Source.LIVE, readVersion = null)

    fun saveHistory(conversationId: String, changes: Map<String, TurnFileChangeSummary>, readVersion: Long?) {
        changes.forEach { (generationId, summary) -> save(conversationId, generationId, summary, Source.HISTORY, readVersion) }
    }

    fun onlyUnknown(conversationId: String, changes: Map<String, TurnFileChangeSummary>): Map<String, TurnFileChangeSummary> =
        if (changes.isEmpty()) changes else changes - generationIds(conversationId).toSet()

    fun delete(conversationId: String) {
        generationIds(conversationId).forEach { generationId -> documents.delete(entryKey(conversationId, generationId)) }
        documents.delete(indexKey(conversationId))
    }

    private fun save(conversationId: String, generationId: String, summary: TurnFileChangeSummary, source: Source, readVersion: Long?) {
        if (!summary.authoritativeTurnDiff || generationId.isBlank()) return
        val key = entryKey(conversationId, generationId)
        if (source == Source.HISTORY && blocksHistory(readDocument(key), readVersion)) return
        val ids = generationIds(conversationId)
        // 独立保存每轮补丁，只在出现新轮次时更新索引。
        writeDocument(key, mapOf(
            "source" to source.wireValue,
            "version" to (readVersion ?: reserveVersion()),
            "files" to summary.files.map(::encodeFileChange),
            "totalAddedLines" to summary.totalAddedLines,
            "totalRemovedLines" to summary.totalRemovedLines,
        ))
        if (generationId !in ids) writeDocument(indexKey(conversationId), mapOf("generationIds" to ids + generationId))
    }

    private fun blocksHistory(existing: JsonValue.JObject?, readVersion: Long?): Boolean {
        if (JsonFields.string(existing, "source") == Source.LIVE.wireValue) return true
        // 缺少元数据的旧记录按历史版本零处理。远端分页标识没有跨读取的单调保证。
        return readVersion != null && (JsonFields.long(existing, "version") ?: 0L) > readVersion
    }

    private fun readDocument(key: String): JsonValue.JObject? = documents.read(key)?.let {
        JsonFields.obj(Json.parse(it.decodeToString())) ?: error("MIRROR_CORRUPTED")
    }

    private fun writeDocument(key: String, fields: Map<String, Any?>) =
        documents.write(key, Json.canonical(Json.of(fields)).toByteArray())
}

internal fun encodeFileChange(file: FileChangeEntry): Map<String, Any?> = mapOf(
    "path" to file.path,
    "oldPath" to file.oldPath,
    "kind" to file.kind.name,
    "addedLines" to file.addedLines,
    "removedLines" to file.removedLines,
    "unifiedDiff" to file.unifiedDiff,
    "oldText" to file.oldText,
    "newText" to file.newText,
    "sourceStepId" to file.sourceStepId,
)

internal fun decodeFileChange(value: JsonValue.JObject): FileChangeEntry {
    val kind = JsonFields.string(value, "kind")
    return FileChangeEntry(
        path = JsonFields.string(value, "path") ?: error("MIRROR_CORRUPTED"),
        oldPath = JsonFields.string(value, "oldPath"),
        kind = FileChangeKind.entries.firstOrNull { it.name == kind } ?: FileChangeKind.UNKNOWN,
        addedLines = JsonFields.int(value, "addedLines"),
        removedLines = JsonFields.int(value, "removedLines"),
        unifiedDiff = JsonFields.string(value, "unifiedDiff"),
        oldText = JsonFields.string(value, "oldText"),
        newText = JsonFields.string(value, "newText"),
        sourceStepId = JsonFields.string(value, "sourceStepId"),
    )
}
