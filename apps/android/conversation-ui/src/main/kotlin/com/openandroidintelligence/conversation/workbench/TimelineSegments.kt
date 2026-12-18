package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.TurnSegmentItem

internal fun TimelineDisplayModel.buildTurnSegment(
    segment: List<TurnSegmentItem>,
    generation: GenerationState?,
): List<TimelineDisplayItem> {
    val allNativeOnly = segment.all { it.nativeOnly }
    val generationState = segment.firstNotNullOfOrNull { it.entry.executionGenerationState } ?: generation
    val terminalGeneration = generationState?.isTerminal() == true

    if (allNativeOnly) {
        return listOf(TimelineDisplayItem.Execution(buildUnifiedRun(segment, generation, allNativeOnly = true)))
    }

    val hasAnyExecution = segment.any(TurnSegmentItem::hasEffectiveProcess)
    if (!hasAnyExecution) {
        return visibleSingles(segment, terminalGeneration)
    }

    val run = buildUnifiedRun(segment, generation, allNativeOnly = false)
    if (run.steps.isEmpty() && !run.hasFinalAnswer) {
        return visibleSingles(segment, terminalGeneration)
    }
    return listOf(TimelineDisplayItem.Execution(run))
}

private fun TimelineDisplayModel.visibleSingles(segment: List<TurnSegmentItem>, terminal: Boolean): List<TimelineDisplayItem> =
    segment.mapNotNull { item ->
        val entry = item.entry
        if (item.analysis?.blocks != null && !item.analysis.finalVisible && entry.attachments.isEmpty()) {
            return@mapNotNull null
        }
        TimelineDisplayItem.Single(if (terminal) entry.copy(isStreaming = false) else entry)
    }

/** 旧版同条消息已带过程和末尾正文，独立工具事实仍归属这条消息的过程。 */
private fun TimelineDisplayModel.findLegacyFinalItem(segment: List<TurnSegmentItem>): TurnSegmentItem? {
    val index = segment.indexOfLast { !it.entry.executionFact && (it.hasEffectiveProcess || it.hasFinalText) }
    val candidate = segment.getOrNull(index) ?: return null
    if (!candidate.hasFinalText || candidate.analysis?.executionCount == 0) return null
    return candidate.takeIf { segment.drop(index + 1).none { it.hasVisibleProgress } }
}

private data class SegmentAnswer(val item: TurnSegmentItem, val attachmentOnly: Boolean)

private fun TimelineDisplayModel.selectSegmentAnswer(
    resolved: List<TurnSegmentItem>,
    allNativeOnly: Boolean,
    streamActive: Boolean,
): SegmentAnswer {
    if (allNativeOnly) return SegmentAnswer(resolved.first(), attachmentOnly = false)
    val explicit = resolved.lastOrNull(TurnSegmentItem::hasExplicitAnswer)
    if (explicit != null) return SegmentAnswer(explicit, isAttachmentOnlyAnswer(explicit, streamActive))
    val lastVisible = resolved.lastOrNull(TurnSegmentItem::hasVisiblePayload) ?: return SegmentAnswer(resolved.last(), false)
    val attachmentOnly = isAttachmentOnlyAnswer(lastVisible, streamActive)
    if (attachmentOnly || lastVisible.hasFinalText || lastVisible.isProcessAttachment) {
        return SegmentAnswer(lastVisible, attachmentOnly)
    }
    return SegmentAnswer(findLegacyFinalItem(resolved) ?: resolved.last(), false)
}

private fun TimelineDisplayModel.isAttachmentOnlyAnswer(item: TurnSegmentItem, streamActive: Boolean): Boolean {
    if (item.nativeOnly || item.isProgress || item.hasFinalText || item.entry.attachments.isEmpty()) return false
    return item.isFinal || item.isLastInTurn && !streamActive
}

/**
 * 统一执行段构建器：无论段内是纯原生工具、纯思考、单条异构混合还是跨条交错（思考1 -> 工具A -> 思考2 -> 工具B），
 * 全部通过唯一有序循环展平到 [AssistantExecutionRun.steps]，绝不按类型拆分归堆。
 */
private fun TimelineDisplayModel.buildUnifiedRun(
    segment: List<TurnSegmentItem>,
    generation: GenerationState?,
    allNativeOnly: Boolean,
): AssistantExecutionRun {
    val generationId = segment.firstNotNullOfOrNull { it.entry.generationId?.takeIf { id -> id.isNotBlank() } }
    val explicitGenerationState = segment.firstNotNullOfOrNull { it.entry.executionGenerationState }
    val effectiveGenerationState = explicitGenerationState ?: generation.takeUnless { allNativeOnly }
    val terminalGeneration = effectiveGenerationState?.isTerminal() == true
    val allNativeSteps = segment.flatMap { it.sourceSteps }
    val streamActive = isProcessStreaming(segment, allNativeSteps, effectiveGenerationState)
    val resolved = segment.map { item -> resolveProcessItem(item, terminalGeneration, streamActive) }

    val (finalItem, attachmentOnlyAnswer) = selectSegmentAnswer(resolved, allNativeOnly, streamActive)
    val finalEntry = finalItem.entry
    val hasFinalAnswer = attachmentOnlyAnswer || finalItem.hasFinalText
    val finalBlocks = if (hasFinalAnswer && !attachmentOnlyAnswer) finalItem.analysis?.finalBlocks.orEmpty() else emptyList()
    val steps = TimelineExecutionSteps(generationId, terminalGeneration, streamActive)
    resolved.forEach { item -> steps.append(item, item === finalItem && hasFinalAnswer) }
    val result = steps.finish(allNativeOnly, allNativeSteps)
    val stableFinal = finalEntry.withFinalStreamingState(streamActive, allNativeOnly)

    return AssistantExecutionRun(
        segmentKey = segment.first().processKey(generationId),
        finalEntry = stableFinal,
        finalBlocks = finalBlocks,
        steps = result.steps,
        stepCount = result.stepCount,
        failedStepCount = result.failedCount,
        interrupted = result.interrupted,
        isStreaming = streamActive,
        finalEntryIsStreaming = !allNativeOnly && finalEntry.isStreaming && streamActive,
        hasFinalAnswer = hasFinalAnswer,
        generationId = generationId,
        processOrigin = result.origin,
    )
}

private fun TimelineDisplayModel.resolveProcessItem(item: TurnSegmentItem, terminal: Boolean, streaming: Boolean): TurnSegmentItem {
    if (item.nativeOnly || item.analysis?.blocks != null) return item
    return item.copy(analysis = analyseParsed(item.entry, item.sourceSteps, terminal, streaming))
}
