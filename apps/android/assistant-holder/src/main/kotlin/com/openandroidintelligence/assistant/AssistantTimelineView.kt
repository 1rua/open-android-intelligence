package com.openandroidintelligence.assistant

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.openandroidintelligence.conversation.assistant.AssistantReadingBinding
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.workbench.AttachmentPreviewHost
import com.openandroidintelligence.conversation.workbench.ExecutionTimingStore
import com.openandroidintelligence.conversation.workbench.FileDiffSheetHost
import com.openandroidintelligence.conversation.workbench.ScrollToLatestButton as WorkbenchScrollToLatestButton
import com.openandroidintelligence.conversation.workbench.StreamingPresentationRegistry
import com.openandroidintelligence.conversation.workbench.ThinkingIndicator
import com.openandroidintelligence.conversation.workbench.TimelineDisplayItem
import com.openandroidintelligence.conversation.workbench.TimelineDisplayRow
import com.openandroidintelligence.conversation.workbench.ToolCardRevealTracker
import com.openandroidintelligence.conversation.workbench.rememberExecutionTimingStore
import com.openandroidintelligence.conversation.workbench.rememberFileDiffSheetState
import com.openandroidintelligence.conversation.workbench.rememberAssistantReadingPlayback
import com.openandroidintelligence.conversation.workbench.rememberTimelineDisplayItems
import com.openandroidintelligence.conversation.workbench.rememberTimelineRows
import com.openandroidintelligence.conversation.workbench.rememberToolCardRevealTracker
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** Compose 测试钩子：按稳定标签断言时间线区域。 */
internal object AssistantTimelineTags {
    const val ROOT = "assistant_timeline"
    const val LIST = "assistant_timeline_list"
    const val THINKING = "assistant_timeline_thinking"
}

/** 时间线的渲染输入：补回本进程缩略图/时长后的条目与折叠后的展示项。 */
internal class AssistantTimelineContent(
    val entries: List<TimelineEntry>,
    val displayItems: List<TimelineDisplayItem>,
)

/** 计算一次时间线的渲染输入并按会话与预览修订号缓存。 */
@Composable
internal fun rememberAssistantTimelineContent(
    entries: List<TimelineEntry>,
    previews: AssistantLocalPreviews,
    threadId: String?,
    generation: GenerationState?,
    generationId: String? = null,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    agentQuestions: List<AgentQuestionCard> = emptyList(),
): AssistantTimelineContent {
    val resolvedEntries = rememberAssistantTimelineEntries(entries, previews)
    val groupedItems = rememberTimelineDisplayItems(
        entries = resolvedEntries,
        threadId = threadId,
        generation = generation,
        generationId = generationId,
        turnFileChangesByGeneration = turnFileChangesByGeneration,
        agentQuestions = agentQuestions,
    )
    val displayItems = rememberTimelineRows(groupedItems, threadId)
    return remember(resolvedEntries, displayItems) { AssistantTimelineContent(resolvedEntries, displayItems) }
}

@Composable
internal fun rememberAssistantTimelineEntries(
    entries: List<TimelineEntry>,
    previews: AssistantLocalPreviews,
): List<TimelineEntry> = remember(entries, previews, previews.revision) { entries.withLocalPreviews(previews) }

/** 系统助理会话的时间线视图，复用工作台展示行与同窗口 Diff 浮层。 */
@Composable
internal fun AssistantTimelineView(
    entries: List<TimelineEntry>,
    previews: AssistantLocalPreviews,
    modifier: Modifier = Modifier,
    threadId: String? = null,
    generation: GenerationState? = null,
    generationId: String? = null,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit = { _, _ -> },
    onDownloadAttachment: ((String) -> Unit)? = null,
    onRequestOriginalAttachment: ((String) -> Unit)? = null,
    onOpenFileDiff: ((TurnFileChangeSummary, Int) -> Unit)? = null,
    listState: LazyListState? = null,
    emptyContent: (@Composable () -> Unit)? = null,
    ready: Boolean = true,
    reading: AssistantReadingBinding? = null,
) {
    val playback = rememberAssistantReadingPlayback(entries, threadId, reading, generation)
    val isThinking = playback.ready && generation.isGenerating() && entries.none { !it.isUser && it.isStreaming }
    val content = rememberAssistantTimelineContent(playback.entries, previews, threadId, generation, generationId, turnFileChangesByGeneration)
    val timing = rememberExecutionTimingStore(threadId = threadId)
    val presentations = playback.presentations
    val toolCardRevealTracker = rememberToolCardRevealTracker(threadId, content.displayItems, ready = ready && playback.ready)
    val state = listState ?: rememberLazyListState()
    val follow = rememberTimelineFollowController(state, threadId, content.displayItems, isThinking)
    val fileDiffSheetState = rememberFileDiffSheetState()
    LaunchedEffect(threadId) { fileDiffSheetState.dismiss() }

    AttachmentPreviewHost(
        attachments = content.entries.flatMap { it.attachments },
        onDownload = onDownloadAttachment,
        onRequestOriginal = onRequestOriginalAttachment,
        modifier = modifier.fillMaxSize().testTag(AssistantTimelineTags.ROOT),
        inWindow = true,
    ) { openPreview ->
        FileDiffSheetHost(
            state = fileDiffSheetState,
            useModalBottomSheet = false,
            modifier = Modifier.fillMaxSize(),
        ) { openHostFileDiff ->
            AssistantTimelineListBox(
                state = state,
                displayItems = content.displayItems,
                isThinking = isThinking,
                atLatest = follow.atLatest,
                onScrollToLatest = follow.scrollToLatest,
                presentations = presentations,
                toolCardRevealTracker = toolCardRevealTracker,
                timing = timing,
                threadId = threadId,
                onDecide = onDecide,
                onDownloadAttachment = onDownloadAttachment,
                onRequestOriginalAttachment = onRequestOriginalAttachment,
                onOpenAttachmentPreview = openPreview,
                onOpenFileDiff = onOpenFileDiff ?: openHostFileDiff,
                emptyContent = if (playback.ready) emptyContent else ({ AssistantTimelineLoading() }),
            )
        }
    }
}

private data class TimelineFollowController(
    val atLatest: Boolean,
    val scrollToLatest: () -> Unit,
)

@Composable
private fun rememberTimelineFollowController(
    state: LazyListState,
    threadId: String?,
    displayItems: List<TimelineDisplayItem>,
    isThinking: Boolean,
): TimelineFollowController {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val scope = rememberCoroutineScope()
    var followLatest by remember(threadId) { mutableStateOf(true) }
    val atLatest by remember(state) {
        derivedStateOf { AssistantSessionWindowPolicy.shouldFollowLatest(state) }
    }
    val dragging by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) { if (dragging) followLatest = false }
    LaunchedEffect(state) {
        snapshotFlow { state.isScrollInProgress to AssistantSessionWindowPolicy.shouldFollowLatest(state) }
            .distinctUntilChanged()
            .collect { (scrolling, latest) -> if (!scrolling) followLatest = latest }
    }
    val tailSignature = Triple(displayItems.size, displayItems.lastOrNull()?.key, isThinking)
    var previousTailSignature by remember(threadId) { mutableStateOf(tailSignature) }
    LaunchedEffect(threadId, tailSignature) {
        val previous = previousTailSignature
        previousTailSignature = tailSignature
        val shouldScroll = previous != tailSignature && followLatest && (displayItems.isNotEmpty() || isThinking)
        if (shouldScroll) {
            if (reduceMotion) state.scrollToItem(0) else state.animateScrollToItem(0)
        }
    }
    return TimelineFollowController(
        atLatest = atLatest,
        scrollToLatest = {
            followLatest = true
            scope.launch { if (reduceMotion) state.scrollToItem(0) else state.animateScrollToItem(0) }
        },
    )
}

@Composable
private fun AssistantTimelineListBox(
    state: LazyListState,
    displayItems: List<TimelineDisplayItem>,
    isThinking: Boolean,
    atLatest: Boolean,
    onScrollToLatest: () -> Unit,
    presentations: StreamingPresentationRegistry,
    toolCardRevealTracker: ToolCardRevealTracker,
    timing: ExecutionTimingStore,
    threadId: String?,
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit,
    onDownloadAttachment: ((String) -> Unit)?,
    onRequestOriginalAttachment: ((String) -> Unit)?,
    onOpenAttachmentPreview: (String) -> Unit,
    onOpenFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    emptyContent: (@Composable () -> Unit)?,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        if (displayItems.isEmpty() && !isThinking) {
            emptyContent?.invoke()
        } else {
            LazyColumn(
                state = state,
                reverseLayout = true,
                contentPadding = PaddingValues(horizontal = Dimensions.TimelineHorizontal, vertical = Dimensions.SpaceSmall),
                verticalArrangement = Arrangement.spacedBy(Dimensions.TimelineSpacing),
                modifier = Modifier.fillMaxSize().testTag(AssistantTimelineTags.LIST),
            ) {
                if (isThinking) {
                    item(key = AssistantTimelineTags.THINKING) {
                        ThinkingIndicator(
                            modifier = Modifier.testTag(AssistantTimelineTags.THINKING).padding(vertical = Dimensions.SpaceSmall),
                        )
                    }
                }
                items(items = displayItems.asReversed(), key = { it.key }, contentType = { it.contentType }) { item ->
                    TimelineDisplayRow(
                        item = item,
                        presentations = presentations,
                        toolCardRevealTracker = toolCardRevealTracker,
                        onDecide = onDecide,
                        timing = timing,
                        onDownloadAttachment = onDownloadAttachment,
                        onRequestOriginalAttachment = onRequestOriginalAttachment,
                        onOpenAttachmentPreview = onOpenAttachmentPreview,
                        onOpenFileDiff = onOpenFileDiff,
                        evidenceOwner = threadId,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        WorkbenchScrollToLatestButton(
            visible = !atLatest && (displayItems.isNotEmpty() || isThinking),
            onClick = onScrollToLatest,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/** 生成中且没有终态：仅认明确的中间生成状态。 */
private fun GenerationState?.isGenerating(): Boolean =
    this == GenerationState.QUEUED ||
        this == GenerationState.RUNNING ||
        this == GenerationState.CANCEL_REQUESTED

/** 把本进程的本地缩略图与语音时长补回附件投影。 */
private fun List<TimelineEntry>.withLocalPreviews(
    previews: AssistantLocalPreviews,
): List<TimelineEntry> = map { entry ->
    if (entry.attachments.isEmpty()) return@map entry
    entry.copy(
        attachments = entry.attachments.map { attachment ->
            val previewBytes = attachment.previewBytes ?: previews.thumbnail(attachment.draftId)
            val duration = attachment.audioDurationMs ?: previews.voiceDuration(attachment.draftId)
            when {
                previewBytes == null && duration == null && attachment.isImage ->
                    attachment.copy(localState = AttachmentLocalState.UNAVAILABLE)
                previewBytes == null && duration == null -> attachment
                else -> attachment.copy(previewBytes = previewBytes, audioDurationMs = duration)
            }
        },
    )
}
