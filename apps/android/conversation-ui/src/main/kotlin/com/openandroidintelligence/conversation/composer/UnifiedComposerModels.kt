package com.openandroidintelligence.conversation.composer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.workbench.PastedImageContent

/** 模型可选项的纯 UI 描述。 */
@Immutable
data class ComposerModelOption(
    val key: String,
    val label: String,
    val providerId: String? = null,
    val providerName: String? = null,
    val testId: String = key,
)

/** 思考强度可选项的纯 UI 描述。 */
@Immutable
data class ComposerEffortOption(
    val id: String,
    val label: String,
)

/** 底部输入框内置模型与思考强度选择状态，按非空能力动态渲染。 */
@Immutable
data class ComposerModelSelectorState(
    val currentModelLabel: String?,
    val models: List<ComposerModelOption>,
    val currentEffortLabel: String?,
    val efforts: List<ComposerEffortOption>,
    val busy: Boolean = false,
    val onSelectModel: (String) -> Unit,
    val onSelectEffort: (String) -> Unit,
    val currentModelKey: String? = models.singleOrNull { it.label == currentModelLabel }?.key,
    val currentEffortId: String? = efforts.singleOrNull { it.label == currentEffortLabel }?.id,
)

/** 右侧单一动态主操作按钮的三态。 */
enum class UnifiedComposerPrimaryMode {
    STOP,
    SEND,
    VOICE,
}

/** 一体化输入框稳定测试标签。 */
object UnifiedComposerTags {
    const val CONTAINER = "unified_composer_container"
    const val TOOLBAR = "unified_composer_toolbar"
    const val MODEL_SELECTOR = "unified_composer_model_selector"
    const val EFFORT_SELECTOR = "unified_composer_effort_selector"
    fun modelOption(id: String) = "unified_composer_model_option_$id"
    fun effortOption(id: String) = "unified_composer_effort_option_$id"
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
