package com.openandroidintelligence.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import com.openandroidintelligence.conversation.assistant.AssistantAttachmentDto
import com.openandroidintelligence.conversation.workbench.AgentQuestionActionHandler
import com.openandroidintelligence.conversation.theme.OpenAndroidIntelligenceTheme
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecorder
import com.openandroidintelligence.conversation.voice.VoiceRecorderState
import com.openandroidintelligence.conversation.voice.VoiceRejection
import com.openandroidintelligence.conversation.voice.activeRecording
import com.openandroidintelligence.conversation.voice.voiceRejectionMessage
import com.openandroidintelligence.conversation.workbench.AttachmentPreviewHost
import com.openandroidintelligence.conversation.workbench.AttachmentPreviewHostState
import com.openandroidintelligence.conversation.workbench.ComposerAttachmentOverlay
import com.openandroidintelligence.conversation.workbench.ComposerAttachmentSource
import com.openandroidintelligence.ui.resources.R as UiR

/** 圈选期间由会话持有的系统截图所有权凭据。 */
internal class AssistantScreenSelection(val bitmap: Bitmap)

/** 系统助理会话与 ASSIST 兜底页共用的 Compose 界面。 */
@Composable
internal fun AssistantSessionContent(
    client: AssistantBridgeClient,
    controller: AssistantSessionUiController,
    previews: AssistantLocalPreviews,
    modifier: Modifier = Modifier,
    selection: AssistantScreenSelection? = null,
    onFinishSelection: () -> Unit = {},
    onSelectionReady: (AssistantSelectionResult) -> Unit = {},
    onStartSelection: (() -> Unit)? = null,
    onOpenApp: () -> Unit = {},
    onExit: () -> Unit = {},
    initialText: String? = null,
    onContentHeightChanged: (Int) -> Unit = {},
    resetOnEntry: Boolean = false,
    onResolvedAppearance: (darkTheme: Boolean) -> Unit = {},
    frozenScreenshot: State<Bitmap?>? = null,
    onRequestHandoff: () -> Unit = {},
    onDragWindowExpanded: (Boolean) -> Unit = {},
    onAddAttachment: (AssistantAttachmentKind) -> Unit = {},
    onExitFrozen: () -> Unit = {},
    attachmentSheetVisible: Boolean = false,
    onDismissAttachmentSheet: () -> Unit = {},
    onPickAttachmentSource: (ComposerAttachmentSource) -> Unit = {},
) {
    val state by client.state.collectAsState()
    AssistantSessionContentWithState(
        state = state,
        client = client,
        controller = controller,
        previews = previews,
        modifier = modifier,
        selection = selection,
        onFinishSelection = onFinishSelection,
        onSelectionReady = onSelectionReady,
        onStartSelection = onStartSelection,
        onOpenApp = onOpenApp,
        onExit = onExit,
        initialText = initialText,
        onContentHeightChanged = onContentHeightChanged,
        resetOnEntry = resetOnEntry,
        onResolvedAppearance = onResolvedAppearance,
        frozenScreenshot = frozenScreenshot,
        onRequestHandoff = onRequestHandoff,
        onDragWindowExpanded = onDragWindowExpanded,
        onAddAttachment = onAddAttachment,
        onExitFrozen = onExitFrozen,
        attachmentSheetVisible = attachmentSheetVisible,
        onDismissAttachmentSheet = onDismissAttachmentSheet,
        onPickAttachmentSource = onPickAttachmentSource,
    )
}

@Composable
internal fun AssistantSessionContentWithState(
    state: AssistantState,
    client: AssistantBridgeClient,
    controller: AssistantSessionUiController,
    previews: AssistantLocalPreviews,
    modifier: Modifier = Modifier,
    selection: AssistantScreenSelection? = null,
    onFinishSelection: () -> Unit = {},
    onSelectionReady: (AssistantSelectionResult) -> Unit = {},
    onStartSelection: (() -> Unit)? = null,
    onOpenApp: () -> Unit = {},
    onExit: () -> Unit = {},
    initialText: String? = null,
    onContentHeightChanged: (Int) -> Unit = {},
    resetOnEntry: Boolean = false,
    onResolvedAppearance: (darkTheme: Boolean) -> Unit = {},
    frozenScreenshot: State<Bitmap?>? = null,
    onRequestHandoff: () -> Unit = {},
    onDragWindowExpanded: (Boolean) -> Unit = {},
    onAddAttachment: (AssistantAttachmentKind) -> Unit = {},
    onExitFrozen: () -> Unit = {},
    attachmentSheetVisible: Boolean = false,
    onDismissAttachmentSheet: () -> Unit = {},
    onPickAttachmentSource: (ComposerAttachmentSource) -> Unit = {},
) {
    val context = LocalContext.current
    val notice = assistantSessionNotice(state, context)
    val onRetryTimeline = assistantTimelineRetry(state, client)
    ObserveAcceptedAssistantSend(state.acceptedSendRequestId, controller, client, onExitFrozen)
    val recorder = rememberAssistantVoiceRecorder(client, context, controller, state.sessionId)
    val voiceState by recorder.state.collectAsState()
    val attachments = rememberCompactAttachments(state.attachments, previews)
    val frozenSource = frozenScreenshot?.value?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }

    AssistantAppearanceScope(state = state, onResolvedAppearance = onResolvedAppearance) {
        AssistantAttachmentPreviewWindow(state, previews, controller.attachmentPreview, modifier) {
            AssistantSessionStageRouter(
                state = state,
                client = client,
                controller = controller,
                previews = previews,
                context = context,
                recorder = recorder,
                voiceState = voiceState,
                attachments = attachments,
                selection = selection,
                frozenSource = frozenSource,
                onFinishSelection = onFinishSelection,
                onSelectionReady = onSelectionReady,
                onStartSelection = onStartSelection,
                onOpenApp = onOpenApp,
                onExit = onExit,
                initialText = initialText,
                onContentHeightChanged = onContentHeightChanged,
                resetOnEntry = resetOnEntry,
                onRequestHandoff = onRequestHandoff,
                onDragWindowExpanded = onDragWindowExpanded,
                onAddAttachment = onAddAttachment,
                onExitFrozen = onExitFrozen,
                notice = notice,
                onRetryTimeline = onRetryTimeline,
            )
            ComposerAttachmentOverlay(
                visible = attachmentSheetVisible,
                onDismiss = onDismissAttachmentSheet,
                onPick = onPickAttachmentSource,
            )
        }
    }
}

/** 背景包含整个会话窗口，也覆盖横条、提示和就地附件来源面板。 */
@Composable
private fun AssistantAttachmentPreviewWindow(
    state: AssistantState,
    previews: AssistantLocalPreviews,
    previewState: AttachmentPreviewHostState,
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val entries = rememberAssistantTimelineEntries(state.timeline, previews)
    val attachments = remember(entries) { entries.flatMap { it.attachments } }
    AttachmentPreviewHost(
        attachments = attachments,
        onDownload = null,
        onRequestOriginal = null,
        modifier = modifier.fillMaxSize(),
        inWindow = true,
        state = previewState,
    ) {
        Box(Modifier.fillMaxSize(), content = content)
    }
}

/** 主进程接受发送后更新浮层形态，每个回执只消费一次。 */
@Composable
private fun ObserveAcceptedAssistantSend(
    acceptedSendRequestId: String?,
    controller: AssistantSessionUiController,
    client: AssistantBridgeClient,
    onExitFrozen: () -> Unit,
) {
    LaunchedEffect(acceptedSendRequestId) {
        acceptedSendRequestId?.let { requestId ->
            controller.dispatch(AssistantUiEvent.SendRequested(accepted = true))
            onExitFrozen()
            client.consumeAcceptedSend(requestId)
        }
    }
}

@Composable
private fun rememberAssistantVoiceRecorder(
    client: AssistantBridgeClient,
    context: Context,
    controller: AssistantSessionUiController,
    sessionId: String?,
): VoiceRecorder {
    val recorder = remember(client, context, controller) {
        VoiceRecorder.create(
            context = context,
            onRecorded = { voice, _ ->
                sendRecordedVoice(
                    client = client,
                    voice = voice,
                    onSent = { controller.dispatch(AssistantUiEvent.VoiceSent) },
                )
            },
            onRejected = { rejection -> client.showAdvisory(voiceRejectionMessage(rejection)) },
        )
    }
    DisposableEffect(recorder) { onDispose { recorder.close() } }
    LaunchedEffect(sessionId) { recorder.onSessionChanged(sessionId) }
    return recorder
}

@Composable
private fun rememberCompactAttachments(
    wireAttachments: List<AssistantAttachmentDto>,
    previews: AssistantLocalPreviews,
): List<AssistantCompactAttachment> {
    val attachmentKeys = wireAttachments.map {
        listOf(it.draftId, it.filename, it.mediaType, it.isImage, it.localKey)
    }
    val previewsRevision = previews.revision
    return remember(attachmentKeys, previews, previewsRevision) {
        wireAttachments.map { it.toCompactAttachment(previews) }
    }
}

@Composable
private fun BoxScope.AssistantSessionStageRouter(
    state: AssistantState,
    client: AssistantBridgeClient,
    controller: AssistantSessionUiController,
    previews: AssistantLocalPreviews,
    context: Context,
    recorder: VoiceRecorder,
    voiceState: VoiceRecorderState,
    attachments: List<AssistantCompactAttachment>,
    selection: AssistantScreenSelection?,
    frozenSource: Bitmap?,
    onFinishSelection: () -> Unit,
    onSelectionReady: (AssistantSelectionResult) -> Unit,
    onStartSelection: (() -> Unit)?,
    onOpenApp: () -> Unit,
    onExit: () -> Unit,
    initialText: String?,
    onContentHeightChanged: (Int) -> Unit,
    resetOnEntry: Boolean,
    onRequestHandoff: () -> Unit,
    onDragWindowExpanded: (Boolean) -> Unit,
    onAddAttachment: (AssistantAttachmentKind) -> Unit,
    onExitFrozen: () -> Unit,
    notice: String?,
    onRetryTimeline: (() -> Unit)?,
) {
    val recording = voiceState.activeRecording()
    if (selection != null) {
        AssistantSelectionStage(
            screenshot = selection.bitmap,
            previews = previews,
            localKey = SCREEN_SELECTION_LOCAL_KEY,
            beginPreparation = client.screenPreparation::begin,
            onSelectionReady = { result ->
                onSelectionReady(result)
                onFinishSelection()
            },
            onCancel = onFinishSelection,
            onCropRejected = { client.showAdvisory(context.getString(UiR.string.assistant_selection_crop_too_small)) },
        )
    } else if (frozenSource == null) {
        AssistantStandardRootMount(
            state, client, controller, previews, context, recorder, voiceState, recording, attachments,
            onStartSelection, onOpenApp, onExit, initialText, onContentHeightChanged, resetOnEntry,
            onRequestHandoff, onDragWindowExpanded, onAddAttachment, notice, onRetryTimeline,
        )
    }
    if (frozenSource != null) {
        AssistantFrozenSceneMount(
            frozenSource, state, client, controller, previews, context, recorder, voiceState, recording,
            attachments, onAddAttachment, onRequestHandoff, onSelectionReady, onExitFrozen, notice, onRetryTimeline,
        )
    }
}

@Composable
private fun BoxScope.AssistantStandardRootMount(
    state: AssistantState,
    client: AssistantBridgeClient,
    controller: AssistantSessionUiController,
    previews: AssistantLocalPreviews,
    context: Context,
    recorder: VoiceRecorder,
    voiceState: VoiceRecorderState,
    recording: ActiveVoiceRecording?,
    attachments: List<AssistantCompactAttachment>,
    onStartSelection: (() -> Unit)?,
    onOpenApp: () -> Unit,
    onExit: () -> Unit,
    initialText: String?,
    onContentHeightChanged: (Int) -> Unit,
    resetOnEntry: Boolean,
    onRequestHandoff: () -> Unit,
    onDragWindowExpanded: (Boolean) -> Unit,
    onAddAttachment: (AssistantAttachmentKind) -> Unit,
    notice: String?,
    onRetryTimeline: (() -> Unit)?,
) {
    AssistantSessionRoot(
        modifier = Modifier.align(Alignment.BottomCenter),
        draft = state.draft,
        onDraftChange = client::updateDraft,
        enabled = state.bridgeAvailable && !state.bridgeComposerOmitted,
        isGenerating = state.isGenerating,
        isStopping = state.isStopping,
        hasUnknownOutcome = state.hasUnknownOutcome,
        onSend = { false },
        onSendDraft = { text -> client.send(text); false },
        onStop = client::cancel,
        onExit = onExit,
        controller = controller,
        timeline = state.timeline,
        sessionId = state.sessionId,
        threadId = state.activeThread,
        reading = client.reading.binding(state),
        generation = state.generationState,
        generationId = state.generationId,
        turnFileChangesByGeneration = state.turnFileChangesByGeneration,
        notice = notice,
        onRetryTimeline = onRetryTimeline,
        onDismissNotice = if (state.advisory != null) client::clearAdvisory else null,
        previews = previews,
        initialText = initialText,
        onStartRecording = {
            startAssistantVoiceRecording(context, client, recorder, voiceState, state.sessionId, UiR.string.perm_audio_in_session_required)
        },
        recording = recording,
        onCancelRecording = { recorder.cancel() },
        onFinishRecording = { recorder.send { state.sessionId } },
        attachments = attachments,
        onRemoveAttachment = { draftId -> client.removeAttachment(draftId) },
        onDecide = { approvalId, choice -> client.decideApproval(approvalId, choice) },
        agentQuestions = state.agentQuestions,
        onQuestionAction = assistantQuestionHandler(state, client),
        onStartScreenSelection = onStartSelection,
        onOpenApp = onOpenApp,
        onRequestHandoff = onRequestHandoff,
        handoffEnabled = state.canHandoff,
        onDragWindowExpanded = onDragWindowExpanded,
        onAddAttachment = onAddAttachment,
        onContentHeightChanged = onContentHeightChanged,
        resetOnEntry = resetOnEntry,
    )
}

@Composable
private fun AssistantFrozenSceneMount(
    frozen: Bitmap,
    state: AssistantState,
    client: AssistantBridgeClient,
    controller: AssistantSessionUiController,
    previews: AssistantLocalPreviews,
    context: Context,
    recorder: VoiceRecorder,
    voiceState: VoiceRecorderState,
    recording: ActiveVoiceRecording?,
    attachments: List<AssistantCompactAttachment>,
    onAddAttachment: (AssistantAttachmentKind) -> Unit,
    onRequestHandoff: () -> Unit,
    onSelectionReady: (AssistantSelectionResult) -> Unit,
    onExitFrozen: () -> Unit,
    notice: String?,
    onRetryTimeline: (() -> Unit)?,
) {
    AssistantFrozenSelectionScene(
        screenshot = frozen,
        previews = previews,
        sessionId = state.sessionId,
        threadId = state.activeThread,
        draft = state.draft,
        onDraftChange = client::updateDraft,
        enabled = state.bridgeAvailable && !state.bridgeComposerOmitted,
        isGenerating = state.isGenerating,
        isStopping = state.isStopping,
        hasUnknownOutcome = state.hasUnknownOutcome,
        onSend = { false },
        onSendDraft = { text -> client.send(text); false },
        onStop = client::cancel,
        controller = controller,
        notice = notice,
        onRetryTimeline = onRetryTimeline,
        onDismissNotice = if (state.advisory != null) client::clearAdvisory else null,
        attachments = attachments,
        onRemoveAttachment = { draftId -> client.removeAttachment(draftId) },
        onStartRecording = {
            startAssistantVoiceRecording(context, client, recorder, voiceState, state.sessionId, UiR.string.assistant_voice_permission_required)
        },
        recording = recording,
        onCancelRecording = { recorder.cancel() },
        onFinishRecording = { recorder.send { state.sessionId } },
        onAddAttachment = onAddAttachment,
        onRequestHandoff = onRequestHandoff,
        handoffEnabled = state.canHandoff,
        onSelectionReady = { result ->
            onSelectionReady(result)
            controller.dispatch(AssistantUiEvent.ScreenSelectionCommitted)
        },
        onSelectionRejected = {
            client.showAdvisory(context.getString(UiR.string.assistant_selection_attachment_limit_reached))
        },
        onExitFrozen = onExitFrozen,
        acceptsNewSelection = state.canAddAttachment,
        beginPreparation = client.screenPreparation::begin,
    )
}

/** 捕获绘制时的会话和导航代次，避免旧卡片动作借用新会话身份。 */
private fun assistantQuestionHandler(state: AssistantState, client: AssistantBridgeClient): AgentQuestionActionHandler? {
    val sessionId = state.sessionId ?: return null
    val epoch = state.questionNavigationEpoch ?: return null
    if (!state.canInteract) return null
    return { conversationId, questionId, action ->
        client.submitQuestionAction(sessionId, conversationId, epoch, questionId, action)
    }
}

private fun startAssistantVoiceRecording(
    context: Context,
    client: AssistantBridgeClient,
    recorder: VoiceRecorder,
    voiceState: VoiceRecorderState,
    sessionId: String?,
    permissionDeniedRes: Int,
) {
    when {
        voiceState is VoiceRecorderState.Sending -> client.showAdvisory(voiceRejectionMessage(VoiceRejection.ALREADY_SENDING))
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            client.showAdvisory(context.getString(permissionDeniedRes))
        else -> recorder.start(sessionId)
    }
}

/** 主题与外观解析：优先消费主进程下发的已保存外观，缺省时回落本地偏好。 */
@Composable
internal fun AssistantAppearanceScope(
    state: AssistantState,
    onResolvedAppearance: (darkTheme: Boolean) -> Unit,
    content: @Composable () -> Unit,
) {
    val appearanceContext = LocalContext.current
    val fallbackAppearance = remember(appearanceContext) { readFallbackAppearance(appearanceContext) }
    val appearance = state.appearance ?: fallbackAppearance
    val darkTheme = appearance.darkTheme(appearanceContext)
    val currentOnResolvedAppearance by rememberUpdatedState(onResolvedAppearance)
    LaunchedEffect(darkTheme) { currentOnResolvedAppearance(darkTheme) }
    OpenAndroidIntelligenceTheme(
        darkTheme = darkTheme,
        dynamicColor = appearance.dynamicColor,
        palette = appearance.resolvedPalette(),
        reduceMotion = appearance.reduceMotion,
        streamingHapticFeedback = appearance.streamingHapticFeedback,
        content = content,
    )
}

/** 圈选产物的本地定位键：一次会话内只保留最近一次圈选结果。 */
private const val SCREEN_SELECTION_LOCAL_KEY = "assistant-screen-selection"

/** 草稿附件投影转换为输入栏缩略条条目。 */
internal fun AssistantAttachmentDto.toCompactAttachment(
    previews: AssistantLocalPreviews,
): AssistantCompactAttachment = AssistantCompactAttachment(
    id = draftId,
    filename = filename.ifBlank { draftId },
    mediaType = mediaType,
    thumbnail = if (isImage) previews.thumbnail(localKey)?.toImageBitmap() else null,
)

/** 把本进程保存的缩略图字节解码成可绘制的位图；坏字节返回 null。 */
internal fun ByteArray.toImageBitmap(): ImageBitmap? = runCatching {
    BitmapFactory.decodeByteArray(this, 0, size)?.asImageBitmap()
}.getOrNull()
