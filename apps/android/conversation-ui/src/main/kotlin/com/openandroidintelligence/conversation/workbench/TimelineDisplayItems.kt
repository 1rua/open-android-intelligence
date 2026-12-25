package com.openandroidintelligence.conversation.workbench

import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.StreamPresentationOrigin
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry

/**
 * 时间线展示项：要么是单条消息（普通回答 / 用户消息 / 审批 / 系统回执），
 * 一段按真实时序平铺的助手执行过程（规格 §3.1 / R3），或一张独立问答卡。
 */
sealed interface TimelineDisplayItem {
    val key: String

    /**
     * LazyColumn 的复用分池标识：同一个 key 的呈现类型变化时（单条消息转为执行段），
     * 必须让 Compose 重建子组合，而不是复用类型已经不匹配的旧节点。
     */
    val contentType: String

    data class Single(
        val entry: TimelineEntry,
        /** 仅用于列表复用；用户行升级服务端身份时，entry.key 仍保留真实消息 ID。 */
        override val key: String = entry.key,
        /** 该轮结束后归属到本条最终助手展示项的文件变动汇总；未结束或无变动时为空。 */
        val turnFileChanges: TurnFileChangeSummary? = null,
        val finalOnly: Boolean = false,
        /** 同轮后续执行可确定这是过程回答。宿主给出的回复阶段仍按原值保存。 */
        val isProcessReply: Boolean = false,
        /** 同一条聚合消息中的过程正文范围，源消息身份和完整正文仍在 entry 中。 */
        val bodyRange: IntRange? = null,
    ) : TimelineDisplayItem {
        override val contentType: String get() = "single"
    }

    data class Question(val card: AgentQuestionCard) : TimelineDisplayItem {
        override val key: String get() = "agent-question:${card.conversationId.length}:${card.conversationId}:${card.id.value}"
        override val contentType: String get() = "agent-question"
    }

    data class Execution(val run: AssistantExecutionRun, private val listKey: String? = null) : TimelineDisplayItem {
        /**
         * 原生步骤用任务与公共来源身份固定段 key，旧 markup 沿用首条消息的 key。
         * 流式增量与事实行替换成历史来源消息时，展示身份保持稳定。
         */
        override val key: String get() = listKey ?: run.segmentKey

        override val contentType: String get() = "execution"
    }
}

/**
 * 一段连续助手执行过程的聚合结果；同一 generation 可有多个展示段。
 *
 * [finalBlocks] 是 [finalEntry] 里「尾部正文之前」的最终回答块；
 * 没有最终正文时为空，宿主不应伪造回答占位。
 */
data class AssistantExecutionRun(
    /**
     * 段身份：原生步骤取任务与公共来源身份，旧 markup 取段内首条消息 key。
     *
     * LazyColumn 的展示项 key 用这个字段，而不是随最终回答变化的 [key]；
     * 否则多消息回合里 finalEntry 换成后一条时，展示项会被当成新项。
     */
    val segmentKey: String,
    val finalEntry: TimelineEntry,
    val finalBlocks: List<TimelineBlock>,
    val steps: List<ExecutionStep>,
    val stepCount: Int,
    val failedStepCount: Int,
    val interrupted: Boolean,
    val isStreaming: Boolean,
    /** 只有最终回答所在消息仍在流式时，才在最终正文末尾画光标。 */
    val finalEntryIsStreaming: Boolean,
    val hasFinalAnswer: Boolean,
    /**
     * 本回合是否已结束且输出了最终回答，与过程卡是否挂载无关：
     * 当 `!isStreaming` 且满足以下任一条件时为 `true`：
     * 1. 本执行段内部已包含最终回答（`hasFinalAnswer == true`）；
     * 2. 纯原生工具执行段紧随同回合已完成的独立最终助手回答（兼容 `[Execution, Single(final)]` 拆分契约）。
     */
    val hasCompletedFinalAnswer: Boolean = !isStreaming && hasFinalAnswer,
    /** 宿主明确提供的任务身份，与连续展示段的身份分开保存。 */
    val generationId: String? = null,
    /** 首个执行步骤的来源，后续新增步骤不改变入场资格。 */
    val processOrigin: StreamPresentationOrigin? = null,
    /** 该轮结束后归属到本执行段的文件变动汇总；未结束、无变动或已挂到后续终答气泡时为空。 */
    val turnFileChanges: TurnFileChangeSummary? = null,
    val finalAnswerKey: String = finalEntry.key,
    val answerShownSeparately: Boolean = false,
) {
    val toolCallCount: Int = steps.count { it is ExecutionStep.ToolCall }
}

/**
 * 助手执行段中的一个步骤，按真实发生时间顺序展平。
 *
 * [stepKey] 保留既有步骤标识。原生工具用 [ToolCall.timingKey] 独立记录耗时，叙述与附件不参与计时。
 */
sealed interface ExecutionStep {
    val stepKey: String?
    val entryKey: String

    data class Thought(
        val block: TimelineBlock.ThoughtBlock,
        override val entryKey: String,
        val blockIndex: Int,
        val entryIsStreaming: Boolean,
        val thoughtKey: String = "$entryKey:thought:$blockIndex",
        val stepId: String? = null,
        val presentationOrigin: StreamPresentationOrigin? = null,
    ) : ExecutionStep {
        override val stepKey: String
            get() = stepId?.takeIf { it.isNotBlank() }?.let { "$entryKey:thought:$it" } ?: "$entryKey#$blockIndex"
    }

    data class ToolCall(
        val block: TimelineBlock.ToolCallBlock,
        override val entryKey: String,
        val blockIndex: Int,
        val entryIsStreaming: Boolean,
        val nativeStepId: String? = null,
        val presentationOrigin: StreamPresentationOrigin? = null,
        internal val timingKey: String = toolTimingKey(entryKey, blockIndex, nativeStepId),
    ) : ExecutionStep {
        override val stepKey: String get() = nativeStepId?.let { "$entryKey:$it" } ?: "$entryKey#$blockIndex"
        val isSnapshot: Boolean get() = presentationOrigin == StreamPresentationOrigin.SNAPSHOT

        internal fun toolCallKey(segmentKey: String): String =
            toolCallPresentationKey(segmentKey, entryKey, blockIndex, nativeStepId)

        /** 原生调用已知身份但没有名称时，只参与计数。 */
        val hasVisibleCard: Boolean get() = nativeStepId == null || block.toolName.isNotBlank()
    }

    data class Narrative(
        val block: TimelineBlock,
        override val entryKey: String,
        val sourceEntry: TimelineEntry? = null,
        val bodyRange: IntRange? = null,
    ) : ExecutionStep {
        override val stepKey: String? get() = null
    }

    data class Attachments(val entry: TimelineEntry) : ExecutionStep {
        override val stepKey: String? get() = null
        override val entryKey: String get() = entry.key
    }
}

/** 单条消息经统一有序构建后的异构块表示，同时服务于 [TimelineDisplayModel] 与 [AssistantMessageContent]。 */
internal sealed interface OrderedTimelineBlock {
    val block: TimelineBlock

    data class Thought(
        override val block: TimelineBlock.ThoughtBlock,
        val stepId: String? = null,
    ) : OrderedTimelineBlock

    data class ToolCall(
        override val block: TimelineBlock.ToolCallBlock,
        val nativeStepId: String? = null,
        val entryStreamingOverride: Boolean? = null,
        val fromSnapshotText: Boolean = false,
    ) : OrderedTimelineBlock {
        val hasVisibleCard: Boolean get() = nativeStepId == null || block.toolName.isNotBlank()

        fun toolCallKey(entryKey: String, blockIndex: Int): String =
            toolCallPresentationKey(entryKey, entryKey, blockIndex, nativeStepId)
    }

    data class Other(
        override val block: TimelineBlock,
        val bodyRange: IntRange? = null,
    ) : OrderedTimelineBlock
}

/** 步骤是否「没有成功完成」（思考未闭合、工具仍在运行但流已结束）。 */
internal fun ExecutionStep.isInterruptedStep(): Boolean = when (this) {
    is ExecutionStep.Thought -> !block.isComplete && !entryIsStreaming
    is ExecutionStep.ToolCall -> block.isRunning && !entryIsStreaming
    else -> false
}
