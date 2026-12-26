package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.*
import com.openandroidintelligence.conversation.ports.*
import com.openandroidintelligence.gateway.schema.JsonValue
import com.openandroidintelligence.conversation.data.remote.RemoteTimelineSource as Source

internal fun RemoteTimelineProjection.accept(
    value: JsonValue,
    history: Boolean,
    receivedAt: Long,
    historyRead: Long? = null,
    catchUpReplay: Boolean = false,
    historyOrigin: RemoteHistoryOrigin = RemoteHistoryOrigin.DEFAULT,
    projectQuickControl: Boolean = true,
): List<VerifiedConversationEvent> {
    if (!history) terminalGeneration = null
    val source = Source(history, if (history) 0 else receivedAt, historyRead, catchUpReplay, projectQuickControl)
    val type = value.text("type")
    if (type == "snapshot") return acceptSnapshot(value, receivedAt, source)
    if (type == "assistant-stream") return acceptAssistantStream(value, source)
    val wrappedEvent = value.at("event")
    if (type == "event" || wrappedEvent != null) return acceptDurableEvent(value, wrappedEvent, source, historyOrigin)
    val method = value.text("method") ?: return emptyList()
    // 原生实时帧没有跨连接可比的宿主序号。即使稍后补齐归档，也保留本次订阅的来源。
    val native = if (history) source else source.copy(localOrderSource = projectionId)
    return acceptNativeFrame(value, method, native)
}

private fun RemoteTimelineProjection.acceptSnapshot(value: JsonValue, receivedAt: Long, source: Source): List<VerifiedConversationEvent> {
    projectHarnessSnapshotControls(value, source)
    val stream = RemoteTimelineStreamSnapshot(value)
    val fresh = harnessReplyAttempts.acceptsSnapshot(stream.cursor)
    val replay = value.array("records").orEmpty().flatMap { record ->
        accept(record, history = true, receivedAt, source.historyRead, projectQuickControl = source.projectQuickControl)
    }
    val activeTurn = stream.activeTurn(historicalTurnId).takeIf { fresh }
    val events = replay + finishHistoricalReplay(historyRead = source.historyRead, activeGenerationId = activeTurn).events
    stream.cursor?.let { lastSeq = maxOf(lastSeq ?: it, it) }
    harnessReplyAttempts.observeCursor(stream.cursor)
    return if (fresh) projectFreshStreamSnapshot(stream, activeTurn, source, events) else events
}

private fun RemoteTimelineProjection.projectFreshStreamSnapshot(stream: RemoteTimelineStreamSnapshot, activeTurn: String?, source: Source,
    history: List<VerifiedConversationEvent>): List<VerifiedConversationEvent> {
    val retired = settleMissingHarnessSegments(stream, source)
    val archives = harnessReplyAttempts.releaseWaitingArchives().currentHarnessArchives(rows)
    val settled = (history + archives).filterNot { it is VerifiedConversationEvent.TimelineUpsert && it.message.id in retired.replacedIds }
        .withHarnessBaselineRetractions(retired.removed, harnessReplyAttempts::rememberReplacement)
    return settled + retired.replacements + projectStreamSnapshot(stream, activeTurn, source)
}

private data class SettledHarnessSegments(
    val removed: List<VerifiedConversationEvent.TimelineTombstoned>,
    val replacements: List<VerifiedConversationEvent>,
) {
    val replacedIds = replacements.filterIsInstance<VerifiedConversationEvent.TimelineUpsert>().mapTo(hashSetOf()) { it.message.id }
}

private fun RemoteTimelineProjection.settleMissingHarnessSegments(stream: RemoteTimelineStreamSnapshot, source: Source): SettledHarnessSegments {
    val removed = mutableListOf<VerifiedConversationEvent.TimelineTombstoned>()
    val replacements = mutableListOf<VerifiedConversationEvent>()
    for (attempt in harnessReplyAttempts.retireMissing(stream)) {
        val archive = harnessReplyAttempts.baselineArchive(attempt, stream.cursor)?.currentHarnessArchive(rows)
        val replacement = archive?.takeIf { harnessAttemptSegments.matchesArchivedPrefix(attempt, it.message, rows) }
            ?.let { replaceHarnessAttempt(attempt, it, source) }.orEmpty()
        if (replacement.isEmpty()) removed += retractAssistantAttempt(attempt, source, keepFrozen = true)
        else replacements += replacement
    }
    return SettledHarnessSegments(removed, replacements)
}

private fun RemoteTimelineProjection.projectHarnessSnapshotControls(value: JsonValue, source: Source) {
    if (backend != "harness" || !source.projectQuickControl || RemoteBodyVisibility.isHidden(value)) return
    val projections = value.at("projections") ?: value.at("snapshot")?.at("projections")
    projections?.at("values")?.let { quickControl.harnessSnapshot(it, source.quickControlReplay) }
}

private fun RemoteTimelineProjection.projectStreamSnapshot(
    stream: RemoteTimelineStreamSnapshot,
    activeTurn: String?,
    source: Source,
): List<VerifiedConversationEvent> = buildList {
    val replay = Source(true, 0, source.historyRead, projectQuickControl = source.projectQuickControl)
    val allowed = stream.allowsEnvelope
    for (entry in stream.entries.filter { harnessReplyAttempts.acceptSnapshot(it, allowed) }) {
        addAll(inToolTurn(explicitTurn(entry) ?: activeTurn) { assistantSnapshot(entry, replay, allowed) })
    }
    stream.message?.let { addAll(projectSnapshotMessage(it, activeTurn, replay, allowed)) }
    stream.activeAttempt?.takeIf { harnessReplyAttempts.acceptSnapshot(it, allowed) }?.let { attempt ->
        addAll(inToolTurn(stream.activeAttemptTurn ?: activeTurn) {
            assistantActiveAttempt(attempt, source, fallbackTurn = activeTurn, allowsEnvelope = allowed)
        })
    }
}

private fun RemoteTimelineProjection.projectSnapshotMessage(
    message: JsonValue,
    activeTurn: String?,
    source: Source,
    allowed: Boolean,
): List<VerifiedConversationEvent> {
    if (!allowed) {
        val id = message.nonBlankText("id") ?: return emptyList()
        return hideTimelineRow(id, source)
    }
    if (backend == "harness" && rows[message.nonBlankText("id")]?.state == "CONFIRMED") return emptyList()
    return inToolTurn(explicitTurn(message) ?: activeTurn) {
        upsert(message, "assistant", true, null, source, toolTurn)
    }
}

private fun RemoteTimelineProjection.acceptAssistantStream(value: JsonValue, source: Source): List<VerifiedConversationEvent> {
    val frame = value.at("frame") ?: return emptyList()
    harnessReplyAttempts.end(frame, { retractAssistantAttempt(it, source) }, { attempt, archive ->
        replaceHarnessAttempt(attempt, archive, source)
    })?.let { return it.currentHarnessArchives(rows) }
    val turn = explicitTurn(frame) ?: attemptTurns[frame.text("attemptId")] ?: generationId
    if (!source.historical && turn?.let(::terminal)?.state == GenerationState.FAILED) return emptyList()
    if (!harnessReplyAttempts.acceptLive(frame, value)) return emptyList()
    return inToolTurn(turn) { assistantStream(frame, source, value) }
}

private fun RemoteTimelineProjection.acceptDurableEvent(
    envelope: JsonValue,
    wrappedEvent: JsonValue?,
    source: Source,
    historyOrigin: RemoteHistoryOrigin,
): List<VerifiedConversationEvent> {
    val event = wrappedEvent ?: envelope
    val seq = event.number("seq")
    if (!acceptDurableSequence(seq, source.historical)) return emptyList()
    val durableSource = source.copy(
        time = durableEventTime(event, source), historySequence = archiveSequence(seq, source.historical, persistentMessageSequence),
    )
    val data = event.at("data")
    val turn = canonicalTimelineTurn(data?.let(::explicitTurn) ?: currentTurn(source))
    if (RemoteBodyVisibility.isHidden(envelope) || RemoteBodyVisibility.isHidden(event)) {
        val id = (data?.at("message") ?: data)?.nonBlankText("id") ?: return emptyList()
        return hideTimelineRow(id, durableSource, mayBeArchived = true)
    }
    val acpArchive = isAcpArchivedTimelineEvent(envelope, wrappedEvent, event, seq, source.historical, historyOrigin)
    val events = inToolTurn(turn) { durable(event, durableSource, acpArchive) }
        .map { recordHistoryToolOrder(event, it, durableSource) }
    if (!source.historical && event.text("type") == "turn/start") idleHistory.confirmQuestionTurn(generationId)
    return harnessReplyAttempts.reconcile(event, events) { attempt, archive ->
        replaceHarnessAttempt(attempt, archive, durableSource)
    }
}

private fun RemoteTimelineProjection.recordHistoryToolOrder(
    event: JsonValue, projected: VerifiedConversationEvent, source: Source,
): VerifiedConversationEvent {
    if (!source.historical || event.text("type") !in DURABLE_TOOL_CALL_TYPES) return projected
    val upsert = projected as? VerifiedConversationEvent.TimelineUpsert ?: return projected
    val row = upsert.message
    if (row.historySequence != null) return projected
    if (!row.id.startsWith("history-tool:") && !row.isAcpToolOwner()) return projected
    val ordered = row.copy(historySequence = source.historySequence)
    rows[row.id] = ordered
    return upsert.copy(message = ordered)
}

private fun RemoteTimelineProjection.acceptDurableSequence(seq: Long?, historical: Boolean): Boolean {
    if (historical || seq == null) return true
    val previous = lastSeq
    if (previous != null) {
        if (seq <= previous) return false
        if (seq != previous + 1) throw RemoteSessionException("REMOTE_HISTORY_GAP")
    }
    lastSeq = seq
    return true
}

private fun RemoteTimelineProjection.durableEventTime(event: JsonValue, source: Source): Long {
    val time = event.number("time")?.takeIf { it > 0 }
    if (!source.historical) return time ?: source.time
    if (time != null) lastHistoricalTimestamp = time
    return lastHistoricalTimestamp
}

internal fun RemoteTimelineProjection.currentTurn(source: Source): String? = if (source.historical) historicalTurnId else generationId
