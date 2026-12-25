package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.TurnSegmentItem

internal fun TimelineDisplayModel.buildTurnSegment(
    segment: List<TurnSegmentItem>,
    generation: GenerationState?,
): List<TimelineDisplayItem> {
    val hasExecution = segment.any { it.sourceSteps.isNotEmpty() || (it.analysis?.executionCount ?: 0) > 0 }
    fun keepsBubble(index: Int) = segment[index].keepsProgressBubble(hasExecution, segment.getOrNull(index - 1))
    val firstProgress = segment.indices.firstOrNull(::keepsBubble) ?: return buildSegmentItems(segment, generation)
    return buildList {
        var start = 0
        for (index in firstProgress until segment.size) {
            val item = segment[index]
            if (!keepsBubble(index)) continue
            // 助手播报独立显示，前后的执行步骤各自形成连续过程卡。
            if (start < index) {
                val before = buildSegmentItems(segment.subList(start, index), generation, splitByProgress = true)
                addAll(before.map { it.beforeProgressReply() })
            }
            add(item.progressBubble(generation))
            start = index + 1
        }
        if (start < segment.size) {
            addAll(buildSegmentItems(segment.subList(start, segment.size), generation, splitByProgress = true))
        }
    }
}

private fun TimelineDisplayItem.beforeProgressReply(): TimelineDisplayItem {
    if (this !is TimelineDisplayItem.Execution || !run.isStreaming || run.steps.any(ExecutionStep::isActivelyStreaming)) return this
    // 整轮仍在执行时，已结束的卡片不再跟随尾部回答显示生成动画。
    return copy(run = run.copy(isStreaming = false, finalEntryIsStreaming = false))
}

private fun TurnSegmentItem.progressBubble(generation: GenerationState?): TimelineDisplayItem.Single {
    val terminal = (entry.executionGenerationState ?: generation)?.isTerminal() == true
    return TimelineDisplayItem.Single(if (terminal) entry.copy(isStreaming = false) else entry, isProcessReply = true)
}

// 有正文时附件跟随气泡，仅有附件时继续按执行步骤或终答归属展示。
private fun TurnSegmentItem.keepsProgressBubble(hasExecution: Boolean, previous: TurnSegmentItem?): Boolean =
    !isFinal && sourceSteps.isEmpty() && analysis?.executionCount == 0 && analysis.finalVisible &&
        (isProgress || hasExecution && !isLastInTurn && !belongsToNativeTool(previous))

// 同条原生工具消息会先拆出工具再处理附件说明，保留附件与该工具的归属。
private fun TurnSegmentItem.belongsToNativeTool(previous: TurnSegmentItem?): Boolean =
    isProcessAttachment && previous?.nativeOnly == true && previous.entry.key == entry.key

private fun TimelineDisplayModel.buildSegmentItems(
    segment: List<TurnSegmentItem>,
    generation: GenerationState?,
    splitByProgress: Boolean = false,
): List<TimelineDisplayItem> {
    val allNativeOnly = segment.all { it.nativeOnly }
    // 独立原生工具沿用自身状态，播报拆出的工具卡仍要随整轮结束。
    val generationState = segment.firstNotNullOfOrNull { it.entry.executionGenerationState }
        ?: generation?.takeIf { !allNativeOnly || splitByProgress && it.isTerminal() }
    val terminalGeneration = generationState?.isTerminal() == true

    if (allNativeOnly) {
        return listOf(TimelineDisplayItem.Execution(buildUnifiedRun(segment, generationState, allNativeOnly = true)))
    }

    val hasAnyExecution = segment.any(TurnSegmentItem::hasEffectiveProcess)
    if (!hasAnyExecution) {
        return visibleSingles(segment, terminalGeneration)
    }

    val run = buildUnifiedRun(segment, generationState, allNativeOnly = false)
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
    return candidate.takeIf {
        segment.drop(index + 1).none { later -> later.hasVisibleProgress || later.hasIndependentToolAfter(candidate) }
    }
}

private fun TurnSegmentItem.hasIndependentToolAfter(previous: TurnSegmentItem): Boolean {
    if (!entry.executionFact) return false
    // 有来源时按归属判断。无来源但先后顺序明确时，完成任务不能把后续工具移到正文前。
    val reply = previous.entry
    val archivedAnswer = reply.hasReasoningSteps && reply.executionGenerationState == GenerationState.COMPLETED
    return sourceSteps.any { step ->
        val source = step.sourceMessageId
        val order = step.orderSequence ?: entry.orderSequence
        val later = order != null && reply.orderSequence != null && order > reply.orderSequence
        if (source.isNullOrBlank()) !archivedAnswer || later else source != reply.key
    }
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
    val terminalGeneration = generation?.isTerminal() == true
    val allNativeSteps = segment.flatMap { it.sourceSteps }
    val streamActive = isProcessStreaming(segment, allNativeSteps, generation)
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
