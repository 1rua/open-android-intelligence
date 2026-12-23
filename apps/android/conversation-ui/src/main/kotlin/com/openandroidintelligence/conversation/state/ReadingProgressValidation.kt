package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.workbench.TimelineReplyIdentity
import com.openandroidintelligence.conversation.workbench.isAnswerEligible
import com.openandroidintelligence.conversation.workbench.readableThoughtText
import java.security.MessageDigest
import java.util.Base64

internal fun readingPrefixDigest(text: String, offset: Int): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.take(offset).toByteArray()))

/** 只认领当前消息的有效原文前缀，并使用当前时间线的位置与身份。 */
internal fun ReplyReadingMark.confirmedBy(entry: TimelineEntry, text: String): ReplyReadingMark? {
    if (!matchesEntry(entry)) return null
    if (revision > (entry.presentation?.revision ?: 0L) || offset !in 0..text.length) return null
    if (text.getOrNull(offset)?.isLowSurrogate() == true && text.getOrNull(offset - 1)?.isHighSurrogate() == true) return null
    if (prefixDigest != readingPrefixDigest(text, offset)) return null
    val current = TimelineReplyIdentity(entry)
    return copy(
        generationId = current.generation,
        clientId = current.client,
        historySequence = entry.historySequence,
        orderSequence = entry.orderSequence,
        placeholder = current.placeholder,
    )
}

private fun ReplyReadingMark.matchesEntry(entry: TimelineEntry): Boolean =
    TimelineReplyIdentity(entry.key, generationId, clientId, placeholder).matchesMessage(entry)

/** 较新修订只追加原文时，保留其他窗口已经实际显示的更远位置。 */
internal fun ConversationReadingProgress.retainingVerifiedSharedPrefixes(
    previous: ConversationReadingProgress?, entries: List<TimelineEntry>,
): ConversationReadingProgress {
    if (previous == null || entries.isEmpty()) return this
    val owners by lazy { entries.associateBy { it.key } }
    val replies = marks.retainingVerifiedOffsets(previous.marks) { key ->
        owners[key]?.takeIf { it.isAnswerEligible() && !it.executionFact }?.let { it to it.text }
    }
    val thoughts = thoughtMarks.retainingVerifiedOffsets(previous.thoughtMarks) { key ->
        val entry = owners[key.substringBeforeLast(":thought:", "")]
        entry?.readableThoughtText(key)?.let { entry to it }
    }
    return copy(marks = replies, thoughtMarks = thoughts)
}

private inline fun List<ReplyReadingMark>.retainingVerifiedOffsets(
    recorded: List<ReplyReadingMark>, sourceFor: (String) -> Pair<TimelineEntry, String>?,
): List<ReplyReadingMark> {
    if (isEmpty() || recorded.isEmpty()) return this
    val recordedByKey = recorded.associateBy { it.key }
    return map { submitted ->
        val previous = recordedByKey[submitted.key] ?: return@map submitted
        if (previous.offset <= submitted.offset || previous.revision >= submitted.revision) return@map submitted
        val (entry, text) = sourceFor(submitted.key) ?: return@map submitted
        if (!submitted.matchesEntry(entry)) return@map submitted
        val verified = previous.confirmedBy(entry, text) ?: return@map submitted
        if (submitted.confirmedBy(entry, text) == null) return@map previous
        verified.copy(revision = submitted.revision)
    }
}
