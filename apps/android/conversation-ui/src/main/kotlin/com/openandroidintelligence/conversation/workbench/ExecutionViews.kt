package com.openandroidintelligence.conversation.workbench

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.components.M3ExpandableExpressiveCard
import com.openandroidintelligence.conversation.components.rememberExpandChevronRotation
import com.openandroidintelligence.conversation.motion.AppTransitions
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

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
    bubbleWrapper: (@Composable (@Composable ColumnScope.() -> Unit) -> Unit)? = null,
) {
    val renderInBubble: @Composable (@Composable ColumnScope.() -> Unit) -> Unit = { body ->
        if (bubbleWrapper != null) {
            bubbleWrapper(body)
        } else {
            Column(modifier = modifier, content = body)
        }
    }
    val text = entry.text
    if (text.isBlank() && !entry.hasExecutionSteps && !entry.hasReasoningSteps) {
        if (entry.isStreaming && (presentations == null || presentations.frameFor(entry)?.active == true)) {
            renderInBubble {
                StreamingCursor(
                    modifier = Modifier.padding(vertical = Dimensions.SpaceTiny),
                )
            }
        }
        return
    }

    if (!entry.hasPotentialExecutionBlocks()) {
        renderInBubble {
            StreamingReplyBody(entry, presentations) { shownBlocks, presenting ->
                MarkdownDocumentView(blocks = shownBlocks, isStreaming = presenting)
            }
        }
        return
    }

    val entryStreaming = entry.isStreaming && entry.executionGenerationState?.isTerminal() != true
    val orderedBlocks = remember(entry) { entry.orderedAssistantBlocks() }

    val lastExecutionIndex = orderedBlocks.indexOfLast { isExecutionBlock(it.block) }
    if (lastExecutionIndex < 0) {
        renderInBubble {
            StreamingReplyBody(entry, presentations) { shownBlocks, presenting ->
                MarkdownDocumentView(blocks = shownBlocks, isStreaming = presenting)
            }
        }
        return
    }

    val stepBlocks = remember(orderedBlocks, lastExecutionIndex) {
        orderedBlocks.subList(0, lastExecutionIndex + 1)
    }
    val finalBlocks = remember(orderedBlocks, lastExecutionIndex) {
        if (lastExecutionIndex + 1 < orderedBlocks.size) {
            orderedBlocks.subList(lastExecutionIndex + 1, orderedBlocks.size)
                .map { it.block }
                .filter { it !is TimelineBlock.Paragraph || it.text.isNotBlank() }
        } else {
            emptyList()
        }
    }
    val groups = remember(stepBlocks) { groupRealtimeOrderedBlocks(stepBlocks) }
    val toolCallCount = remember(stepBlocks) { stepBlocks.count { it is OrderedTimelineBlock.ToolCall } }
    val hasFailure = remember(stepBlocks, entryStreaming) {
        stepBlocks.any { item ->
            when (item) {
                is OrderedTimelineBlock.ToolCall -> {
                    val stepStreaming = item.entryStreamingOverride ?: entryStreaming
                    !item.block.isSuccess || (item.block.isRunning && !stepStreaming)
                }
                is OrderedTimelineBlock.Thought -> !item.block.isComplete && !entryStreaming
                else -> false
            }
        }
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        val lastStep = stepBlocks.last()
        val lastShowsLiveIndicator = when (lastStep) {
            is OrderedTimelineBlock.Thought -> entryStreaming && !lastStep.block.isComplete
            is OrderedTimelineBlock.ToolCall -> lastStep.hasVisibleCard && lastStep.block.isRunningForDisplay(
                lastStep.entryStreamingOverride ?: entryStreaming,
            )
            is OrderedTimelineBlock.Other -> false
        }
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
            renderInBubble {
                if (presentations != null) {
                    StreamingReplyBody(entry, presentations, finalOnly = true) { shownBlocks, presenting ->
                        MarkdownDocumentView(
                            blocks = if (shownBlocks.isNotEmpty() || presenting) shownBlocks else finalBlocks,
                            isStreaming = presenting,
                        )
                    }
                } else {
                    MarkdownDocumentView(
                        blocks = finalBlocks,
                        isStreaming = entryStreaming,
                    )
                }
            }
        }
    }
}

/**
 * 历史与实时执行段共用默认收起的过程卡。展开后按 [AssistantExecutionRun.steps] 的顺序
 * 显示思考、已命名工具、中间叙述与过程附件，最终回答仍独立显示。
 */
@Composable
fun AssistantExecutionTurnBody(
    run: AssistantExecutionRun,
    modifier: Modifier = Modifier,
    presentations: StreamingPresentationRegistry? = null,
    finalAnswerSlot: @Composable (List<TimelineBlock>, Boolean) -> Unit = { blocks, streaming ->
        MarkdownDocumentView(blocks = blocks, isStreaming = streaming)
    },
    processAttachmentsSlot: @Composable (TimelineEntry) -> Unit = {},
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (run.stepCount > 0) {
            ObserveRunStepTimings(run)
            val lastShowsLiveIndicator = when (val last = run.steps.lastOrNull()) {
                is ExecutionStep.Thought -> run.isStreaming && last.entryIsStreaming && !last.block.isComplete
                is ExecutionStep.ToolCall -> last.hasVisibleCard && last.block.isRunningForDisplay(run.isStreaming && last.entryIsStreaming)
                else -> false
            }
            TurnProcessCollapseCard(
                segmentKey = run.segmentKey,
                toolCallCount = run.toolCallCount,
                hasFailure = run.failedStepCount > 0 || run.interrupted,
                streamingWithoutFinalAnswer = run.isStreaming && !run.hasFinalAnswer,
                lastShowsLiveIndicator = lastShowsLiveIndicator,
            ) { allowChildEntrance ->
                ExecutionStepsList(
                    run = run,
                    presentations = presentations,
                    allowChildEntrance = allowChildEntrance,
                    processAttachmentsSlot = processAttachmentsSlot,
                )
            }
        } else {
            ExecutionStepsList(
                run = run,
                presentations = presentations,
                allowChildEntrance = true,
                processAttachmentsSlot = processAttachmentsSlot,
            )
            if (run.isStreaming && !run.hasFinalAnswer && run.steps.isNotEmpty()) {
                StreamingCursor(modifier = Modifier.padding(top = Dimensions.SpaceTiny))
            }
        }

        if (run.hasFinalAnswer && run.finalBlocks.isNotEmpty()) {
            // 最终回答是真正的回答，保持普通（非紧凑）Markdown 渲染；
            // 只有整轮仍在流式时才把光标交给正文。
            finalAnswerSlot(run.finalBlocks, run.finalEntryIsStreaming)
        }
    }
}

/**
 * 从首个执行步骤挂载的过程折叠卡：
 * 完整复用工具卡片容器视觉（`surfaceContainerHigh` / `onSurface` / `outlineVariant` 1dp 边框 /
 * `AppRadius.Compact -> AppRadius.Medium` 圆角形变）与统一折叠动效令牌（`ExpandableRegion` +
 * `rememberExpandChevronRotation`），展开状态随 [segmentKey] 持久化避免滚动回收丢失。
 */
@Composable
private fun TurnProcessCollapseCard(
    segmentKey: String,
    toolCallCount: Int,
    hasFailure: Boolean,
    streamingWithoutFinalAnswer: Boolean,
    lastShowsLiveIndicator: Boolean,
    content: @Composable ColumnScope.(allowChildEntrance: Boolean) -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val stateColors = LocalAppStateColors.current
    var expanded by rememberSaveable(segmentKey) { mutableStateOf(false) }
    val bodyEntranceGate = remember(segmentKey) { ProcessBodyEntranceGate() }
    val tracker = LocalToolCardRevealTracker.current
    val animateEntrance = remember(tracker, segmentKey) {
        tracker?.consumeProcessEntranceAnimation(segmentKey) == true
    }

    val title = if (toolCallCount >= 1) {
        pluralStringResource(UiR.plurals.conv_turn_process_tool_calls, toolCallCount, toolCallCount)
    } else {
        stringResource(UiR.string.conv_turn_process_thought_only)
    }
    val leadingIcon = when {
        hasFailure -> Icons.Default.Warning
        toolCallCount >= 1 -> Icons.Default.Build
        else -> Icons.Default.Psychology
    }
    val leadingTint = if (hasFailure) stateColors.warning else MaterialTheme.colorScheme.onSurfaceVariant
    val chevronRotation = rememberExpandChevronRotation(
        expanded = expanded,
        reduced = reduceMotion,
        label = "turn-process-chevron",
    )

    ExecutionCardEntrance(
        cardKey = segmentKey,
        animateEntrance = animateEntrance,
        modifier = Modifier.fillMaxWidth(),
    ) {
        M3ExpandableExpressiveCard(
            expanded = expanded,
            onExpandedChange = {
                bodyEntranceGate.reset()
                expanded = it
            },
            modifier = Modifier
                .fillMaxWidth()
                .onGloballyPositioned { bodyEntranceGate.cardCoordinates = it }
                .testTag(processRevealKey(segmentKey)),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
            collapsedCornerRadius = AppRadius.Card,
            expandedCornerRadius = AppRadius.Card,
            pressedCornerRadius = AppRadius.Large,
            toggleClickLabel = stringResource(
                if (expanded) UiR.string.conv_turn_process_collapse_label else UiR.string.conv_turn_process_expand_label,
            ),
            toggleStateDescription = stringResource(
                if (expanded) UiR.string.conv_turn_process_state_expanded else UiR.string.conv_turn_process_state_collapsed,
            ),
            header = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                ) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = leadingTint,
                        modifier = Modifier.size(Dimensions.SmallIcon),
                    )
                    Text(
                        text = title,
                        style = AppTextStyles.Thought,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(Dimensions.SmallIcon)
                            .rotate(chevronRotation),
                    )
                }
            },
            expandedContent = {
                Column(
                    modifier = Modifier.fillMaxWidth().onGloballyPositioned {
                        if (expanded) bodyEntranceGate.onBodyPositioned(it)
                    },
                    verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(Dimensions.StrokeHairline)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = Dimensions.SpaceCompact,
                                end = Dimensions.SpaceCompact,
                                bottom = Dimensions.SpaceCompact,
                            ),
                        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                    ) {
                        content(expanded && bodyEntranceGate.fullyOpen)
                    }
                }
            },
        )
    }

    if (streamingWithoutFinalAnswer && (!expanded || !lastShowsLiveIndicator)) {
        StreamingCursor(modifier = Modifier.padding(top = Dimensions.SpaceTiny))
    }
}

/** 过程卡正文达到完整高度后，才让后续加入的工具独立展开。 */
private class ProcessBodyEntranceGate {
    var cardCoordinates: LayoutCoordinates? = null
    var fullyOpen by mutableStateOf(false)
        private set

    fun reset() { fullyOpen = false }

    fun onBodyPositioned(body: LayoutCoordinates) {
        if (fullyOpen) return
        val card = cardCoordinates?.takeIf { it.isAttached } ?: return
        // 只计算卡片内部的裁切，列表视口和贴底滚动不参与判断。
        val fullHeight = card.localBoundingBoxOf(body, clipBounds = false).height
        val visibleHeight = card.localBoundingBoxOf(body, clipBounds = true).height
        if (fullHeight > 0f && visibleHeight >= fullHeight - 0.5f) fullyOpen = true
    }
}

/** 历史与已消费的卡片直接布置，实时卡让下方内容随实测高度移动。 */
@Composable
internal fun ExecutionCardEntrance(
    cardKey: String?,
    animateEntrance: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!animateEntrance) {
        Box(modifier) { content() }
        return
    }
    val visibility = remember(cardKey) { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(
        visibleState = visibility,
        modifier = modifier,
        enter = AppTransitions.disclosureExpandVertical(LocalMotionPolicy.current.isReduced),
        exit = ExitTransition.None,
    ) {
        content()
    }
}

@Composable
private fun ExecutionStepsList(
    run: AssistantExecutionRun,
    presentations: StreamingPresentationRegistry?,
    allowChildEntrance: Boolean,
    processAttachmentsSlot: @Composable (TimelineEntry) -> Unit,
) {
    run.steps.forEachIndexed { index, step ->
        if (step is ExecutionStep.ToolCall && !step.hasVisibleCard) return@forEachIndexed
        val presentationKey = step.renderKey(run.segmentKey)
        key(presentationKey ?: "${step.entryKey}:$index") {
            when (step) {
                is ExecutionStep.Thought -> MarkdownThoughtBlockView(
                    block = step.block,
                    isStreaming = run.isStreaming && step.entryIsStreaming,
                    timingKey = step.stepKey,
                    thoughtKey = step.thoughtKey,
                    presentations = presentations,
                    observeTiming = false,
                )

                is ExecutionStep.ToolCall -> MarkdownToolCallView(
                    block = step.block,
                    isStreaming = run.isStreaming && step.entryIsStreaming,
                    timingKey = step.timingKey,
                    revealKey = presentationKey,
                    animateEntrance = if (allowChildEntrance) null else false,
                    observeTiming = false,
                )

                is ExecutionStep.Narrative -> CompositionLocalProvider(
                    LocalMarkdownCompact provides true,
                ) {
                    MarkdownDocumentView(
                        blocks = listOf(step.block),
                        isStreaming = false,
                    )
                }

                is ExecutionStep.Attachments -> processAttachmentsSlot(step.entry)
            }
        }
    }
}

@Composable
private fun OrderedRealtimeGroupsContent(
    entryKey: String,
    groups: List<RealtimeGroup>,
    entryStreaming: Boolean,
    allowChildEntrance: Boolean,
    presentations: StreamingPresentationRegistry?,
) {
    var thoughtOrdinal = 0
    groups.forEachIndexed { groupIndex, group ->
        when (group) {
            is RealtimeGroup.Card -> {
                val item = group.item
                if (item is OrderedTimelineBlock.ToolCall && !item.hasVisibleCard) return@forEachIndexed
                val timingKey = group.timingKey(entryKey)
                val currentThoughtKey = if (item is OrderedTimelineBlock.Thought) {
                    "$entryKey:thought:${thoughtOrdinal++}"
                } else null
                key(timingKey) {
                    when (item) {
                        is OrderedTimelineBlock.Thought -> MarkdownThoughtBlockView(
                            block = item.block,
                            isStreaming = entryStreaming,
                            timingKey = timingKey,
                            thoughtKey = currentThoughtKey,
                            presentations = presentations,
                            observeTiming = false,
                        )

                        is OrderedTimelineBlock.ToolCall -> MarkdownToolCallView(
                            block = item.block,
                            isStreaming = item.entryStreamingOverride ?: entryStreaming,
                            timingKey = timingKey,
                            animateEntrance = if (allowChildEntrance) null else false,
                            observeTiming = false,
                        )

                        is OrderedTimelineBlock.Other -> Unit
                    }
                }
            }

            is RealtimeGroup.Narrative -> key("$entryKey:narrative:$groupIndex") {
                CompositionLocalProvider(
                    LocalMarkdownCompact provides true,
                ) {
                    MarkdownDocumentView(
                        blocks = group.blocks,
                        isStreaming = false,
                    )
                }
            }
        }
    }
}

/** 实时渲染的分组：思维链/工具卡各占一组，连续的非执行块合并成一段紧凑叙述。 */
private sealed interface RealtimeGroup {
    data class Card(val item: OrderedTimelineBlock, val blockIndex: Int) : RealtimeGroup
    data class Narrative(val blocks: List<TimelineBlock>) : RealtimeGroup
}

private fun groupRealtimeOrderedBlocks(blocks: List<OrderedTimelineBlock>): List<RealtimeGroup> {
    val groups = mutableListOf<RealtimeGroup>()
    val narrative = mutableListOf<TimelineBlock>()

    fun flushNarrative() {
        if (narrative.isEmpty()) return
        val visibleBlocks = narrative.filter { block ->
            when (block) {
                is TimelineBlock.Paragraph -> block.text.isNotBlank()
                else -> true
            }
        }
        if (visibleBlocks.isNotEmpty()) {
            groups += RealtimeGroup.Narrative(visibleBlocks)
        }
        narrative.clear()
    }

    blocks.forEachIndexed { index, item ->
        if (isExecutionBlock(item.block)) {
            flushNarrative()
            groups += RealtimeGroup.Card(item = item, blockIndex = index)
        } else {
            val block = item.block
            if (block !is TimelineBlock.Paragraph || block.text.isNotBlank()) {
                narrative += block
            }
        }
    }
    flushNarrative()
    return groups
}

private fun RealtimeGroup.Card.timingKey(entryKey: String): String = when (val block = item) {
    is OrderedTimelineBlock.ToolCall -> block.toolCallKey(entryKey, blockIndex)
    is OrderedTimelineBlock.Thought -> block.stepId?.takeIf { it.isNotBlank() }?.let { "$entryKey:thought:$it" }
        ?: "$entryKey#$blockIndex"
    is OrderedTimelineBlock.Other -> "$entryKey#$blockIndex"
}

private fun ExecutionStep.renderKey(segmentKey: String): String? = when (this) {
    is ExecutionStep.ToolCall -> toolCallKey(segmentKey)
    else -> stepKey
}

/** 正在显示的过程段即使折叠也观察耗时，轮次升级和审批拆段沿用已确认的计时身份。 */
@Composable
private fun ObserveRunStepTimings(run: AssistantExecutionRun) {
    run.steps.forEach { step ->
        val (timingKey, running) = when (step) {
            is ExecutionStep.Thought -> step.stepKey to (run.isStreaming && step.entryIsStreaming && !step.block.isComplete)
            is ExecutionStep.ToolCall -> step.timingKey to
                (step.hasVisibleCard && step.block.isRunningForDisplay(run.isStreaming && step.entryIsStreaming))
            else -> return@forEach
        }
        key(timingKey) { ObserveExecutionTiming(timingKey, running) }
    }
}

@Composable
private fun ObserveOrderedStepTimings(entryKey: String, groups: List<RealtimeGroup>, entryStreaming: Boolean) {
    groups.forEach { group ->
        if (group !is RealtimeGroup.Card) return@forEach
        val running = when (val item = group.item) {
            is OrderedTimelineBlock.Thought -> entryStreaming && !item.block.isComplete
            is OrderedTimelineBlock.ToolCall -> item.hasVisibleCard && item.block.isRunningForDisplay(
                item.entryStreamingOverride ?: entryStreaming,
            )
            else -> return@forEach
        }
        val timingKey = group.timingKey(entryKey)
        key(timingKey) { ObserveExecutionTiming(timingKey, running) }
    }
}
