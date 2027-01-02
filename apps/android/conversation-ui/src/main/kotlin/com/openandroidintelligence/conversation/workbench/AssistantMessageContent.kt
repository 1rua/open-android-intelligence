package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.Dimensions

/**
 * 单条助手消息的正文内容（附件、元数据、复制由宿主渲染，规格 §4.4）。
 *
 * - 正文为空且仍在流式：只显示流式光标；
 * - 正文为空、已结束且无步骤：不渲染占位空气泡；
 * - 没有执行块：保持既有 [MarkdownDocumentView] 的普通正文渲染；
 * - 有执行块时使用默认收起的过程卡，展开后仍按真实顺序渲染，最终正文独立显示。
 */
@Composable
fun AssistantMessageContent(
    entry: TimelineEntry,
    modifier: Modifier = Modifier,
    presentations: StreamingPresentationRegistry? = null,
    displayKey: String = entry.key,
    finalOnly: Boolean = false,
    bubbleWrapper: (@Composable (@Composable ColumnScope.() -> Unit) -> Unit)? = null,
) {
    val renderInBubble: @Composable (@Composable ColumnScope.() -> Unit) -> Unit = { body ->
        if (bubbleWrapper != null) bubbleWrapper(body) else Column(modifier = modifier, content = body)
    }
    val orderedBlocks = remember(entry, finalOnly) {
        if (!finalOnly && entry.hasPotentialExecutionBlocks()) entry.orderedAssistantBlocks() else emptyList()
    }
    val lastExecutionIndex = orderedBlocks.indexOfLast { isExecutionBlock(it.block) }
    if (lastExecutionIndex < 0) {
        if (entry.text.isNotBlank()) {
            renderPlainStreamingReply(entry, presentations, displayKey, finalOnly, renderInBubble)
            return
        }
        if (!entry.hasReasoningSteps && entry.isStreaming &&
            (presentations == null || presentations.frameFor(entry)?.active == true)
        ) {
            renderInBubble { StreamingCursor(modifier = Modifier.padding(vertical = Dimensions.SpaceTiny)) }
        }
        return
    }
    AssistantExecutionBlocksContent(
        entry = entry,
        orderedBlocks = orderedBlocks,
        lastExecutionIndex = lastExecutionIndex,
        presentations = presentations,
        renderInBubble = renderInBubble,
        modifier = modifier,
    )
}

@Composable
private fun renderPlainStreamingReply(
    entry: TimelineEntry,
    presentations: StreamingPresentationRegistry?,
    displayKey: String,
    finalOnly: Boolean,
    renderInBubble: @Composable (@Composable ColumnScope.() -> Unit) -> Unit,
) {
    if (!rememberMathDiskSizesReady(entry.isStreaming, entry.text)) return
    renderInBubble {
        StreamingReplyBody(entry, presentations, finalOnly = finalOnly, displayKey = displayKey) { shownBlocks, presenting ->
            MarkdownDocumentView(blocks = shownBlocks.filterNot { it is TimelineBlock.ThoughtBlock }, isStreaming = presenting)
        }
    }
}

@Composable
private fun AssistantExecutionBlocksContent(
    entry: TimelineEntry,
    orderedBlocks: List<OrderedTimelineBlock>,
    lastExecutionIndex: Int,
    presentations: StreamingPresentationRegistry?,
    renderInBubble: @Composable (@Composable ColumnScope.() -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entryStreaming = entry.isStreaming && entry.executionGenerationState?.isTerminal() != true
    val stepBlocks = remember(orderedBlocks, lastExecutionIndex) {
        orderedBlocks.subList(0, lastExecutionIndex + 1)
    }
    val finalBlocks = remember(orderedBlocks, lastExecutionIndex) {
        extractTrailingFinalBlocks(orderedBlocks, lastExecutionIndex)
    }
    val groups = remember(stepBlocks) { groupRealtimeOrderedBlocks(stepBlocks) }
    val toolCallCount = remember(stepBlocks) { stepBlocks.count { it is OrderedTimelineBlock.ToolCall } }
    val hasFailure = remember(stepBlocks, entryStreaming) { hasExecutionBlockFailure(stepBlocks, entryStreaming) }
    val lastShowsLiveIndicator = lastStepShowsLiveIndicator(stepBlocks.last(), entryStreaming)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        ObserveOrderedStepTimings(entry.key, groups, entryStreaming)
        TurnProcessCollapseCard(
            segmentKey = entry.key,
            toolCallCount = toolCallCount,
            hasFailure = hasFailure,
            streamingWithoutFinalAnswer = entryStreaming && finalBlocks.isEmpty(),
            lastShowsLiveIndicator = lastShowsLiveIndicator,
        ) { allowChildEntrance ->
            OrderedRealtimeGroupsContent(
                entryKey = entry.key,
                groups = groups,
                entryStreaming = entryStreaming,
                allowChildEntrance = allowChildEntrance,
                presentations = presentations,
            )
        }
        if (finalBlocks.isNotEmpty()) {
            // 尾部最终回答与过程卡平级垂直排列，不再把过程卡嵌套在气泡 16dp 内边距里。
            renderFinalAnswerInBubble(entry, finalBlocks, entryStreaming, presentations, renderInBubble)
        }
    }
}

@Composable
private fun renderFinalAnswerInBubble(
    entry: TimelineEntry,
    finalBlocks: List<TimelineBlock>,
    entryStreaming: Boolean,
    presentations: StreamingPresentationRegistry?,
    renderInBubble: @Composable (@Composable ColumnScope.() -> Unit) -> Unit,
) {
    if (!rememberMathDiskSizesReady(entryStreaming, entry.text, finalBlocks)) return
    renderInBubble {
        if (presentations != null || entry.replyQuestions.isNotEmpty()) {
            StreamingReplyBody(entry, presentations, finalOnly = true) { shownBlocks, presenting ->
                MarkdownDocumentView(
                    blocks = if (shownBlocks.isNotEmpty() || presenting) shownBlocks else finalBlocks,
                    isStreaming = presenting,
                )
            }
        } else {
            MarkdownDocumentView(blocks = finalBlocks, isStreaming = entryStreaming)
        }
    }
}

private fun extractTrailingFinalBlocks(
    orderedBlocks: List<OrderedTimelineBlock>,
    lastExecutionIndex: Int,
): List<TimelineBlock> {
    if (lastExecutionIndex + 1 >= orderedBlocks.size) return emptyList()
    return orderedBlocks.subList(lastExecutionIndex + 1, orderedBlocks.size)
        .map { it.block }
        .filter { it !is TimelineBlock.Paragraph || it.text.isNotBlank() }
}

private fun hasExecutionBlockFailure(
    stepBlocks: List<OrderedTimelineBlock>,
    entryStreaming: Boolean,
): Boolean = stepBlocks.any { item ->
    when (item) {
        is OrderedTimelineBlock.ToolCall -> {
            val stepStreaming = item.entryStreamingOverride ?: entryStreaming
            !item.block.isSuccess || (item.block.isRunning && !stepStreaming)
        }
        is OrderedTimelineBlock.Thought -> !item.block.isComplete && !entryStreaming
        else -> false
    }
}

private fun lastStepShowsLiveIndicator(
    lastStep: OrderedTimelineBlock,
    entryStreaming: Boolean,
): Boolean = when (lastStep) {
    is OrderedTimelineBlock.Thought -> entryStreaming && !lastStep.block.isComplete
    is OrderedTimelineBlock.ToolCall -> lastStep.hasVisibleCard && lastStep.block.isRunningForDisplay(
        lastStep.entryStreamingOverride ?: entryStreaming,
    )
    is OrderedTimelineBlock.Other -> false
}
