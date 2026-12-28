package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent

internal fun workbenchCanonicalStepId(stepId: String): String =
    ToolCallPairing.normalizeCallId(stepId) ?: stepId

internal fun workbenchCanonicalStep(step: NativeExecutionStep): NativeExecutionStep {
    val cleanId = workbenchCanonicalStepId(step.stepId)
    return if (step.stepId == cleanId) step else step.copy(stepId = cleanId)
}

internal fun workbenchValidExecutionEvent(event: VerifiedConversationEvent.ExecutionStepsUpdated): Boolean {
    if (event.generationId.isBlank() || event.executionRevision < 0) return false
    return event.steps.none { it.stepId.isBlank() || it.eventId.isBlank() || it.revision < 0 }
}

internal fun workbenchAcceptsExecutionRevision(
    event: VerifiedConversationEvent.ExecutionStepsUpdated,
    previousRevision: Long,
    previousSteps: List<NativeExecutionStep>,
): Boolean {
    if (event.executionRevision > previousRevision) return true
    return event.steps.any { incoming ->
        val incomingId = workbenchCanonicalStepId(incoming.stepId)
        val previous = previousSteps.firstOrNull { workbenchCanonicalStepId(it.stepId) == incomingId }
        when {
            previous == null -> event.executionRevision == previousRevision
            !ToolCallPairing.isTerminalStatus(previous.status) &&
                ToolCallPairing.isTerminalStatus(incoming.status) -> true
            else -> false
        }
    }
}

internal fun workbenchExecutionPromptConflicts(previous: String?, incoming: String?): Boolean =
    previous != null && !incoming.isNullOrBlank() && previous != incoming

/** 无可用消息锚点时保留独立工具轮，优先按轮次归属与顺序号插入，再回退到时间边界。 */
internal fun WorkbenchHistoryWindow.insertStandaloneExecution(
    entries: MutableList<TimelineEntry>,
    identity: Pair<String, String>,
    candidates: List<NativeExecutionStep>,
    facts: NativeExecutionFacts,
    terminal: Boolean,
    buildEntry: (String, String, List<NativeExecutionStep>, NativeExecutionFacts, Long, Boolean, ClientMessageId?) -> TimelineEntry,
) {
    val steps = executionStepsInWindow(identity, candidates)
    if (steps.isEmpty()) return
    val ordered = steps.sortedBy { it.orderSequence ?: Long.MAX_VALUE }
    val first = ordered.first()
    val generationId = identity.second
    val timestamp = first.occurredAt?.takeIf { it > 0L } ?: facts.occurredAt
    val key = "execution-fact:$generationId:${first.stepId}"
    val row = buildEntry(key, generationId, ordered, facts, timestamp, terminal, null)
    entries.add(standaloneInsertionIndex(entries, generationId, first.orderSequence, timestamp), row)
}

private fun standaloneInsertionIndex(
    entries: List<TimelineEntry>,
    generationId: String,
    stepOrderSequence: Long?,
    timestamp: Long,
): Int {
    val turnStart = entries.indexOfFirst { it.generationId == generationId }
    if (turnStart >= 0) return indexWithinTurn(entries, turnStart, generationId, stepOrderSequence)
    indexByOrderSequence(entries, stepOrderSequence)?.let { return it }
    return indexByTimestampOrLiveBoundary(entries, timestamp)
}

private fun indexByOrderSequence(entries: List<TimelineEntry>, stepOrderSequence: Long?): Int? {
    if (stepOrderSequence == null) return null
    return entries.indexOfFirst { it.orderSequence != null && it.orderSequence > stepOrderSequence }.takeIf { it >= 0 }
}

private fun indexByTimestampOrLiveBoundary(entries: List<TimelineEntry>, timestamp: Long): Int {
    if (timestamp > 0L) {
        return entries.indexOfFirst { it.isUser && it.timestamp > timestamp }.takeIf { it >= 0 } ?: entries.size
    }
    // 零时间戳归档工具没有显式锚点时，不越过后续带墙钟时间的实时用户行。
    return entries.indexOfFirst { it.isUser && it.timestamp > 0L && it.historySequence == null }
        .takeIf { it >= 0 } ?: entries.size
}

private fun indexWithinTurn(
    entries: List<TimelineEntry>,
    turnStart: Int,
    generationId: String,
    stepOrderSequence: Long?,
): Int {
    val turnEnd = ((turnStart + 1) until entries.size)
        .firstOrNull { entries[it].isUser && entries[it].generationId != generationId } ?: entries.size
    if (stepOrderSequence == null) return turnEnd
    return (turnStart until turnEnd).firstOrNull { idx ->
        val seq = entries[idx].orderSequence
        seq != null && seq > stepOrderSequence
    } ?: turnEnd
}

/** 原生工具是独立的展示事实，版本号与正文版本各自维护。 */
internal data class NativeExecutionFacts(
    val revision: Long,
    val occurredAt: Long,
    val steps: List<NativeExecutionStep>,
    val presentationOrigins: Map<String, StreamPresentationOrigin>,
    val clientMessageId: String?,
    val userMessageId: String?,
)

internal data class ExecutionRecordPlan(
    val event: VerifiedConversationEvent.ExecutionStepsUpdated,
    val targetKey: Pair<String, String>,
    val incomingStepIds: Set<String>,
    val merge: WorkbenchExecutionMerge,
)

/** 仅保存一次投影的中间结果，不持有控制器中的状态。 */
internal class WorkbenchExecutionMerge(
    var occurredAt: Long,
    var clientMessageId: String?,
    var userMessageId: String?,
    previousOrigins: Map<String, StreamPresentationOrigin>,
) {
    val steps = linkedMapOf<String, NativeExecutionStep>()
    val origins = previousOrigins.toMutableMap()

    fun addCanonicalStep(step: NativeExecutionStep) {
        val previous = steps[step.stepId]
        steps[step.stepId] = previous?.applyNewerSnapshot(step) ?: step
    }

    fun mergeMetadata(otherTime: Long, otherClientId: String?, otherUserId: String?) {
        if (otherTime > 0L && (occurredAt <= 0L || otherTime < occurredAt)) occurredAt = otherTime
        if (clientMessageId == null) clientMessageId = otherClientId
        if (userMessageId == null) userMessageId = otherUserId
    }
}

internal fun workbenchFileChangeStepIds(summary: TurnFileChangeSummary): Set<String> =
    summary.files.mapNotNullTo(hashSetOf()) { entry ->
        entry.sourceStepId?.takeIf { it.isNotBlank() }?.let(::workbenchCanonicalStepId)
    }

/** 先保留已登记别名的次序，再追加文件证据匹配到的临时轮次。 */
internal fun workbenchFileChangeAliases(
    conversationId: String,
    generationId: String,
    incomingStepIds: Set<String>,
    aliases: Map<Pair<String, String>, String>,
    summaries: Map<Pair<String, String>, TurnFileChangeSummary>,
): Set<String> {
    val result = linkedSetOf<String>()
    aliases.forEach { (key, mappedGen) ->
        if (key.first == conversationId && mappedGen == generationId) result += key.second
    }
    if (incomingStepIds.isEmpty()) return result
    summaries.forEach { (key, summary) ->
        if (workbenchOverlappingFileSummary(key, summary, conversationId, generationId, incomingStepIds)) {
            result += key.second
        }
    }
    return result
}

private fun workbenchOverlappingFileSummary(
    key: Pair<String, String>,
    summary: TurnFileChangeSummary,
    conversationId: String,
    generationId: String,
    incomingStepIds: Set<String>,
): Boolean {
    if (key.first != conversationId || key.second == generationId) return false
    if (!ToolCallPairing.isProvisionalGenerationId(key.second)) return false
    return summary.files.any { entry ->
        entry.sourceStepId?.takeIf { it.isNotBlank() }?.let(::workbenchCanonicalStepId) in incomingStepIds
    }
}

internal fun workbenchMergeTurnFileChangeSummary(
    existing: TurnFileChangeSummary?,
    incoming: TurnFileChangeSummary,
): TurnFileChangeSummary? {
    if (incoming.authoritativeTurnDiff) {
        if (incoming.files.isEmpty()) return incoming
        return TurnFileChangeAggregator.aggregateEntries(incoming.files, authoritativeTurnDiff = true) ?: incoming
    }
    if (existing?.authoritativeTurnDiff == true) return existing
    val normalized = TurnFileChangeAggregator.aggregateEntries(incoming.files, authoritativeTurnDiff = false)
        ?: return existing
    if (existing == null || existing.files.isEmpty()) return normalized
    return TurnFileChangeAggregator.aggregateEntries(
        existing.files + normalized.files,
        authoritativeTurnDiff = false,
    ) ?: normalized
}

internal fun workbenchProjectTurnFileChanges(
    threadId: String?,
    summaries: Map<Pair<String, String>, TurnFileChangeSummary>,
): Map<String, TurnFileChangeSummary> {
    if (threadId == null || summaries.isEmpty()) return emptyMap()
    var projected: LinkedHashMap<String, TurnFileChangeSummary>? = null
    summaries.forEach { (key, summary) ->
        if (key.first == threadId) {
            val target = projected ?: LinkedHashMap<String, TurnFileChangeSummary>().also { projected = it }
            target[key.second] = summary
        }
    }
    return projected ?: emptyMap()
}
