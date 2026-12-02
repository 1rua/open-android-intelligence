package com.openandroidintelligence.conversation.composer

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.motion.ProvideSharedVisibilityScope
import com.openandroidintelligence.conversation.motion.SharedTransitionKeys
import com.openandroidintelligence.conversation.motion.m3SharedBounds
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecordingRow
import com.openandroidintelligence.conversation.workbench.LocalWorkbenchCompositionObserver
import com.openandroidintelligence.conversation.workbench.PastedImageContent
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlin.math.ceil
import kotlin.math.roundToInt

/** 模型可选项的纯 UI 描述。 */
@Immutable
data class ComposerModelOption(
    val key: String,
    val label: String,
)

/** 思考强度可选项的纯 UI 描述。 */
@Immutable
data class ComposerEffortOption(
    val id: String,
    val label: String,
)

/**
 * 底部输入框内置模型与思考强度选择状态。
 *
 * 按非空能力动态渲染：[models] 非空才显示模型胶囊，[efforts] 非空才显示思考强度胶囊。
 */
@Immutable
data class ComposerModelSelectorState(
    val currentModelLabel: String?,
    val models: List<ComposerModelOption>,
    val currentEffortLabel: String?,
    val efforts: List<ComposerEffortOption>,
    val busy: Boolean = false,
    val onSelectModel: (String) -> Unit,
    val onSelectEffort: (String) -> Unit,
)

/** 右侧单一动态主操作按钮的三态。 */
enum class UnifiedComposerPrimaryMode {
    STOP,
    SEND,
    VOICE,
}

/** 稳定测试标签。 */
object UnifiedComposerTags {
    const val CONTAINER = "unified_composer_container"
    const val TOOLBAR = "unified_composer_toolbar"
    const val MODEL_SELECTOR = "unified_composer_model_selector"
    const val EFFORT_SELECTOR = "unified_composer_effort_selector"
    const val PRIMARY_ACTION = "unified_composer_primary_action"
    const val RECORDING = "unified_composer_recording"
}

/** 一体化输入框的纯 UI 输入状态。 */
@Immutable
data class UnifiedComposerState(
    val draft: String,
    val draftEpoch: Long = 0L,
    val editorKey: Any? = null,
    val externalEditor: TextFieldState? = null,
    val placeholder: String? = null,
    val inputContentDescription: String? = null,
    val expandedStateDescription: String? = null,
    val enabled: Boolean = true,
    val maxLines: Int = 4,
    val hasAttachments: Boolean = false,
    val hasPendingAttachments: Boolean = hasAttachments,
    val generation: GenerationState = GenerationState.IDLE,
    val canSend: Boolean = false,
    val voiceEnabled: Boolean = true,
    val supportsBusyDelivery: Boolean = true,
    val showBusyDeliveryChoice: Boolean = false,
    val recording: ActiveVoiceRecording? = null,
    val modelSelector: ComposerModelSelectorState? = null,
    val forceExpanded: Boolean = false,
)

/** 一体化输入框的宿主回调集合；附件弹层载体由宿主按窗口类型决定。 */
@Immutable
data class UnifiedComposerCallbacks(
    val onDraftChange: (String) -> Unit,
    val onDraftEdit: ((String, Long) -> Unit)? = null,
    val onSubmitDraft: ((String, Long) -> Long?)? = null,
    val onSend: () -> Unit,
    val onStop: () -> Unit,
    val onAttachClick: () -> Unit,
    val onVoiceClick: () -> Unit,
    val onCancelRecording: () -> Unit = {},
    val onFinishRecording: () -> Unit = {},
    val onPasteImages: ((PastedImageContent) -> Unit)? = null,
)

/** 一体化输入框的外观与宿主集成配置。 */
@Immutable
data class UnifiedComposerAppearance(
    val containerShape: Shape? = null,
    val containerColor: Color? = null,
    val borderStroke: BorderStroke? = null,
    val applyWindowInsets: Boolean = true,
    val applyImePadding: Boolean = true,
    val showFocusBorder: Boolean = true,
    val showGenerationStatus: Boolean = true,
    val keepAttachDuringRecording: Boolean = true,
    val useSharedBounds: Boolean = true,
    val inputTestTag: String = "chat-composer-input",
    val attachTestTag: String = "chat-composer-attach",
    val primaryActionTestTag: String? = null,
    val recordingTestTag: String? = null,
    val attachContentDescription: String? = null,
    val sendContentDescription: String? = null,
    val stopContentDescription: String? = null,
    val stoppingContentDescription: String? = null,
    val voiceContentDescription: String? = null,
    val sendIcon: ImageVector = Icons.Default.ArrowUpward,
    val stopIcon: ImageVector = Icons.Default.Stop,
    val voiceIcon: ImageVector = Icons.Default.Mic,
)

/** 计算右侧单一动态主按钮模式。 */
internal fun resolveUnifiedPrimaryActionMode(
    generation: GenerationState,
    hasPendingInput: Boolean,
    supportsBusyDelivery: Boolean,
): UnifiedComposerPrimaryMode {
    val running = generation == GenerationState.RUNNING || generation == GenerationState.QUEUED
    val waitingCancel = generation == GenerationState.CANCEL_REQUESTED
    val showStop = waitingCancel || (running && (!hasPendingInput || !supportsBusyDelivery))
    return when {
        showStop -> UnifiedComposerPrimaryMode.STOP
        hasPendingInput -> UnifiedComposerPrimaryMode.SEND
        else -> UnifiedComposerPrimaryMode.VOICE
    }
}

/**
 * 解耦的一体化底部输入框（纯 UI，零数据层/传输层依赖），供主聊天、悬浮气泡与数字助手复用。
 *
 * 形态：
 * - 单行紧凑态（未聚焦、空草稿、无附件、无排队/引导条）：同一 `20.dp` 容器内单行排布
 *   `[+] [输入框] [单一动态主按钮]`；
 * - 展开/多行一体态（聚焦 / 有文本 / 多行 / 有附件 / 显示排队引导 / 菜单展开）：同一 `20.dp` 容器内
 *   上下两层——上层全宽多行输入区，下层左起 `[+]`、可选扩展前置操作、按非空能力动态展示的模型与思考强度胶囊，
 *   最右侧单一动态主操作按钮（停止 / 发送 / 语音）。
 *
 * 架构约束：
 * - 焦点状态局部持有，绝不抬升到外层页面，避免破坏 `WorkbenchImeAnimationPerfTest` 重组隔离约束；
 * - 通过单一 `Layout` 节点承载输入框与操作栏，紧凑态与展开态切换时 `BasicTextField` 永不销毁重建，
 *   保证焦点、选区、撤销栈与 IME 连接连续不丢失。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun UnifiedComposer(
    state: UnifiedComposerState,
    callbacks: UnifiedComposerCallbacks,
    modifier: Modifier = Modifier,
    appearance: UnifiedComposerAppearance = UnifiedComposerAppearance(),
    topSlot: (@Composable () -> Unit)? = null,
    extraLeadingActions: (@Composable RowScope.() -> Unit)? = null,
    bottomSlot: (@Composable () -> Unit)? = null,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val ownedEditor = if (state.externalEditor == null) {
        key(state.editorKey) { rememberTextFieldState(state.draft) }
    } else {
        null
    }
    val activeEditor = state.externalEditor ?: checkNotNull(ownedEditor)

    var editorEpoch by remember(state.editorKey) { mutableLongStateOf(state.draftEpoch) }
    var reportedValue by remember(state.editorKey) { mutableStateOf(state.draft) }
    val currentDraft by rememberUpdatedState(state.draft)
    val currentDraftEpoch by rememberUpdatedState(state.draftEpoch)
    val currentOnDraftChange by rememberUpdatedState(callbacks.onDraftChange)
    val currentOnDraftEdit by rememberUpdatedState(callbacks.onDraftEdit)
    val currentOnSubmitDraft by rememberUpdatedState(callbacks.onSubmitDraft)
    val currentOnSend by rememberUpdatedState(callbacks.onSend)

    fun reportEdit(text: String, epoch: Long) {
        reportedValue = text
        currentOnDraftEdit?.invoke(text, epoch) ?: currentOnDraftChange(text)
    }

    if (state.externalEditor == null) {
        // 保持与原 ComposerBar 完全一致的代次与外部清空防竞态同步。
        val restoreExternalDraft = state.draftEpoch > editorEpoch ||
            (state.draftEpoch == editorEpoch && state.draft != reportedValue)
        SideEffect {
            if (restoreExternalDraft && state.draftEpoch >= editorEpoch) {
                val changedEpoch = state.draftEpoch != editorEpoch
                editorEpoch = state.draftEpoch
                reportedValue = state.draft
                if (changedEpoch || activeEditor.text.toString() != state.draft) {
                    activeEditor.edit { replace(0, length, state.draft) }
                }
            }
        }
        LaunchedEffect(activeEditor) {
            snapshotFlow {
                Triple(activeEditor.text.toString(), editorEpoch, currentDraft to currentDraftEpoch)
            }.collect { (text, epoch, external) ->
                if (epoch == editorEpoch && text == activeEditor.text.toString() && text != reportedValue &&
                    (external.second < epoch ||
                        (external.second == epoch && external.first == reportedValue))
                ) {
                    reportEdit(text, epoch)
                }
            }
        }
    }

    val inputTransformation = remember(activeEditor, state.externalEditor != null) {
        if (state.externalEditor != null) {
            InputTransformation {
                currentOnDraftChange(asCharSequence().toString())
            }
        } else {
            InputTransformation {
                val text = asCharSequence().toString()
                if (text != reportedValue) reportEdit(text, editorEpoch)
            }
        }
    }

    val submitDraft: () -> Unit = {
        val snapshotText = activeEditor.text.toString()
        val submitWithEpoch = currentOnSubmitDraft
        if (submitWithEpoch != null) {
            val acceptedEpoch = submitWithEpoch(snapshotText, editorEpoch)
            if (acceptedEpoch != null) {
                editorEpoch = acceptedEpoch
                reportedValue = ""
                activeEditor.edit { replace(0, length, "") }
            }
        } else {
            if (state.externalEditor == null && snapshotText != reportedValue) {
                reportEdit(snapshotText, editorEpoch)
            }
            currentOnSend()
        }
    }

    val editorText = activeEditor.text.toString()
    val effectiveText = when {
        state.externalEditor != null -> editorText
        editorEpoch > state.draftEpoch -> editorText
        else -> state.draft
    }
    val hasPendingInput = effectiveText.isNotBlank() || state.hasPendingAttachments
    val waitingCancel = state.generation == GenerationState.CANCEL_REQUESTED
    val primaryMode = resolveUnifiedPrimaryActionMode(
        generation = state.generation,
        hasPendingInput = hasPendingInput,
        supportsBusyDelivery = state.supportsBusyDelivery,
    )
    val primaryEnabled = when (primaryMode) {
        UnifiedComposerPrimaryMode.STOP -> !waitingCancel
        UnifiedComposerPrimaryMode.SEND -> state.enabled && state.canSend
        UnifiedComposerPrimaryMode.VOICE -> state.enabled && state.voiceEnabled
    }

    var focused by remember(state.editorKey) { mutableStateOf(false) }
    var selectorMenuOpen by remember(state.editorKey) { mutableStateOf(false) }
    val expanded = focused ||
        effectiveText.isNotEmpty() ||
        state.hasAttachments ||
        state.showBusyDeliveryChoice ||
        state.forceExpanded ||
        selectorMenuOpen

    val insetModifier = if (appearance.applyWindowInsets) {
        Modifier
            .navigationBarsPadding()
            .consumeWindowInsets(WindowInsets.navigationBars)
            .then(if (appearance.applyImePadding) Modifier.imePadding() else Modifier)
    } else {
        Modifier
    }

    val attachDesc = appearance.attachContentDescription ?: stringResource(UiR.string.conv_composer_cd_add_attachment)
    val sendDesc = appearance.sendContentDescription ?: stringResource(UiR.string.conv_action_send)
    val stopDesc = appearance.stopContentDescription ?: stringResource(UiR.string.conv_action_stop_generating)
    val stoppingDesc = appearance.stoppingContentDescription ?: stringResource(UiR.string.conv_composer_action_wait_cancel)
    val voiceDesc = appearance.voiceContentDescription ?: stringResource(UiR.string.conv_composer_cd_voice_input)
    val placeholderText = state.placeholder ?: stringResource(UiR.string.conv_composer_hint)
    val inputDesc = state.inputContentDescription ?: stringResource(UiR.string.composer_input_cd)
    val expandedDesc = state.expandedStateDescription ?: stringResource(UiR.string.composer_expanded_state_desc)
    val containerShape = appearance.containerShape ?: RoundedCornerShape(AppRadius.Card)
    val containerColor = appearance.containerColor ?: MaterialTheme.colorScheme.surfaceContainer

    Column(modifier = modifier.fillMaxWidth().then(insetModifier)) {
        topSlot?.invoke()

        AnimatedContent(
            targetState = state.recording,
            contentKey = { it != null },
            contentAlignment = Alignment.BottomCenter,
            transitionSpec = {
                fadeIn(MotionSpecs.fade(reduced)) togetherWith
                    fadeOut(MotionSpecs.fade(reduced))
            },
            label = "unified-composer-recording-mode",
        ) { activeRecording ->
            ProvideSharedVisibilityScope {
                val sharedContainerBounds = if (appearance.useSharedBounds) {
                    Modifier.m3SharedBounds(
                        key = SharedTransitionKeys.composerContainer(),
                        clipShape = containerShape,
                    )
                } else {
                    Modifier
                }
                if (activeRecording != null) {
                    if (appearance.keepAttachDuringRecording) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(sharedContainerBounds)
                                .padding(vertical = Dimensions.SpaceTiny),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
                        ) {
                            ComposerCircleIconAction(
                                icon = Icons.Default.Add,
                                contentDescription = attachDesc,
                                enabled = state.enabled,
                                onClick = callbacks.onAttachClick,
                                modifier = Modifier.testTag(appearance.attachTestTag),
                            )
                            VoiceRecordingRow(
                                elapsedMs = activeRecording.elapsedMs,
                                level = activeRecording.level,
                                onCancel = callbacks.onCancelRecording,
                                onSend = callbacks.onFinishRecording,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag(appearance.recordingTestTag ?: UnifiedComposerTags.RECORDING),
                            )
                        }
                    } else {
                        VoiceRecordingRow(
                            elapsedMs = activeRecording.elapsedMs,
                            level = activeRecording.level,
                            onCancel = callbacks.onCancelRecording,
                            onSend = callbacks.onFinishRecording,
                            modifier = Modifier
                                .fillMaxWidth()
                                .then(sharedContainerBounds)
                                .testTag(appearance.recordingTestTag ?: UnifiedComposerTags.RECORDING),
                        )
                    }
                } else {
                    UnifiedComposerInputCard(
                        editor = activeEditor,
                        editorKey = state.editorKey,
                        inputTransformation = inputTransformation,
                        placeholder = placeholderText,
                        inputContentDescription = inputDesc,
                        expanded = expanded,
                        expandedStateDescription = expandedDesc,
                        focused = focused,
                        onFocusChange = { focused = it },
                        enabled = state.enabled,
                        maxLines = state.maxLines,
                        onPasteImages = callbacks.onPasteImages,
                        onAttachClick = callbacks.onAttachClick,
                        attachDesc = attachDesc,
                        attachTestTag = appearance.attachTestTag,
                        inputTestTag = appearance.inputTestTag,
                        extraLeadingActions = extraLeadingActions,
                        modelSelector = state.modelSelector,
                        onSelectorMenuVisibilityChanged = { selectorMenuOpen = it },
                        primaryMode = primaryMode,
                        waitingCancel = waitingCancel,
                        primaryEnabled = primaryEnabled,
                        sendDesc = sendDesc,
                        stopDesc = stopDesc,
                        stoppingDesc = stoppingDesc,
                        voiceDesc = voiceDesc,
                        sendIcon = appearance.sendIcon,
                        stopIcon = appearance.stopIcon,
                        voiceIcon = appearance.voiceIcon,
                        primaryTestTag = appearance.primaryActionTestTag
                            ?: if (primaryMode == UnifiedComposerPrimaryMode.VOICE) {
                                "chat-composer-voice"
                            } else {
                                "chat-composer-send"
                            },
                        useSharedBounds = appearance.useSharedBounds,
                        onSend = submitDraft,
                        onStop = callbacks.onStop,
                        onVoiceClick = callbacks.onVoiceClick,
                        containerShape = containerShape,
                        containerColor = containerColor,
                        borderStroke = appearance.borderStroke,
                        showFocusBorder = appearance.showFocusBorder,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(sharedContainerBounds),
                    )
                }
            }
        }

        if (appearance.showGenerationStatus) {
            bottomSlot?.invoke()
        }
    }
}

/** 单一 20dp 圆角容器：紧凑单行态与展开双层一体态共用同一个输入子节点，过渡平滑且不丢焦点。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedComposerInputCard(
    editor: TextFieldState,
    editorKey: Any?,
    inputTransformation: InputTransformation,
    placeholder: String,
    inputContentDescription: String,
    expanded: Boolean,
    expandedStateDescription: String,
    focused: Boolean,
    onFocusChange: (Boolean) -> Unit,
    enabled: Boolean,
    maxLines: Int,
    onPasteImages: ((PastedImageContent) -> Unit)?,
    onAttachClick: () -> Unit,
    attachDesc: String,
    attachTestTag: String,
    inputTestTag: String,
    extraLeadingActions: (@Composable RowScope.() -> Unit)?,
    modelSelector: ComposerModelSelectorState?,
    onSelectorMenuVisibilityChanged: (Boolean) -> Unit,
    primaryMode: UnifiedComposerPrimaryMode,
    waitingCancel: Boolean,
    primaryEnabled: Boolean,
    sendDesc: String,
    stopDesc: String,
    stoppingDesc: String,
    voiceDesc: String,
    sendIcon: ImageVector,
    stopIcon: ImageVector,
    voiceIcon: ImageVector,
    primaryTestTag: String,
    useSharedBounds: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoiceClick: () -> Unit,
    containerShape: Shape,
    containerColor: Color,
    borderStroke: BorderStroke?,
    showFocusBorder: Boolean,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val borderColorState = animateColorAsState(
        targetValue = if (showFocusBorder && focused) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0f)
        },
        animationSpec = MotionSpecs.effectsFast(reduced),
        label = "unified-composer-focus-border",
    )
    val sizeSpec = if (expanded) {
        MotionSpecs.expand<IntSize>(reduced)
    } else {
        MotionSpecs.collapse<IntSize>(reduced)
    }
    val hasCapabilities = modelSelector != null &&
        (modelSelector.models.isNotEmpty() || modelSelector.efforts.isNotEmpty())
    val gapPx = Dimensions.SpaceSmall
    val tierGapPx = Dimensions.SpaceTiny

    Surface(
        shape = containerShape,
        color = containerColor,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = borderStroke,
        modifier = modifier
            .animateContentSize(sizeSpec)
            .drawWithContent {
                drawContent()
                if (showFocusBorder) {
                    val color = borderColorState.value
                    if (color.alpha > 0f) {
                        val strokePx = if (Dimensions.StrokeHairline == Dp.Hairline) {
                            1f
                        } else {
                            ceil(Dimensions.StrokeHairline.toPx())
                        }
                        val halfStroke = strokePx / 2f
                        val radiusPx = (AppRadius.Card.toPx() - halfStroke).coerceAtLeast(0f)
                        drawRoundRect(
                            color = color,
                            topLeft = Offset(halfStroke, halfStroke),
                            size = Size(
                                width = (size.width - strokePx).coerceAtLeast(0f),
                                height = (size.height - strokePx).coerceAtLeast(0f),
                            ),
                            cornerRadius = CornerRadius(radiusPx, radiusPx),
                            style = Stroke(width = strokePx),
                        )
                    }
                }
            }
            .semantics {
                if (expanded) stateDescription = expandedStateDescription
            }
            .testTag(UnifiedComposerTags.CONTAINER),
    ) {
        Layout(
            content = {
                Box(modifier = Modifier.layoutId(SLOT_INPUT)) {
                    key(editorKey) {
                        UnifiedComposerInputField(
                            editor = editor,
                            inputTransformation = inputTransformation,
                            placeholder = placeholder,
                            inputContentDescription = inputContentDescription,
                            enabled = enabled,
                            maxLines = maxLines,
                            onFocusChange = onFocusChange,
                            onPasteImages = onPasteImages,
                            testTag = inputTestTag,
                        )
                    }
                }
                Box(modifier = Modifier.layoutId(SLOT_ATTACH)) {
                    ComposerCircleIconAction(
                        icon = Icons.Default.Add,
                        contentDescription = attachDesc,
                        enabled = enabled,
                        onClick = onAttachClick,
                        modifier = Modifier.testTag(attachTestTag),
                    )
                }
                Box(modifier = Modifier.layoutId(SLOT_EXTRA_LEADING)) {
                    if (extraLeadingActions != null) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
                            content = extraLeadingActions,
                        )
                    }
                }
                Box(modifier = Modifier.layoutId(SLOT_SELECTORS)) {
                    if (expanded && hasCapabilities) {
                        ComposerCapabilitySelectors(
                            selector = modelSelector!!,
                            enabled = enabled,
                            onMenuVisibilityChanged = onSelectorMenuVisibilityChanged,
                        )
                    }
                }
                Box(modifier = Modifier.layoutId(SLOT_PRIMARY)) {
                    UnifiedComposerPrimaryAction(
                        mode = primaryMode,
                        waitingCancel = waitingCancel,
                        enabled = primaryEnabled,
                        sendContentDescription = sendDesc,
                        stopContentDescription = stopDesc,
                        stoppingContentDescription = stoppingDesc,
                        voiceContentDescription = voiceDesc,
                        sendIcon = sendIcon,
                        stopIcon = stopIcon,
                        voiceIcon = voiceIcon,
                        useSharedBounds = useSharedBounds,
                        onSend = onSend,
                        onStop = onStop,
                        onVoiceClick = onVoiceClick,
                        modifier = Modifier.testTag(primaryTestTag),
                    )
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
        ) { measurables, constraints ->
            val inputMeasurable = measurables.first { it.layoutId == SLOT_INPUT }
            val attachMeasurable = measurables.first { it.layoutId == SLOT_ATTACH }
            val extraMeasurable = measurables.first { it.layoutId == SLOT_EXTRA_LEADING }
            val selectorsMeasurable = measurables.first { it.layoutId == SLOT_SELECTORS }
            val primaryMeasurable = measurables.first { it.layoutId == SLOT_PRIMARY }

            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val attachPlaceable = attachMeasurable.measure(loose)
            val extraPlaceable = extraMeasurable.measure(loose)
            val primaryPlaceable = primaryMeasurable.measure(loose)
            val gap = gapPx.roundToPx()
            val tierGap = tierGapPx.roundToPx()
            val minRowHeight = Dimensions.ComposerMinHeight.roundToPx()

            val leftSectionWidth = attachPlaceable.width +
                if (extraPlaceable.width > 0) gap + extraPlaceable.width else 0
            val maxW = if (constraints.hasBoundedWidth) {
                constraints.maxWidth
            } else {
                leftSectionWidth + gap + primaryPlaceable.width + gap + 200.dp.roundToPx()
            }

            if (!expanded) {
                val selectorsPlaceable = selectorsMeasurable.measure(Constraints.fixed(0, 0))
                val inputMaxWidth = (maxW - leftSectionWidth - gap - primaryPlaceable.width - gap)
                    .coerceAtLeast(0)
                val inputPlaceable = inputMeasurable.measure(
                    Constraints(
                        minWidth = inputMaxWidth,
                        maxWidth = inputMaxWidth,
                        minHeight = 0,
                        maxHeight = constraints.maxHeight,
                    ),
                )
                val totalHeight = maxOf(
                    minRowHeight,
                    attachPlaceable.height,
                    extraPlaceable.height,
                    inputPlaceable.height,
                    primaryPlaceable.height,
                )
                layout(maxW, totalHeight) {
                    attachPlaceable.placeRelative(0, (totalHeight - attachPlaceable.height) / 2)
                    if (extraPlaceable.width > 0) {
                        extraPlaceable.placeRelative(
                            attachPlaceable.width + gap,
                            (totalHeight - extraPlaceable.height) / 2,
                        )
                    }
                    inputPlaceable.placeRelative(
                        leftSectionWidth + gap,
                        (totalHeight - inputPlaceable.height) / 2,
                    )
                    selectorsPlaceable.placeRelative(0, 0)
                    primaryPlaceable.placeRelative(
                        (maxW - primaryPlaceable.width).coerceAtLeast(0),
                        (totalHeight - primaryPlaceable.height) / 2,
                    )
                }
            } else {
                val inputPlaceable = inputMeasurable.measure(
                    Constraints(
                        minWidth = maxW,
                        maxWidth = maxW,
                        minHeight = 0,
                        maxHeight = constraints.maxHeight,
                    ),
                )
                val selectorsMaxWidth = (maxW - leftSectionWidth - gap - primaryPlaceable.width - gap)
                    .coerceAtLeast(0)
                val selectorsPlaceable = selectorsMeasurable.measure(
                    Constraints(
                        minWidth = 0,
                        maxWidth = selectorsMaxWidth,
                        minHeight = 0,
                        maxHeight = constraints.maxHeight,
                    ),
                )
                val toolbarHeight = maxOf(
                    minRowHeight,
                    attachPlaceable.height,
                    extraPlaceable.height,
                    selectorsPlaceable.height,
                    primaryPlaceable.height,
                )
                val totalHeight = inputPlaceable.height + tierGap + toolbarHeight
                val toolbarY = inputPlaceable.height + tierGap
                layout(maxW, totalHeight) {
                    inputPlaceable.placeRelative(0, 0)
                    attachPlaceable.placeRelative(0, toolbarY + (toolbarHeight - attachPlaceable.height) / 2)
                    if (extraPlaceable.width > 0) {
                        extraPlaceable.placeRelative(
                            attachPlaceable.width + gap,
                            toolbarY + (toolbarHeight - extraPlaceable.height) / 2,
                        )
                    }
                    if (selectorsPlaceable.width > 0) {
                        selectorsPlaceable.placeRelative(
                            leftSectionWidth + gap,
                            toolbarY + (toolbarHeight - selectorsPlaceable.height) / 2,
                        )
                    }
                    primaryPlaceable.placeRelative(
                        (maxW - primaryPlaceable.width).coerceAtLeast(0),
                        toolbarY + (toolbarHeight - primaryPlaceable.height) / 2,
                    )
                }
            }
        }
    }
}

/** 文本输入区：保留 `contentReceiver` IME 图片粘贴、多行最大高度内滚动及重组计数探针。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedComposerInputField(
    editor: TextFieldState,
    inputTransformation: InputTransformation,
    placeholder: String,
    inputContentDescription: String,
    enabled: Boolean,
    maxLines: Int,
    onFocusChange: (Boolean) -> Unit,
    onPasteImages: ((PastedImageContent) -> Unit)?,
    testTag: String,
) {
    LocalWorkbenchCompositionObserver.current?.invoke("composer_input")
    val resolver = LocalContext.current.contentResolver
    val currentOnPasteImages by rememberUpdatedState(onPasteImages)
    val receiver = remember(resolver) {
        ReceiveContentListener { content ->
            if (currentOnPasteImages == null) {
                content
            } else {
                val images = mutableListOf<Uri>()
                val remaining = content.consume { item ->
                    val uri = item.uri
                    val type = uri?.let { runCatching { resolver.getType(it) }.getOrNull() }
                    val image = uri?.scheme == "content" &&
                        (type?.startsWith("image/") ?: content.clipMetadata.clipDescription.hasMimeType("image/*"))
                    if (image) images += checkNotNull(uri)
                    image
                }
                if (images.isNotEmpty()) {
                    currentOnPasteImages?.invoke(
                        PastedImageContent(images.distinct(), content.platformTransferableContent?.extras),
                    )
                }
                remaining
            }
        }
    }
    BasicTextField(
        state = editor,
        inputTransformation = inputTransformation,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onPasteImages != null) Modifier.contentReceiver(receiver) else Modifier)
            .onFocusChanged { onFocusChange(it.isFocused) }
            .semantics { contentDescription = inputContentDescription }
            .testTag(testTag),
        lineLimits = TextFieldLineLimits.MultiLine(
            minHeightInLines = 1,
            maxHeightInLines = maxLines.coerceAtLeast(1),
        ),
        textStyle = MaterialTheme.typography.bodyLarge.copy(
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        decorator = { innerTextField ->
            Box(
                modifier = Modifier.padding(
                    horizontal = Dimensions.SpaceSmall,
                    vertical = Dimensions.SpaceCompact,
                ),
            ) {
                if (editor.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                innerTextField()
            }
        },
    )
}

/** 底部工具栏内的模型与思考强度选择胶囊，严格按非空能力动态渲染。 */
@Composable
private fun ComposerCapabilitySelectors(
    selector: ComposerModelSelectorState,
    enabled: Boolean,
    onMenuVisibilityChanged: (Boolean) -> Unit,
) {
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var effortMenuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(modelMenuExpanded, effortMenuExpanded) {
        onMenuVisibilityChanged(modelMenuExpanded || effortMenuExpanded)
    }

    val interactive = enabled && !selector.busy
    Row(
        modifier = Modifier
            .horizontalScroll(rememberScrollState())
            .testTag(UnifiedComposerTags.TOOLBAR),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        if (selector.models.isNotEmpty()) {
            val label = selector.currentModelLabel?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.composer_model_selector_default)
            val cd = stringResource(UiR.string.composer_model_selector_cd, label)
            Box {
                ComposerSelectorPill(
                    label = label,
                    contentDescription = cd,
                    enabled = interactive,
                    busy = selector.busy,
                    onClick = { modelMenuExpanded = true },
                    modifier = Modifier.testTag(UnifiedComposerTags.MODEL_SELECTOR),
                )
                DropdownMenu(
                    expanded = modelMenuExpanded,
                    onDismissRequest = { modelMenuExpanded = false },
                    shape = RoundedCornerShape(AppRadius.Card),
                ) {
                    selector.models.forEach { option ->
                        val isSelected = option.label == selector.currentModelLabel
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = option.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(Dimensions.SmallIcon),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                modelMenuExpanded = false
                                selector.onSelectModel(option.key)
                            },
                        )
                    }
                }
            }
        }

        if (selector.efforts.isNotEmpty()) {
            val label = selector.currentEffortLabel?.takeIf { it.isNotBlank() }
                ?: stringResource(UiR.string.composer_effort_selector_default)
            val cd = stringResource(UiR.string.composer_effort_selector_cd, label)
            Box {
                ComposerSelectorPill(
                    label = label,
                    contentDescription = cd,
                    enabled = interactive,
                    busy = selector.busy,
                    onClick = { effortMenuExpanded = true },
                    modifier = Modifier.testTag(UnifiedComposerTags.EFFORT_SELECTOR),
                )
                DropdownMenu(
                    expanded = effortMenuExpanded,
                    onDismissRequest = { effortMenuExpanded = false },
                    shape = RoundedCornerShape(AppRadius.Card),
                ) {
                    selector.efforts.forEach { option ->
                        val isSelected = option.label == selector.currentEffortLabel
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = option.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(Dimensions.SmallIcon),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                effortMenuExpanded = false
                                selector.onSelectEffort(option.id)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerSelectorPill(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .heightIn(min = SelectorPillMinHeight)
            .clip(CircleShape)
            .semantics { this.contentDescription = contentDescription }
            .bouncyClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(
                start = Dimensions.SpaceCompact,
                end = Dimensions.SpaceSmall,
                top = Dimensions.SpaceTiny,
                bottom = Dimensions.SpaceTiny,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
                    .copy(alpha = if (enabled) 1f else DisabledContentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = SelectorPillMaxTextWidth),
            )
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(SelectorBusySpinnerSize),
                    strokeWidth = Dimensions.StrokeStitch,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                        .copy(alpha = if (enabled) 1f else DisabledContentAlpha),
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
        }
    }
}

/** 圆形图标按钮：视觉直径 44dp、触摸目标 48dp，供「＋」与可选扩展前置按钮复用。 */
@Composable
fun ComposerCircleIconAction(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .size(Dimensions.MinimumTouchTarget)
            .clip(CircleShape)
            .bouncyClickable(
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(Dimensions.ComposerControl),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                        .copy(alpha = if (enabled) 1f else DisabledContentAlpha),
                    modifier = Modifier.size(Dimensions.Icon),
                )
            }
        }
    }
}

/**
 * 右侧单一动态主操作按钮（停止 / 发送 / 语音三态平滑形变）。
 *
 * 所有配色来自 `MaterialTheme.colorScheme`，宽度、圆角、底色与图标在同一物理弹簧下过渡。
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun UnifiedComposerPrimaryAction(
    mode: UnifiedComposerPrimaryMode,
    waitingCancel: Boolean,
    enabled: Boolean,
    sendContentDescription: String,
    stopContentDescription: String,
    stoppingContentDescription: String,
    voiceContentDescription: String,
    sendIcon: ImageVector,
    stopIcon: ImageVector,
    voiceIcon: ImageVector,
    useSharedBounds: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onVoiceClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()

    val isStop = mode == UnifiedComposerPrimaryMode.STOP
    val targetWidth = if (isStop) StopActionWidth else Dimensions.ComposerPrimaryAction
    val width by animateDpAsState(
        targetValue = targetWidth,
        animationSpec = MotionSpecs.spatialFast(reduced),
        label = "unified-primary-width",
    )
    val targetCornerPercent = when {
        enabled && pressed -> PressedActionCornerPercent
        isStop -> StopActionCornerPercent
        else -> 50f
    }
    val cornerPercent by animateFloatAsState(
        targetValue = targetCornerPercent,
        animationSpec = MotionSpecs.spatialFast(reduced),
        label = "unified-primary-corner",
    )
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed && !reduced) MotionSpecs.PressScaleCompact else 1f,
        animationSpec = MotionSpecs.press(reduced),
        label = "unified-primary-scale",
    )
    val targetContainerColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = DisabledContainerAlpha)
        mode == UnifiedComposerPrimaryMode.SEND -> MaterialTheme.colorScheme.primary
        mode == UnifiedComposerPrimaryMode.STOP -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val targetContentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = DisabledContentAlpha)
        mode == UnifiedComposerPrimaryMode.SEND -> MaterialTheme.colorScheme.onPrimary
        mode == UnifiedComposerPrimaryMode.STOP -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        animationSpec = MotionSpecs.effectsFast(reduced),
        label = "unified-primary-container",
    )
    val contentColor by animateColorAsState(
        targetValue = targetContentColor,
        animationSpec = MotionSpecs.effectsFast(reduced),
        label = "unified-primary-content",
    )
    val shape = RoundedCornerShape(percent = cornerPercent.coerceIn(0f, 50f).roundToInt())
    val activeDescription = when (mode) {
        UnifiedComposerPrimaryMode.STOP -> if (waitingCancel) stoppingContentDescription else stopContentDescription
        UnifiedComposerPrimaryMode.SEND -> sendContentDescription
        UnifiedComposerPrimaryMode.VOICE -> voiceContentDescription
    }
    val onClick = when (mode) {
        UnifiedComposerPrimaryMode.STOP -> onStop
        UnifiedComposerPrimaryMode.SEND -> onSend
        UnifiedComposerPrimaryMode.VOICE -> onVoiceClick
    }
    val sharedModifier = if (useSharedBounds) {
        Modifier.m3SharedBounds(
            key = SharedTransitionKeys.composerAction("send-stop"),
            clipShape = shape,
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .then(sharedModifier)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .width(width.coerceAtLeast(Dimensions.MinimumTouchTarget))
            .height(Dimensions.ComposerPrimaryAction.coerceAtLeast(Dimensions.MinimumTouchTarget))
            .background(color = containerColor, shape = shape)
            .clip(shape)
            .semantics { contentDescription = activeDescription }
            .clickable(
                interactionSource = interactionSource,
                indication = LocalIndication.current,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = mode,
            transitionSpec = {
                if (reduced) {
                    fadeIn(MotionSpecs.reducedFade()) togetherWith fadeOut(MotionSpecs.reducedFade())
                } else {
                    (fadeIn(MotionSpecs.effectsFast(false)) +
                        scaleIn(MotionSpecs.spatialFast(false), initialScale = 0.8f))
                        .togetherWith(
                            fadeOut(MotionSpecs.effectsFast(false)) +
                                scaleOut(MotionSpecs.spatialFast(false), targetScale = 0.8f),
                        )
                }
            },
            label = "unified-primary-icon",
        ) { currentMode ->
            Icon(
                imageVector = when (currentMode) {
                    UnifiedComposerPrimaryMode.STOP -> stopIcon
                    UnifiedComposerPrimaryMode.SEND -> sendIcon
                    UnifiedComposerPrimaryMode.VOICE -> voiceIcon
                },
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(Dimensions.Icon),
            )
        }
    }
}

private const val SLOT_INPUT = "input"
private const val SLOT_ATTACH = "attach"
private const val SLOT_EXTRA_LEADING = "extra_leading"
private const val SLOT_SELECTORS = "selectors"
private const val SLOT_PRIMARY = "primary"

private const val DisabledContainerAlpha = 0.12f
private const val DisabledContentAlpha = 0.38f
private val StopActionWidth = 56.dp
private const val StopActionCornerPercent = 36f
private const val PressedActionCornerPercent = 32f
private val SelectorPillMinHeight = 36.dp
private val SelectorPillMaxTextWidth = 144.dp
private val SelectorBusySpinnerSize = 14.dp
