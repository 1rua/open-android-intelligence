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
import androidx.compose.material3.IconButtonDefaults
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
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.unit.Dp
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
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 底部悬浮输入栏：复用 [UnifiedComposer] 并保留助手弹簧进场与屏幕圈选入口。 */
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
    onStartScreenSelection: (() -> Unit)? = null,
    onAddAttachment: (AssistantAttachmentKind) -> Unit = {},
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    hasUnknownOutcome: Boolean = false,
    attachments: List<AssistantCompactAttachment> = emptyList(),
    onRemoveAttachment: (String) -> Unit = {},
    recording: ActiveVoiceRecording? = null,
    onCancelRecording: () -> Unit = {},
    onFinishRecording: () -> Unit = {},
    animateEntrance: Boolean = true,
    cardShape: Shape? = null,
    embedAttachmentsInCard: Boolean = false,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val entranceProgress = rememberCompactBarEntrance(animateEntrance, reduceMotion)
    val entranceRisePx = with(LocalDensity.current) { CompactEntranceOvershoot.toPx() }
    var measuredHeightPx by remember { mutableIntStateOf(0) }
    val screenCropDesc = stringResource(UiR.string.assistant_compact_action_screen_crop)
    val composerState = buildAssistantComposerState(editor, enabled, isGenerating, isStopping, hasUnknownOutcome, attachments, recording)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { measuredHeightPx = it.height }
            .graphicsLayer {
                translationY = (1f - entranceProgress) * (measuredHeightPx + entranceRisePx)
                val scale = CompactEntranceStartScale + (1f - CompactEntranceStartScale) * entranceProgress
                scaleX = scale
                scaleY = scale
                alpha = entranceProgress.coerceIn(0f, 1f)
            },
    ) {
        val stripSlot: @Composable () -> Unit = {
            CompactAttachmentStripSlot(attachments, reduceMotion, onRemoveAttachment, embedAttachmentsInCard)
        }
        UnifiedComposer(
            state = composerState,
            callbacks = UnifiedComposerCallbacks(
                onDraftChange = onDraftChange,
                onSend = onSend,
                onStop = onStop,
                onAttachClick = { onAddAttachment(AssistantAttachmentKind.SHEET) },
                onVoiceClick = onStartRecording,
                onCancelRecording = onCancelRecording,
                onFinishRecording = onFinishRecording,
            ),
            appearance = rememberAssistantComposerAppearance(cardShape),
            topSlot = if (embedAttachmentsInCard) null else stripSlot,
            cardTopSlot = if (embedAttachmentsInCard) stripSlot else null,
            extraLeadingActions = onStartScreenSelection?.let { startCrop ->
                { ComposerCircleIconAction(Icons.Outlined.CropFree, screenCropDesc, startCrop, enabled = enabled) }
            },
        )
    }
}

@Composable
private fun rememberCompactBarEntrance(
    animateEntrance: Boolean,
    reduceMotion: Boolean,
): Float {
    val entrance = remember { Animatable(if (animateEntrance && !reduceMotion) 0f else 1f) }
    LaunchedEffect(entrance, animateEntrance, reduceMotion) {
        if (!animateEntrance || reduceMotion) {
            entrance.snapTo(1f)
            return@LaunchedEffect
        }
        withFrameNanos { }
        entrance.animateTo(1f, MotionSpecs.entrance(reduced = false))
    }
    return entrance.value
}

@Composable
private fun buildAssistantComposerState(
    editor: TextFieldState,
    enabled: Boolean,
    isGenerating: Boolean,
    isStopping: Boolean,
    hasUnknownOutcome: Boolean,
    attachments: List<AssistantCompactAttachment>,
    recording: ActiveVoiceRecording?,
): UnifiedComposerState {
    val hasPendingInput = editor.text.isNotBlank() || attachments.isNotEmpty()
    val generation = when {
        isStopping -> GenerationState.CANCEL_REQUESTED
        isGenerating -> GenerationState.RUNNING
        else -> GenerationState.IDLE
    }
    return UnifiedComposerState(
        draft = editor.text.toString(),
        externalEditor = editor,
        placeholder = stringResource(
            if (enabled) UiR.string.assistant_compact_input_placeholder else UiR.string.assistant_compact_input_unavailable,
        ),
        inputContentDescription = stringResource(UiR.string.assistant_compact_input_desc),
        expandedStateDescription = stringResource(UiR.string.assistant_compact_bar_expanded_desc),
        enabled = enabled,
        maxLines = CompactMaxInputLines,
        hasAttachments = attachments.isNotEmpty(),
        hasPendingAttachments = attachments.isNotEmpty(),
        generation = generation,
        canSend = enabled && hasPendingInput && !isGenerating && !hasUnknownOutcome,
        voiceEnabled = enabled,
        supportsBusyDelivery = false,
        recording = recording,
    )
}

@Composable
private fun rememberAssistantComposerAppearance(cardShape: Shape?): UnifiedComposerAppearance =
    UnifiedComposerAppearance(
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
    )

private data class AttachmentStripStyle(
    val stripModifier: Modifier,
    val horizontalPadding: Dp,
    val tileColor: Color,
    val animateHeight: Boolean,
)

@Composable
private fun rememberAttachmentStripStyle(embeddedInCard: Boolean): AttachmentStripStyle = if (embeddedInCard) {
    // 展开态内嵌在输入栏卡片内：顶部避开分隔边框，高度过渡交给外层卡片 animateContentSize 统一驱动，避免双层动画叠加。
    AttachmentStripStyle(
        stripModifier = Modifier.padding(top = Dimensions.SpaceSmall),
        horizontalPadding = Dimensions.SpaceSmall,
        tileColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        animateHeight = false,
    )
} else {
    AttachmentStripStyle(
        stripModifier = Modifier.padding(bottom = Dimensions.SpaceSmall),
        horizontalPadding = Dimensions.SpaceTiny,
        tileColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        animateHeight = true,
    )
}

@Composable
private fun CompactAttachmentStripSlot(
    attachments: List<AssistantCompactAttachment>,
    reduceMotion: Boolean,
    onRemoveAttachment: (String) -> Unit,
    embeddedInCard: Boolean = false,
) {
    val style = rememberAttachmentStripStyle(embeddedInCard)
    val enter = if (style.animateHeight) {
        fadeIn(MotionSpecs.fade(reduceMotion)) + expandVertically(animationSpec = MotionSpecs.morph(reduceMotion))
    } else {
        fadeIn(MotionSpecs.fade(reduceMotion))
    }
    val exit = if (style.animateHeight) {
        fadeOut(MotionSpecs.fade(reduceMotion)) + shrinkVertically(animationSpec = MotionSpecs.morph(reduceMotion))
    } else {
        fadeOut(MotionSpecs.fade(reduceMotion))
    }
    AnimatedVisibility(visible = attachments.isNotEmpty(), enter = enter, exit = exit) {
        CompactAttachmentStrip(
            attachments = attachments,
            onRemove = onRemoveAttachment,
            style = style,
            modifier = style.stripModifier,
        )
    }
}

/** Compose 测试钩子：按稳定标签断言输入栏与附件条。 */
internal object AssistantCompactBarTags {
    const val INPUT = "assistant_compact_input"
    const val HANDLE = "assistant_compact_handle"
    const val RECORDING = "assistant_compact_recording"
    const val ATTACHMENTS = "assistant_compact_attachments"
    const val ATTACH_MEDIA = "assistant_compact_attach_media"
    const val ATTACH_DOCUMENT = "assistant_compact_attach_document"
    fun attachment(id: String): String = "assistant_compact_attachment_$id"
}

/** 已加入当前草稿的附件展示数据。 */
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
    style: AttachmentStripStyle,
    modifier: Modifier = Modifier,
) {
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .testTag(AssistantCompactBarTags.ATTACHMENTS),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        contentPadding = PaddingValues(horizontal = style.horizontalPadding),
    ) {
        items(attachments, key = { it.id }) { attachment ->
            CompactAttachmentTile(attachment = attachment, onRemove = onRemove, tileColor = style.tileColor)
        }
    }
}

@Composable
private fun CompactAttachmentTile(
    attachment: AssistantCompactAttachment,
    onRemove: (String) -> Unit,
    tileColor: Color,
) {
    val attachmentDescription = stringResource(UiR.string.assistant_compact_attachment_desc, attachment.filename)
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = tileColor,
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
            CompactAttachmentLeadingVisual(attachment)
            Text(
                text = attachment.filename,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = CompactAttachmentNameWidth),
            )
            IconButton(
                onClick = { onRemove(attachment.id) },
                shapes = IconButtonDefaults.shapes(),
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

@Composable
private fun CompactAttachmentLeadingVisual(attachment: AssistantCompactAttachment) {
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
}

private fun compactAttachmentIcon(mediaType: String): ImageVector = when {
    mediaType.startsWith("audio/") -> Icons.Outlined.GraphicEq
    mediaType.startsWith("image/") -> Icons.Outlined.Image
    else -> Icons.AutoMirrored.Filled.InsertDriveFile
}

private const val CompactMaxInputLines = 6
private val CompactEntranceOvershoot = 32.dp
private const val CompactEntranceStartScale = 0.86f
private val CompactAttachmentNameWidth = 120.dp
private val CompactAttachmentThumbnail = 32.dp
