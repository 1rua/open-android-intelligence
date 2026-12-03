package com.openandroidintelligence.conversation.workbench

import android.net.Uri
import android.os.Bundle
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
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
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.conversation.voice.VoiceRecordingRow
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** Keep the IME's URI permission token alive until the host has staged the selected images. */
data class PastedImageContent(val uris: List<Uri>, val permissionOwner: Bundle? = null)

/**
 * 主聊天与悬浮气泡窗口的底部输入栏薄封装，直接委托给 [UnifiedComposer]：
 * 1. 单行紧凑态与展开多行一体态共享统一 `20.dp` 容器；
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
    inFlightAttachmentIds: Set<String> = emptySet(),
    onPasteImages: ((PastedImageContent) -> Unit)? = null,
    /** Controller and conversation identity; a change discards selection, IME composition and undo. */
    editorKey: Any? = null,
    /** Submission callbacks: selecting a mode does not invoke either one. */
    onQueue: () -> Unit = onSend,
    onSteer: () -> Unit = onSend,
    pendingDeliveries: List<PendingDelivery> = emptyList(),
    onRetryPendingDelivery: () -> Unit = {},
    draftEpoch: Long = 0L,
    onDraftEdit: ((String, Long) -> Unit)? = null,
    onSubmitDraft: ((String, Long, MessageDeliveryMode) -> Long?)? = null,
    modelSelector: ComposerModelSelectorState? = null,
) {
    val running = generation == GenerationState.RUNNING || generation == GenerationState.QUEUED
    val hasPendingAttachments = attachments.any { it.id.value !in inFlightAttachmentIds }
    val showBusyDeliveryChoice = running && (draft.isNotBlank() || hasPendingAttachments)
    var deliveryMode by remember(editorKey, running) { mutableStateOf(MessageDeliveryMode.STEER) }
    var showAttachmentsSheet by remember { mutableStateOf(false) }

    UnifiedComposer(
        state = UnifiedComposerState(
            draft = draft,
            draftEpoch = draftEpoch,
            editorKey = editorKey,
            placeholder = stringResource(UiR.string.conv_composer_hint),
            enabled = true,
            maxLines = 4,
            hasAttachments = attachments.isNotEmpty(),
            hasPendingAttachments = hasPendingAttachments,
            generation = generation,
            canSend = canSend,
            voiceEnabled = voiceInputEnabled,
            supportsBusyDelivery = true,
            showBusyDeliveryChoice = showBusyDeliveryChoice,
            recording = recording,
            modelSelector = modelSelector,
        ),
        callbacks = buildComposerBarCallbacks(
            onDraftChange, onDraftEdit, onSubmitDraft, showBusyDeliveryChoice, deliveryMode,
            onSend, onQueue, onSteer, onStop, { showAttachmentsSheet = true }, onVoiceInput,
            onCancelRecording, onFinishRecording, onPasteImages,
        ),
        appearance = composerBarAppearance(applyImePadding),
        modifier = modifier,
        topSlot = {
            ComposerBarTopSlot(
                pendingDeliveries, onRetryPendingDelivery, attachments, inFlightAttachmentIds,
                onRemoveAttachment, onRetryAttachment, showBusyDeliveryChoice, deliveryMode,
                onSelectDeliveryMode = { deliveryMode = it },
            )
        },
        bottomSlot = {
            generationLabel(generation)?.let { label -> ComposerGenerationStatus(label = label, generation = generation) }
        },
    )

    if (showAttachmentsSheet) {
        ComposerAttachmentSheet(
            onDismiss = { showAttachmentsSheet = false },
            onPick = { source -> dispatchAttachmentSourcePick(source, onPickCamera, onPickGallery, onPickDocument) },
        )
    }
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
    inFlightAttachmentIds: Set<String>,
    onRemoveAttachment: (String) -> Unit,
    onRetryAttachment: (String) -> Unit,
    showBusyDeliveryChoice: Boolean,
    deliveryMode: MessageDeliveryMode,
    onSelectDeliveryMode: (MessageDeliveryMode) -> Unit,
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
            inFlightAttachmentIds = inFlightAttachmentIds,
            onRemove = onRemoveAttachment,
            onRetry = onRetryAttachment,
            modifier = Modifier.padding(bottom = Dimensions.SpaceSmall),
        )
    }
    if (showBusyDeliveryChoice) {
        BusyDeliveryChoice(selectedMode = deliveryMode, onSelect = onSelectDeliveryMode)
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
    inFlightAttachmentIds: Set<String>,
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
                removeEnabled = draft.id.value !in inFlightAttachmentIds,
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
    val reduced = LocalMotionPolicy.current.isReduced
    val style = rememberAttachmentChipStyle(draft.state)
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = style.container,
        contentColor = style.content,
        modifier = modifier.animateContentSize(MotionSpecs.morph(reduced)),
    ) {
        AttachmentDraftChipRow(draft, style, onRemove, onRetry, removeEnabled)
    }
}

private data class AttachmentChipStyle(
    val container: androidx.compose.ui.graphics.Color,
    val content: androidx.compose.ui.graphics.Color,
    val stateTint: androidx.compose.ui.graphics.Color,
    val working: Boolean,
    val canRetry: Boolean,
    val unknown: Boolean,
)

@Composable
private fun rememberAttachmentChipStyle(state: AttachmentState): AttachmentChipStyle {
    val failed = state == AttachmentState.RETRYABLE_FAILURE || state == AttachmentState.TERMINAL_FAILURE
    val unknown = state == AttachmentState.OUTCOME_UNKNOWN
    val working = isAttachmentStateWorking(state)
    val (container, content, stateTint) = attachmentChipColors(state, failed, unknown)
    return AttachmentChipStyle(
        container = container,
        content = content,
        stateTint = stateTint,
        working = working,
        canRetry = state == AttachmentState.RETRYABLE_FAILURE || unknown,
        unknown = unknown,
    )
}

private fun isAttachmentStateWorking(state: AttachmentState): Boolean =
    state == AttachmentState.LOCAL_PREPARING ||
        state == AttachmentState.CREATE_PENDING ||
        state == AttachmentState.UPLOADING ||
        state == AttachmentState.VERIFYING

@Composable
private fun attachmentChipColors(
    state: AttachmentState,
    failed: Boolean,
    unknown: Boolean,
): Triple<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> {
    val stateColors = LocalAppStateColors.current
    val container = when {
        failed -> MaterialTheme.colorScheme.errorContainer
        unknown -> stateColors.warningContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val content = when {
        failed -> MaterialTheme.colorScheme.onErrorContainer
        unknown -> stateColors.onWarningContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    return Triple(container, content, attachmentChipStateTint(state, failed, unknown))
}

@Composable
private fun attachmentChipStateTint(
    state: AttachmentState,
    failed: Boolean,
    unknown: Boolean,
): androidx.compose.ui.graphics.Color {
    val stateColors = LocalAppStateColors.current
    return when {
        failed -> MaterialTheme.colorScheme.error
        unknown -> stateColors.warning
        state == AttachmentState.VERIFIED -> stateColors.success
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
private fun AttachmentDraftChipRow(
    draft: AttachmentDraft,
    style: AttachmentChipStyle,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    removeEnabled: Boolean,
) {
    Row(
        modifier = Modifier.padding(
            start = Dimensions.SpaceCompact,
            end = Dimensions.SpaceTiny,
            top = Dimensions.SpaceTiny,
            bottom = Dimensions.SpaceTiny,
        ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(
            imageVector = if (draft.mediaType.startsWith("image/")) Icons.Default.Image else Icons.AutoMirrored.Filled.InsertDriveFile,
            contentDescription = null,
            tint = style.stateTint,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        AttachmentDraftChipLabels(draft, style.content)
        AttachmentDraftChipStatus(draft.state, style)
        AttachmentDraftChipActions(style, removeEnabled, onRetry, onRemove)
    }
}

@Composable
private fun AttachmentDraftChipLabels(draft: AttachmentDraft, content: androidx.compose.ui.graphics.Color) {
    Column(modifier = Modifier.widthIn(max = AttachmentNameWidth)) {
        Text(
            text = draft.filename,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = attachmentProgressLabel(draft),
            style = MaterialTheme.typography.labelSmall,
            color = content.copy(alpha = 0.8f),
        )
        draft.errorMessage?.let { code ->
            Text(
                text = attachmentErrorLabel(code),
                style = MaterialTheme.typography.labelSmall,
                color = content.copy(alpha = 0.9f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AttachmentDraftChipStatus(state: AttachmentState, style: AttachmentChipStyle) {
    if (style.working) {
        CircularProgressIndicator(
            modifier = Modifier.size(AttachmentProgressSize),
            strokeWidth = 2.dp,
            color = style.stateTint,
        )
    } else {
        Icon(
            imageVector = attachmentStatusIcon(state),
            contentDescription = null,
            tint = style.stateTint,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
    }
}

@Composable
private fun AttachmentDraftChipActions(
    style: AttachmentChipStyle,
    removeEnabled: Boolean,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
) {
    if (style.canRetry) {
        IconButton(onClick = onRetry) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = stringResource(
                    if (style.unknown) UiR.string.conv_composer_cd_verify_upload else UiR.string.conv_composer_cd_retry_upload,
                ),
                tint = style.stateTint,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        }
    }
    IconButton(onClick = onRemove, enabled = removeEnabled) {
        Icon(
            imageVector = Icons.Default.Close,
            contentDescription = stringResource(UiR.string.conv_composer_cd_remove_attachment),
            tint = style.content.copy(alpha = if (removeEnabled) 0.8f else 0.38f),
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
    }
}

private fun attachmentStatusIcon(state: AttachmentState): ImageVector = when (state) {
    AttachmentState.VERIFIED -> Icons.Default.CheckCircle
    AttachmentState.RETRYABLE_FAILURE,
    AttachmentState.TERMINAL_FAILURE,
    -> Icons.Default.ErrorOutline
    AttachmentState.OUTCOME_UNKNOWN -> Icons.AutoMirrored.Filled.HelpOutline
    AttachmentState.CANCELLED -> Icons.Default.Cancel
    AttachmentState.LOCAL_PREPARING,
    AttachmentState.CREATE_PENDING,
    AttachmentState.UPLOADING,
    AttachmentState.VERIFYING,
    -> Icons.Default.Schedule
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

private fun attachmentProgressLabel(draft: AttachmentDraft): String {
    val totalBytes = draft.totalBytes
    return when {
        draft.state == AttachmentState.LOCAL_PREPARING && draft.transferredBytes > 0L ->
            "正在准备文件 · 已读 ${formatAttachmentSize(draft.transferredBytes)}"
        draft.state == AttachmentState.UPLOADING && totalBytes != null ->
            "正在上传 · ${formatAttachmentSize(draft.transferredBytes)} / ${formatAttachmentSize(totalBytes)}"
        else -> attachmentStateLabel(draft.state)
    }
}

private fun attachmentErrorLabel(code: String): String = when {
    code.contains("ATTACHMENT_STORAGE_UNAVAILABLE") -> "本机存储空间不足或暂存不可用"
    code.contains("ATTACHMENT_READ_FAILED") -> "无法读取所选文件"
    code.contains("ATTACHMENT_DIGEST_MISMATCH") || code.contains("DIGEST_MISMATCH") -> "附件完整性校验失败"
    else -> "错误代码：${code.take(80)}"
}

fun generationLabel(state: GenerationState): String? = when (state) {
    GenerationState.IDLE, GenerationState.COMPLETED, GenerationState.FAILED -> null
    GenerationState.QUEUED -> "消息已接收，等待回复"
    GenerationState.RUNNING -> "正在接收回复"
    GenerationState.CANCEL_REQUESTED -> "正在请求停止，等待 Gateway 确认"
    GenerationState.CANCELLED -> "本次生成已停止"
    GenerationState.UNSUPPORTED -> "当前 Gateway 不支持停止生成"
    GenerationState.OUTCOME_UNKNOWN -> null
}

fun formatAttachmentSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> java.lang.String.format(java.util.Locale.getDefault(), "%.1f MB", bytes.toDouble() / (1024 * 1024))
}

@Composable
private fun BusyDeliveryChoice(
    selectedMode: MessageDeliveryMode,
    onSelect: (MessageDeliveryMode) -> Unit,
) {
    val queueCd = stringResource(UiR.string.conv_composer_queue_cd)
    val steerCd = stringResource(UiR.string.conv_composer_steer_cd)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = selectedMode == MessageDeliveryMode.QUEUE,
                onClick = { onSelect(MessageDeliveryMode.QUEUE) },
                modifier = Modifier.weight(1f).semantics { contentDescription = queueCd },
                label = { Text(stringResource(UiR.string.conv_composer_queue_label)) },
                leadingIcon = {
                    Icon(
                        if (selectedMode == MessageDeliveryMode.QUEUE) Icons.Default.Check else Icons.Default.Schedule,
                        contentDescription = null,
                        modifier = Modifier.size(Dimensions.SmallIcon),
                    )
                },
            )
            FilterChip(
                selected = selectedMode == MessageDeliveryMode.STEER,
                onClick = { onSelect(MessageDeliveryMode.STEER) },
                modifier = Modifier.weight(1f).semantics { contentDescription = steerCd },
                label = { Text(stringResource(UiR.string.conv_composer_steer_label)) },
                leadingIcon = {
                    Icon(
                        if (selectedMode == MessageDeliveryMode.STEER) Icons.Default.Check else Icons.Default.Send,
                        contentDescription = null,
                        modifier = Modifier.size(Dimensions.SmallIcon),
                    )
                },
            )
        }
        Text(
            text = stringResource(UiR.string.conv_composer_mode_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun PendingDeliveryStrip(
    deliveries: List<PendingDelivery>,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (deliveries.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceTiny),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        deliveries.forEach { delivery ->
            PendingDeliveryItemRow(delivery = delivery, onRetry = onRetry)
        }
    }
}

@Composable
private fun PendingDeliveryItemRow(delivery: PendingDelivery, onRetry: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(AppRadius.Small),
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
                TextButton(onClick = onRetry) { Text(stringResource(UiR.string.conv_composer_delivery_retry)) }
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

/** 附件卡片文件名区域的最大宽度，避免长文件名把操作按钮挤出屏幕。 */
private val AttachmentNameWidth = 150.dp

/** 附件卡片上传中的不定进度直径。 */
private val AttachmentProgressSize = 14.dp
