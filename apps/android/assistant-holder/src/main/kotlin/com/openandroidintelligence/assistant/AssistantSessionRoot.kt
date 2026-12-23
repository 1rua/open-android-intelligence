package com.openandroidintelligence.assistant

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import com.openandroidintelligence.design.components.PrimaryAction
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.assistant.AssistantReadingBinding
import com.openandroidintelligence.conversation.model.AgentQuestionCard
import com.openandroidintelligence.conversation.model.ApprovalChoice
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.state.TimelineEntry
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.workbench.AttachmentPreviewHostState
import com.openandroidintelligence.conversation.workbench.FileDiffSheetHost
import com.openandroidintelligence.conversation.workbench.ThinkingIndicator
import com.openandroidintelligence.conversation.workbench.AgentQuestionActionHandler
import com.openandroidintelligence.conversation.workbench.TimelineDisplayRow
import com.openandroidintelligence.conversation.workbench.rememberExecutionTimingStore
import com.openandroidintelligence.conversation.workbench.rememberFileDiffSheetState
import com.openandroidintelligence.conversation.workbench.rememberAssistantReadingPlayback
import com.openandroidintelligence.conversation.workbench.rememberToolCardRevealTracker
import com.openandroidintelligence.conversation.workbench.warmUpMarkdownMathDiskCache
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.roundToInt

/** 横条拖满时整棵浮层的上移距离。 */
private val handoffLiftDistance = 72.dp

/** Compose 测试钩子：按稳定标签断言根节点与提示条。 */
internal object AssistantSessionRootTags {
    const val ROOT = "assistant_session_root"
    const val NOTICE = "assistant_session_notice"
}

/** 界面状态持有者：系统助理会话与 ASSIST 兜底页共用同一条状态转移规则。 */
internal class AssistantSessionUiController(
    initial: AssistantUiState = AssistantUiState.Visible(),
) {
    var state: AssistantUiState by mutableStateOf(initial)
        private set

    val attachmentPreview = AttachmentPreviewHostState()

    var onTerminated: (() -> Unit)? = null
        private set

    fun bindOnTerminated(callback: (() -> Unit)?) {
        onTerminated = callback
    }

    var onStateChanged: ((AssistantUiState) -> Unit)? = null
        private set

    fun bindOnStateChanged(callback: ((AssistantUiState) -> Unit)?) {
        onStateChanged = callback
    }

    fun dispatch(event: AssistantUiEvent) {
        val previous = state
        val next = reduce(previous, event)
        state = next
        if ((next as? AssistantUiState.Visible)?.surface != AssistantSurfaceState.EXPANDED_CONVERSATION) {
            attachmentPreview.dismiss()
        }
        onStateChanged?.invoke(next)
        if (next is AssistantUiState.Terminated && previous !is AssistantUiState.Terminated) {
            onTerminated?.invoke()
        }
    }

    /** 当前可见状态；已结束时返回 null。 */
    fun visible(): AssistantUiState.Visible? = state as? AssistantUiState.Visible
}

/** 宿主无关的助理界面根组合：系统助理会话与 ASSIST 兜底页复用同一棵组合树。 */
@Composable
internal fun AssistantSessionRoot(
    draft: String,
    onDraftChange: (String) -> Unit,
    enabled: Boolean,
    isGenerating: Boolean,
    isStopping: Boolean,
    hasUnknownOutcome: Boolean,
    onSend: () -> Boolean,
    onSendDraft: ((String) -> Boolean)? = null,
    onStop: () -> Unit,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    controller: AssistantSessionUiController = remember { AssistantSessionUiController() },
    timeline: List<TimelineEntry> = emptyList(),
    threadId: String? = null,
    generation: GenerationState? = null,
    generationId: String? = null,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary> = emptyMap(),
    notice: String? = null,
    onDismissNotice: (() -> Unit)? = null,
    onRetryTimeline: (() -> Unit)? = null,
    previews: AssistantLocalPreviews? = null,
    initialText: String? = null,
    onStartRecording: () -> Unit = {},
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    attachments: List<AssistantCompactAttachment> = emptyList(),
    onRemoveAttachment: (String) -> Unit = {},
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit = { _, _ -> },
    agentQuestions: List<AgentQuestionCard> = emptyList(),
    onQuestionAction: AgentQuestionActionHandler? = null,
    /**
     * 屏幕圈选入口：**只有 ASSIST 兜底页**传入（它没有系统截图，点它给出说明）。
     * 系统助理会话传 null，输入栏里没有第二个圈选入口。
     */
    onStartScreenSelection: (() -> Unit)? = null,
    onOpenApp: () -> Unit = {},
    onRequestHandoff: () -> Unit = {},
    handoffEnabled: Boolean = enabled,
    /** 拖动横条期间窗口是否需要临时铺满（见 [AssistantDragHandle.onDragWindowExpanded]）。 */
    onDragWindowExpanded: (Boolean) -> Unit = {},
    onAddAttachment: (AssistantAttachmentKind) -> Unit = {},
    onContentHeightChanged: (Int) -> Unit = {},
    resetOnEntry: Boolean = true,
    sessionId: String? = null,
    reading: AssistantReadingBinding? = null,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { warmUpMarkdownMathDiskCache(context) }
    LaunchedEffect(controller, resetOnEntry) {
        if (resetOnEntry) controller.dispatch(AssistantUiEvent.SessionShown)
    }
    LaunchedEffect(controller, onExit) { controller.bindOnTerminated(onExit) }

    val visible = controller.state as? AssistantUiState.Visible ?: return
    val expanded = visible.surface == AssistantSurfaceState.EXPANDED_CONVERSATION
    val editor = rememberAssistantSyncedEditor(sessionId, threadId, draft, onDraftChange, initialText)
    val reportDraft: (String) -> Unit = { value ->
        val bounded = value.take(MAX_ASSISTANT_DRAFT_CHARS)
        if (editor.text.toString() != bounded) editor.setTextAndPlaceCursorAtEnd(bounded)
        onDraftChange(bounded)
    }
    val send: () -> Unit = {
        val accepted = onSendDraft?.invoke(editor.text.toString()) ?: onSend()
        controller.dispatch(AssistantUiEvent.SendRequested(accepted = accepted))
    }
    val activePreviews = previews ?: rememberAssistantLocalPreviews(threadId)
    val fileDiffSheetState = rememberFileDiffSheetState()
    LaunchedEffect(expanded, threadId) { if (!expanded) fileDiffSheetState.dismiss() }
    LaunchedEffect(threadId) {
        fileDiffSheetState.dismiss()
        controller.attachmentPreview.dismiss()
    }

    FileDiffSheetHost(
        state = fileDiffSheetState,
        useModalBottomSheet = false,
        modifier = modifier.fillMaxWidth(),
    ) { openFileDiff ->
        AssistantSessionRootBody(
            expanded, editor, reportDraft, send, enabled, isGenerating, isStopping, hasUnknownOutcome,
            onStop, timeline, activePreviews, threadId, generation, generationId, turnFileChangesByGeneration,
            notice, onDismissNotice, attachments, onRemoveAttachment, recording, onStartRecording,
            onCancelRecording, onFinishRecording, onStartScreenSelection, onAddAttachment, onOpenApp,
            onDecide, openFileDiff, onRequestHandoff, onDragWindowExpanded, onContentHeightChanged,
            agentQuestions, onQuestionAction, onRetryTimeline, handoffEnabled, controller.attachmentPreview::open,
            reading?.takeIf { it.target.sessionId == sessionId },
        )
    }
}

@Composable
internal fun rememberAssistantSyncedEditor(
    sessionId: String?,
    threadId: String?,
    draft: String,
    onDraftChange: (String) -> Unit,
    initialText: String? = null,
): TextFieldState {
    // 不同会话即便草稿相同，也不能共用编辑器的撤销记录。
    val editor = key(sessionId, threadId) { rememberTextFieldState(draft) }
    LaunchedEffect(editor, draft) {
        if (editor.text.toString() != draft) editor.restoreAssistantDraft(draft)
    }
    LaunchedEffect(initialText) {
        val seed = initialText?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        if (editor.text.isNotEmpty() || draft.isNotEmpty()) return@LaunchedEffect
        editor.restoreAssistantDraft(seed.take(MAX_ASSISTANT_DRAFT_CHARS))
        onDraftChange(editor.text.toString())
    }
    return editor
}

// 只有外部草稿覆盖才清除撤销历史，普通输入的同文回显保留光标和本地编辑记录。
private fun TextFieldState.restoreAssistantDraft(draft: String) {
    setTextAndPlaceCursorAtEnd(draft)
    undoState.clearHistory()
}

@Composable
private fun AssistantSessionRootBody(
    expanded: Boolean,
    editor: TextFieldState,
    reportDraft: (String) -> Unit,
    send: () -> Unit,
    enabled: Boolean,
    isGenerating: Boolean,
    isStopping: Boolean,
    hasUnknownOutcome: Boolean,
    onStop: () -> Unit,
    timeline: List<TimelineEntry>,
    previews: AssistantLocalPreviews,
    threadId: String?,
    generation: GenerationState?,
    generationId: String?,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
    notice: String?,
    onDismissNotice: (() -> Unit)?,
    attachments: List<AssistantCompactAttachment>,
    onRemoveAttachment: (String) -> Unit,
    recording: ActiveVoiceRecording?,
    onStartRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onFinishRecording: () -> Unit,
    onStartScreenSelection: (() -> Unit)?,
    onAddAttachment: (AssistantAttachmentKind) -> Unit,
    onOpenApp: () -> Unit,
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit,
    onOpenFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    onRequestHandoff: () -> Unit,
    onDragWindowExpanded: (Boolean) -> Unit,
    onContentHeightChanged: (Int) -> Unit,
    agentQuestions: List<AgentQuestionCard>,
    onQuestionAction: AgentQuestionActionHandler?,
    onRetryTimeline: (() -> Unit)?,
    handoffEnabled: Boolean,
    onOpenAttachmentPreview: (String) -> Unit,
    reading: AssistantReadingBinding?,
) {
    val density = LocalDensity.current
    val availableHeightPx = with(density) { LocalConfiguration.current.screenHeightDp.dp.toPx() }.roundToInt()
    var handoffProgress by remember { mutableFloatStateOf(0f) }
    val handoffShiftPx = with(density) { handoffLiftDistance.toPx() }
    val composer: @Composable (Boolean) -> Unit = { expandedMode ->
        AssistantCompactBar(
            editor, reportDraft, isGenerating, isStopping, send, onStop, onStartRecording,
            onStartScreenSelection, onAddAttachment, enabled = enabled, hasUnknownOutcome = hasUnknownOutcome,
            attachments = attachments, onRemoveAttachment = onRemoveAttachment, recording = recording,
            onCancelRecording = onCancelRecording, onFinishRecording = onFinishRecording,
            animateEntrance = !expandedMode,
            cardShape = if (expandedMode) InputBarShape else null,
            embedAttachmentsInCard = expandedMode,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .wrapContentHeight(align = Alignment.Bottom, unbounded = true)
            .onSizeChanged { onContentHeightChanged(it.height) }
            .graphicsLayer { translationY = -handoffShiftPx * handoffProgress; alpha = 1f - 0.35f * handoffProgress }
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).union(WindowInsets.ime))
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall)
            .testTag(AssistantSessionRootTags.ROOT),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        AssistantRootDragHandle(expanded, handoffEnabled, onRequestHandoff, { handoffProgress = it }, onDragWindowExpanded)
        if (!notice.isNullOrBlank()) {
            AssistantNoticeBar(notice, onDismissNotice, Modifier.testTag(AssistantSessionRootTags.NOTICE), onRetryTimeline)
        }
        if (expanded) {
            ExpandedConversation(
                timeline, previews, threadId, generation, generationId, turnFileChangesByGeneration,
                isGenerating, availableHeightPx, enabled, onOpenApp, onDecide, onOpenFileDiff,
                agentQuestions, onQuestionAction, onOpenAttachmentPreview,
                reading,
            ) { composer(true) }
        } else {
            composer(false)
        }
    }
}

@Composable
private fun AssistantRootDragHandle(
    expanded: Boolean,
    enabled: Boolean,
    onRequestHandoff: () -> Unit,
    onDragProgress: (Float) -> Unit,
    onDragWindowExpanded: (Boolean) -> Unit,
) = AssistantDragHandle(
    onRequestHandoff = onRequestHandoff,
    enabled = enabled,
    stateDescription = stringResource(
        if (expanded) UiR.string.assistant_handle_state_expanded else UiR.string.assistant_handle_state_compact,
    ),
    onDragProgress = onDragProgress,
    onDragWindowExpanded = onDragWindowExpanded,
)

/** 展开态：会话框与输入栏共用一张卡片，高度上限由面板按屏幕高度计算。 */
@Composable
private fun ExpandedConversation(
    timeline: List<TimelineEntry>,
    previews: AssistantLocalPreviews,
    threadId: String?,
    generation: GenerationState?,
    generationId: String?,
    turnFileChangesByGeneration: Map<String, TurnFileChangeSummary>,
    isGenerating: Boolean,
    availableHeightPx: Int,
    enabled: Boolean,
    onOpenApp: () -> Unit,
    onDecide: (approvalId: String, choice: ApprovalChoice) -> Unit,
    onOpenFileDiff: (TurnFileChangeSummary, Int) -> Unit,
    agentQuestions: List<AgentQuestionCard>,
    onQuestionAction: AgentQuestionActionHandler?,
    onOpenAttachmentPreview: (String) -> Unit,
    reading: AssistantReadingBinding?,
    composer: @Composable () -> Unit,
) {
    val playback = rememberAssistantReadingPlayback(timeline, threadId, reading, generation, agentQuestions.isNotEmpty())
    val content = rememberAssistantTimelineContent(
        entries = playback.entries,
        previews = previews,
        threadId = threadId,
        generation = generation,
        generationId = generationId,
        turnFileChangesByGeneration = turnFileChangesByGeneration,
        agentQuestions = agentQuestions,
    )
    val timing = rememberExecutionTimingStore(threadId = threadId)
    val presentations = playback.presentations
    val timelineReady = playback.ready && (enabled || content.displayItems.isNotEmpty())
    val toolCardRevealTracker = rememberToolCardRevealTracker(threadId, content.displayItems, timelineReady)
    val isThinking = isGenerating && content.entries.none { !it.isUser && it.isStreaming }

    AssistantExpandedPanel(
        expanded = true,
        messages = content.displayItems,
        itemKey = { it.key },
        emptyContent = {
            when {
                !playback.ready -> AssistantTimelineLoading()
                isThinking -> ThinkingIndicator()
                else -> AssistantEmptyState(enabled = enabled, onOpenApp = onOpenApp)
            }
        },
        composer = composer,
        itemContent = { item ->
            TimelineDisplayRow(
                item = item,
                presentations = presentations,
                toolCardRevealTracker = toolCardRevealTracker,
                onDecide = onDecide,
                questionActionsAvailable = onQuestionAction != null,
                onQuestionAction = onQuestionAction,
                timing = timing,
                onOpenAttachmentPreview = onOpenAttachmentPreview,
                onOpenFileDiff = onOpenFileDiff,
                evidenceOwner = threadId,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        availableHeightPx = availableHeightPx,
    )
}

@Composable
internal fun AssistantTimelineLoading() {
    Text(text = stringResource(UiR.string.common_status_loading_title), style = MaterialTheme.typography.bodyMedium)
}

/** 空态：没有消息时给出一句可执行的下一步。 */
@Composable
private fun AssistantEmptyState(
    enabled: Boolean,
    onOpenApp: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(
            modifier = Modifier.padding(Dimensions.SpaceMedium),
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            if (enabled) {
                Text(text = stringResource(UiR.string.assistant_empty_state_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    text = stringResource(UiR.string.assistant_empty_state_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(text = stringResource(UiR.string.assistant_disconnected_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    text = stringResource(UiR.string.assistant_disconnected_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                PrimaryAction(onClick = onOpenApp) { Text(stringResource(UiR.string.assistant_disconnected_action_open_app)) }
            }
        }
    }
}
