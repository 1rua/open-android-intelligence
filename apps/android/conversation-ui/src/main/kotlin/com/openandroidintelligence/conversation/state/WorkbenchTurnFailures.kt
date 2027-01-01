package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ConversationFailure
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.ports.AgentMessageErrorCode
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode

private fun WorkbenchSession.failureRowIdentity(threadId: String, entry: TimelineEntry): String {
    val clientId = entry.clientMessageId?.value
    if (clientId != null && atomsFor(threadId)[clientId]?.delivery == MessageDeliveryMode.STEER) {
        return "client:$clientId"
    }
    val generationId = entry.generationId?.takeIf(String::isNotBlank)
        ?: clientId?.let { messageGenerations[threadId to it]?.id }
    return when {
        generationId != null -> "turn:$generationId"
        clientId != null -> "client:$clientId"
        else -> "row:${entry.key}"
    }
}

/** 在持久化诊断行尚未到达时，用已验证的回执或快照补足第一帧。 */
internal fun WorkbenchSession.recordTurnFailure(
    threadId: String,
    generationId: String?,
    clientId: String?,
    failure: ConversationFailure?,
    errorCode: AgentMessageErrorCode? = null,
    occurredAt: Long = 0L,
    fromLiveEvent: Boolean = false,
) {
    val row = TimelineEntry(
        key = "turn-failure:$threadEpoch:$generationFactRevision",
        sender = "assistant",
        text = "",
        isUser = false,
        timestamp = occurredAt.takeIf { it > 0 } ?: mirrored.values.maxOfOrNull { it.timestamp } ?: 0L,
        pendingAcceptance = false,
        batchGroupId = null,
        messageStatusErrorCode = errorCode,
        clientMessageId = clientId?.let(::ClientMessageId),
        generationId = generationId,
        failure = failure,
        failureDiagnostic = true,
    )
    val key = threadId to failureRowIdentity(threadId, row)
    turnFailureRows[key] = turnFailureRows[key]?.let { mergeFailureRows(it, row) } ?: row
    if (fromLiveEvent && threadId == activeThreadId && openingHistoryEpoch == threadEpoch) {
        openingLiveFailureReceiptIds += key.second
    }
}

private fun WorkbenchSession.mergeFailureRows(earlier: TimelineEntry, later: TimelineEntry): TimelineEntry {
    val previous = earlier.failure
    val incoming = later.failure
    val failure = mergeFailure(previous, incoming)
    return earlier.copy(
        failure = failure,
        messageStatusErrorCode = later.messageStatusErrorCode ?: earlier.messageStatusErrorCode,
        submissionFailureCode = later.submissionFailureCode ?: earlier.submissionFailureCode,
        clientMessageId = earlier.clientMessageId ?: later.clientMessageId,
    )
}

private fun WorkbenchSession.mergeFailure(previous: ConversationFailure?, incoming: ConversationFailure?): ConversationFailure? {
    if (incoming == null || incoming.origin == ConversationFailureOrigin.UNKNOWN) return previous ?: incoming
    if (previous == null || previous.origin != incoming.origin) return incoming
    return inheritFailureDetails(previous, incoming)
}

private fun WorkbenchSession.inheritFailureDetails(previous: ConversationFailure, incoming: ConversationFailure): ConversationFailure =
    incoming.copy(
        code = incoming.code ?: previous.code,
        message = incoming.message ?: previous.message,
        reason = incoming.reason ?: previous.reason,
        details = incoming.details ?: previous.details,
        rawText = incoming.rawText ?: previous.rawText,
    )

private fun WorkbenchSession.isSubmissionFailure(threadId: String, row: TimelineEntry, clients: Set<String>): Boolean {
    if (row.clientMessageId?.value in clients) return true
    val generationId = row.generationId ?: return false
    return clients.any { client ->
        atomsFor(threadId)[client]?.delivery != MessageDeliveryMode.STEER &&
            messageGenerations[threadId to client]?.id == generationId
    }
}

internal fun WorkbenchSession.withTurnFailures(
    threadId: String,
    entries: List<TimelineEntry>,
    submissionClients: Set<String>?,
): List<TimelineEntry> {
    val failures = linkedMapOf<String, TimelineEntry>()
    fun include(row: TimelineEntry) {
        if (row.generationId?.let { threadId to it in cancelledGenerations } == true) return
        val identity = failureRowIdentity(threadId, row)
        failures[identity] = failures[identity]?.let { mergeFailureRows(it, row) } ?: row
    }
    val bodyRows = failureBodies(entries, ::include)
    includeTurnReceipts(threadId, submissionClients, ::include)
    if (failures.isEmpty()) return bodyRows
    return insertFailureRows(threadId, bodyRows, failures)
}

private fun WorkbenchSession.failureBodies(entries: List<TimelineEntry>, include: (TimelineEntry) -> Unit) =
    entries.mapNotNull { row ->
        if (row.failureDiagnostic) {
            include(row)
            return@mapNotNull null
        }
        val failed = row.failure != null ||
            (row.isUser && row.messageStatus == AgentMessageStatus.FAILED && row.submissionFailureCode == null)
        if (!failed) return@mapNotNull row
        include(row)
        // 使用独立行展示，正文及其发送、重试、复制入口保持原身份。
        row.copy(failure = row.failure ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN))
    }

private fun WorkbenchSession.insertFailureRows(
    threadId: String, bodyRows: List<TimelineEntry>, failures: Map<String, TimelineEntry>,
): List<TimelineEntry> {
    val diagnosticRows = failures.map { (identity, row) ->
        TimelineEntry(
            key = "failure:$identity", sender = "assistant", text = "", isUser = false,
            timestamp = row.timestamp, pendingAcceptance = false, batchGroupId = null,
            messageStatusErrorCode = row.messageStatusErrorCode, failure = row.failure,
            submissionFailureCode = row.submissionFailureCode,
            clientMessageId = row.clientMessageId, generationId = row.generationId, failureDiagnostic = true,
            orderSequence = row.orderSequence,
        )
    }
    // 独立行放在同轮最后一条消息之后；没有消息时按回执时间插入。
    val insertAfter = diagnosticRows.groupBy { diagnostic ->
        bodyRows.indexOfLast { row -> "failure:${failureRowIdentity(threadId, row)}" == diagnostic.key }
            .takeIf { it >= 0 } ?: bodyRows.indexOfLast { it.timestamp <= diagnostic.timestamp }
    }
    return buildList {
        addAll(insertAfter[-1].orEmpty())
        bodyRows.forEachIndexed { index, row ->
            add(row)
            addAll(insertAfter[index].orEmpty())
        }
    }
}

private fun WorkbenchSession.includeTurnReceipts(threadId: String, submissionClients: Set<String>?, include: (TimelineEntry) -> Unit) {
    turnFailureRows.forEach { (key, row) ->
        if (key.first != threadId) return@forEach
        if (submissionClients == null || key.second in openingLiveFailureReceiptIds ||
            isSubmissionFailure(threadId, row, submissionClients)
        ) include(row)
    }
}
