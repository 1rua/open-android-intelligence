package com.openandroidintelligence.conversation.composer

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.SharedTransitionKeys
import com.openandroidintelligence.conversation.motion.m3SharedBounds
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecordingRow
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 解耦的一体化底部输入框（纯 UI，零数据层/传输层依赖），供主聊天、悬浮气泡与数字助手复用。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun UnifiedComposer(
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
    modifier: Modifier = Modifier,
    appearance: UnifiedComposerAppearance = UnifiedComposerAppearance(),
    topSlot: (@Composable () -> Unit)? = null,
    cardTopSlot: (@Composable () -> Unit)? = null,
    extraLeadingActions: (@Composable RowScope.() -> Unit)? = null,
    bottomSlot: (@Composable () -> Unit)? = null,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val editorBinding = rememberSyncedComposerEditor(state, callbacks)
    val actionState = resolveComposerActionState(state, editorBinding.effectiveText)
    var focused by remember(state.editorKey) { mutableStateOf(false) }
    var selectorMenuOpen by remember(state.editorKey) { mutableStateOf(false) }
    val expanded = shouldExpandComposer(state, editorBinding.effectiveText, focused, selectorMenuOpen)
    val labels = rememberComposerLabels(state, appearance)
    val containerShape = appearance.containerShape ?: MaterialTheme.shapes.largeIncreased
    val containerColor = appearance.containerColor ?: MaterialTheme.colorScheme.surfaceContainer
    // 整个输入卡片共用一圈焦点边框，数字助理仍由宿主提供独立的轮廓。
    val cardAppearance = if (appearance.showFocusBorder && focused) {
        appearance.copy(borderStroke = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.primary))
    } else appearance

    Column(modifier = modifier.fillMaxWidth().then(composerInsetModifier(appearance))) {
        topSlot?.invoke()
        if (cardTopSlot != null) {
            val sharedBounds = composerSharedBoundsModifier(appearance, containerShape)
            UnifiedComposerEmbeddedCardHost(
                state, callbacks, cardAppearance, editorBinding, labels, expanded,
                { focused = it }, actionState, cardTopSlot, extraLeadingActions,
                { selectorMenuOpen = it }, containerShape, containerColor, reduced, sharedBounds,
            )
        } else {
            UnifiedComposerStandardHost(
                state, callbacks, cardAppearance, editorBinding, labels, expanded,
                { focused = it }, actionState, extraLeadingActions, { selectorMenuOpen = it },
                containerShape, containerColor, reduced,
            )
        }
        if (appearance.showGenerationStatus) bottomSlot?.invoke()
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun composerSharedBoundsModifier(appearance: UnifiedComposerAppearance, containerShape: Shape): Modifier =
    if (appearance.useSharedBounds) {
        Modifier.m3SharedBounds(SharedTransitionKeys.composerContainer(), clipShape = containerShape)
    } else {
        Modifier
    }

@OptIn(ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
private fun UnifiedComposerStandardHost(
    state: UnifiedComposerState, callbacks: UnifiedComposerCallbacks, appearance: UnifiedComposerAppearance,
    editorBinding: SyncedComposerEditor, labels: ComposerResolvedLabels, expanded: Boolean,
    onFocusChange: (Boolean) -> Unit, actionState: ComposerActionState,
    extraLeadingActions: (@Composable RowScope.() -> Unit)?, onSelectorMenuVisibilityChanged: (Boolean) -> Unit,
    containerShape: Shape, containerColor: Color, reduced: Boolean,
) {
    AnimatedContent(
        targetState = state.recording,
        contentKey = { it != null },
        contentAlignment = Alignment.BottomCenter,
        transitionSpec = { fadeIn(MotionSpecs.fade(reduced)) togetherWith fadeOut(MotionSpecs.fade(reduced)) },
        label = "unified-composer-recording-mode",
    ) { activeRecording ->
        ProvideSharedVisibilityScope {
            val sharedBounds = composerSharedBoundsModifier(appearance, containerShape)
            if (activeRecording != null) {
                UnifiedComposerRecordingControls(
                    activeRecording, state.enabled, appearance, labels.attachDesc, callbacks, sharedBounds,
                )
            } else {
                UnifiedComposerInputCard(
                    editorBinding.editor, state.editorKey, editorBinding.inputTransformation, labels, expanded,
                    onFocusChange, state, callbacks, appearance, actionState, cardTopSlot = null,
                    extraLeadingActions, onSelectorMenuVisibilityChanged, editorBinding.submitDraft, containerShape,
                    containerColor, Modifier.fillMaxWidth().then(sharedBounds),
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedComposerEmbeddedCardHost(
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
    appearance: UnifiedComposerAppearance,
    editorBinding: SyncedComposerEditor,
    labels: ComposerResolvedLabels,
    expanded: Boolean,
    onFocusChange: (Boolean) -> Unit,
    actionState: ComposerActionState,
    cardTopSlot: @Composable () -> Unit,
    extraLeadingActions: (@Composable RowScope.() -> Unit)?,
    onSelectorMenuVisibilityChanged: (Boolean) -> Unit,
    containerShape: Shape,
    containerColor: Color,
    reduced: Boolean,
    sharedBounds: Modifier,
) {
    // 展开态下将卡片容器与顶部附件槽提升到录音/文本切换之外，既保持零缝隙连续背景，也完整保留附件条横向滚动位置。
    Surface(
        shape = containerShape,
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = appearance.borderStroke,
        modifier = Modifier.fillMaxWidth().then(sharedBounds).testTag(UnifiedComposerTags.CONTAINER),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            cardTopSlot()
            AnimatedContent(
                targetState = state.recording,
                contentKey = { it != null },
                contentAlignment = Alignment.BottomCenter,
                transitionSpec = { fadeIn(MotionSpecs.fade(reduced)) togetherWith fadeOut(MotionSpecs.fade(reduced)) },
                label = "unified-composer-embedded-recording-mode",
            ) { activeRecording ->
                if (activeRecording != null) {
                    UnifiedComposerRecordingControls(
                        activeRecording, state.enabled, appearance, labels.attachDesc, callbacks,
                        Modifier.fillMaxWidth().padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
                    )
                } else {
                    UnifiedComposerInputCard(
                        editorBinding.editor, state.editorKey, editorBinding.inputTransformation, labels, expanded,
                        onFocusChange, state, callbacks, appearance, actionState, cardTopSlot = null,
                        extraLeadingActions, onSelectorMenuVisibilityChanged, editorBinding.submitDraft, containerShape,
                        containerColor, Modifier.fillMaxWidth(), wrapInSurface = false,
                    )
                }
            }
        }
    }
}

internal data class SyncedComposerEditor(
    val editor: TextFieldState,
    val inputTransformation: InputTransformation,
    val effectiveText: String,
    val submitDraft: () -> Unit,
)

internal data class ComposerActionState(
    val primaryMode: UnifiedComposerPrimaryMode,
    val waitingCancel: Boolean,
    val primaryEnabled: Boolean,
)

internal data class ComposerResolvedLabels(
    val attachDesc: String,
    val sendDesc: String,
    val stopDesc: String,
    val stoppingDesc: String,
    val voiceDesc: String,
    val placeholderText: String,
    val inputDesc: String,
    val expandedDesc: String,
)

@Composable
private fun rememberSyncedComposerEditor(
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
): SyncedComposerEditor {
    val ownedEditor = if (state.externalEditor == null) key(state.editorKey) { rememberTextFieldState(state.draft) } else null
    val activeEditor = state.externalEditor ?: checkNotNull(ownedEditor)
    val editorEpochState = remember(state.editorKey) { mutableLongStateOf(state.draftEpoch) }
    val reportedValueState = remember(state.editorKey) { mutableStateOf(state.draft) }
    val currentDraft by rememberUpdatedState(state.draft)
    val currentDraftEpoch by rememberUpdatedState(state.draftEpoch)
    val currentOnDraftChange by rememberUpdatedState(callbacks.onDraftChange)
    val currentOnDraftEdit by rememberUpdatedState(callbacks.onDraftEdit)
    val currentOnSubmitDraft by rememberUpdatedState(callbacks.onSubmitDraft)
    val currentOnSend by rememberUpdatedState(callbacks.onSend)

    fun reportEdit(text: String, epoch: Long) {
        reportedValueState.value = text
        currentOnDraftEdit?.invoke(text, epoch) ?: currentOnDraftChange(text)
    }

    if (state.externalEditor == null) {
        SyncOwnedDraftEpoch(
            activeEditor = activeEditor,
            draft = state.draft,
            draftEpoch = state.draftEpoch,
            editorEpochState = editorEpochState,
            reportedValueState = reportedValueState,
            currentDraftProvider = { currentDraft to currentDraftEpoch },
            onReportEdit = ::reportEdit,
        )
    }

    val inputTransformation = remember(activeEditor, state.externalEditor != null) {
        InputTransformation {
            val text = asCharSequence().toString()
            if (state.externalEditor != null) currentOnDraftChange(text)
            else if (text != reportedValueState.value) reportEdit(text, editorEpochState.longValue)
        }
    }
    val submitDraft: () -> Unit = {
        submitComposerDraft(
            activeEditor, state.externalEditor != null, editorEpochState, reportedValueState,
            currentOnSubmitDraft, ::reportEdit, currentOnSend,
        )
    }
    val editorText = activeEditor.text.toString()
    val effectiveText = if (state.externalEditor != null || editorEpochState.longValue > state.draftEpoch) editorText else state.draft
    return SyncedComposerEditor(activeEditor, inputTransformation, effectiveText, submitDraft)
}

@Composable
private fun SyncOwnedDraftEpoch(
    activeEditor: TextFieldState,
    draft: String,
    draftEpoch: Long,
    editorEpochState: androidx.compose.runtime.MutableLongState,
    reportedValueState: androidx.compose.runtime.MutableState<String>,
    currentDraftProvider: () -> Pair<String, Long>,
    onReportEdit: (String, Long) -> Unit,
) {
    val shouldRestore = shouldRestoreExternalDraft(draft, draftEpoch, editorEpochState.longValue, reportedValueState.value)
    SideEffect {
        if (shouldRestore) {
            val changedEpoch = draftEpoch != editorEpochState.longValue
            editorEpochState.longValue = draftEpoch
            reportedValueState.value = draft
            if (changedEpoch || activeEditor.text.toString() != draft) activeEditor.restoreDraft(draft)
        }
    }
    LaunchedEffect(activeEditor) {
        snapshotFlow { Triple(activeEditor.text.toString(), editorEpochState.longValue, currentDraftProvider()) }
            .collect { (text, epoch, external) ->
                if (shouldPublishLocalEdit(text, activeEditor.text.toString(), epoch, editorEpochState.longValue, reportedValueState.value, external)) {
                    onReportEdit(text, epoch)
                }
            }
    }
}

// 外部草稿覆盖和成功提交均开始新的撤销历史，避免撤销时恢复已发送的内容。
private fun TextFieldState.restoreDraft(draft: String) {
    edit { replace(0, length, draft) }
    undoState.clearHistory()
}

private fun shouldRestoreExternalDraft(
    draft: String,
    draftEpoch: Long,
    editorEpoch: Long,
    reportedValue: String,
): Boolean = draftEpoch > editorEpoch || (draftEpoch == editorEpoch && draft != reportedValue)

private fun shouldPublishLocalEdit(
    text: String,
    currentText: String,
    epoch: Long,
    editorEpoch: Long,
    reportedValue: String,
    external: Pair<String, Long>,
): Boolean {
    val externalMatches = external.second < epoch || (external.second == epoch && external.first == reportedValue)
    return epoch == editorEpoch && text == currentText && text != reportedValue && externalMatches
}

private fun submitComposerDraft(
    activeEditor: TextFieldState,
    hasExternalEditor: Boolean,
    editorEpochState: androidx.compose.runtime.MutableLongState,
    reportedValueState: androidx.compose.runtime.MutableState<String>,
    onSubmitWithEpoch: ((String, Long) -> Long?)?,
    onReportEdit: (String, Long) -> Unit,
    onSend: () -> Unit,
) {
    val snapshotText = activeEditor.text.toString()
    if (onSubmitWithEpoch != null) {
        val acceptedEpoch = onSubmitWithEpoch(snapshotText, editorEpochState.longValue) ?: return
        editorEpochState.longValue = acceptedEpoch
        reportedValueState.value = ""
        activeEditor.restoreDraft("")
    } else {
        if (!hasExternalEditor && snapshotText != reportedValueState.value) onReportEdit(snapshotText, editorEpochState.longValue)
        onSend()
    }
}

private fun resolveComposerActionState(
    state: UnifiedComposerState,
    effectiveText: String,
): ComposerActionState {
    val hasPendingInput = effectiveText.isNotBlank() || state.hasPendingAttachments
    val waitingCancel = state.generation == GenerationState.CANCEL_REQUESTED
    val primaryMode = resolveUnifiedPrimaryActionMode(state.generation, hasPendingInput, state.supportsBusyDelivery)
    val primaryEnabled = when (primaryMode) {
        UnifiedComposerPrimaryMode.STOP -> !waitingCancel
        UnifiedComposerPrimaryMode.SEND -> state.enabled && state.canSend
        UnifiedComposerPrimaryMode.VOICE -> state.enabled && state.voiceEnabled
    }
    return ComposerActionState(primaryMode, waitingCancel, primaryEnabled)
}

private fun shouldExpandComposer(
    state: UnifiedComposerState,
    effectiveText: String,
    focused: Boolean,
    selectorMenuOpen: Boolean,
): Boolean = focused ||
    effectiveText.isNotEmpty() ||
    state.hasAttachments ||
    state.showBusyDeliveryChoice ||
    state.forceExpanded ||
    selectorMenuOpen

@Composable
private fun composerInsetModifier(appearance: UnifiedComposerAppearance): Modifier =
    if (appearance.applyWindowInsets) {
        Modifier
            .navigationBarsPadding()
            .consumeWindowInsets(WindowInsets.navigationBars)
            .then(if (appearance.applyImePadding) Modifier.imePadding() else Modifier)
    } else {
        Modifier
    }

@Composable
private fun rememberComposerLabels(
    state: UnifiedComposerState,
    appearance: UnifiedComposerAppearance,
): ComposerResolvedLabels = ComposerResolvedLabels(
    attachDesc = appearance.attachContentDescription ?: stringResource(UiR.string.conv_composer_cd_add_attachment),
    sendDesc = appearance.sendContentDescription ?: stringResource(UiR.string.conv_action_send),
    stopDesc = appearance.stopContentDescription ?: stringResource(UiR.string.conv_action_stop_generating),
    stoppingDesc = appearance.stoppingContentDescription ?: stringResource(UiR.string.conv_composer_action_wait_cancel),
    voiceDesc = appearance.voiceContentDescription ?: stringResource(UiR.string.conv_composer_cd_voice_input),
    placeholderText = state.placeholder ?: stringResource(UiR.string.conv_composer_hint),
    inputDesc = state.inputContentDescription ?: stringResource(UiR.string.composer_input_cd),
    expandedDesc = state.expandedStateDescription ?: stringResource(UiR.string.composer_expanded_state_desc),
)

@Composable
private fun UnifiedComposerRecordingControls(
    recording: ActiveVoiceRecording,
    enabled: Boolean,
    appearance: UnifiedComposerAppearance,
    attachDesc: String,
    callbacks: UnifiedComposerCallbacks,
    containerModifier: Modifier,
) {
    val recordingTag = appearance.recordingTestTag ?: UnifiedComposerTags.RECORDING
    if (appearance.keepAttachDuringRecording) {
        Row(
            modifier = Modifier.fillMaxWidth().then(containerModifier).padding(vertical = Dimensions.SpaceTiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            ComposerCircleIconAction(
                icon = Icons.Default.Add,
                contentDescription = attachDesc,
                enabled = enabled,
                onClick = callbacks.onAttachClick,
                modifier = Modifier.testTag(appearance.attachTestTag),
            )
            VoiceRecordingRow(
                elapsedMs = recording.elapsedMs,
                level = recording.level,
                onCancel = callbacks.onCancelRecording,
                onSend = callbacks.onFinishRecording,
                modifier = Modifier.weight(1f).testTag(recordingTag),
            )
        }
    } else {
        VoiceRecordingRow(
            elapsedMs = recording.elapsedMs,
            level = recording.level,
            onCancel = callbacks.onCancelRecording,
            onSend = callbacks.onFinishRecording,
            modifier = Modifier.fillMaxWidth().then(containerModifier).testTag(recordingTag),
        )
    }
}
