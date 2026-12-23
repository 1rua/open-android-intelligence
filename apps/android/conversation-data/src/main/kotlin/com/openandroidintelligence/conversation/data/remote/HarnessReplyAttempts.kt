package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.ports.TimelineMessage
import com.openandroidintelligence.conversation.ports.StreamAttemptPosition
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent.TimelineUpsert
import com.openandroidintelligence.gateway.schema.JsonValue

/** 在同一 Harness 会话的持久游标域内对账临时回复。 */
internal class HarnessReplyAttempts(private val enabled: Boolean) {
    private data class Attempt(val start: Long, val turn: Long, val step: Long) {
        fun mayCommit(record: JsonValue, sequence: Long): Boolean =
            sequence > start && record.number("turn") == turn && record.number("step") == step
    }

    private data class Archive(val event: TimelineUpsert, val waitingFor: Set<String> = emptySet())

    private val active = linkedMapOf<String, Attempt>()
    private val ended = linkedMapOf<String, Long?>()
    private val awaitingArchive = linkedSetOf<String>()
    private val archives = linkedMapOf<Long, Archive>()
    private val replaced = linkedMapOf<String, Map<String, Long>>()
    private var newestCursor = -1L

    fun position(id: String, blockKeys: Set<String>): StreamAttemptPosition? = active[id]?.let {
        StreamAttemptPosition(it.turn, it.step, it.start, id, blockKeys.toSet())
    }

    /** 只恢复本机生成且携带明确开始证据的尝试，不把旧正文放回当前连接的消息表。 */
    fun restore(row: TimelineMessage): String? {
        val position = row.streamAttemptPosition ?: return null
        val id = position.attemptId ?: row.id.takeIf { it.startsWith("remote-stream:") }?.removePrefix("remote-stream:")
        if (!enabled || id.isNullOrBlank() || id in ended || !row.id.belongsToHarnessAttempt(id)) return null
        val attempt = Attempt(position.startedAfterSequence, position.turn, position.step)
        if (active[id]?.let { it != attempt } == true) return null
        if (!row.endsExecutionSegment) active.putIfAbsent(id, attempt)
        return id
    }

    fun observeCursor(cursor: Long?) {
        if (enabled && cursor != null) newestCursor = maxOf(newestCursor, cursor)
    }

    fun acceptsSnapshot(cursor: Long?): Boolean = !enabled || cursor == null || cursor >= newestCursor

    fun acceptSnapshot(frame: JsonValue, allowsEnvelope: Boolean): Boolean = accept(
        frame, allowsEnvelope && RemoteBodyVisibility.allowsAssistantBody(frame) &&
            frame.at("message")?.let(RemoteBodyVisibility::allowsAssistantBody) != false,
    )

    fun acceptLive(frame: JsonValue, envelope: JsonValue): Boolean = accept(
        frame, frame.text("type") == "start" && RemoteBodyVisibility.allowsAssistantBody(envelope) &&
            RemoteBodyVisibility.allowsAssistantBody(frame),
    )

    private fun accept(frame: JsonValue, hasVisibleStart: Boolean): Boolean {
        if (!enabled) return true
        val attemptId = frame.nonBlankText("attemptId") ?: return true
        if (attemptId in ended) return false
        if (hasVisibleStart) attempt(frame)?.let { active.putIfAbsent(attemptId, it) }
        return true
    }

    /** 完整流快照只证实哪些尝试已退出，持久回复的归属仍取自 end 回执。 */
    fun retireMissing(snapshot: RemoteTimelineStreamSnapshot): List<String> {
        if (!enabled || !snapshot.hasCompleteAttemptState) return emptyList()
        val cursor = snapshot.cursor ?: return emptyList()
        val activeId = snapshot.activeAttempt?.nonBlankText("attemptId")
        val missing = active.filter { (id, attempt) -> id != activeId && attempt.start < cursor }.keys.toList()
        val committed = awaitingArchive.filter { id -> id != activeId && ended[id]?.let { it <= cursor } == true }
        missing.forEach { recordEnd(it, null) }
        awaitingArchive.removeAll(committed.toSet())
        return missing + committed
    }

    /** 完整基线退役尝试后，仅唯一共享同轮同一步的候选可进一步核对已冻结前缀。 */
    fun baselineArchive(attemptId: String, cursor: Long?): TimelineUpsert? {
        val candidate = archives.entries.singleOrNull {
            cursor != null && it.key <= cursor && attemptId in it.value.waitingFor
        }?.value ?: return null
        return candidate.event.takeIf { candidate.waitingFor == setOf(attemptId) }
    }

    fun end(frame: JsonValue, retire: (String) -> List<VerifiedConversationEvent>,
        replace: (String, TimelineUpsert) -> List<VerifiedConversationEvent>): List<VerifiedConversationEvent>? {
        if (!enabled || frame.text("type") != "end") return null
        val id = frame.nonBlankText("attemptId") ?: return emptyList()
        if (id in ended) return emptyList()
        val outcome = frame.at("outcome") ?: return retireUncommitted(id, retire)
        return when (outcome.text("kind")) {
            "committed" -> endCommitted(id, outcome, replace)
            "abandoned" -> retireUncommitted(id, retire)
            else -> emptyList()
        }
    }

    private fun endCommitted(id: String, outcome: JsonValue,
        replace: (String, TimelineUpsert) -> List<VerifiedConversationEvent>): List<VerifiedConversationEvent> {
        val sequence = committedSequence(id, outcome) ?: return emptyList()
        val hadAttempt = id in active
        recordEnd(id, sequence)
        val archive = archives[sequence]
        val replacement = archive?.let { replace(id, it.event) }.orEmpty()
        if (archive != null && replacement.isNotEmpty()) archives[sequence] = Archive(archive.event)
        else if (hadAttempt) awaitingArchive.add(id)
        return replacement + releaseWaitingArchives()
    }

    private fun committedSequence(id: String, outcome: JsonValue): Long? {
        if (outcome.text("eventType") != "assistant/message") return null
        val sequence = outcome.number("seq")?.takeIf { it >= 0 } ?: return null
        if (sequence <= (active[id]?.start ?: -1) || sequence in ended.values) return null
        return sequence
    }

    private fun retireUncommitted(id: String, retire: (String) -> List<VerifiedConversationEvent>): List<VerifiedConversationEvent> {
        recordEnd(id, null)
        return releaseWaitingArchives() + retire(id)
    }

    private fun recordEnd(id: String, seq: Long?) {
        active.remove(id)
        ended[id] = seq
        if (ended.size > 4096) {
            val oldest = ended.keys.first()
            ended.remove(oldest)
            awaitingArchive.remove(oldest)
        }
    }

    fun reconcile(
        record: JsonValue, projected: List<VerifiedConversationEvent>,
        replace: (String, TimelineUpsert) -> List<VerifiedConversationEvent>,
    ): List<VerifiedConversationEvent> {
        val sequence = record.number("seq") ?: return projected
        observeCursor(sequence)
        if (!enabled) return projected
        if (record.text("type") != "assistant/message") return withoutWaitingArchives(projected)
        val data = record.at("data") ?: return projected
        val event = projected.archive(data) ?: return withoutWaitingArchives(projected)
        val attemptId = ended.entries.firstOrNull { it.value == sequence }?.key
        if (attemptId != null) return projectCommit(attemptId, event, sequence, projected, replace)
        val contenders = active.filterValues { it.mayCommit(data, sequence) }.keys
        rememberArchive(sequence, Archive(event, contenders))
        return withoutWaitingArchives(projected.map { if (it == event) knownReplacement(event) else it })
    }

    private fun projectCommit(
        attemptId: String, event: TimelineUpsert, sequence: Long, projected: List<VerifiedConversationEvent>,
        replace: (String, TimelineUpsert) -> List<VerifiedConversationEvent>,
    ): List<VerifiedConversationEvent> {
        rememberArchive(sequence, Archive(event))
        awaitingArchive.remove(attemptId)
        val existing = replaced[event.message.id].orEmpty().filterKeys { it.belongsToHarnessAttempt(attemptId) }
        if (existing.isNotEmpty()) return projected.map { if (it == event) knownReplacement(event) else it }
        val replacement = replace(attemptId, event)
        if (replacement.isEmpty()) return projected
        val retired = replacement.filterIsInstance<TimelineUpsert>().flatMap { it.projectionRetractions.keys }.toSet()
        return projected.filterNot { it == event || it is TimelineUpsert && it.message.id in retired } + replacement
    }

    private fun rememberArchive(sequence: Long, archive: Archive) {
        archives[sequence] = archive
        if (archives.size > 4096) archives.remove(archives.keys.first())
    }

    fun releaseWaitingArchives(): List<TimelineUpsert> {
        val pending = archives.filterValues { archive ->
            archive.waitingFor.isNotEmpty() && archive.waitingFor.none(active::containsKey)
        }
        pending.forEach { (sequence, archive) -> archives[sequence] = archive.copy(waitingFor = emptySet()) }
        return pending.values.map { it.event }
    }

    fun rememberReplacement(event: TimelineUpsert): TimelineUpsert {
        replaced[event.message.id] = replaced[event.message.id].orEmpty() + event.projectionRetractions
        if (replaced.size > 4096) replaced.remove(replaced.keys.first())
        return event
    }

    private fun knownReplacement(event: TimelineUpsert): TimelineUpsert =
        replaced[event.message.id]?.let { event.copy(projectionRetractions = it) } ?: event

    fun awaitsArchive(sequence: Long): Boolean = awaitingArchive.any { ended[it] == sequence }

    fun retractionsFor(ids: Set<String>): Map<String, Long> = buildMap {
        ids.forEach { putAll(replaced[it].orEmpty()) }
    }

    fun waitingArchiveIds(): Set<String> = archives.values.asSequence().filter { it.waitingFor.isNotEmpty() }
        .mapTo(hashSetOf()) { it.event.message.id }

    private fun withoutWaitingArchives(events: List<VerifiedConversationEvent>): List<VerifiedConversationEvent> =
        events.filterNot { it is TimelineUpsert && isWaiting(it.message.id) }

    private fun isWaiting(messageId: String): Boolean = archives.values.any {
        it.waitingFor.isNotEmpty() && it.event.message.id == messageId
    }

    private fun List<VerifiedConversationEvent>.archive(data: JsonValue): TimelineUpsert? {
        val messageId = (data.at("message") ?: data).nonBlankText("id") ?: return null
        return filterIsInstance<TimelineUpsert>().firstOrNull {
            val row = it.message
            row.id == messageId && row.sender == "assistant" && row.state == "CONFIRMED" && !row.localPlaceholder
        }
    }

    private fun attempt(frame: JsonValue): Attempt? {
        val turn = frame.number("turn")?.takeIf { it > 0 } ?: return null
        val step = frame.number("step")?.takeIf { it > 0 } ?: return null
        val start = frame.number("startedAfterSeq")?.takeIf { it >= 0 } ?: return null
        return Attempt(start, turn, step)
    }
}

internal fun TimelineUpsert.replacingHarnessAttempt(
    message: TimelineMessage, retraction: VerifiedConversationEvent.TimelineTombstoned,
): TimelineUpsert = copy(
    eventId = "harness-replace:${retraction.eventId}", revision = retraction.revision,
    message = message.copy(contentRevision = retraction.revision),
    projectionRetractions = mapOf(retraction.messageId to retraction.revision),
)

internal fun TimelineUpsert.currentHarnessArchive(rows: Map<String, TimelineMessage>): TimelineUpsert? =
    rows[message.id]?.let { copy(message = it, revision = it.contentRevision ?: revision) }

internal fun List<VerifiedConversationEvent>.currentHarnessArchives(rows: Map<String, TimelineMessage>): List<VerifiedConversationEvent> =
    mapNotNull { event -> if (event is TimelineUpsert) event.currentHarnessArchive(rows) else event }

/** 新基线明确撤下旧尝试时，和同批已核验的持久正文一次发布。 */
internal fun List<VerifiedConversationEvent>.withHarnessBaselineRetractions(
    retractions: List<VerifiedConversationEvent.TimelineTombstoned>,
    remember: (TimelineUpsert) -> TimelineUpsert,
): List<VerifiedConversationEvent> {
    if (retractions.isEmpty()) return this
    val index = indexOfFirst { it is TimelineUpsert && !it.message.localPlaceholder && it.message.sender == "assistant" }
    val durable = getOrNull(index) as? TimelineUpsert ?: return this + retractions
    val retired = retractions.associate { it.messageId to it.revision }
    val replacement = remember(durable.copy(projectionRetractions = durable.projectionRetractions + retired))
    return toMutableList().apply { set(index, replacement) }
}

/** 只有明确回执关联的临时行能补齐归档里缺失的工具步骤。 */
internal fun TimelineMessage.mergeHarnessReplyTools(provisional: TimelineMessage, owned: Set<String>): TimelineMessage {
    val own = timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>().mapTo(hashSetOf()) { it.stepId }
    val missing = provisional.timelineSteps.filterIsInstance<ExecutionTimelineStep.ToolCallStep>()
        .filter { it.stepId in owned && it.stepId !in own }
    val migrated = missing.map { it.copy(step = it.step.copy(sourceMessageId = id), bodyOffset = 0) }
    val updated = (migrated + timelineSteps).mapIndexed { index, step ->
        if (step is ExecutionTimelineStep.ToolCallStep) step.copy(step = step.step.copy(sourceMessageId = id), orderIndex = index)
        else step
    }
    val prior = executionSteps + provisional.executionSteps.filter { it.stepId in owned }.map { it.copy(sourceMessageId = id) }
    return copy(timelineSteps = updated, executionSteps = mergeDerivedExecutionSteps(updated, prior))
}
