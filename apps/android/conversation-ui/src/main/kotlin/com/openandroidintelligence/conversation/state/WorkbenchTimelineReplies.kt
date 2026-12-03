package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.MessagePart
import com.openandroidintelligence.conversation.ports.TimelineMessage

internal class WorkbenchTimelineReplies(
    private val messages: MutableMap<String, TimelineMessage>,
    private val events: WorkbenchTimelineEvents,
    private val authoritativeMessageIds: Boolean,
    private val pendingBatch: () -> List<TimelineEntry>,
) {
    fun isInCurrentTurn(timestamp: Long): Boolean {
        if (timestamp <= 0L || hasUserMessageAfter(timestamp)) return false
        val latest = latestUserTimestamp()
        return latest > 0L && timestamp >= latest - 5_000L
    }

    /** 已确认回复收起同轮旧分片，但保留不同的原生消息 ID。 */
    fun pruneConfirmedDuplicates(message: TimelineMessage): Boolean {
        if (message.sender != "assistant" || message.state != "CONFIRMED") return false
        val text = messageTextOf(message)
        val duplicates = messages.entries.filter { (key, previous) ->
            key != message.id && isDuplicateReply(key, previous, message, text)
        }.map { it.key }
        duplicates.forEach(events::removeMessage)
        val latest = latestUserTimestamp()
        if (removeConfirmedStreams(message, text, latest)) return true
        return !hasUserMessageAfter(message.timestamp) && latest > 0L && message.timestamp >= latest - 5_000L
    }

    /** 相邻用户消息划分轮次，时间容差只用于吸收同一轮内的时钟偏差。 */
    fun isCoveredByConfirmedReply(message: TimelineMessage, text: String): Boolean = messages.values.any { previous ->
        previous.sender == "assistant" && previous.state == "CONFIRMED" &&
            !haveDistinctNativeAssistantIds(previous, message) &&
            (sameNormalizedReplyId(previous.id, message.id) || confirmedTextCovers(previous, message, text))
    }

    fun haveDistinctNativeAssistantIds(first: TimelineMessage, second: TimelineMessage): Boolean =
        distinctReplyIds(first.id, first.clientMessageId, first.localPlaceholder, second.id, second.clientMessageId, second.localPlaceholder)

    fun haveDistinctNativeAssistantIds(first: TimelineEntry, second: TimelineEntry): Boolean =
        distinctReplyIds(first.key, first.clientMessageId, first.localPlaceholder, second.key, second.clientMessageId, second.localPlaceholder)

    private fun distinctReplyIds(
        firstId: String,
        firstClientId: ClientMessageId?,
        firstLocal: Boolean,
        secondId: String,
        secondClientId: ClientMessageId?,
        secondLocal: Boolean,
    ): Boolean {
        if (firstId == secondId || firstLocal || secondLocal) return false
        if (authoritativeMessageIds) return true
        // 只有旧网关依靠前缀识别临时行。
        return (firstClientId != null || secondClientId != null) && !temporaryReplyId(firstId) && !temporaryReplyId(secondId)
    }

    private fun hasUserMessageBetween(first: TimelineMessage, second: TimelineMessage): Boolean {
        val minT = minOf(first.timestamp, second.timestamp)
        val maxT = maxOf(first.timestamp, second.timestamp)
        if (minT == maxT) return userBetweenEqualTimestamps(first.id, second.id)
        val userInMirror = messages.values.any { it.sender == "user" && it.timestamp > minT && it.timestamp <= maxT }
        val userInPending = pendingBatch().any { it.isUser && it.timestamp > minT && it.timestamp <= maxT }
        return userInMirror || userInPending
    }

    private fun userBetweenEqualTimestamps(firstId: String, secondId: String): Boolean {
        // 秒级时间相同时按镜像顺序划分轮次，尚未入镜像的第二条消息位于末尾。
        val ordered = messages.values.toList()
        val firstIndex = ordered.indexOfFirst { it.id == firstId }
        val secondIndex = ordered.indexOfFirst { it.id == secondId }.takeIf { it >= 0 } ?: ordered.size
        if (firstIndex < 0 || firstIndex == secondIndex) return false
        return ordered.subList(minOf(firstIndex, secondIndex) + 1, maxOf(firstIndex, secondIndex)).any { it.sender == "user" }
    }

    private fun hasUserMessageAfter(timestamp: Long): Boolean {
        val userInMirror = messages.values.any { it.sender == "user" && it.timestamp > timestamp }
        val userInPending = pendingBatch().any { it.isUser && it.timestamp > timestamp }
        return userInMirror || userInPending
    }

    private fun latestUserTimestamp(): Long = maxOf(
        messages.values.filter { it.sender == "user" }.maxOfOrNull { it.timestamp } ?: 0L,
        pendingBatch().filter { it.isUser }.maxOfOrNull { it.timestamp } ?: 0L,
    )

    private fun confirmedTextCovers(previous: TimelineMessage, incoming: TimelineMessage, text: String): Boolean =
        text.isNotBlank() && compatibleClients(previous, incoming) && !hasUserMessageBetween(previous, incoming) &&
            previous.timestamp >= incoming.timestamp - 5_000L && messageTextOf(previous).startsWith(text)

    private fun isDuplicateReply(key: String, previous: TimelineMessage, incoming: TimelineMessage, text: String): Boolean {
        if (previous.sender != "assistant" || previous.state != "CONFIRMED") return false
        if (haveDistinctNativeAssistantIds(previous, incoming)) return false
        if (sameNormalizedReplyId(key, incoming.id)) return true
        return compatibleClients(previous, incoming) && !hasUserMessageBetween(previous, incoming) &&
            sameReplyContent(previous, incoming, text)
    }

    private fun removeConfirmedStreams(confirmed: TimelineMessage, text: String, latestUser: Long): Boolean {
        val streaming = messages.filterValues {
            it.sender == "assistant" && it.state == "STREAMING" && sharesStreamGeneration(it, confirmed)
        }
        var removed = false
        for ((id, stream) in streaming) {
            if (streamSuperseded(stream, confirmed, text, latestUser)) {
                events.removeMessage(id)
                removed = true
            }
        }
        return removed
    }

    private fun streamSuperseded(stream: TimelineMessage, confirmed: TimelineMessage, text: String, latestUser: Long): Boolean {
        if (haveDistinctNativeAssistantIds(stream, confirmed)) return false
        if (sameNormalizedReplyId(stream.id, confirmed.id)) return true
        if (stream.clientMessageId != null && stream.clientMessageId == confirmed.clientMessageId) return true
        if (!sameStreamingTurn(stream, confirmed, latestUser)) return false
        val streamText = messageTextOf(stream)
        return confirmedCoversStream(confirmed, text, stream, streamText) || isStaleEmptyStream(confirmed, stream, streamText)
    }

    private fun sameStreamingTurn(stream: TimelineMessage, confirmed: TimelineMessage, latestUser: Long): Boolean =
        compatibleClients(stream, confirmed) && !hasUserMessageBetween(stream, confirmed) &&
            confirmed.timestamp >= stream.timestamp - 5_000L && (latestUser == 0L || confirmed.timestamp >= latestUser - 10_000L)
}

internal fun messageTextOf(message: TimelineMessage): String =
    message.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.value }

internal fun normalizeEntryKey(key: String): String = key.removePrefix("local_")
    .removePrefix("stream_")
    .removePrefix("asst_")
    .removePrefix("msg_")
    .removePrefix("cconv_")

private fun sameNormalizedReplyId(first: String, second: String): Boolean {
    val normalized = normalizeEntryKey(first)
    return normalized.isNotBlank() && normalized == normalizeEntryKey(second)
}

private fun temporaryReplyId(id: String): Boolean = id.startsWith("local_") || id.startsWith("stream_") || id.startsWith("asst_")

private fun compatibleClients(first: TimelineMessage, second: TimelineMessage): Boolean =
    first.clientMessageId == null || second.clientMessageId == null || first.clientMessageId == second.clientMessageId

private fun sameReplyContent(previous: TimelineMessage, incoming: TimelineMessage, text: String): Boolean =
    (text.isNotBlank() && messageTextOf(previous) == text) || (incoming.parts.isNotEmpty() && previous.parts == incoming.parts)

private fun confirmedCoversStream(confirmed: TimelineMessage, text: String, stream: TimelineMessage, streamText: String): Boolean =
    (text.isNotBlank() && text.startsWith(streamText)) || (stream.parts.isNotEmpty() && stream.parts == confirmed.parts)

private fun isStaleEmptyStream(confirmed: TimelineMessage, stream: TimelineMessage, streamText: String): Boolean =
    streamText.isBlank() && stream.parts.none { it is MessagePart.Attachment } && confirmed.timestamp >= stream.timestamp
