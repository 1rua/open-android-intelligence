package com.openandroidintelligence.conversation.data.remote

import com.openandroidintelligence.conversation.model.ExecutionTimelineStep
import com.openandroidintelligence.conversation.model.NativeExecutionStep
import com.openandroidintelligence.conversation.model.ToolCallPairing

internal fun mergeExecutionStep(existing: NativeExecutionStep, incoming: NativeExecutionStep): NativeExecutionStep {
    val merged = existing.mergeWith(incoming)
    // Codex 的空 changes 数组是明确的预览撤回；其他工具的缺省列表仍沿用通用合并规则。
    return if (incoming.toolName == "fileChange" && incoming.arguments == "[]" &&
        (!ToolCallPairing.isTerminalStatus(existing.status) || ToolCallPairing.isTerminalStatus(incoming.status))
    ) merged.copy(fileChanges = emptyList()) else merged
}

internal fun mergeDerivedExecutionSteps(
    timelineSteps: List<ExecutionTimelineStep>,
    existingSteps: List<NativeExecutionStep>,
): List<NativeExecutionStep> {
    val merged = linkedMapOf<String, NativeExecutionStep>()
    timelineSteps.forEach { item ->
        if (item is ExecutionTimelineStep.ToolCallStep) {
            merged[item.step.stepId] = merged[item.step.stepId]?.let { mergeExecutionStep(it, item.step) } ?: item.step
        }
    }
    existingSteps.forEach { old ->
        if (old.stepId !in merged) {
            merged[old.stepId] = old
        }
    }
    return merged.values.toList()
}
