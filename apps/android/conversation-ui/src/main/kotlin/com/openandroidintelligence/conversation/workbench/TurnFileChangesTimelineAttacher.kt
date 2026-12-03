package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.ApprovalCardState
import com.openandroidintelligence.conversation.state.TimelineEntry

private sealed interface TurnFileBucket {
    data class ByGeneration(val resolvedGenerationId: String) : TurnFileBucket
    data class Unbound(val ordinal: Int) : TurnFileBucket
}

private data class CollectedTurnEntries(
    val entriesByTurn: Map<TurnFileBucket, List<TimelineEntry>>,
    val unboundStepsByTurn: Map<TurnFileBucket.Unbound, List<NativeExecutionStep>>,
    val waitingApprovalTurns: Set<TurnFileBucket>,
)

private data class TurnDisplayTargets(
    val itemIndicesByTurn: Map<TurnFileBucket, List<Int>>,
    val lastVisibleIndexByTurn: Map<TurnFileBucket, Int>,
)

/**
 * 轮次文件变动后处理：在不增删列表项、不改动已有 item key 的前提下，
 * 按轮次聚合原生步骤与权威轮次 Diff，并仅在该轮结束后挂载到最后一个可见助手项。
 */
internal fun attachTurnFileChanges(
    items: List<TimelineDisplayItem>,
    entries: List<TimelineEntry>,
    latestNativeSteps: Map<Pair<String, String>, NativeExecutionStep>,
    effectiveGenerationId: (String?) -> String?,
    rawGenerationAliases: Map<String, Set<String>>,
    generation: GenerationState?,
    currentTurnKeys: Set<String>,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
): List<TimelineDisplayItem> {
    if (items.isEmpty()) return items
    if (!hasAnyTurnFileChangeCandidate(entries, latestNativeSteps, turnFileChangesByGeneration)) return items

    val provisionalToAuthoritative = resolveProvisionalGenerations(items)
    val resolveTurnGen: (String?) -> String? = { raw ->
        effectiveGenerationId(raw)?.let { provisionalToAuthoritative[it] ?: it }
    }
    val aliasesByResolvedGen = buildGenerationAliases(rawGenerationAliases, provisionalToAuthoritative)
    val collected = collectTurnEntriesAndSteps(entries, resolveTurnGen)
    val genStepsByTurn = collectGenerationSteps(latestNativeSteps, resolveTurnGen)
    val targets = locateTurnDisplayTargets(items, resolveTurnGen)
    if (targets.lastVisibleIndexByTurn.isEmpty()) return items

    val summaryByTargetIndex = mutableMapOf<Int, TurnFileChangeSummary>()
    targets.lastVisibleIndexByTurn.forEach { (bucket, targetIndex) ->
        val summary = resolveTurnFileChangeSummary(
            bucket = bucket,
            items = items,
            collected = collected,
            genStepsByTurn = genStepsByTurn,
            turnItemIndices = targets.itemIndicesByTurn[bucket].orEmpty(),
            generation = generation,
            currentTurnKeys = currentTurnKeys,
            turnFileChangesByGeneration = turnFileChangesByGeneration,
            aliasesByResolvedGen = aliasesByResolvedGen,
        )
        if (summary != null) summaryByTargetIndex[targetIndex] = summary
    }
    return applyTurnFileSummaries(items, summaryByTargetIndex)
}

private fun hasAnyTurnFileChangeCandidate(
    entries: List<TimelineEntry>,
    latestNativeSteps: Map<Pair<String, String>, NativeExecutionStep>,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
): Boolean {
    if (turnFileChangesByGeneration.isNotEmpty()) return true
    if (latestNativeSteps.values.any { it.fileChanges.isNotEmpty() }) return true
    return entries.any { entry ->
        isExecutionEligible(entry) &&
            entry.generationId.isNullOrBlank() &&
            entry.allNativeSteps().any { it.fileChanges.isNotEmpty() }
    }
}

private fun resolveProvisionalGenerations(items: List<TimelineDisplayItem>): Map<String, String> {
    val result = mutableMapOf<String, String>()
    items.forEachIndexed { index, item ->
        val runGen = completedProvisionalExecutionGen(item) ?: return@forEachIndexed
        val nextGen = authoritativeNextAssistantGen(items.getOrNull(index + 1), runGen) ?: return@forEachIndexed
        result[runGen] = nextGen
    }
    return result
}

private fun completedProvisionalExecutionGen(item: TimelineDisplayItem): String? {
    val run = (item as? TimelineDisplayItem.Execution)?.run ?: return null
    val runGen = run.generationId?.takeIf(String::isNotBlank) ?: return null
    val match = ToolCallPairing.isProvisionalGenerationId(runGen) && !run.hasFinalAnswer && run.hasCompletedFinalAnswer
    return runGen.takeIf { match }
}

private fun authoritativeNextAssistantGen(nextItem: TimelineDisplayItem?, runGen: String): String? {
    val next = (nextItem as? TimelineDisplayItem.Single)?.entry ?: return null
    val nextGen = next.generationId?.takeIf(String::isNotBlank) ?: return null
    val valid = isExecutionEligible(next) && nextGen != runGen && !ToolCallPairing.isProvisionalGenerationId(nextGen)
    return nextGen.takeIf { valid }
}

private fun buildGenerationAliases(
    rawGenerationAliases: Map<String, Set<String>>,
    provisionalToAuthoritative: Map<String, String>,
): Map<String, Set<String>> {
    val aliasesByResolvedGen = mutableMapOf<String, MutableSet<String>>()
    rawGenerationAliases.forEach { (resolved, aliases) ->
        val target = provisionalToAuthoritative[resolved] ?: resolved
        val bucket = aliasesByResolvedGen.getOrPut(target) { linkedSetOf() }
        if (resolved != target) bucket.add(resolved)
        bucket.addAll(aliases)
    }
    provisionalToAuthoritative.forEach { (provisional, authoritative) ->
        aliasesByResolvedGen.getOrPut(authoritative) { linkedSetOf() }.add(provisional)
    }
    return aliasesByResolvedGen
}

private fun collectTurnEntriesAndSteps(
    entries: List<TimelineEntry>,
    resolveTurnGen: (String?) -> String?,
): CollectedTurnEntries {
    val entriesByTurn = linkedMapOf<TurnFileBucket, MutableList<TimelineEntry>>()
    val unboundStepsByTurn = linkedMapOf<TurnFileBucket.Unbound, LinkedHashMap<String, NativeExecutionStep>>()
    val waitingApprovalTurns = hashSetOf<TurnFileBucket>()
    var unboundOrdinal = 0
    entries.forEach { entry ->
        if (entry.isUser) {
            unboundOrdinal++
            return@forEach
        }
        val bucket = resolveTurnBucket(resolveTurnGen(entry.generationId), unboundOrdinal)
        if (entry.approval is ApprovalCardState.Waiting || entry.approval is ApprovalCardState.Submitting) {
            waitingApprovalTurns += bucket
        }
        if (!isExecutionEligible(entry)) return@forEach
        entriesByTurn.getOrPut(bucket) { mutableListOf() }.add(entry)
        if (bucket is TurnFileBucket.Unbound) {
            mergeEntryStepsInto(unboundStepsByTurn.getOrPut(bucket) { linkedMapOf() }, entry.allNativeSteps())
        }
    }
    return CollectedTurnEntries(
        entriesByTurn = entriesByTurn,
        unboundStepsByTurn = unboundStepsByTurn.mapValues { (_, steps) -> steps.values.toList() },
        waitingApprovalTurns = waitingApprovalTurns,
    )
}

private fun mergeEntryStepsInto(
    target: LinkedHashMap<String, NativeExecutionStep>,
    steps: List<NativeExecutionStep>,
) {
    steps.forEach { step ->
        val stepKey = normalizeNativeStepId(step.stepId).ifBlank { step.eventId }
        target[stepKey] = target[stepKey]?.mergeDisplaySnapshot(step) ?: step
    }
}

private fun collectGenerationSteps(
    latestNativeSteps: Map<Pair<String, String>, NativeExecutionStep>,
    resolveTurnGen: (String?) -> String?,
): Map<TurnFileBucket.ByGeneration, List<NativeExecutionStep>> {
    val grouped = linkedMapOf<TurnFileBucket.ByGeneration, LinkedHashMap<String, NativeExecutionStep>>()
    latestNativeSteps.forEach { (canonicalKey, step) ->
        val resolvedGen = resolveTurnGen(canonicalKey.first) ?: return@forEach
        val bucket = TurnFileBucket.ByGeneration(resolvedGen)
        val mergedSteps = grouped.getOrPut(bucket) { linkedMapOf() }
        val stepKey = normalizeNativeStepId(step.stepId).ifBlank { step.eventId }
        mergedSteps[stepKey] = mergedSteps[stepKey]?.mergeDisplaySnapshot(step) ?: step
    }
    return grouped.mapValues { (_, steps) -> steps.values.toList() }
}

private fun locateTurnDisplayTargets(
    items: List<TimelineDisplayItem>,
    resolveTurnGen: (String?) -> String?,
): TurnDisplayTargets {
    val itemIndicesByTurn = linkedMapOf<TurnFileBucket, MutableList<Int>>()
    val lastVisibleIndexByTurn = linkedMapOf<TurnFileBucket, Int>()
    var unboundOrdinal = 0
    items.forEachIndexed { index, item ->
        when (item) {
            is TimelineDisplayItem.Single -> {
                if (item.entry.isUser) {
                    unboundOrdinal++
                } else if (isExecutionEligible(item.entry)) {
                    val bucket = resolveTurnBucket(resolveTurnGen(item.entry.generationId), unboundOrdinal)
                    itemIndicesByTurn.getOrPut(bucket) { mutableListOf() }.add(index)
                    if (isVisibleAssistantSingle(item.entry)) lastVisibleIndexByTurn[bucket] = index
                }
            }

            is TimelineDisplayItem.Execution -> {
                val bucket = resolveTurnBucket(resolveTurnGen(item.run.generationId), unboundOrdinal)
                itemIndicesByTurn.getOrPut(bucket) { mutableListOf() }.add(index)
                lastVisibleIndexByTurn[bucket] = index
            }
        }
    }
    return TurnDisplayTargets(itemIndicesByTurn, lastVisibleIndexByTurn)
}

private fun resolveTurnFileChangeSummary(
    bucket: TurnFileBucket,
    items: List<TimelineDisplayItem>,
    collected: CollectedTurnEntries,
    genStepsByTurn: Map<TurnFileBucket.ByGeneration, List<NativeExecutionStep>>,
    turnItemIndices: List<Int>,
    generation: GenerationState?,
    currentTurnKeys: Set<String>,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
    aliasesByResolvedGen: Map<String, Set<String>>,
): TurnFileChangeSummary? {
    val turnEntries = collected.entriesByTurn[bucket].orEmpty()
    val turnSteps = when (bucket) {
        is TurnFileBucket.ByGeneration -> genStepsByTurn[bucket].orEmpty()
        is TurnFileBucket.Unbound -> collected.unboundStepsByTurn[bucket].orEmpty()
    }
    val explicitState = turnEntries.lastOrNull { it.executionGenerationState != null }?.executionGenerationState
    val effectiveState = explicitState ?: generation.takeIf { turnEntries.any { entry -> entry.key in currentTurnKeys } }
    val isTerminal = effectiveState?.isTerminal() == true
    val waitingApproval = !isTerminal && bucket in collected.waitingApprovalTurns
    if (!isTurnReadyForFileChanges(effectiveState, isTerminal, turnEntries, turnSteps, turnItemIndices, items, waitingApproval)) {
        return null
    }
    val authoritativeSummary = lookupAuthoritativeSummary(bucket, turnFileChangesByGeneration, aliasesByResolvedGen)
    val excludedStepIds = if (isTerminal) {
        turnSteps.asSequence().filter { it.status == NativeExecutionStatus.RUNNING }.mapTo(hashSetOf()) { it.stepId }
    } else {
        emptySet()
    }
    return TurnFileChangeAggregator.aggregateTurn(
        steps = turnSteps,
        authoritativeSummary = authoritativeSummary,
        excludedStepIds = excludedStepIds,
    )?.takeIf { it.files.isNotEmpty() }
}

private fun isUnfinishedGenerationState(state: GenerationState?): Boolean =
    state.isActiveExecution() || state == GenerationState.OUTCOME_UNKNOWN || state == GenerationState.UNSUPPORTED

private fun isTurnReadyForFileChanges(
    effectiveState: GenerationState?,
    isTerminal: Boolean,
    turnEntries: List<TimelineEntry>,
    turnSteps: List<NativeExecutionStep>,
    turnItemIndices: List<Int>,
    items: List<TimelineDisplayItem>,
    waitingApproval: Boolean,
): Boolean {
    if (isUnfinishedGenerationState(effectiveState) || waitingApproval) return false
    if (turnEntries.any { it.localPlaceholder || it.pendingAcceptance }) return false
    if (!isTerminal && turnEntries.any { it.isStreaming }) return false
    if (hasStreamingOrInterruptedDisplayItem(turnItemIndices, items, isTerminal)) return false
    return isTerminal || !hasRunningNativeOrToolStep(turnSteps, turnItemIndices, items)
}

private fun hasStreamingOrInterruptedDisplayItem(
    turnItemIndices: List<Int>,
    items: List<TimelineDisplayItem>,
    isTerminal: Boolean,
): Boolean = turnItemIndices.any { idx ->
    when (val displayItem = items[idx]) {
        is TimelineDisplayItem.Execution -> displayItem.run.isStreaming || (!isTerminal && displayItem.run.interrupted)
        is TimelineDisplayItem.Single -> !isTerminal && displayItem.entry.isStreaming
    }
}

private fun hasRunningNativeOrToolStep(
    turnSteps: List<NativeExecutionStep>,
    turnItemIndices: List<Int>,
    items: List<TimelineDisplayItem>,
): Boolean {
    if (turnSteps.any { it.status == NativeExecutionStatus.RUNNING }) return true
    return turnItemIndices.any { idx ->
        val execution = items[idx] as? TimelineDisplayItem.Execution ?: return@any false
        execution.run.steps.any { step -> step is ExecutionStep.ToolCall && step.block.isRunning }
    }
}

private fun lookupAuthoritativeSummary(
    bucket: TurnFileBucket,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
    aliasesByResolvedGen: Map<String, Set<String>>,
): TurnFileChangeSummary? = when (bucket) {
    is TurnFileBucket.ByGeneration -> turnFileChangesByGeneration[bucket.resolvedGenerationId]
        ?: aliasesByResolvedGen[bucket.resolvedGenerationId]?.firstNotNullOfOrNull { turnFileChangesByGeneration[it] }
    is TurnFileBucket.Unbound -> null
}

private fun applyTurnFileSummaries(
    items: List<TimelineDisplayItem>,
    summaryByTargetIndex: Map<Int, TurnFileChangeSummary>,
): List<TimelineDisplayItem> {
    if (summaryByTargetIndex.isEmpty()) return items
    return items.mapIndexed { index, item ->
        val summary = summaryByTargetIndex[index] ?: return@mapIndexed item
        when (item) {
            is TimelineDisplayItem.Execution -> item.copy(run = item.run.copy(turnFileChanges = summary))
            is TimelineDisplayItem.Single -> item.copy(turnFileChanges = summary)
        }
    }
}

private fun resolveTurnBucket(resolvedGen: String?, unboundOrdinal: Int): TurnFileBucket =
    if (resolvedGen != null) TurnFileBucket.ByGeneration(resolvedGen) else TurnFileBucket.Unbound(unboundOrdinal)

private fun isVisibleAssistantSingle(entry: TimelineEntry): Boolean =
    entry.text.isNotBlank() ||
        entry.attachments.isNotEmpty() ||
        entry.hasExecutionSteps ||
        entry.hasReasoningSteps
