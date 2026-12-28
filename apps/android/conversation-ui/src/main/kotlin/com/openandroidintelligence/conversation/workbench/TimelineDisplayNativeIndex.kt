package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.state.isStaleDuplicateUserEcho

/** 单帧时间线构建阶段预收集的原生步骤索引与临时 generationId 映射。 */
internal data class TimelineNativeStepIndex(
    val latestNativeSteps: LinkedHashMap<Pair<String, String>, NativeExecutionStep>,
    val nativeStepSources: Map<Pair<String, String>, Int>,
    val identityAliases: Map<Pair<String, String>, Pair<String, String>>,
    val ephemeralToAuthoritativeGeneration: Map<String, String>,
) {
    fun effectiveGenerationId(rawGenerationId: String?): String? {
        val clean = rawGenerationId?.takeIf(String::isNotBlank) ?: return null
        return ephemeralToAuthoritativeGeneration[clean] ?: clean
    }

    fun rawGenerationAliases(): Map<String, Set<String>> {
        val aliases = mutableMapOf<String, MutableSet<String>>()
        ephemeralToAuthoritativeGeneration.forEach { (ephemeral, authoritative) ->
            aliases.getOrPut(authoritative) { linkedSetOf() }.add(ephemeral)
        }
        return aliases
    }

    fun sourceStepsForEntry(
        entryIndex: Int,
        rawGenerationId: String?,
        allEntryNative: List<NativeExecutionStep>,
    ): List<NativeExecutionStep> {
        if (rawGenerationId == null || allEntryNative.isEmpty()) return allEntryNative
        return allEntryNative
            .distinctBy { normalizeNativeStepId(it.stepId) }
            .mapNotNull { step ->
                val cleanStepId = normalizeNativeStepId(step.stepId)
                val canonical = identityAliases[rawGenerationId to cleanStepId] ?: (rawGenerationId to cleanStepId)
                if (nativeStepSources[canonical] == entryIndex) latestNativeSteps[canonical] else null
            }
    }
}

/** 收集每个原生步骤的首次来源索引、合并后最新快照及跨临时 generationId 的别名。 */
internal fun collectTimelineNativeStepIndex(entries: List<TimelineEntry>): TimelineNativeStepIndex {
    val latestNativeSteps = linkedMapOf<Pair<String, String>, NativeExecutionStep>()
    val nativeStepSources = mutableMapOf<Pair<String, String>, Int>()
    val identityAliases = mutableMapOf<Pair<String, String>, Pair<String, String>>()
    val canonicalKeysByStepId = mutableMapOf<String, MutableList<Pair<String, String>>>()
    val ephemeralToAuthoritative = mutableMapOf<String, String>()
    val provisionalByCanonical = mutableMapOf<Pair<String, String>, MutableSet<String>>()

    entries.forEachIndexed { index, entry ->
        val generationId = entry.generationId?.takeIf(String::isNotBlank)
        if (!isExecutionEligible(entry) || generationId == null) return@forEachIndexed
        entry.allNativeSteps().forEach { rawStep ->
            recordNativeStepSnapshot(
                entries, index, generationId, rawStep,
                latestNativeSteps, nativeStepSources, identityAliases, canonicalKeysByStepId,
                ephemeralToAuthoritative, provisionalByCanonical,
            )
        }
    }
    return TimelineNativeStepIndex(latestNativeSteps, nativeStepSources, identityAliases, ephemeralToAuthoritative)
}

private fun recordNativeStepSnapshot(
    entries: List<TimelineEntry>,
    entryIndex: Int,
    generationId: String,
    rawStep: NativeExecutionStep,
    latestNativeSteps: LinkedHashMap<Pair<String, String>, NativeExecutionStep>,
    nativeStepSources: MutableMap<Pair<String, String>, Int>,
    identityAliases: MutableMap<Pair<String, String>, Pair<String, String>>,
    canonicalKeysByStepId: MutableMap<String, MutableList<Pair<String, String>>>,
    ephemeralToAuthoritative: MutableMap<String, String>,
    provisionalByCanonical: MutableMap<Pair<String, String>, MutableSet<String>>,
) {
    val cleanStepId = normalizeNativeStepId(rawStep.stepId)
    val step = if (rawStep.stepId == cleanStepId) rawStep else rawStep.copy(stepId = cleanStepId)
    val rawIdentity = generationId to cleanStepId
    val canonical = identityAliases[rawIdentity] ?: resolveCanonicalStepIdentity(
        entries, entryIndex, generationId, cleanStepId, nativeStepSources, canonicalKeysByStepId,
        ephemeralToAuthoritative, provisionalByCanonical,
    )
    identityAliases[rawIdentity] = canonical
    val previous = latestNativeSteps[canonical]
    if (previous == null) {
        nativeStepSources[canonical] = entryIndex
        latestNativeSteps[canonical] = step
        canonicalKeysByStepId.getOrPut(cleanStepId) { mutableListOf() }.add(canonical)
    } else {
        latestNativeSteps[canonical] = previous.mergeDisplaySnapshot(step)
    }
}

private fun resolveCanonicalStepIdentity(
    entries: List<TimelineEntry>,
    entryIndex: Int,
    generationId: String,
    cleanStepId: String,
    nativeStepSources: Map<Pair<String, String>, Int>,
    canonicalKeysByStepId: Map<String, List<Pair<String, String>>>,
    ephemeralToAuthoritative: MutableMap<String, String>,
    provisionalByCanonical: MutableMap<Pair<String, String>, MutableSet<String>>,
): Pair<String, String> {
    val existingMatch = canonicalKeysByStepId[cleanStepId]?.lastOrNull { existingKey ->
        val existingIndex = nativeStepSources[existingKey] ?: return@lastOrNull false
        val anyProvisional = ToolCallPairing.isProvisionalGenerationId(generationId) ||
            ToolCallPairing.isProvisionalGenerationId(existingKey.first)
        anyProvisional && !hasTurnBreakBetween(entries, existingIndex, entryIndex)
    } ?: return generationId to cleanStepId

    recordGenerationAlias(existingMatch, generationId, ephemeralToAuthoritative, provisionalByCanonical)
    return existingMatch
}

private fun recordGenerationAlias(
    existingMatch: Pair<String, String>,
    incomingGen: String,
    ephemeralToAuthoritative: MutableMap<String, String>,
    provisionalByCanonical: MutableMap<Pair<String, String>, MutableSet<String>>,
) {
    val existingGen = existingMatch.first
    val existingProvisional = ToolCallPairing.isProvisionalGenerationId(existingGen)
    val incomingProvisional = ToolCallPairing.isProvisionalGenerationId(incomingGen)
    val provisionals = provisionalByCanonical.getOrPut(existingMatch) { linkedSetOf() }
    if (existingProvisional) provisionals.add(existingGen)
    if (incomingProvisional) provisionals.add(incomingGen)
    // 链式临时轮次（如 request -> acp-turn -> 权威 ID）必须整体收敛到同一权威 generationId。
    val authoritative = when {
        !incomingProvisional -> incomingGen
        !existingProvisional -> existingGen
        else -> provisionals.firstNotNullOfOrNull { ephemeralToAuthoritative[it] }
    } ?: return
    provisionals.forEach { ephemeralToAuthoritative[it] = authoritative }
}

private fun hasTurnBreakBetween(entries: List<TimelineEntry>, fromIndex: Int, toIndex: Int): Boolean {
    for (idx in (fromIndex + 1) until toIndex) {
        if (!isExecutionEligible(entries[idx]) && !isStaleDuplicateUserEcho(entries, idx)) return true
    }
    return false
}

/** 计算属于当前活跃生成回合的条目键集合。 */
internal fun resolveCurrentTurnKeys(
    entries: List<TimelineEntry>,
    generation: GenerationState?,
    generationId: String?,
    stepIndex: TimelineNativeStepIndex,
): Set<String> {
    if (generation == null) return emptySet()
    val latestTurnEntry = entries.lastOrNull { it.isUser || isExecutionEligible(it) }
    val currentGen = stepIndex.effectiveGenerationId(generationId ?: latestTurnEntry?.generationId)
    return if (currentGen != null) {
        entries.asSequence()
            .filter { isExecutionEligible(it) && stepIndex.effectiveGenerationId(it.generationId) == currentGen }
            .mapTo(hashSetOf()) { it.key }
    } else {
        entries.asReversed().asSequence()
            .takeWhile { !it.isUser }
            .filter { isExecutionEligible(it) && stepIndex.effectiveGenerationId(it.generationId) == null }
            .mapTo(hashSetOf()) { it.key }
    }
}

/** 记录每个有效 generationId 在当前帧中最后一条具备自身内容的消息索引。 */
internal fun computeLastMessageIndexByTurn(
    entries: List<TimelineEntry>,
    stepIndex: TimelineNativeStepIndex,
): Map<String, Int> {
    val result = mutableMapOf<String, Int>()
    val nativeSourceIndices = stepIndex.nativeStepSources.values.toHashSet()
    for (index in entries.indices.reversed()) {
        val entry = entries[index]
        val turn = stepIndex.effectiveGenerationId(entry.generationId) ?: continue
        if (turn !in result && entry.canAnchorLastMessage(index in nativeSourceIndices)) result[turn] = index
    }
    return result
}

private fun TimelineEntry.canAnchorLastMessage(ownsNativeSteps: Boolean): Boolean {
    if (isUser) return true
    if (!isExecutionEligible(this)) return false
    if (ownsNativeSteps || attachments.isNotEmpty()) return true
    if (text.isNotBlank() && !mayContainExecutionMarkup(text)) return true
    if (!hasReasoningSteps && text.isBlank()) return false
    return orderedAssistantBlocks().any { block -> isExecutionBlock(block.block) || block.block.hasVisibleContent() }
}

/** 同轮内只要后续仍有正文或执行内容，先保留当前条目供整段判断。 */
internal fun hasTrailingContentInSameGeneration(
    entries: List<TimelineEntry>,
    fromIndex: Int,
    resolvedGenerationId: String?,
    stepIndex: TimelineNativeStepIndex,
): Boolean {
    if (resolvedGenerationId.isNullOrBlank() || entries[fromIndex].endsExecutionSegment) return false
    for (nextIdx in (fromIndex + 1) until entries.size) {
        val next = entries[nextIdx]
        if (!isExecutionEligible(next) || stepIndex.effectiveGenerationId(next.generationId) != resolvedGenerationId) {
            return false
        }
        if (next.hasProcessPayload()) return true
        if (next.endsExecutionSegment) return false
    }
    return false
}

private fun TimelineEntry.hasProcessPayload(): Boolean =
    text.isNotBlank() || attachments.isNotEmpty() || hasReasoningSteps || hasExecutionSteps

/** 将原生步骤最新快照映射回单条消息的有序 timelineSteps。 */
internal fun filterEntryTimelineSteps(
    entry: TimelineEntry,
    resolvedGenerationId: String?,
    sourceStepById: Map<String, NativeExecutionStep>,
): List<ExecutionTimelineStep> {
    if (entry.timelineSteps.isEmpty() || resolvedGenerationId == null) return entry.timelineSteps
    return entry.timelineSteps.mapNotNull { step ->
        when (step) {
            is ExecutionTimelineStep.ThinkingStep -> step
            is ExecutionTimelineStep.ToolCallStep ->
                sourceStepById[normalizeNativeStepId(step.stepId)]?.let { updated -> step.copy(step = updated) }
        }
    }
}
