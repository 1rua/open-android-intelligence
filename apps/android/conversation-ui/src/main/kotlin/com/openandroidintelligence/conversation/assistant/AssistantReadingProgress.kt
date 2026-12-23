package com.openandroidintelligence.conversation.assistant

import com.openandroidintelligence.conversation.state.ConversationReadingProgress
import com.openandroidintelligence.conversation.state.READING_PROGRESS_MARK_LIMIT
import com.openandroidintelligence.conversation.state.ReplyReadingMark
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.WorkbenchController
import com.openandroidintelligence.conversation.state.timelineLoadResult
import com.openandroidintelligence.conversation.workbench.TimelineReplyIdentity
import com.openandroidintelligence.conversation.workbench.isAnswerEligible
import com.openandroidintelligence.conversation.workbench.readableThoughtText
import android.util.Base64
import java.security.MessageDigest
import org.json.JSONObject
import org.json.JSONArray

const val ASSISTANT_READING_PROGRESS_COMMAND = "reading.progress"
const val ASSISTANT_READING_PROGRESS_PAYLOAD_KEY = "readingProgress"
private const val MAX_READING_JSON_CHARS = 24 * 1024
private val prefixDigestPattern = Regex("[A-Za-z0-9+/]{43}=")

/** 只为当前已验证的助理会话传输显示进度。 */
data class AssistantReadingTarget(
    val sessionId: String,
    val conversationId: String,
    val navigationEpoch: Long,
)

data class AssistantReadingState(
    val navigationEpoch: Long,
    val progress: ConversationReadingProgress? = null,
    val loading: Boolean = false,
    val emptyConversation: Boolean = false,
    val available: Boolean = true,
)

data class AssistantReadingCommand(
    val target: AssistantReadingTarget,
    val progress: ConversationReadingProgress,
    val flush: Boolean,
)

/** 复用工作台读取失败处理，取消必须及时传播给会话绑定任务。 */
suspend fun WorkbenchController.loadAssistantReadingState(target: AssistantReadingTarget): AssistantReadingState {
    val result = timelineLoadResult { loadReadingProgress(target.conversationId) }
    return AssistantReadingState(target.navigationEpoch, result.getOrNull(), available = result.isSuccess)
}

/** 只传身份、原文位置和摘要，未包含任何正文。 */
fun encodeReadingProgressCommand(command: AssistantReadingCommand): String? = JSONObject().apply {
    put("sessionId", command.target.sessionId)
    put("conversationId", command.target.conversationId)
    put("navigationEpoch", command.target.navigationEpoch)
    put("flush", command.flush)
    writeReadingMarks(command.progress)
}.toString().takeIf { it.length <= MAX_READING_JSON_CHARS }

fun decodeReadingProgressCommand(payload: String): AssistantReadingCommand? {
    if (payload.length > MAX_READING_JSON_CHARS) return null
    return runCatching {
        val body = JSONObject(payload)
        AssistantReadingCommand(
            AssistantReadingTarget(body.readingId("sessionId"), body.readingId("conversationId"), body.readingLong("navigationEpoch")),
            body.readReadingMarks(), body.optBoolean("flush"),
        )
    }.getOrNull()
}

internal fun AssistantReadingState.toReadingJson(): JSONObject = JSONObject().apply {
    put("navigationEpoch", navigationEpoch)
    if (loading) put("loading", true)
    if (emptyConversation) put("emptyConversation", true)
    if (!available) put("available", false)
    progress?.let { writeReadingMarks(it) }
}.let { json ->
    if (json.toString().length <= MAX_READING_JSON_CHARS) json
    else JSONObject().put("navigationEpoch", navigationEpoch).put("available", false)
}

internal fun JSONObject.toReadingState(): AssistantReadingState = AssistantReadingState(
    navigationEpoch = readingLong("navigationEpoch"),
    progress = if (has("marks")) readReadingMarks() else null,
    loading = optBoolean("loading"),
    emptyConversation = optBoolean("emptyConversation"),
    available = optBoolean("available", true),
)

private fun JSONObject.writeReadingMarks(progress: ConversationReadingProgress) {
    put("marks", progress.marks.toJsonArray { it.toReadingMarkJson() })
    if (progress.thoughtMarks.isNotEmpty()) put("thoughtMarks", progress.thoughtMarks.toJsonArray { it.toReadingMarkJson() })
}

private fun JSONObject.readReadingMarks() = ConversationReadingProgress(
    getJSONArray("marks").readMarks(),
    if (has("thoughtMarks")) getJSONArray("thoughtMarks").readMarks() else emptyList(),
)

private fun JSONArray.readMarks(): List<ReplyReadingMark> {
    require(length() <= READING_PROGRESS_MARK_LIMIT)
    val marks = (0 until length()).map { getJSONObject(it).toReadingMark() }
    require(marks.map { it.key }.distinct().size == marks.size)
    return marks
}

private fun ReplyReadingMark.toReadingMarkJson() = JSONObject().apply {
    put("key", key)
    put("generationId", generationId)
    put("clientId", clientId)
    put("offset", offset)
    put("prefixDigest", prefixDigest)
    put("historySequence", historySequence)
    put("orderSequence", orderSequence)
    put("revision", revision)
    if (placeholder) put("placeholder", true)
}

private fun JSONObject.toReadingMark() = ReplyReadingMark(
    key = readingId("key"),
    generationId = opt("generationId") as? String,
    clientId = opt("clientId") as? String,
    offset = readingLong("offset").also { require(it <= Int.MAX_VALUE) }.toInt(),
    prefixDigest = readingId("prefixDigest").also { require(prefixDigestPattern.matches(it)) },
    historySequence = (opt("historySequence") as? Number)?.toLong(),
    orderSequence = (opt("orderSequence") as? Number)?.toLong(),
    revision = readingLong("revision"),
    placeholder = optBoolean("placeholder"),
)

private fun JSONObject.readingId(key: String) = (get(key) as String).also { require(it.isNotBlank()) }

private fun JSONObject.readingLong(key: String): Long {
    val value = get(key)
    require(value is Int || value is Long)
    return (value as Number).toLong().also { require(it >= 0) }
}

/** 进度由当前会话的权威正文校验，身份或字符前缀变化时舍弃旧位置。 */
fun ConversationReadingProgress.validatedAgainst(
    entries: List<TimelineEntry>,
    emptyConversation: Boolean,
): ConversationReadingProgress? {
    if (marks.isEmpty() && thoughtMarks.isEmpty()) return takeIf { emptyConversation }
    val byKey = marks.associateBy { it.key }
    val replies = entries.filter { it.isAnswerEligible() && !it.executionFact }
        .mapNotNull { entry -> byKey[entry.key]?.confirmedBy(entry, entry.text) }
    val owners = entries.associateBy { it.key }
    val thoughts = thoughtMarks.mapNotNull { mark ->
        val entry = owners[mark.key.substringBeforeLast(":thought:", "")] ?: return@mapNotNull null
        entry.readableThoughtText(mark.key)?.let { mark.confirmedBy(entry, it) }
    }
    return ConversationReadingProgress(replies, thoughts).takeIf { replies.isNotEmpty() || thoughts.isNotEmpty() }
}

private fun ReplyReadingMark.confirmedBy(entry: TimelineEntry, text: String): ReplyReadingMark? {
    val identity = TimelineReplyIdentity(entry.key, generationId, clientId, placeholder)
    if (!identity.matchesMessage(entry)) return null
    if (revision > (entry.presentation?.revision ?: 0L) || offset !in 0..text.length) return null
    if (text.getOrNull(offset)?.isLowSurrogate() == true && text.getOrNull(offset - 1)?.isHighSurrogate() == true) return null
    val digest = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()), Base64.NO_WRAP)
    if (prefixDigest != digest) return null
    val current = TimelineReplyIdentity(entry)
    return copy(
        generationId = current.generation,
        clientId = current.client,
        historySequence = entry.historySequence,
        orderSequence = entry.orderSequence,
        placeholder = current.placeholder,
    )
}

/** 预算不足时先省略可恢复的显示进度，保留草稿与会话身份。 */
internal fun AssistantStateDto.withoutReadingProgress(): AssistantStateDto =
    copy(reading = reading?.copy(progress = null, loading = false, available = false))

/** 界面只回传实际排版的位置，传输身份随会话切换失效。 */
data class AssistantReadingBinding(
    val target: AssistantReadingTarget,
    val state: AssistantReadingState,
    val incompleteKeys: Set<String> = emptySet(),
    val incompleteThoughtKeys: Set<String> = emptySet(),
    val save: (ConversationReadingProgress, Boolean) -> Unit,
)
