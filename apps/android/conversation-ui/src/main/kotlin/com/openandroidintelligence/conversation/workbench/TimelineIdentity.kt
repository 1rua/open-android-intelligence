package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.ProcessKey
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.ThoughtHandoff
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.ToolTimingAnchor
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.ToolTimingAlias
import com.openandroidintelligence.conversation.workbench.TimelineDisplayModel.TurnSegmentItem

/** 旧消息没有任务标识时，仅在已经划定的执行段内合并同一个调用。 */
internal fun TimelineDisplayModel.mergeUnboundToolUpdates(segment: List<TurnSegmentItem>): List<TurnSegmentItem> {
    if (segment.size < 2 || !segment.first().entry.generationId.isNullOrBlank()) return segment

    val latest = mutableMapOf<String, NativeExecutionStep>()
    var hasUpdates = false
    segment.forEach { item ->
        item.sourceSteps.forEach { step ->
            if (step.stepId.isNotBlank()) {
                val previous = latest[step.stepId]
                if (previous != null) hasUpdates = true
                latest[step.stepId] = previous?.mergeDisplaySnapshot(step) ?: step
            }
        }
    }
    if (!hasUpdates) return segment

    return segment.mapNotNull { item -> applyUnboundUpdate(item, latest) }
}

private fun TimelineDisplayModel.applyUnboundUpdate(item: TurnSegmentItem, latest: MutableMap<String, NativeExecutionStep>): TurnSegmentItem? {
    // 首次出现的位置接纳最新内容，后续重复位置只保留其它合法内容。
    val steps = item.sourceSteps.mapNotNull { step ->
        if (step.stepId.isBlank()) step else latest.remove(step.stepId)
    }
    if (steps == item.sourceSteps) return item
    val ids = steps.mapTo(hashSetOf()) { it.stepId }
    val entry = item.entry.copy(
        executionSteps = steps,
        timelineSteps = item.entry.timelineSteps.filter {
            it !is ExecutionTimelineStep.ToolCallStep || normalizeNativeStepId(it.stepId) in ids
        },
    )
    return if (steps.isEmpty() && !entry.hasReasoningSteps && entry.text.isBlank() && entry.attachments.isEmpty()) {
        null
    } else {
        item.copy(entry = entry, sourceSteps = steps, analysis = null)
    }
}

/** 优先按共享消息或步骤衔接相邻快照，纯思考缺少共同锚点时只允许确证回合一对一交接。 */
internal fun TimelineDisplayModel.retainProcessKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
    val usedKeys = items.filterIsInstance<TimelineDisplayItem.Single>().mapTo(hashSetOf()) { it.key }
    val segmentCounts = items.asSequence().filterIsInstance<TimelineDisplayItem.Execution>()
        .mapNotNull { it.run.generationId }.groupingBy { it }.eachCount()
    val keysFromPreviousFrame = processKeysByAnchor
    val nextKeysByAnchor = mutableMapOf<String, MutableList<ProcessKey>>()
    val nextThoughtHandoffKeys = mutableMapOf<ThoughtHandoff, String>()
    var boundaryKey: String? = null
    val resolvedItems = items.map { item ->
        if (item !is TimelineDisplayItem.Execution) {
            boundaryKey = item.segmentBoundaryKey() ?: boundaryKey
            return@map item
        }
        val run = item.run
        val anchors = processAnchors(item)
        val previousKey = anchors.firstNotNullOfOrNull { anchor ->
            previousProcessKey(keysFromPreviousFrame[anchor].orEmpty(), run.generationId, usedKeys)
        }
        val handoff = thoughtHandoff(item, segmentCounts, boundaryKey)
        val handoffKey = previousHandoffKey(item, handoff, usedKeys)
        val key = reserveProcessKey(previousKey ?: handoffKey ?: item.key, run, usedKeys)
        anchors.forEach { nextKeysByAnchor.getOrPut(it) { mutableListOf() }.add(ProcessKey(run.generationId, key)) }
        if (handoff != null && item.key.startsWith("remote-stream:")) nextThoughtHandoffKeys[handoff] = key
        if (key == item.key) item else item.copy(run = run.copy(segmentKey = key))
    }
    processKeysByAnchor = nextKeysByAnchor
    thoughtHandoffKeys = nextThoughtHandoffKeys
    return resolvedItems
}

private fun TimelineDisplayModel.previousProcessKey(candidates: List<ProcessKey>, generation: String?, usedKeys: Set<String>): String? {
    val sameGeneration = candidates.filter { it.generationId == generation }
    val matches = sameGeneration.ifEmpty {
        candidates.filter { it.generationId.canShareProcessWith(generation) }
    }
    return matches.singleOrNull()?.key?.takeUnless { it in usedKeys }
}

private fun TimelineDisplayModel.thoughtHandoff(
    item: TimelineDisplayItem.Execution,
    segmentCounts: Map<String, Int>,
    boundary: String?,
): ThoughtHandoff? {
    val run = item.run
    val generation = run.generationId ?: return null
    if (segmentCounts[generation] != 1 || generation.isBlank() || ToolCallPairing.isProvisionalGenerationId(generation)) return null
    if (run.stepCount == 0 || run.toolCallCount > 0) return null
    return ThoughtHandoff(generation, boundary)
}

private fun TimelineDisplayModel.previousHandoffKey(
    item: TimelineDisplayItem.Execution,
    handoff: ThoughtHandoff?,
    usedKeys: Set<String>,
): String? {
    if (handoff == null || NativeExecutionStep.isTemporarySourceMessageId(item.key)) return null
    if (item.run.finalEntry.localPlaceholder || item.run.finalEntry.pendingAcceptance) return null
    return thoughtHandoffKeys[handoff]?.takeUnless { it in usedKeys }
}

/** 与过程键一样按相邻快照保留原生调用别名，计时以整轮为范围，允许步骤移到另一展示段。 */
internal fun TimelineDisplayModel.retainToolTimingKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
    val current = timingAliases(items)

    toolTimingAliases = matchTimingAliases(current)

    val changedKeys = toolTimingAliases.filter { (key, alias) -> key != alias.key }
    if (changedKeys.isEmpty()) return items
    return items.map { item ->
        if (item !is TimelineDisplayItem.Execution) return@map item
        val steps = item.run.steps.map { step ->
            val alias = (step as? ExecutionStep.ToolCall)?.let { changedKeys[it.timingKey] }
            if (step is ExecutionStep.ToolCall && alias != null) step.copy(timingKey = alias.key) else step
        }
        if (steps == item.run.steps) item else item.copy(run = item.run.copy(steps = steps))
    }
}

private fun TimelineDisplayModel.timingAliases(items: List<TimelineDisplayItem>): Map<String, ToolTimingAlias> {
    val current = mutableMapOf<String, ToolTimingAlias>()
    var userKey: String? = null
    for (item in items) {
        if (item is TimelineDisplayItem.Single && item.entry.isUser) userKey = item.key
        if (item !is TimelineDisplayItem.Execution) continue
        val turn = item.run.generationId
        val provisional = provisionalTurn(turn)
        appendToolAliases(current, item, userKey, provisional)
    }
    return current
}

private fun TimelineDisplayModel.appendToolAliases(
    current: MutableMap<String, ToolTimingAlias>, item: TimelineDisplayItem.Execution, userKey: String?, provisional: Boolean,
) {
        for (step in item.run.steps) {
            if (step !is ExecutionStep.ToolCall) continue
            val callId = ToolCallPairing.normalizeCallId(step.nativeStepId) ?: continue
            current[step.timingKey] = ToolTimingAlias(ToolTimingAnchor(userKey, callId), provisional, step.timingKey)
        }
}

private fun TimelineDisplayModel.matchTimingAliases(current: Map<String, ToolTimingAlias>): Map<String, ToolTimingAlias> {
    val previous = toolTimingAliases
    // 先保留还在当前快照里的身份。只在同一用户轮次内匹配一对一的临时键到正式键，审批行不改变该边界。
    val replaced = previous.filter { (key, alias) -> alias.provisional && key !in current }
        .values.groupBy { it.anchor }
    val confirmed = current.filter { (key, alias) -> !alias.provisional && key !in previous }
        .values.groupingBy { it.anchor }.eachCount()
    return current.mapValues { (key, alias) ->
        val retainedKey = previous[key]?.key ?: if (!alias.provisional && confirmed[alias.anchor] == 1) {
            replaced[alias.anchor]?.singleOrNull()?.key
        } else null
        if (retainedKey == null) alias else alias.copy(key = retainedKey)
    }
}

private fun TimelineDisplayModel.provisionalTurn(turn: String?) = turn == null || ToolCallPairing.isProvisionalGenerationId(turn)

/**
 * 为执行段补齐 [AssistantExecutionRun.hasCompletedFinalAnswer]：
 * 既覆盖段内自带最终正文，也覆盖纯原生工具段紧随同回合独立最终助手气泡（`[Execution, Single(final)]`）的契约。
 */
internal fun TimelineDisplayModel.markCompletedFinalAnswers(
    items: List<TimelineDisplayItem>, activeTurnKeys: Set<String>,
): List<TimelineDisplayItem> = items.mapIndexed { index, item ->
    if (item !is TimelineDisplayItem.Execution) return@mapIndexed item
    val run = item.run
    val completed = when {
        run.isStreaming -> false
        run.hasFinalAnswer -> true
        else -> followedByAnswer(run, items.getOrNull(index + 1), activeTurnKeys)
    }
    if (completed == run.hasCompletedFinalAnswer) item else item.copy(run = run.copy(hasCompletedFinalAnswer = completed))
}

private fun TimelineDisplayModel.followedByAnswer(run: AssistantExecutionRun, next: TimelineDisplayItem?, active: Set<String>): Boolean {
    val message = next as? TimelineDisplayItem.Single ?: return false
    if (message.isProcessReply) return false
    val entry = message.entry
    if (!entry.isAnswerEligible() || !sameAnswerTurn(run.generationId, entry.generationId)) return false
    if (entry.isStreaming || (entry.text.isBlank() && entry.attachments.isEmpty())) return false
    val generation = entry.executionGenerationState
    return if (generation != null) generation.isTerminal() else entry.key !in active
}

private fun TimelineDisplayModel.sameAnswerTurn(current: String?, next: String?): Boolean =
    current == null || next == null || current == next ||
        ToolCallPairing.isProvisionalGenerationId(current) || ToolCallPairing.isProvisionalGenerationId(next)

internal fun TimelineDisplayModel.retainUserItemKeys(items: List<TimelineDisplayItem>): List<TimelineDisplayItem> {
    val singleUsersByClient = items.filterIsInstance<TimelineDisplayItem.Single>()
        .filter { it.entry.isUser && it.entry.clientMessageId != null }
        .groupBy { requireNotNull(it.entry.clientMessageId).value }
        .filterValues { it.size == 1 }
    // 不跨缺失行或身份冲突保留别名，也不随历史会话无限积累。
    userItemKeys.keys.retainAll(singleUsersByClient.keys)
    val reservedKeys = items.mapTo(hashSetOf()) { it.key }
    return items.map { item ->
        if (item !is TimelineDisplayItem.Single || !item.entry.isUser) return@map item
        val clientId = item.entry.clientMessageId?.value ?: return@map item
        // 同一 client 对应多行时逐条保留真实键，不能把合法消息交给列表误合并。
        if (clientId !in singleUsersByClient) return@map item
        val firstKey = userItemKeys.getOrPut(clientId) { item.key }
        val key = if (firstKey == item.key || reservedKeys.add(firstKey)) firstKey else item.key
        // 旧别名若与另一条消息或执行段撞键，退回本行真实键并保持后续帧稳定。
        userItemKeys[clientId] = key
        item.copy(key = key)
    }
}
