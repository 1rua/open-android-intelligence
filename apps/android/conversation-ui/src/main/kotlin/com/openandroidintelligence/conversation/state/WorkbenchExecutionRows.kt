package com.openandroidintelligence.conversation.state

import com.openandroidintelligence.conversation.model.ClientMessageId
import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.NativeExecutionStatus
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.ToolCallPairing
import com.openandroidintelligence.conversation.ports.GenerationTracker
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import kotlinx.coroutines.flow.first

internal fun WorkbenchSession.insertNativeExecutionRows(entries: List<TimelineEntry>): List<TimelineEntry> {
    val threadId = activeThreadId ?: return entries
    return ExecutionRows(this, threadId, entries).render(entries)
}

/** 一次渲染共享同一份历史终态。实时状态按读取时刻判定，避免屏蔽迟到的取消回执。 */
private class ExecutionRows(
    private val session: WorkbenchSession,
    private val threadId: String,
    entries: List<TimelineEntry>,
) {
    private val tracker = session.repository as? GenerationTracker
    private val historicalTerminals = entries.asSequence().filter { entry ->
        entry.isUser && entry.generationId != null &&
            entry.clientMessageId?.value?.let { session.atomsFor(threadId)[it]?.delivery } != MessageDeliveryMode.STEER
    }.mapNotNull { entry ->
        entry.messageStatus?.terminalGenerationState()?.let { requireNotNull(entry.generationId) to it }
    }.groupBy({ it.first }, { it.second }).mapValues { (_, states) -> states.distinct().singleOrNull() }

    private val result = mutableListOf<TimelineEntry>()

    fun render(entries: List<TimelineEntry>): List<TimelineEntry> {
        entries.mapTo(result, ::project)
        session.executionFacts.forEach { (identity, facts) ->
            if (identity.first == threadId && facts.steps.isNotEmpty()) insertMissing(identity, facts)
        }
        return result
    }

    private fun taskState(generationId: String): GenerationState? = with(session) {
        when {
            threadId to generationId in cancelledGenerations -> GenerationState.CANCELLED
            threadId to generationId in finishedGenerations -> finishedGenerations[threadId to generationId]
            historicalTerminals[generationId] != null -> historicalTerminals[generationId]
            tracker?.generationId?.value == generationId -> tracker.generationState?.value
            else -> null
        }
    }

    private fun isTerminalState(state: GenerationState?): Boolean =
        state == GenerationState.COMPLETED || state == GenerationState.FAILED || state == GenerationState.CANCELLED

    private fun visibleSteps(generationId: String, steps: List<NativeExecutionStep>): List<NativeExecutionStep> =
        if (isTerminalState(taskState(generationId))) steps.map { step ->
            if (step.status == NativeExecutionStatus.RUNNING) step.copy(status = NativeExecutionStatus.UNKNOWN) else step
        } else steps

    private fun generationsCompatibleForStep(
        entryGen: String?,
        factGen: String,
        step: NativeExecutionStep,
        entryKey: String,
    ): Boolean {
        if (entryGen == factGen) return true
        if (!step.sourceMessageId.isNullOrBlank() && step.sourceMessageId == entryKey) return true
        if (entryGen == null) return true
        return ToolCallPairing.isProvisionalGenerationId(entryGen) ||
            ToolCallPairing.isProvisionalGenerationId(factGen)
    }

    private fun project(entry: TimelineEntry): TimelineEntry {
        if (entry.failureDiagnostic) return entry
        val generationId = entry.generationId
        if (entry.hasExecutionSteps) return mergeEmbeddedTools(entry)
        if (generationId == null || entry.isUser) return entry
        // 保持稳定正文的对象身份，减少流式追加时的历史重建。
        val terminal = taskState(generationId)?.takeIf(::isTerminalState)
        if (entry.executionGenerationState == terminal) return entry
        val projected = entry.copy(executionGenerationState = terminal)
        session.renderedEntryCache[entry.key]?.takeIf { it.entry === entry }?.let { cached ->
            session.renderedEntryCache[entry.key] = cached.copy(entry = projected)
        }
        return projected
    }

    private fun stepUpdates(entry: TimelineEntry): Map<String, NativeExecutionStep> {
        val updates = linkedMapOf<String, NativeExecutionStep>()
        session.executionFacts.forEach { (identity, facts) ->
            if (identity.first != threadId) return@forEach
            facts.steps.forEach { step ->
                if (generationsCompatibleForStep(entry.generationId, identity.second, step, entry.key)) {
                    val id = workbenchCanonicalStepId(step.stepId)
                    val normalized = if (step.stepId == id) step else step.copy(stepId = id)
                    updates[id] = updates[id]?.applyNewerSnapshot(normalized) ?: normalized
                }
            }
        }
        return updates
    }

    private fun mergeEmbeddedTools(entry: TimelineEntry): TimelineEntry {
        val generationId = entry.generationId
        val updates = stepUpdates(entry)
        val resolvedState = generationId?.let(::taskState)
        val terminal = isTerminalState(resolvedState)
        val steps = entry.executionSteps.map { it.applyNewerSnapshot(updates[workbenchCanonicalStepId(it.stepId)]) }
        val mergedExec = if (generationId != null) visibleSteps(generationId, steps) else steps
        val mergedTimeline = entry.timelineSteps.map { step ->
            when (step) {
                is ExecutionTimelineStep.ThinkingStep -> step
                is ExecutionTimelineStep.ToolCallStep -> {
                    val updated = step.step.applyNewerSnapshot(updates[workbenchCanonicalStepId(step.stepId)])
                    val settled = if (terminal && updated.status == NativeExecutionStatus.RUNNING) {
                        updated.copy(status = NativeExecutionStatus.UNKNOWN)
                    } else updated
                    step.copy(step = settled)
                }
            }
        }
        return entry.copy(
            executionSteps = mergedExec,
            timelineSteps = mergedTimeline,
            executionGenerationState = resolvedState,
        )
    }

    private fun buildFactEntry(
        key: String,
        generationId: String,
        steps: List<NativeExecutionStep>,
        facts: NativeExecutionFacts,
        timestamp: Long,
        terminal: Boolean,
        clientId: ClientMessageId? = null,
    ): TimelineEntry {
        val visible = visibleSteps(generationId, steps)
        return TimelineEntry(
            key = key,
            sender = "system",
            text = "",
            isUser = false,
            timestamp = timestamp,
            pendingAcceptance = false,
            batchGroupId = null,
            generationId = generationId,
            clientMessageId = clientId,
            executionSteps = visible,
            executionFact = true,
            presentation = StreamPresentationMetadata(StreamPresentationOrigin.SNAPSHOT, facts.revision,
                facts.presentationOrigins),
            isStreaming = !terminal && visible.any { it.status == NativeExecutionStatus.RUNNING },
            executionGenerationState = taskState(generationId),
            timelineSteps = visible.mapIndexed { idx, step ->
                ExecutionTimelineStep.ToolCallStep(step = step, bodyOffset = 0, orderIndex = idx)
            },
            orderSequence = visible.firstOrNull()?.orderSequence,
        )
    }

    private fun entryHasThought(entry: TimelineEntry): Boolean =
        entry.hasReasoningSteps || entry.text.contains("<think", ignoreCase = true)

    private fun insertMissing(identity: Pair<String, String>, facts: NativeExecutionFacts) {
        val generationId = identity.second
        val terminal = isTerminalState(taskState(generationId))
        val missing = facts.steps.filterNot { step ->
            val cleanStepId = workbenchCanonicalStepId(step.stepId)
            result.any { entry ->
                generationsCompatibleForStep(entry.generationId, generationId, step, entry.key) &&
                    (entry.executionSteps.any { workbenchCanonicalStepId(it.stepId) == cleanStepId } ||
                        entry.timelineSteps.any { it is ExecutionTimelineStep.ToolCallStep && workbenchCanonicalStepId(it.stepId) == cleanStepId })
            }
        }
        // 有宿主来源的步骤按其真实消息位置插入；缺源行时限定在当前回合窗口内，防止跨轮插队。
        val bySource = missing.filter { !it.sourceMessageId.isNullOrBlank() }.groupBy { requireNotNull(it.sourceMessageId) }
        bySource.forEach { (source, steps) -> insertAtSource(generationId, source, steps, facts, terminal) }
        val legacy = missing.filter { it.sourceMessageId.isNullOrBlank() }
        if (legacy.isNotEmpty()) insertByOrder(identity, legacy, facts, terminal)
    }

    private fun anchors(facts: NativeExecutionFacts) = result.withIndex().filter { (_, entry) ->
        entry.isUser && (facts.userMessageId != null && entry.key == facts.userMessageId ||
            facts.clientMessageId != null && entry.clientMessageId?.value == facts.clientMessageId)
    }

    private fun firstReply(generationId: String) =
        result.indexOfFirst { !it.executionFact && !it.isUser && it.generationId == generationId }

    private fun turnEnd(start: Int, generationId: String): Int =
        (start until result.size).firstOrNull { result[it].isUser && result[it].generationId != generationId }
            ?: result.size

    private fun insertAtSource(
        generationId: String, sourceId: String, steps: List<NativeExecutionStep>,
        facts: NativeExecutionFacts, terminal: Boolean,
    ) {
        val sourceIndex = result.indexOfFirst { it.key == sourceId && it.generationId == generationId && !it.isUser }
        val occurredAt = steps.mapNotNull { it.occurredAt }.firstOrNull()
        val orderSeq = steps.mapNotNull { it.orderSequence }.minOrNull()
        if (sourceIndex < 0 && occurredAt == null && orderSeq == null) return
        val index = if (sourceIndex >= 0) sourceIndex else sourcePosition(generationId, facts, orderSeq, occurredAt)
        result.add(
            index,
            buildFactEntry(
                key = "execution-fact:$generationId:$sourceId",
                facts = facts,
                generationId = generationId,
                steps = steps,
                timestamp = occurredAt ?: result.getOrNull(sourceIndex)?.timestamp ?: facts.occurredAt,
                terminal = terminal,
            ),
        )
    }

    private fun sourcePosition(
        generationId: String, facts: NativeExecutionFacts, orderSeq: Long?, occurredAt: Long?,
    ): Int {
        val start = anchors(facts).singleOrNull()?.index?.plus(1) ?: firstReply(generationId).takeIf { it >= 0 }
        val end = start?.let { turnEnd(it, generationId) } ?: result.size
        return ((start ?: 0) until end).firstOrNull { idx ->
            val existing = result[idx]
            if (orderSeq != null && existing.orderSequence != null) existing.orderSequence > orderSeq
            else occurredAt != null && existing.timestamp > occurredAt
        } ?: end
    }

    private fun insertByOrder(
        identity: Pair<String, String>, legacy: List<NativeExecutionStep>, facts: NativeExecutionFacts, terminal: Boolean,
    ) {
        val generationId = identity.second
        val anchors = anchors(facts)
        if (anchors.size > 1) return
        val anchor = anchors.singleOrNull()
        val messageIndex = firstReply(generationId)
        val hasExplicitOrdering = legacy.any { it.orderSequence != null || (it.occurredAt ?: 0L) > 0L }
        val minIndex = firstSlot(generationId, anchor?.index, messageIndex, hasExplicitOrdering)
            ?: return session.historyWindow.insertStandaloneExecution(result, identity, legacy, facts, terminal, ::buildFactEntry)
        val maxIndex = turnEnd(minIndex, generationId)
        val timestamp = anchor?.value?.timestamp ?: result.getOrNull(messageIndex)?.timestamp ?: facts.occurredAt
        insertWithinTurn(generationId, legacy, facts, terminal, minIndex, maxIndex, hasExplicitOrdering, timestamp)
    }

    private fun insertWithinTurn(
        generationId: String, legacy: List<NativeExecutionStep>, facts: NativeExecutionFacts, terminal: Boolean,
        minIndex: Int, maxIndex: Int, hasExplicitOrdering: Boolean, timestamp: Long,
    ) {
        val hasThoughtsInWindow = (minIndex until maxIndex).any { idx ->
            val e = result[idx]
            !e.isUser && entryHasThought(e)
        }
        val clientId = facts.clientMessageId?.let { runCatching { ClientMessageId(it) }.getOrNull() }
        if (!hasExplicitOrdering && !hasThoughtsInWindow) {
            var index = minIndex
            while (index < maxIndex && result[index].executionFact) index++
            result.add(index, buildFactEntry("execution-fact:$generationId", generationId, legacy, facts,
                timestamp, terminal, clientId))
            return
        }

        // 从后向前插入，保持先前计算的下标有效。
        val groups = orderedSteps(legacy, generationId).groupBy { step ->
            val arrival = arrivalOrder(generationId, step)
            (minIndex until maxIndex).firstOrNull { isAfter(result[it], step, arrival) } ?: maxIndex
        }
        groups.entries.sortedByDescending { it.key }.forEach { (slot, steps) ->
            val first = steps.first()
            val key = "execution-fact:$generationId:${first.stepId}"
            val time = first.occurredAt?.takeIf { it > 0L } ?: timestamp
            result.add(slot, buildFactEntry(key, generationId, steps, facts, time, terminal, clientId))
        }
    }

    private fun firstSlot(generationId: String, anchor: Int?, messageIndex: Int, ordered: Boolean): Int? {
        val activeTail = tracker?.generationId?.value == generationId &&
            taskState(generationId) in setOf(GenerationState.RUNNING, GenerationState.QUEUED, GenerationState.CANCEL_REQUESTED)
        return anchor?.plus(1) ?: messageIndex.takeIf { it >= 0 }
            ?: (result.indexOfLast { it.generationId != generationId } + 1).takeIf { activeTail && ordered }
    }

    private fun arrivalOrder(generationId: String, step: NativeExecutionStep) =
        session.executionStepArrivalOrder[Triple(threadId, generationId, workbenchCanonicalStepId(step.stepId))]

    private fun orderedSteps(steps: List<NativeExecutionStep>, generationId: String) = steps.sortedWith(
        compareBy(
            { it.orderSequence ?: Long.MAX_VALUE },
            { arrivalOrder(generationId, it) ?: Long.MAX_VALUE },
            { it.occurredAt ?: Long.MAX_VALUE },
        ),
    )

    // 先按宿主顺序；零时间戳归档行尊重主干顺序，不被先到达的实时到达序反超倒挂。
    private fun isAfter(existing: TimelineEntry, step: NativeExecutionStep, stepArrival: Long?): Boolean {
        val bySequence = later(existing.orderSequence, step.orderSequence)
        if (bySequence != null) return bySequence
        if (existing.timestamp <= 0L && existing.historySequence != null) return false
        val byArrival = later(session.mirroredArrivalOrder[threadId to existing.key], stepArrival)
        if (!existing.isUser && step.orderSequence == null && byArrival != null) return byArrival
        return later(existing.timestamp.takeIf { it > 0 }, step.occurredAt?.takeIf { it > 0 })
            ?: (!existing.isUser && byArrival == true)
    }

    private fun later(value: Long?, baseline: Long?): Boolean? =
        if (value == null || baseline == null || value == baseline) null else value > baseline
}
