package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.VerifiedConversationEvent
import kotlinx.coroutines.flow.first

internal fun WorkbenchSession.recordExecutionFacts(event: VerifiedConversationEvent.ExecutionStepsUpdated, fromHistory: Boolean = false) {
    if (!workbenchValidExecutionEvent(event)) return
    val key = event.conversationId.value to event.generationId
    val previous = executionFacts[key]
    if (!acceptExecutionFacts(event, previous, fromHistory)) return
    val incomingStepIds = event.steps.mapTo(hashSetOf()) { workbenchCanonicalStepId(it.stepId) }
    val provisional = ToolCallPairing.isProvisionalGenerationId(event.generationId)
    val overlaps = overlappingExecutionFacts(event, incomingStepIds, provisional)
    val targetKey = executionTargetKey(key, provisional, overlaps)
    val targetPrevious = executionFacts[targetKey]
    val merge = createExecutionMerge(event, targetPrevious)
    val plan = ExecutionRecordPlan(event, targetKey, incomingStepIds, merge)
    if (!provisional) {
        overlaps.forEach { (provisionalKey, facts) -> mergeProvisionalExecutionFacts(plan, provisionalKey, facts) }
    } else if (targetKey != key) {
        historyWindow.moveExecutionSteps(key, targetKey, incomingStepIds)
        rememberProvisionalGenerationAlias(event.conversationId.value, event.generationId, targetKey.second)
    }
    targetPrevious?.steps?.forEach { merge.addCanonicalStep(workbenchCanonicalStep(it)) }
    recordIncomingExecutionSteps(plan)
    val revision = maxOf(targetPrevious?.revision ?: 0L, event.executionRevision)
    executionFacts[targetKey] = NativeExecutionFacts(
        revision, merge.occurredAt, merge.steps.values.toList(), merge.origins,
        merge.clientMessageId, merge.userMessageId,
    )
}

private fun WorkbenchSession.createExecutionMerge(
    event: VerifiedConversationEvent.ExecutionStepsUpdated,
    previous: NativeExecutionFacts?,
): WorkbenchExecutionMerge = WorkbenchExecutionMerge(
    occurredAt = previous?.occurredAt ?: event.occurredAt,
    clientMessageId = previous?.clientMessageId ?: event.clientMessageId?.takeIf { it.isNotBlank() },
    userMessageId = previous?.userMessageId ?: event.userMessageId?.takeIf { it.isNotBlank() },
    previousOrigins = previous?.presentationOrigins.orEmpty(),
)

private fun WorkbenchSession.acceptExecutionFacts(
    event: VerifiedConversationEvent.ExecutionStepsUpdated,
    previous: NativeExecutionFacts?,
    fromHistory: Boolean,
): Boolean {
    if (workbenchExecutionPromptConflicts(previous?.clientMessageId, event.clientMessageId)) return false
    if (workbenchExecutionPromptConflicts(previous?.userMessageId, event.userMessageId)) return false
    if (fromHistory) historyWindow.includeExecutionSteps(event)
    return previous == null || workbenchAcceptsExecutionRevision(event, previous.revision, previous.steps)
}

private fun WorkbenchSession.overlappingExecutionFacts(
    event: VerifiedConversationEvent.ExecutionStepsUpdated,
    incomingStepIds: Set<String>,
    incomingIsProvisional: Boolean,
): List<Map.Entry<Pair<String, String>, NativeExecutionFacts>> = executionFacts.entries.filter { (key, facts) ->
    key.first == event.conversationId.value && key.second != event.generationId &&
        (incomingIsProvisional || ToolCallPairing.isProvisionalGenerationId(key.second)) &&
        facts.steps.any { workbenchCanonicalStepId(it.stepId) in incomingStepIds }
}

private fun WorkbenchSession.executionTargetKey(
    key: Pair<String, String>,
    incomingIsProvisional: Boolean,
    overlaps: List<Map.Entry<Pair<String, String>, NativeExecutionFacts>>,
): Pair<String, String> {
    if (!incomingIsProvisional) return key
    return overlaps.firstOrNull { (otherKey, _) ->
        !ToolCallPairing.isProvisionalGenerationId(otherKey.second)
    }?.key ?: key
}

private fun WorkbenchSession.mergeProvisionalExecutionFacts(
    plan: ExecutionRecordPlan,
    provisionalKey: Pair<String, String>,
    facts: NativeExecutionFacts,
) {
    val remaining = mergeProvisionalExecutionSteps(plan, provisionalKey, facts)
    historyWindow.moveExecutionSteps(provisionalKey, plan.targetKey, plan.incomingStepIds)
    plan.merge.mergeMetadata(facts.occurredAt, facts.clientMessageId, facts.userMessageId)
    if (remaining.isEmpty()) {
        executionFacts.remove(provisionalKey)
    } else {
        executionFacts[provisionalKey] = facts.copy(
            steps = remaining,
            presentationOrigins = facts.presentationOrigins.filterKeys { it !in plan.incomingStepIds },
        )
    }
    rememberProvisionalGenerationAlias(plan.event.conversationId.value, provisionalKey.second, plan.targetKey.second)
}

private fun WorkbenchSession.mergeProvisionalExecutionSteps(
    plan: ExecutionRecordPlan,
    provisionalKey: Pair<String, String>,
    facts: NativeExecutionFacts,
): List<NativeExecutionStep> {
    val remaining = mutableListOf<NativeExecutionStep>()
    facts.steps.forEach { rawStep ->
        val step = workbenchCanonicalStep(rawStep)
        if (step.stepId !in plan.incomingStepIds) {
            remaining += step
        } else {
            plan.merge.addCanonicalStep(step)
            facts.presentationOrigins[step.stepId]?.let { plan.merge.origins.putIfAbsent(step.stepId, it) }
            migrateExecutionArrival(plan, provisionalKey, step.stepId)
        }
    }
    return remaining
}

private fun WorkbenchSession.migrateExecutionArrival(plan: ExecutionRecordPlan, provisionalKey: Pair<String, String>, stepId: String) {
    val conversationId = plan.event.conversationId.value
    val previousKey = Triple(conversationId, provisionalKey.second, stepId)
    val targetKey = Triple(conversationId, plan.targetKey.second, stepId)
    executionStepArrivalOrder.remove(previousKey)?.let { executionStepArrivalOrder.putIfAbsent(targetKey, it) }
}

private fun WorkbenchSession.recordIncomingExecutionSteps(plan: ExecutionRecordPlan) {
    val event = plan.event
    val clientId = event.clientMessageId?.takeIf { it.isNotBlank() }
    val origin = displayOrigin(event.conversationId.value, event.presentationOrigin,
        generationId = event.generationId, clientId = clientId)
    event.steps.forEach { rawStep ->
        val step = workbenchCanonicalStep(rawStep)
        val arrivalKey = Triple(event.conversationId.value, plan.targetKey.second, step.stepId)
        if (arrivalKey !in executionStepArrivalOrder) executionStepArrivalOrder[arrivalKey] = ++nextArrivalOrder
        if (step.toolName.isNotBlank()) plan.merge.origins.putIfAbsent(step.stepId, origin)
        plan.merge.addCanonicalStep(step)
    }
}

private fun WorkbenchSession.rememberProvisionalGenerationAlias(
    conversationId: String,
    provisionalGenId: String,
    authoritativeGenId: String,
) {
    if (provisionalGenId.isBlank() || authoritativeGenId.isBlank() || provisionalGenId == authoritativeGenId) return
    if (!ToolCallPairing.isProvisionalGenerationId(provisionalGenId)) return
    if (ToolCallPairing.isProvisionalGenerationId(authoritativeGenId)) return
    provisionalGenerationAliases[conversationId to provisionalGenId] = authoritativeGenId
    while (provisionalGenerationAliases.size > MAX_PROVISIONAL_GENERATION_ALIASES) {
        provisionalGenerationAliases.remove(provisionalGenerationAliases.keys.first())
    }
    turnFileChanges.migrateAlias(conversationId, provisionalGenId, authoritativeGenId)
}

internal fun WorkbenchSession.recordTurnFileChanges(event: VerifiedConversationEvent.TurnFileChangesUpdated) {
    recordTurnFileChanges(
        conversationId = event.conversationId.value,
        rawGenId = event.generationId,
        summary = event.summary,
    )
}

internal fun WorkbenchSession.recordTurnFileChangesSnapshot(
    conversationId: String,
    snapshots: Map<String, TurnFileChangeSummary>,
    snapshotBaseVersion: Long,
) {
    snapshots.forEach { (generationId, summary) ->
        recordTurnFileChanges(conversationId, generationId, summary, snapshotBaseVersion)
    }
}

internal fun WorkbenchSession.recordTurnFileChanges(
    conversationId: String,
    rawGenId: String,
    summary: TurnFileChangeSummary,
    snapshotBaseVersion: Long? = null,
) {
    if (rawGenId.isBlank()) return
    val incomingStepIds = workbenchFileChangeStepIds(summary)
    val targetGenId = fileChangeTargetGeneration(conversationId, rawGenId, incomingStepIds)
    if (!ToolCallPairing.isProvisionalGenerationId(rawGenId)) {
        val aliases = turnFileChanges.aliases(
            conversationId, rawGenId, incomingStepIds, provisionalGenerationAliases,
        )
        aliases.forEach { rememberProvisionalGenerationAlias(conversationId, it, rawGenId) }
    }
    turnFileChanges.record(conversationId to targetGenId, summary, snapshotBaseVersion)
}

private fun WorkbenchSession.fileChangeTargetGeneration(
    conversationId: String,
    generationId: String,
    incomingStepIds: Set<String>,
): String {
    val current = provisionalGenerationAliases[conversationId to generationId] ?: generationId
    if (!ToolCallPairing.isProvisionalGenerationId(generationId) || current != generationId || incomingStepIds.isEmpty()) {
        return current
    }
    val matched = executionFacts.entries.firstOrNull { (key, facts) ->
        key.first == conversationId && !ToolCallPairing.isProvisionalGenerationId(key.second) &&
            facts.steps.any { workbenchCanonicalStepId(it.stepId) in incomingStepIds }
    }?.key?.second ?: return current
    rememberProvisionalGenerationAlias(conversationId, generationId, matched)
    return matched
}

internal fun WorkbenchSession.rememberExecutionTerminal(threadId: String, generationId: String,
    terminal: GenerationState = GenerationState.COMPLETED): Boolean {
    val changed = finishedGenerations.putIfAbsent(threadId to generationId, terminal) == null
    while (finishedGenerations.size > 4096) finishedGenerations.remove(finishedGenerations.keys.first())
    return changed
}
