package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineProjection.TerminalReceipt

internal fun RemoteTimelineProjection.allocateOrder(explicitSeq: Long? = null, historical: Boolean = false): Long {
    if (explicitSeq != null && historical) {
        if (explicitSeq > nextOrderSequence) nextOrderSequence = explicitSeq
        return explicitSeq
    }
    val allocated = if (explicitSeq != null && explicitSeq > nextOrderSequence) {
        explicitSeq
    } else {
        nextOrderSequence + 1L
    }
    nextOrderSequence = allocated
    return allocated
}

/** 每条回显只认领一次。 */
internal fun RemoteTimelineProjection.bindUserRequest(itemId: String, clientId: ClientMessageId): List<VerifiedConversationEvent> {
    if (itemId in hiddenCodexItems) return emptyList()
    val existing = rows[itemId]
    if (existing != null && (existing.sender != "user" ||
            (existing.clientMessageId != null && existing.clientMessageId != clientId))) return emptyList()
    if (userRequestsByItem.putIfAbsent(itemId, clientId) != null) return emptyList()
    return listOfNotNull(
        userEchoAccepted(itemId, clientId, clock()),
        existing?.copy(clientMessageId = clientId, contentRevision = nextRevision())?.let {
            rows[itemId] = it
            VerifiedConversationEvent.TimelineUpsert("request-identity:$itemId:$revision", clock(), revision, it)
        },
    )
}

internal fun RemoteTimelineProjection.userEchoAccepted(id: String, clientId: ClientMessageId, time: Long) =
    VerifiedConversationEvent.MessageAccepted("user-accepted:${clientId.value}", time, id, clientId.value, ConversationId(sessionId))

internal fun RemoteTimelineProjection.nextAcpId(prefix: String): String = "$prefix:$projectionId:${++liveSequence}"

internal fun RemoteTimelineProjection.currentAcpMessage(source: Source) =
    if (source.historical) historicalAcpMessage else liveAcpMessage

internal fun RemoteTimelineProjection.freezeNativeDecisionBoundary(occurredAt: Long, observedTurn: String?): RemoteDecisionBoundary {
    val turn = canonicalTimelineTurn(observedTurn)
    if (turn?.let(::terminal) != null) return RemoteDecisionBoundary(null, emptyList())
    val source = Source(false, occurredAt)
    val generation = turn ?: "remote-execution:$sessionId"
    val steps = inToolTurn(turn) {
        knownTools.currentValues().filter { it.stepId !in toolOwnerMessageId && it.stepId !in hiddenToolCallIds }
            .map { publishStandaloneToolRow(it, source, generation) }
    }
    steps.mapTo(decisionToolRows) { it.message.id }
    if (backend == "harness") decisionToolRows += harnessAttemptSegments.freezeVisible(attempts, rows) {
        matchesTurnIdentity(it.generationId, generation)
    }
    val anchor = rows.values.latestVisibleDecisionRow { matchesTurnIdentity(it.generationId, generation) }
    if (anchor == null || anchor.endsExecutionSegment) return RemoteDecisionBoundary(anchor?.id, steps)
    val frozen = anchor.atDecisionBoundary(nextRevision())
    rows[frozen.id] = frozen
    return RemoteDecisionBoundary(frozen.id, steps.filterNot { it.message.id == frozen.id } +
        VerifiedConversationEvent.TimelineUpsert("decision-boundary:${frozen.id}:$revision", occurredAt, revision, frozen))
}

/** 决策出现时立即发布边界，轮次仍在进行，迟到的工具结果继续更新原消息。 */
internal fun RemoteTimelineProjection.freezeAcpExecutionSegment(occurredAt: Long): List<VerifiedConversationEvent> {
    val message = liveAcpMessage ?: return emptyList()
    liveAcpMessage = null
    val row = rows[message.id] ?: return emptyList()
    rows[row.id] = row.atDecisionBoundary()
    message.content.finish()
    return upsertContent(
        row.id, message.content, Source(false, occurredAt), messageTimestamp = row.timestamp, explicitOrder = row.orderSequence,
        explicitGeneration = row.generationId, presentationOrigin = StreamPresentationOrigin.SNAPSHOT,
    )
}

internal fun RemoteTimelineProjection.flushTrailingHistoricalAcpTurn(source: Source, endsSegment: Boolean = false): List<VerifiedConversationEvent> {
    val previous = historicalAcpMessage ?: return emptyList()
    historicalAcpMessage = null
    previous.content.finish(terminalToolsAsUnknown = true)
    if (endsSegment) rows[previous.id]?.let { rows[previous.id] = it.copy(endsExecutionSegment = true) }
    return upsertContent(
        id = previous.id,
        content = previous.content,
        source = source,
        streaming = false,
        messageTimestamp = previous.timestamp,
        explicitOrder = previous.order,
    )
}

internal fun RemoteTimelineProjection.recoverCodexHistoryTerminal(
    codexActive: String?, reportedActive: String?, tail: HistoricalTurnTail,
): TerminalReceipt? {
    // 冷打开时的实时终态可能先到，等首屏核对数字轮次后再完成正文。
    val id = generationId ?: return codexActive?.let {
        confirmGeneration(it)
        terminal(it)
    }
    if (terminal(id) != null || isUnconfirmedGeneration(id)) return null
    val ended = tail.matchingEnd(reportedActive, codexActive != null && codexActive != id) {
        matchesTurnIdentity(it, id)
    } ?: return null
    return rememberTerminal(id, ended.state, ended.occurredAt, ended.failure)
}

internal fun RemoteTimelineProjection.finishHistoricalContent(openTurn: String?, active: String?, source: Source): List<VerifiedConversationEvent> {
    val keepAcp = active != null && historicalAcpMessage != null &&
        (matchesTurnIdentity(rows[historicalAcpMessage?.id]?.generationId, active) || matchesTurnIdentity(historicalTurnId, active))
    val flushed = if (keepAcp) emptyList() else flushTrailingHistoricalAcpTurn(source)
    val settled = if (openTurn != null && !matchesTurnIdentity(openTurn, active)) settleHistoricalRunningTools(openTurn, source, active) else emptyList()
    historicalTurnId = null
    lastHistoricalNumberedTurn = null
    acpHistoricalUserIds.clear()
    return flushed + settled
}

internal fun RemoteTimelineProjection.rememberHistoricalTurnEnd(end: NumberedTurnEnd, explicitNumber: Long?) =
    historicalNumberedTurnEnds.record(end, historicalTurnAliases[explicitNumber?.toString()], generationId)

internal fun RemoteTimelineProjection.ensureAcpAssistantMessage(source: Source): AcpAssistantMessage {
    if (!source.historical) {
        flushBeforeLiveAcpUpdate()
        ensureAcpLiveGeneration()
    }
    currentAcpMessage(source)?.let { return it }
    val id = nextAcpId(if (source.historical) "history-acp" else "remote-acp-stream")
    val message = AcpAssistantMessage(id, source.time, allocateOrder(null, historical = source.historical))
    if (source.historical) historicalAcpMessage = message else liveAcpMessage = message
    return message
}

internal fun RemoteTimelineProjection.flushBeforeLiveAcpUpdate(): List<VerifiedConversationEvent> {
    val previous = historicalAcpMessage ?: return emptyList()
    return flushTrailingHistoricalAcpTurn(Source(historical = true, time = previous.timestamp))
}

internal fun RemoteTimelineProjection.ensureAcpLiveGeneration(): String {
    val active = generationId
    if (active != null && terminal(active) == null) return active
    // 首帧可能是用户输入。分配新轮次时同时丢弃前一轮的提交引用和已冻结执行段。
    if (active != null) {
        submittedGenerationId = null
        liveAcpMessage = null
        generationState = GenerationState.RUNNING
    }
    recordAcpBoundary()
    return nextAcpId("acp-turn").also { generationId = it }
}

internal fun RemoteTimelineProjection.recordTerminal(
    id: String, state: GenerationState, source: Source, failure: ConversationFailure? = null,
): List<VerifiedConversationEvent> {
    val identity = resolveGeneration(id)
    val receipt = if (source.historical) {
        val existing = terminals[identity]
        if (existing?.state == GenerationState.FAILED && state == GenerationState.FAILED && failure != null) {
            existing.copy(failure = existing.failure?.let { mergeConversationFailures(failure, it) } ?: failure)
                .also { terminals[identity] = it }
        } else existing ?: TerminalReceipt(identity, state, source.time, failure)
    } else rememberTerminal(identity, state, source.time, failure)
    return if (receipt.state == GenerationState.FAILED) failureRow(receipt.generationId, receipt.failure, source) else emptyList()
}

private fun RemoteTimelineProjection.rememberTerminal(id: String, state: GenerationState, occurredAt: Long, failure: ConversationFailure? = null): TerminalReceipt {
    val previous = terminals[id]
    val receipt = when {
        previous == null -> TerminalReceipt(id, state, occurredAt, failure)
        previous.state == GenerationState.FAILED && state == GenerationState.FAILED && failure != null ->
            previous.copy(failure = mergeConversationFailures(previous.failure, failure))
        else -> previous
    }
    terminals[id] = receipt
    terminalGeneration = id to receipt.state
    if (id == generationId) generationState = receipt.state
    return receipt
}

private fun RemoteTimelineProjection.failureRow(id: String, failure: ConversationFailure?, source: Source): List<VerifiedConversationEvent> {
    val rowId = failureRowIds.getOrPut(id) { "remote-failure:$id" }
    val previous = rows[rowId]
    val detail = failure ?: previous?.failure ?: ConversationFailure(ConversationFailureOrigin.UNKNOWN)
    if (previous?.failure == detail && previous.generationId == id) {
        return if (source.historical) listOf(VerifiedConversationEvent.TimelineUpsert(
            source.id(rowId), source.time, previous.contentRevision ?: 0L, previous,
        )) else emptyList()
    }
    val revision = nextRevision()
    val row = TimelineMessage(
        rowId, "assistant", emptyList(), previous?.timestamp ?: source.time,
        state = AgentMessageStatus.FAILED.wireValue, conversationId = ConversationId(sessionId),
        generationId = id, contentRevision = revision, failure = detail,
        bodyOrigin = MessageBodyOrigin.REMOTE_VISIBLE,
        orderSequence = previous?.orderSequence ?: allocateOrder(historical = source.historical),
        historySequence = source.archiveSequenceFor(previous),
    )
    rows[rowId] = row
    return listOf(VerifiedConversationEvent.TimelineUpsert(
        source.id("$rowId:$revision"), source.time, revision, row, presentationOrigin = source.presentationOrigin,
    ))
}
