package com.openandroidintelligence.mobile.conversations

import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.READING_PROGRESS_MARK_LIMIT
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.gateway.schema.Json
import com.openandroidintelligence.gateway.schema.JsonFields
import com.openandroidintelligence.gateway.schema.JsonValue

internal const val READING_PROGRESS_RECORD = "reading-progress"

/** 复用镜像的加密事务，进度单独成条，不写入正文、发送记录或事件游标。 */
internal class MirrorReadingProgress(private val mirror: EncryptedConversationMirror) {
    fun load(id: String): ConversationReadingProgress? = transaction {
        if (mirror.isConversationDeleted(id)) null else read(id)
    }

    fun save(id: String, progress: ConversationReadingProgress): ConversationReadingProgress? = transaction {
        if (mirror.isConversationDeleted(id)) return@transaction null
        val current = read(id)
        val updated = progress.retainingNewerMarks(current)
        if (updated == current) return@transaction current
        require(listOf(updated.marks, updated.thoughtMarks).all { it.size <= READING_PROGRESS_MARK_LIMIT && it.all(::validMark) }) {
            "READING_PROGRESS_INVALID"
        }
        val bytes = mirror.encode(mapOf("version" to 1, "marks" to updated.marks.map(::encodeMark),
            "thoughts" to updated.thoughtMarks.map(::encodeMark)))
        try {
            mirror.documents.write("$READING_PROGRESS_RECORD:$id", bytes)
        } finally {
            bytes.fill(0)
        }
        updated
    }

    private inline fun <T> transaction(crossinline action: () -> T): T = synchronized(mirror) {
        mirror.documents.transaction { action() }
    }

    private fun read(id: String): ConversationReadingProgress? {
        val bytes = mirror.documents.read("$READING_PROGRESS_RECORD:$id") ?: return null
        try {
            val record = JsonFields.obj(Json.parse(bytes.decodeToString()))
            if (JsonFields.int(record, "version") != 1) throw MirrorRecordCorruptionException()
            val marks = JsonFields.array(JsonFields.field(record, "marks"))?.items ?: throw MirrorRecordCorruptionException()
            val thoughts = JsonFields.array(JsonFields.field(record, "thoughts"))?.items.orEmpty()
            if (maxOf(marks.size, thoughts.size) > READING_PROGRESS_MARK_LIMIT) throw MirrorRecordCorruptionException()
            return ConversationReadingProgress(marks.map(::decodeMark), thoughts.map(::decodeMark))
        } finally {
            bytes.fill(0)
        }
    }
}

/** SHA-256 摘要编码为一行 Base64，不接收正文片段。 */
private val READING_PREFIX_DIGEST = Regex("[A-Za-z0-9+/]{43}=")

private fun validMark(mark: ReplyReadingMark) =
    mark.key.isNotBlank() && mark.offset >= 0 && READING_PREFIX_DIGEST.matches(mark.prefixDigest)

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
