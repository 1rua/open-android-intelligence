package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.ports.AgentMessageStatus
import com.openandroidintelligence.conversation.sanitizer.ContextInjectionFilter
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions

/**
 * 消息时间线的列表容器。视觉规范严格遵循设计系统与产品规格（2026-10-21 §5.1）：
 * 1. 助手与用户消息各自按内容测量，正文气泡保留长文本与 Markdown 的宽度上限；
 * 2. 用户消息：右对齐气泡，`surfaceContainerHigh` + `onSurface`，20dp 圆角、尾部方向角 4dp；
 * 3. 元数据：时间与状态统一 `AppTextStyles.MonoSmall` + `onSurfaceVariant`，状态用文字表达，
 *    等待用 warning、失败才用 error —— 颜色永远不是唯一信号；
 * 4. Markdown 代码块：深色圆角容器、语言标签、独立复制代码按钮、横向自由滚动与等宽字体。
 *
 * @param onDecide 提交一次结构化审批决策，走它自己的端点（§7.2）。决策与被按下卡片的
 *   标识一起传递，因此一组行可以共用同一个回调而不丢失回答的是哪张审批。无法渲染的
 *   卡片不调用此回调，而是在文本降级行中明确要求用户手动回复宿主命令。
 */
@Composable
fun MessageTimeline(
    entries: List<TimelineEntry>,
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    generation: GenerationState? = null,
    ready: Boolean = true,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
    generationId: String? = null,
) {
    val groupedItems = rememberTimelineDisplayItems(
        entries = entries,
        generation = generation,
        generationId = generationId,
        turnFileChangesByGeneration = turnFileChangesByGeneration,
    )
    val displayItems = rememberTimelineRows(groupedItems)
    val timing = rememberExecutionTimingStore(threadId = null)
    val presentations = rememberStreamingPresentations(entries, owner = null, generation = generation)
    val toolCardRevealTracker = LocalToolCardRevealTracker.current ?: rememberToolCardRevealTracker(
        threadId = null,
        displayItems = displayItems,
        ready = ready,
    )
    AttachmentPreviewHost(
        attachments = entries.flatMap { it.attachments },
        onDownload = onDownloadAttachment,
        onRequestOriginal = onRequestOriginalAttachment,
        modifier = modifier.fillMaxWidth(),
    ) { openPreview ->
        FileDiffSheetHost(
            useModalBottomSheet = true,
            modifier = Modifier.fillMaxWidth(),
        ) { openHostFileDiff ->
            val resolvedOpenFileDiff = onOpenFileDiff ?: openHostFileDiff
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Dimensions.TimelineSpacing),
            ) {
                displayItems.forEach { item ->
                    key(item.key) {
                        TimelineDisplayRow(
                            item = item,
                            onDecide = onDecide,
                            timing = timing,
                            presentations = presentations,
                            toolCardRevealTracker = toolCardRevealTracker,
                            onDownloadAttachment = onDownloadAttachment,
                            onRequestOriginalAttachment = onRequestOriginalAttachment,
                            onOpenAttachmentPreview = openPreview,
                            onOpenFileDiff = resolvedOpenFileDiff,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 时间线中的一行：审批请求独占一行渲染卡片，其余条目按消息方向分派。
 *
 * 卡片把自身的 approvalId 绑定进 [onDecide]，容器因此不必再解构条目：
 * 被按下的那张卡片就是被回答的那张审批（§7.2）。
 */
@Composable
fun TimelineRow(
    entry: TimelineEntry,
    onDecide: (String, ApprovalChoice) -> Unit,
    presentations: StreamingPresentationRegistry? = null,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    turnFileChanges: TurnFileChangeSummary? = null,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
    displayKey: String = entry.key,
    finalOnly: Boolean = false,
) {
    if (entry.failureDiagnostic) {
        ConversationFailureRow(entry.key, entry.failure, modifier, entry.messageStatusErrorCode)
        return
    }
    val approval = entry.approval
    if (approval != null) {
        // A request the Gateway made, not something anyone said: it owns
        // a row of its own so message folding never touches it.
        ApprovalCard(
            state = approval,
            onDecide = { choice -> onDecide(approval.request.approvalId.value, choice) },
            modifier = modifier.fillMaxWidth(),
        )
    } else if (entry.isUser) {
        UserMessageBubble(
            entry = entry,
            modifier = modifier,
            onDownloadAttachment = onDownloadAttachment,
            onRequestOriginalAttachment = onRequestOriginalAttachment,
            onOpenAttachmentPreview = onOpenAttachmentPreview,
        )
    } else if (
        entry.systemThreadId != null ||
        entry.executionFact ||
        ContextInjectionFilter.classifySender(entry.sender) == ContextInjectionFilter.SenderRole.ASSISTANT
    ) {
        AssistantMessageRow(
            entry = entry,
            presentations = presentations,
            displayKey = displayKey,
            finalOnly = finalOnly,
            onDownloadAttachment = onDownloadAttachment,
            onRequestOriginalAttachment = onRequestOriginalAttachment,
            onOpenAttachmentPreview = onOpenAttachmentPreview,
            turnFileChanges = turnFileChanges,
            onOpenFileDiff = onOpenFileDiff,
            modifier = modifier.semantics {
                contentDescription = "OaiMessage:${entry.key}:${if (entry.isStreaming) "streaming" else "completed"}"
            },
        )
    }
    // 缺失或非对话角色（system/developer/context/tool/unknown）在非本地特殊卡片场景下严禁退化渲染为助手气泡
}

/**
 * 用户气泡：`surfaceContainerHigh`（"用户说的内容"这一层），不再是 secondaryContainer。
 * 尾部方向角（右下）压到 4dp，其余三角 20dp —— 方向感来自形状，不靠第二个强调色。
 */
@Composable
private fun UserMessageBubble(
    entry: TimelineEntry,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
) {
    val failed = entry.submissionFailureCode != null || entry.messageStatus == AgentMessageStatus.FAILED
    val fileMetadataVisible = entry.attachments.any { !it.isImage }
    MessageRowLayout(isUser = true, modifier = modifier) {
        MessageAttachments(
            attachments = entry.attachments,
            onDownload = onDownloadAttachment,
            onRequestOriginal = onRequestOriginalAttachment,
            onOpenPreview = onOpenAttachmentPreview,
            fileMetadata = if (fileMetadataVisible) { { MessageMetadata(entry, failed) } } else null,
        )
        if (entry.text.isNotBlank()) {
            MessageBubble(isUser = true, messageKey = entry.key) {
                SelectionContainer {
                    Text(text = entry.text, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        if (!fileMetadataVisible) MessageMetadata(entry, failed)

        // 复制按钮放在气泡外侧下方：只复制原文，不改变气泡本身的排版与高度。
        if (entry.text.isNotBlank()) {
            MessageCopyAction(
                messageKey = entry.key,
                text = entry.text,
                modifier = Modifier.padding(top = Dimensions.SpaceTiny),
            )
        }
    }
}

/**
 * 用户与助手行宽策略分离：
 * - 用户消息：右对齐，保持 `0.86f` 比例与 [Dimensions.MessageWidth] 上限；
 * - 助手消息与过程/工具卡片：全宽铺满可用阅读区，与工具卡片左右严格对齐。
 */
@Composable
internal fun MessageRowLayout(
    isUser: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (isUser) {
        Box(modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
            // Use ordinary layout nodes so expandable step cards can remeasure
            // the bubble directly, without a subcomposition in the animated parent.
            Box(Modifier.fillMaxWidth(Dimensions.MessageWidthFraction), contentAlignment = Alignment.TopEnd) {
                Column(
                    modifier = Modifier.widthIn(max = Dimensions.MessageWidth),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                    content = content,
                )
            }
        }
    } else {
        Column(
            modifier = modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

@Composable
private fun MessageBubble(
    isUser: Boolean,
    messageKey: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.testTag("message-bubble:$messageKey"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(
            topStart = AppRadius.Bubble,
            topEnd = AppRadius.Bubble,
            bottomStart = if (isUser) AppRadius.Bubble else AppRadius.ExtraSmall,
            bottomEnd = if (isUser) AppRadius.ExtraSmall else AppRadius.Bubble,
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            content = content,
        )
    }
}

/**
 * 助手正文与用户正文共用内容自适应气泡。
 * 正文直接交给 [MarkdownDocumentView]，字号走 bodyLarge（16sp / 26sp 行高）。
 */
@Composable
private fun AssistantMessageRow(
    entry: TimelineEntry,
    presentations: StreamingPresentationRegistry? = null,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    turnFileChanges: TurnFileChangeSummary? = null,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
    displayKey: String = entry.key,
    finalOnly: Boolean = false,
) {
    val failed = entry.messageStatus == AgentMessageStatus.FAILED || entry.submissionFailureCode != null
    val fileMetadataVisible = entry.attachments.any { !it.isImage }
    val hasVisibleContent = hasVisibleAssistantEntryContent(entry, presentations)
    val showMetadata = shouldShowAssistantRowMetadata(entry, fileMetadataVisible, hasVisibleContent, turnFileChanges, failed)
    MessageRowLayout(isUser = false, modifier = modifier) {
        MessageAttachments(
            attachments = entry.attachments,
            onDownload = onDownloadAttachment,
            onRequestOriginal = onRequestOriginalAttachment,
            onOpenPreview = onOpenAttachmentPreview,
            fileMetadata = if (fileMetadataVisible) { { MessageMetadata(entry, failed) } } else null,
        )
        if (hasVisibleContent) {
            AssistantMessageContent(
                entry = entry,
                presentations = presentations,
                displayKey = displayKey,
                finalOnly = finalOnly,
                bubbleWrapper = { bubbleContent ->
                    MessageBubble(false, displayKey, Modifier.fillMaxWidth(), bubbleContent)
                },
            )
        }
        TimelineTurnFileChangesSlot(turnFileChanges, onOpenFileDiff)
        if (showMetadata) MessageMetadata(entry = entry, failed = failed)
        val replySource = remember(displayKey) { StreamingReplySource() }
        val copyText = remember(entry, finalOnly) {
            if (finalOnly) entry.text.drop(replySource.start(entry)) else entry.text
        }
        if (copyText.isNotBlank()) MessageCopyAction(messageKey = displayKey, text = copyText)
    }
}

private fun shouldShowAssistantRowMetadata(
    entry: TimelineEntry,
    fileMetadataVisible: Boolean,
    hasVisibleContent: Boolean,
    turnFileChanges: TurnFileChangeSummary?,
    failed: Boolean,
): Boolean {
    if (fileMetadataVisible) return false
    val hasTurnFileChanges = turnFileChanges?.files?.isNotEmpty() == true
    return hasVisibleContent || hasTurnFileChanges || entry.isStreaming || entry.attachments.isNotEmpty() || failed
}

/**
 * 时间线一行的一次渲染结果：普通条目仍交给 [TimelineRow]，
 * 执行段交给 [ExecutionTurnRow]。耗时 store 在这一层注入，
 * 因此从单条呈现转为执行段时，已观察到的耗时不会丢失。
 */
@Composable
fun TimelineDisplayRow(
    item: TimelineDisplayItem,
    onDecide: (String, ApprovalChoice) -> Unit,
    timing: ExecutionTimingStore,
    modifier: Modifier = Modifier,
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenAttachmentPreview: ((String) -> Unit)? = null,
    evidenceOwner: Any? = null,
    presentations: StreamingPresentationRegistry? = null,
    toolCardRevealTracker: ToolCardRevealTracker? = LocalToolCardRevealTracker.current,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
    questionActionsAvailable: Boolean = true,
    onQuestionAction: AgentQuestionActionHandler? = null,
    replyActionsAvailable: Boolean = questionActionsAvailable,
) {
    if (item is TimelineDisplayItem.Single && item.bodyRange != null) {
        ProcessReplySlice(item, item.bodyRange, modifier, onOpenFileDiff)
        return
    }
    val inheritedPreviewScope = LocalImagePreviewScope.current
    ObserveTimelineDisplayEvidence(item = item, evidenceOwner = evidenceOwner)
    CompositionLocalProvider(
        LocalExecutionTiming provides timing,
        LocalReplyAction provides onQuestionAction.takeIf { replyActionsAvailable },
        LocalStreamingPresentationRegistry provides presentations,
        LocalToolCardRevealTracker provides toolCardRevealTracker,
        LocalImagePreviewScope provides (evidenceOwner ?: inheritedPreviewScope),
    ) {
        when (item) {
            is TimelineDisplayItem.Single -> TimelineRow(
                entry = item.entry,
                presentations = presentations,
                onDecide = onDecide,
                modifier = modifier,
                onDownloadAttachment = onDownloadAttachment,
                onRequestOriginalAttachment = onRequestOriginalAttachment,
                onOpenAttachmentPreview = onOpenAttachmentPreview,
                turnFileChanges = item.turnFileChanges,
                onOpenFileDiff = onOpenFileDiff,
                displayKey = item.key,
                finalOnly = item.finalOnly,
            )

            is TimelineDisplayItem.Execution -> ExecutionTurnRow(
                run = item.run,
                presentations = presentations,
                modifier = modifier,
                onDownloadAttachment = onDownloadAttachment,
                onRequestOriginalAttachment = onRequestOriginalAttachment,
                onOpenAttachmentPreview = onOpenAttachmentPreview,
                onOpenFileDiff = onOpenFileDiff,
            )

            is TimelineDisplayItem.Question -> key(evidenceOwner) {
                AgentQuestionCardView(
                    card = item.card,
                    actionsAvailable = questionActionsAvailable,
                    onAction = onQuestionAction?.let { dispatch ->
                        { action -> dispatch(item.card.conversationId, item.card.id, action) }
                    },
                    modifier = modifier,
                )
            }
        }
    }
}

/** 闭合的过程正文独立渲染，不把局部范围作为整条宿主消息记录阅读进度。 */
@Composable
private fun ProcessReplySlice(
    item: TimelineDisplayItem.Single, range: IntRange, modifier: Modifier,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)?,
) {
    val text = remember(item.entry.text, range) { item.entry.text.substring(range).trim('\n', '\r') }
    val blocks = remember(text) { MarkdownParser.parseNarrative(text) }
    MessageRowLayout(isUser = false, modifier = modifier) {
        MessageBubble(false, item.key, Modifier.fillMaxWidth()) {
            MarkdownDocumentView(blocks = blocks, isStreaming = false)
        }
        TimelineTurnFileChangesSlot(item.turnFileChanges, onOpenFileDiff)
        MessageCopyAction(messageKey = item.key, text = text)
    }
}

/**
 * 一个助手执行段：最终消息附件 → 按时序平铺的独立步骤卡片 + 最终回答 → 元数据/复制。
 */
@Composable
private fun ExecutionTurnRow(
    run: AssistantExecutionRun,
    presentations: StreamingPresentationRegistry?,
    modifier: Modifier,
    onDownloadAttachment: ((String) -> Unit)?,
    onRequestOriginalAttachment: ((String) -> Unit)?,
    onOpenAttachmentPreview: ((String) -> Unit)?,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
) {
    val failed = run.finalEntry.isFailedAssistantMessage()
    val showAnswer = run.hasFinalAnswer && !run.answerShownSeparately
    val fileMetadataVisible = showAnswer && run.finalEntry.attachments.any { !it.isImage }
    val hasTurnFileChanges = run.turnFileChanges?.files?.isNotEmpty() == true
    val showMetadata = !run.answerShownSeparately && !fileMetadataVisible &&
        (hasVisibleExecutionTurnContent(run, hasTurnFileChanges) || failed)
    MessageRowLayout(isUser = false, modifier = modifier) {
        if (showAnswer) {
            MessageAttachments(
                attachments = run.finalEntry.attachments,
                onDownload = onDownloadAttachment,
                onRequestOriginal = onRequestOriginalAttachment,
                onOpenPreview = onOpenAttachmentPreview,
                fileMetadata = if (fileMetadataVisible) { { MessageMetadata(run.finalEntry, failed) } } else null,
            )
        }
        ExecutionTurnBodySlot(
            run = run,
            presentations = presentations,
            onDownloadAttachment = onDownloadAttachment,
            onRequestOriginalAttachment = onRequestOriginalAttachment,
            onOpenAttachmentPreview = onOpenAttachmentPreview,
        )
        TimelineTurnFileChangesSlot(run.turnFileChanges, onOpenFileDiff)
        if (showMetadata) MessageMetadata(entry = run.finalEntry, failed = failed)
        if (run.showsProcessCopy()) {
            MessageCopyAction(messageKey = run.finalEntry.key, text = run.finalEntry.text)
        }
    }
}

private fun TimelineEntry.isFailedAssistantMessage(): Boolean =
    messageStatus == AgentMessageStatus.FAILED || submissionFailureCode != null

private fun AssistantExecutionRun.showsProcessCopy(): Boolean =
    !answerShownSeparately && finalEntry.text.isNotBlank()

@Composable
private fun ExecutionTurnBodySlot(
    run: AssistantExecutionRun,
    presentations: StreamingPresentationRegistry?,
    onDownloadAttachment: ((String) -> Unit)?,
    onRequestOriginalAttachment: ((String) -> Unit)?,
    onOpenAttachmentPreview: ((String) -> Unit)?,
) {
    AssistantExecutionTurnBody(
        run = run,
        presentations = presentations,
        finalAnswerSlot = { _, _ ->
            MessageBubble(false, run.finalEntry.key, Modifier.fillMaxWidth()) {
                StreamingReplyBody(entry = run.finalEntry, registry = presentations, finalOnly = true) { shownBlocks, presenting ->
                    MarkdownDocumentView(blocks = shownBlocks, isStreaming = presenting)
                }
            }
        },
        processAttachmentsSlot = { processEntry ->
            if (processEntry.attachments.isNotEmpty()) {
                MessageAttachments(
                    attachments = processEntry.attachments,
                    onDownload = onDownloadAttachment,
                    onRequestOriginal = onRequestOriginalAttachment,
                    onOpenPreview = onOpenAttachmentPreview,
                )
            }
        },
    )
}

internal fun parseMarkdownBlocks(text: String): List<TimelineBlock> =
    MarkdownParser.parse(text)
