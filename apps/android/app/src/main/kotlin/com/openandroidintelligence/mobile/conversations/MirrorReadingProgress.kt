package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.LocalReadingProgressCorruptionException
import com.openandroidintelligence.conversation.state.READING_PROGRESS_MARK_LIMIT
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.isReadingPrefixDigest
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonError
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal const val READING_PROGRESS_RECORD = "reading-progress"

/** 复用镜像的加密事务，进度单独成条，不写入正文、发送记录或事件游标。 */
internal class MirrorReadingProgress(private val mirror: EncryptedConversationMirror) {
    fun load(id: String, stillCurrent: () -> Boolean): ConversationReadingProgress? = synchronized(mirror) {
        if (!stillCurrent()) null else mirror.documents.transaction {
            if (mirror.isConversationDeleted(id)) return@transaction null
            try {
                read(id)
            } catch (failure: MirrorRecordCorruptionException) {
                throw LocalReadingProgressCorruptionException(failure)
            }
        }
    }

    fun save(id: String, progress: ConversationReadingProgress, stillPending: () -> Boolean): ConversationReadingProgress? =
        synchronized(mirror) {
            if (!stillPending()) null else mirror.documents.transaction { saveProgress(id, progress) }
        }

    private fun saveProgress(id: String, progress: ConversationReadingProgress): ConversationReadingProgress? {
        if (mirror.isConversationDeleted(id)) return null
        val key = "$READING_PROGRESS_RECORD:$id"
        val current = readRecoverable(id, key)
        val updated = progress.retainingNewerMarks(current)
        if (updated == current) return current
        require(listOf(updated.marks, updated.thoughtMarks).all { it.size <= READING_PROGRESS_MARK_LIMIT && it.all(::validMark) }) {
            "READING_PROGRESS_INVALID"
        }
        val bytes = mirror.encode(mapOf("version" to 1, "marks" to updated.marks.map(::encodeMark),
            "thoughts" to updated.thoughtMarks.map(::encodeMark), "openedWithoutReply" to updated.openedWithoutReply))
        try {
            mirror.documents.write(key, bytes)
        } finally {
            bytes.fill(0)
        }
        return updated
    }

    private fun readRecoverable(id: String, key: String): ConversationReadingProgress? = try {
        read(id)
    } catch (failure: MirrorRecordCorruptionException) {
        // 已确认损坏的位置可随新位置原子替换。其他读取失败保持原记录。
        GatewayLog.w("OaiPersistence", "phase=READING_PROGRESS recovery=replace_damaged_record kind=${failure.javaClass.simpleName}")
        mirror.documents.delete(key)
        null
    }

    private fun read(id: String): ConversationReadingProgress? {
        val bytes = mirror.documents.read("$READING_PROGRESS_RECORD:$id") ?: return null
        try {
            return decodeProgress(JsonFields.obj(Json.parse(bytes.decodeToString())))
        } catch (failure: JsonError) {
            throw MirrorRecordCorruptionException(failure)
        } finally {
            bytes.fill(0)
        }
    }
}

private fun decodeProgress(record: JsonValue.JObject?): ConversationReadingProgress {
    val version = JsonFields.int(record, "version") ?: throw MirrorRecordCorruptionException()
    check(version == 1) { "READING_PROGRESS_VERSION_UNSUPPORTED" }
    val marks = decodeMarks(JsonFields.field(record, "marks"))
    val thoughts = JsonFields.field(record, "thoughts")?.let(::decodeMarks).orEmpty()
    val openedWithoutReply = JsonFields.field(record, "openedWithoutReply")?.let {
        JsonFields.bool(record, "openedWithoutReply") ?: throw MirrorRecordCorruptionException()
    } ?: (marks.isEmpty() && thoughts.isEmpty())
    return ConversationReadingProgress(marks, thoughts, openedWithoutReply)
}

private fun decodeMarks(value: JsonValue?): List<ReplyReadingMark> {
    val items = JsonFields.array(value)?.items ?: throw MirrorRecordCorruptionException()
    if (items.size > READING_PROGRESS_MARK_LIMIT) throw MirrorRecordCorruptionException()
    return items.map(::decodeMark)
}

private fun validMark(mark: ReplyReadingMark) =
    mark.key.isNotBlank() && mark.offset >= 0 && mark.prefixDigest.isReadingPrefixDigest()

private fun encodeMark(mark: ReplyReadingMark) = mapOf(
    "key" to mark.key,
    "generationId" to mark.generationId,
    "clientId" to mark.clientId,
    "offset" to mark.offset,
    "prefixDigest" to mark.prefixDigest,
    "historySequence" to mark.historySequence,
    "orderSequence" to mark.orderSequence,
    "revision" to mark.revision,
    "placeholder" to mark.placeholder,
)

private fun decodeMark(value: JsonValue): ReplyReadingMark {
    val mark = JsonFields.obj(value) ?: throw MirrorRecordCorruptionException()
    return ReplyReadingMark(
        key = JsonFields.string(mark, "key") ?: throw MirrorRecordCorruptionException(),
        generationId = JsonFields.string(mark, "generationId"),
        clientId = JsonFields.string(mark, "clientId"),
        offset = JsonFields.int(mark, "offset") ?: throw MirrorRecordCorruptionException(),
        prefixDigest = JsonFields.string(mark, "prefixDigest") ?: throw MirrorRecordCorruptionException(),
        historySequence = JsonFields.long(mark, "historySequence"),
        orderSequence = JsonFields.long(mark, "orderSequence"),
        revision = JsonFields.long(mark, "revision") ?: 0L,
        placeholder = JsonFields.bool(mark, "placeholder") ?: false,
    ).also { if (!validMark(it)) throw MirrorRecordCorruptionException() }
}
