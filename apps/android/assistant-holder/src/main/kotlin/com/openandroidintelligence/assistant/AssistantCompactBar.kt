package com.openandroidintelligence.assistant

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CropFree
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.composer.ComposerCircleIconAction
import com.openandroidintelligence.conversation.composer.UnifiedComposer
import com.openandroidintelligence.conversation.composer.UnifiedComposerAppearance
import com.openandroidintelligence.conversation.composer.UnifiedComposerCallbacks
import com.openandroidintelligence.conversation.composer.UnifiedComposerState
import com.openandroidintelligence.conversation.model.GenerationState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.ActiveVoiceRecording
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.resources.R as UiR

/**
 * 底部悬浮输入栏：直接复用 [UnifiedComposer]，保持与主聊天一致的 20dp 圆角与一体化输入体验，
 * 同时保留数字助手独有的弹簧进场动效（[animateEntrance]）、无内嵌 window insets（由外层浮层统一管理）、
 * 无排队/引导（生成中保持停止态）、窗内附件弹层触发（`AssistantAttachmentKind.SHEET`）与
 * ASSIST 兜底页专属的屏幕圈选入口（[onStartScreenSelection]）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AssistantCompactBar(
    editor: TextFieldState,
    onDraftChange: (String) -> Unit,
    isGenerating: Boolean,
    isStopping: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onStartRecording: () -> Unit,
    /**
     * 屏幕圈选入口：**只有 ASSIST 兜底页**传入（它没有系统截图，点它给出说明）。
     *
     * 系统助理会话传 null：唤起后直接在定格截图上画圈，输入栏里不该有第二个入口。
     */
    onStartScreenSelection: (() -> Unit)? = null,
    /** 点击「＋」通知宿主展开同窗口附件弹层（`ComposerAttachmentOverlay`）。 */
    onAddAttachment: (AssistantAttachmentKind) -> Unit = {},
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    hasUnknownOutcome: Boolean = false,
    attachments: List<AssistantCompactAttachment> = emptyList(),
    onRemoveAttachment: (String) -> Unit = {},
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    /** 是否播放首次组合的弹簧进场动画。 */
    animateEntrance: Boolean = true,
    /** 输入栏容器形状；null 时默认使用统一 20dp 圆角，展开会话传入 [InputBarShape] 与消息框无缝衔接。 */
    cardShape: Shape? = null,
) {
    val reduceMotion = LocalMotionPolicy.current.reduceMotion
    val hasPendingInput = editor.text.isNotBlank() || attachments.isNotEmpty()
    val sendEnabled = enabled && hasPendingInput && !isGenerating && !hasUnknownOutcome
    val generation = when {
        isStopping -> GenerationState.CANCEL_REQUESTED
        isGenerating -> GenerationState.RUNNING
        else -> GenerationState.IDLE
    }

    val density = LocalDensity.current
    val entranceRisePx = with(density) { CompactEntranceOvershoot.toPx() }
    val entrance = remember {
        Animatable(if (animateEntrance && !reduceMotion) 0f else 1f)
    }
    var measuredHeightPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(entrance, animateEntrance, reduceMotion) {
        if (!animateEntrance || reduceMotion) {
            entrance.snapTo(1f)
            return@LaunchedEffect
        }
        withFrameNanos { }
        entrance.animateTo(1f, MotionSpecs.entrance(reduced = reduceMotion))
    }

    val placeholder = stringResource(
        if (enabled) UiR.string.assistant_compact_input_placeholder else UiR.string.assistant_compact_input_unavailable,
    )
    val screenCropDesc = stringResource(UiR.string.assistant_compact_action_screen_crop)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { measuredHeightPx = it.height }
            .graphicsLayer {
                translationY = (1f - entrance.value) * (measuredHeightPx + entranceRisePx)
                val scale = CompactEntranceStartScale +
                    (1f - CompactEntranceStartScale) * entrance.value
                scaleX = scale
                scaleY = scale
                alpha = entrance.value.coerceIn(0f, 1f)
            },
    ) {
        UnifiedComposer(
            state = UnifiedComposerState(
                draft = editor.text.toString(),
                externalEditor = editor,
                placeholder = placeholder,
                inputContentDescription = stringResource(UiR.string.assistant_compact_input_desc),
                expandedStateDescription = stringResource(UiR.string.assistant_compact_bar_expanded_desc),
                enabled = enabled,
                maxLines = CompactMaxInputLines,
                hasAttachments = attachments.isNotEmpty(),
                hasPendingAttachments = attachments.isNotEmpty(),
                generation = generation,
                canSend = sendEnabled,
                voiceEnabled = enabled,
                supportsBusyDelivery = false,
                recording = recording,
            ),
            callbacks = UnifiedComposerCallbacks(
                onDraftChange = onDraftChange,
                onSend = onSend,
                onStop = onStop,
                onAttachClick = { onAddAttachment(AssistantAttachmentKind.SHEET) },
                onVoiceClick = onStartRecording,
                onCancelRecording = onCancelRecording,
                onFinishRecording = onFinishRecording,
            ),
            appearance = UnifiedComposerAppearance(
                containerShape = cardShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                borderStroke = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
                applyWindowInsets = false,
                applyImePadding = false,
                showFocusBorder = false,
                showGenerationStatus = false,
                keepAttachDuringRecording = false,
                useSharedBounds = false,
                inputTestTag = AssistantCompactBarTags.INPUT,
                recordingTestTag = AssistantCompactBarTags.RECORDING,
                attachContentDescription = stringResource(UiR.string.assistant_compact_action_add_attachment),
                sendContentDescription = stringResource(UiR.string.assistant_compact_action_send),
                stopContentDescription = stringResource(UiR.string.assistant_compact_action_stop),
                stoppingContentDescription = stringResource(UiR.string.assistant_compact_action_stopping),
                voiceContentDescription = stringResource(UiR.string.assistant_compact_action_voice_input),
                sendIcon = Icons.AutoMirrored.Outlined.Send,
                stopIcon = Icons.Outlined.Stop,
                voiceIcon = Icons.Outlined.Mic,
            ),
            topSlot = {
                AnimatedVisibility(
                    visible = attachments.isNotEmpty(),
                    enter = fadeIn(MotionSpecs.fade(reduceMotion)) +
                        expandVertically(animationSpec = MotionSpecs.morph(reduceMotion)),
                    exit = fadeOut(MotionSpecs.fade(reduceMotion)) +
                        shrinkVertically(animationSpec = MotionSpecs.morph(reduceMotion)),
                ) {
                    CompactAttachmentStrip(
                        attachments = attachments,
                        onRemove = onRemoveAttachment,
                        modifier = Modifier.padding(bottom = Dimensions.SpaceSmall),
                    )
                }
            },
            extraLeadingActions = if (onStartScreenSelection != null) {
                {
                    ComposerCircleIconAction(
                        icon = Icons.Outlined.CropFree,
                        contentDescription = screenCropDesc,
                        enabled = enabled,
                        onClick = onStartScreenSelection,
                    )
                }
            } else {
                null
            },
        )
    }
}

/** Compose 测试钩子：按稳定标签断言，而不是只按文案断言。 */
internal object AssistantCompactBarTags {
    const val INPUT = "assistant_compact_input"
    const val HANDLE = "assistant_compact_handle"
    const val RECORDING = "assistant_compact_recording"
    const val ATTACHMENTS = "assistant_compact_attachments"
    const val ATTACH_MEDIA = "assistant_compact_attach_media"
    const val ATTACH_DOCUMENT = "assistant_compact_attach_document"
    fun attachment(id: String): String = "assistant_compact_attachment_$id"
}

/**
 * 已加入当前草稿的附件；不携带字节或 provider 位置，仅用于展示。
 *
 * [thumbnail] 只在宿主已经解出本地缩略图时提供；没有缩略图时显示按媒体类型区分的图标，
 * 而不是画一个假的图片占位。
 */
@Immutable
internal data class AssistantCompactAttachment(
    val id: String,
    val filename: String,
    val mediaType: String,
    val thumbnail: ImageBitmap? = null,
)

/** 附件缩略条：图片、语音与普通文件共用同一行，横向滑动查看。 */
@Composable
private fun CompactAttachmentStrip(
    attachments: List<AssistantCompactAttachment>,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .testTag(AssistantCompactBarTags.ATTACHMENTS),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceTiny),
    ) {
        items(attachments, key = { it.id }) { attachment ->
            CompactAttachmentTile(attachment = attachment, onRemove = onRemove)
        }
    }
}

@Composable
private fun CompactAttachmentTile(
    attachment: AssistantCompactAttachment,
    onRemove: (String) -> Unit,
) {
    val attachmentDescription = stringResource(UiR.string.assistant_compact_attachment_desc, attachment.filename)
    Surface(
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .testTag(AssistantCompactBarTags.attachment(attachment.id))
            .semantics { contentDescription = attachmentDescription },
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = Dimensions.MinimumTouchTarget)
                .padding(start = Dimensions.SpaceCompact),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            val thumbnail = attachment.thumbnail
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(CompactAttachmentThumbnail)
                        .clip(RoundedCornerShape(AppRadius.Small)),
                )
            } else {
                Icon(
                    imageVector = compactAttachmentIcon(attachment.mediaType),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
            Text(
                text = attachment.filename,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = CompactAttachmentNameWidth),
            )
            IconButton(
                onClick = { onRemove(attachment.id) },
                modifier = Modifier.size(Dimensions.MinimumTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(UiR.string.assistant_compact_attachment_remove_desc, attachment.filename),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            }
        }
    }
}

private fun compactAttachmentIcon(mediaType: String): ImageVector = when {
    mediaType.startsWith("audio/") -> Icons.Outlined.GraphicEq
    mediaType.startsWith("image/") -> Icons.Outlined.Image
    else -> Icons.AutoMirrored.Filled.InsertDriveFile
}

/** 输入框最多显示的行数；超过后改为内部滚动，输入栏不再增高。 */
private const val CompactMaxInputLines = 6

/** 进场起点：整条输入栏位于自身高度 + 32dp 的屏幕底部之下。 */
private val CompactEntranceOvershoot = 32.dp

/** 进场起点缩放：0.86 → 1.0 的「弹出」感。 */
private const val CompactEntranceStartScale = 0.86f

/** 附件文件名最大宽度，避免长文件名把移除按钮挤出屏幕。 */
private val CompactAttachmentNameWidth = 120.dp

/** 附件缩略图边长。 */
private val CompactAttachmentThumbnail = 32.dp
