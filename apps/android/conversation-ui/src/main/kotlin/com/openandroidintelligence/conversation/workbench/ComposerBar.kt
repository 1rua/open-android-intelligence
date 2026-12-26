package com.openandroidintelligence.conversation.workbench

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import com.openandroidintelligence.conversation.composer.AttachmentDraftCard
import com.openandroidintelligence.conversation.composer.BusyDeliveryChoice
import com.openandroidintelligence.conversation.composer.ComposerModelSelectorState
import com.openandroidintelligence.conversation.composer.UnifiedComposer
import com.openandroidintelligence.conversation.composer.UnifiedComposerAppearance
import com.openandroidintelligence.conversation.composer.UnifiedComposerCallbacks
import com.openandroidintelligence.conversation.composer.UnifiedComposerState
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.model.ConversationFailureOrigin
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.ports.MessageDeliveryMode
import com.openandroidintelligence.conversation.ports.PendingDelivery
import com.openandroidintelligence.conversation.ports.PendingDeliveryState
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecordingRow
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 输入法授予的 URI 读取权限须保留到宿主完成图片暂存。 */
data class PastedImageContent(val uris: List<Uri>, val permissionOwner: Bundle? = null)

/**
 * 主聊天与悬浮气泡窗口的底部输入栏薄封装，直接委托给 [UnifiedComposer]：
 * 1. 单行紧凑态与展开多行一体态共享统一的主题容器；
 * 2. 展开态工具栏内置 `+` 附件入口、按后端能力动态展示的模型/思考强度胶囊与右侧单一动态主按钮；
 * 3. 挂载主 App 专属的待发队列条、附件草稿条、排队/引导切换条、生成状态行与 [ComposerAttachmentSheet]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposerBar(
    draft: String,
    onDraftChange: (String) -> Unit,
    generation: GenerationState,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
    onVoiceInput: () -> Unit,
    attachments: List<AttachmentDraft> = emptyList(),
    onRemoveAttachment: (String) -> Unit = {},
    onRetryAttachment: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    applyImePadding: Boolean = true,
    onQuickChip: ((String) -> Unit)? = null,
    voiceInputEnabled: Boolean = true,
    /**
     * 正在录音时的真实时长与音量；null 表示没有录音，显示普通输入行。
     *
     * 录音态与默认数字助手共用 [VoiceRecordingRow]：同一份波形、计时与取消/发送动作，
     * 不在这里另画一套录音界面，也不弹独立卡片遮挡会话内容。
     */
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    onPasteImages: ((PastedImageContent) -> Unit)? = null,
    /** 切换控制器或会话时清空选区、输入法组合状态与撤销历史。 */
    editorKey: Any? = null,
    /** 提交时执行所选方式的回调，选择时不发送。 */
    onQueue: () -> Unit = onSend,
    onSteer: () -> Unit = onSend,
    pendingDeliveries: List<PendingDelivery> = emptyList(),
    onRetryPendingDelivery: () -> Unit = {},
    draftEpoch: Long = 0L,
    onDraftEdit: ((String, Long) -> Unit)? = null,
    onSubmitDraft: ((String, Long, MessageDeliveryMode) -> Long?)? = null,
    modelSelector: ComposerModelSelectorState? = null,
    localSendRecoveryActive: Boolean = false,
    recoveryContent: (@Composable () -> Unit)? = null,
    steeringSupported: Boolean = true,
) {
    val policy = resolveBusyDeliveryPolicy(generation, draft, attachments.isNotEmpty(), localSendRecoveryActive, steeringSupported)
    var selectedMode by remember(editorKey, policy.running) {
        mutableStateOf(if (policy.canSteer) MessageDeliveryMode.STEER else MessageDeliveryMode.QUEUE)
    }
    val effectiveDeliveryMode = if (policy.canSteer) selectedMode else MessageDeliveryMode.QUEUE
    var showAttachmentsSheet by remember(editorKey, LocalWorkbenchNavigationRevision.current) { mutableStateOf(false) }

    UnifiedComposer(
        state = UnifiedComposerState(
            draft = draft, draftEpoch = draftEpoch, editorKey = editorKey,
            placeholder = stringResource(UiR.string.conv_composer_hint), enabled = true, maxLines = 4,
            hasAttachments = attachments.isNotEmpty(), hasPendingAttachments = attachments.isNotEmpty(),
            generation = generation, canSend = canSend, voiceEnabled = voiceInputEnabled,
            supportsBusyDelivery = true, showBusyDeliveryChoice = policy.showChoice,
            recording = recording, modelSelector = modelSelector,
        ),
        callbacks = buildComposerBarCallbacks(
            onDraftChange, onDraftEdit, onSubmitDraft, policy.showChoice, effectiveDeliveryMode,
            onSend, onQueue, onSteer, onStop, { showAttachmentsSheet = true }, onVoiceInput,
            onCancelRecording, onFinishRecording, onPasteImages,
        ),
        appearance = composerBarAppearance(applyImePadding),
        modifier = modifier,
        topSlot = {
            recoveryContent?.invoke()
            ComposerBarTopSlot(
                pendingDeliveries, onRetryPendingDelivery, attachments,
                onRemoveAttachment, onRetryAttachment, policy.showChoice, effectiveDeliveryMode,
                onSelectDeliveryMode = { mode -> selectedMode = if (policy.canSteer) mode else MessageDeliveryMode.QUEUE },
                canSteer = policy.canSteer, steerBlockedByAttachments = policy.steerBlockedByAttachments,
            )
        },
        bottomSlot = {
            LocalContext.current.generationLabel(generation)?.let { ComposerGenerationStatus(label = it, generation = generation) }
        },
    )

    if (showAttachmentsSheet) {
        ComposerAttachmentSheet(
            onDismiss = { showAttachmentsSheet = false },
            onPick = { source -> dispatchAttachmentSourcePick(source, onPickCamera, onPickGallery, onPickDocument) },
        )
    }
}

private data class BusyDeliveryPolicy(
    val running: Boolean,
    val canSteer: Boolean,
    val showChoice: Boolean,
    val steerBlockedByAttachments: Boolean,
)

/** 后端不支持引导或草稿包含附件时均不可引导，必须强制走排队。 */
private fun resolveBusyDeliveryPolicy(
    generation: GenerationState,
    draft: String,
    hasPendingAttachments: Boolean,
    localSendRecoveryActive: Boolean,
    steeringSupported: Boolean,
): BusyDeliveryPolicy {
    val running = generation == GenerationState.RUNNING || generation == GenerationState.QUEUED
    return BusyDeliveryPolicy(
        running = running,
        canSteer = steeringSupported && !hasPendingAttachments,
        showChoice = !localSendRecoveryActive && running && (draft.isNotBlank() || hasPendingAttachments),
        steerBlockedByAttachments = steeringSupported && hasPendingAttachments,
    )
}

private fun buildComposerBarCallbacks(
    onDraftChange: (String) -> Unit,
    onDraftEdit: ((String, Long) -> Unit)?,
    onSubmitDraft: ((String, Long, MessageDeliveryMode) -> Long?)?,
    showBusyDeliveryChoice: Boolean,
    deliveryMode: MessageDeliveryMode,
    onSend: () -> Unit,
    onQueue: () -> Unit,
    onSteer: () -> Unit,
    onStop: () -> Unit,
    onAttachClick: () -> Unit,
    onVoiceInput: () -> Unit,
    onCancelRecording: () -> Unit,
    onFinishRecording: () -> Unit,
    onPasteImages: ((PastedImageContent) -> Unit)?,
): UnifiedComposerCallbacks {
    val activeMode = if (showBusyDeliveryChoice) deliveryMode else MessageDeliveryMode.NORMAL
    return UnifiedComposerCallbacks(
        onDraftChange = onDraftChange,
        onDraftEdit = onDraftEdit,
        onSubmitDraft = onSubmitDraft?.let { submit -> { text, epoch -> submit(text, epoch, activeMode) } },
        onSend = { dispatchLegacyDelivery(activeMode, onSend, onQueue, onSteer) },
        onStop = onStop,
        onAttachClick = onAttachClick,
        onVoiceClick = onVoiceInput,
        onCancelRecording = onCancelRecording,
        onFinishRecording = onFinishRecording,
        onPasteImages = onPasteImages,
    )
}

private fun dispatchLegacyDelivery(
    mode: MessageDeliveryMode,
    onSend: () -> Unit,
    onQueue: () -> Unit,
    onSteer: () -> Unit,
) {
    when (mode) {
        MessageDeliveryMode.QUEUE -> onQueue()
        MessageDeliveryMode.STEER -> onSteer()
        MessageDeliveryMode.NORMAL -> onSend()
    }
}

private fun dispatchAttachmentSourcePick(
    source: ComposerAttachmentSource,
    onPickCamera: () -> Unit,
    onPickGallery: () -> Unit,
    onPickDocument: () -> Unit,
) {
    when (source) {
        ComposerAttachmentSource.CAMERA -> onPickCamera()
        ComposerAttachmentSource.GALLERY -> onPickGallery()
        ComposerAttachmentSource.DOCUMENT -> onPickDocument()
    }
}

@Composable
private fun composerBarAppearance(applyImePadding: Boolean): UnifiedComposerAppearance = UnifiedComposerAppearance(
    applyWindowInsets = true,
    applyImePadding = applyImePadding,
    showFocusBorder = true,
    showGenerationStatus = true,
    keepAttachDuringRecording = true,
    useSharedBounds = true,
    attachContentDescription = stringResource(UiR.string.conv_composer_cd_add_attachment),
    sendContentDescription = stringResource(UiR.string.conv_action_send),
    stopContentDescription = stringResource(UiR.string.conv_action_stop_generating),
    stoppingContentDescription = stringResource(UiR.string.conv_composer_action_wait_cancel),
    voiceContentDescription = stringResource(UiR.string.conv_composer_cd_voice_input),
)

@Composable
private fun ComposerBarTopSlot(
    pendingDeliveries: List<PendingDelivery>,
    onRetryPendingDelivery: () -> Unit,
    attachments: List<AttachmentDraft>,
    onRemoveAttachment: (String) -> Unit,
    onRetryAttachment: (String) -> Unit,
    showBusyDeliveryChoice: Boolean,
    deliveryMode: MessageDeliveryMode,
    onSelectDeliveryMode: (MessageDeliveryMode) -> Unit,
    canSteer: Boolean,
    steerBlockedByAttachments: Boolean,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    PendingDeliveryStrip(deliveries = pendingDeliveries, onRetry = onRetryPendingDelivery)
    AnimatedVisibility(
        visible = attachments.isNotEmpty(),
        enter = fadeIn(MotionSpecs.fade(reduced)) + expandVertically(animationSpec = MotionSpecs.morph(reduced)),
        exit = fadeOut(MotionSpecs.fade(reduced)) + shrinkVertically(animationSpec = MotionSpecs.morph(reduced)),
    ) {
        AttachmentDraftStrip(
            attachments = attachments,
            onRemove = onRemoveAttachment,
            onRetry = onRetryAttachment,
            modifier = Modifier.padding(bottom = Dimensions.SpaceSmall),
        )
    }
    if (showBusyDeliveryChoice) {
        BusyDeliveryChoice(
            selectedMode = deliveryMode,
            onSelect = onSelectDeliveryMode,
            canSteer = canSteer,
            steerBlockedByAttachments = steerBlockedByAttachments,
        )
    }
}

/** 生成状态行：文案来自真实 [GenerationState]，颜色只是第二通道。 */
@Composable
private fun ComposerGenerationStatus(
    label: String,
    generation: GenerationState,
) {
    val waiting = generation == GenerationState.QUEUED ||
        generation == GenerationState.CANCEL_REQUESTED ||
        generation == GenerationState.OUTCOME_UNKNOWN
    val color = when {
        waiting -> LocalAppStateColors.current.warning
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val icon = when {
        waiting -> Icons.Default.HourglassTop
        else -> Icons.Default.Info
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = Dimensions.SpaceSmall,
                end = Dimensions.SpaceSmall,
                top = Dimensions.SpaceTiny,
            )
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = color,
        )
    }
}

@Composable
private fun AttachmentDraftStrip(
    attachments: List<AttachmentDraft>,
    onRemove: (String) -> Unit,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        items(attachments, key = { it.id.value }) { draft ->
            AttachmentDraftChip(
                draft,
                onRemove = { onRemove(draft.id.value) },
                onRetry = { onRetry(draft.id.value) },
            )
        }
    }
}

/**
 * 附件草稿卡片。
 *
 * 状态必须双通道呈现（规格 §4.1）：文字永远来自真实 [AttachmentState]，
 * 颜色只负责第二层区分。等待/结果未知走 `warning` 语义色，失败走 `error`，
 * 「上传中 / 等待合并」绝不画成「已完成」的样子。
 */
@Composable
fun AttachmentDraftChip(
    draft: AttachmentDraft,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    removeEnabled: Boolean = true,
) {
    AttachmentDraftCard(draft, onRemove, onRetry, modifier, removeEnabled)
}

fun attachmentStateLabel(state: AttachmentState): String = when (state) {
    AttachmentState.LOCAL_PREPARING -> "正在准备文件…"
    AttachmentState.CREATE_PENDING -> "正在准备上传…"
    AttachmentState.UPLOADING -> "正在上传"
    AttachmentState.VERIFYING -> "正在确认上传…"
    AttachmentState.VERIFIED -> "已就绪，可发送"
    AttachmentState.RETRYABLE_FAILURE -> "上传失败，可重试"
    AttachmentState.TERMINAL_FAILURE -> "无法上传，请移除后重新选择"
    AttachmentState.OUTCOME_UNKNOWN -> "上传结果未确认，请核实"
    AttachmentState.CANCELLED -> "已取消上传"
}

fun Context.generationLabel(state: GenerationState): String? = when (state) {
    GenerationState.IDLE, GenerationState.COMPLETED, GenerationState.FAILED -> null
    GenerationState.QUEUED -> getString(UiR.string.conv_composer_generation_queued)
    GenerationState.RUNNING -> getString(UiR.string.conv_composer_generation_running)
    GenerationState.CANCEL_REQUESTED -> getString(UiR.string.conv_composer_generation_cancel_requested)
    GenerationState.CANCELLED -> getString(UiR.string.conv_composer_generation_cancelled)
    GenerationState.UNSUPPORTED -> getString(UiR.string.conv_composer_generation_stop_unsupported)
    GenerationState.OUTCOME_UNKNOWN -> null
}

fun formatAttachmentSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> java.lang.String.format(java.util.Locale.getDefault(), "%.1f MB", bytes.toDouble() / (1024 * 1024))
}

@Composable
fun PendingDeliveryStrip(
    deliveries: List<PendingDelivery>,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    DeliveryRows(deliveries, { onRetry() }, modifier)
}

@Composable
internal fun DeliveryRows(
    deliveries: List<PendingDelivery>,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
    canRetry: Boolean = true,
) {
    if (deliveries.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        deliveries.forEach { delivery ->
            PendingDeliveryItemRow(delivery, canRetry) { onRetry(delivery.clientMessageId.value) }
        }
    }
}

@Composable
private fun PendingDeliveryItemRow(delivery: PendingDelivery, canRetry: Boolean, onRetry: () -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceTiny),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Default.Schedule,
                contentDescription = null,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = delivery.text.ifBlank {
                        stringResource(UiR.string.conv_composer_delivery_attachments, delivery.attachmentCount)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(text = pendingDeliveryStateLabel(delivery), style = MaterialTheme.typography.labelSmall)
                if (delivery.state == PendingDeliveryState.OUTCOME_UNKNOWN) {
                    delivery.failure?.let { failure ->
                        ConversationFailureRow(key = "pending:${delivery.clientMessageId.value}", failure = failure)
                    }
                }
            }
            if (delivery.state == PendingDeliveryState.FAILED) {
                TextButton(onClick = onRetry, enabled = canRetry) {
                    Text(stringResource(UiR.string.conv_composer_delivery_retry))
                }
            }
        }
    }
}

@Composable
private fun pendingDeliveryStateLabel(delivery: PendingDelivery): String = when (delivery.state) {
    PendingDeliveryState.QUEUED -> stringResource(UiR.string.conv_composer_delivery_queued)
    PendingDeliveryState.SENDING -> stringResource(UiR.string.conv_composer_delivery_sending)
    PendingDeliveryState.FAILED -> if (delivery.failure?.origin == ConversationFailureOrigin.LOCAL_TRANSPORT) {
        stringResource(UiR.string.conv_failure_local_transport)
    } else {
        stringResource(UiR.string.conv_composer_delivery_failed)
    }
    PendingDeliveryState.OUTCOME_UNKNOWN -> stringResource(UiR.string.conv_composer_delivery_unknown)
}
