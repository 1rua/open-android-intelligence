package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.AttachmentDownloadState
import com.openandroidintelligence.conversation.model.AttachmentLocalState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.voice.formatVoiceDuration
import com.openandroidintelligence.design.components.AppLoadingIndicator
import com.openandroidintelligence.gateway.diagnostics.GatewayLog
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
private fun AttachmentFallbackChip(filename: String, isImage: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = if (isImage) Icons.Default.Image else Icons.AutoMirrored.Filled.InsertDriveFile,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = filename,
                style = MaterialTheme.typography.labelSmall,
                maxLines = if (isImage) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 所有发送者和附件身份都走同一入口；图片与普通文件分别呈现。 */
@Composable
internal fun MessageAttachments(
    attachments: List<TimelineAttachment>,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    onOpenPreview: ((String) -> Unit)? = null,
    fileMetadata: (@Composable () -> Unit)? = null,
) {
    attachments.forEachIndexed { index, attachment ->
        HistoricalAttachmentCard(
            attachment = attachment,
            onDownload = onDownload,
            onRequestOriginal = onRequestOriginal,
            onOpenPreview = onOpenPreview,
            fileMetadata = fileMetadata.takeIf { index == attachments.indexOfLast { !it.isImage } },
        )
    }
}

/**
 * 附件卡分流：
 * - 图片：气泡内只保留图片本身（文件名与下载按钮都已移除），点击进入全屏预览；
 * - 语音：文件名 + 时长芯片，不提供大图预览；
 * - 其它文件：保留文件名、本地/下载状态与下载按钮，PDF 等仍可保存。
 */
@Composable
fun HistoricalAttachmentCard(
    attachment: TimelineAttachment,
    onDownload: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    onRequestOriginal: ((String) -> Unit)? = null,
    onOpenPreview: ((String) -> Unit)? = null,
    showCaption: Boolean = false,
    fileMetadata: (@Composable () -> Unit)? = null,
) {
    when {
        attachment.isImage ->
            ImageAttachmentCard(attachment, modifier, onDownload, onRequestOriginal, onOpenPreview, showCaption)
        attachment.isAudio ->
            AudioAttachmentCard(attachment, modifier, onDownload, fileMetadata)
        else ->
            FileAttachmentCard(attachment, modifier, onDownload, fileMetadata)
    }
}

/**
 * 语音附件：文件名 + 真实时长芯片。
 *
 * 时长只来自本进程观察到的录音结果（见 `TimelineAttachment.audioDurationMs`）；
 * 没有记录时只显示文件名，不编造一个「0 秒」。
 */
@Composable
private fun AudioAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    metadata: (@Composable () -> Unit)?,
) {
    val name = attachment.filename.ifBlank { stringResource(UiR.string.conv_timeline_voice_default_name) }
    val audioLabel = stringResource(UiR.string.conv_timeline_voice_cd, name)
    Column(modifier.widthIn(max = Dimensions.MessageWidth), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = audioLabel },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = Dimensions.SpaceSmall),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Icon(
                    imageVector = Icons.Outlined.GraphicEq,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                attachment.audioDurationMs?.takeIf { it > 0L }?.let { duration ->
                    Surface(
                        shape = MaterialTheme.shapes.extraSmall,
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.testTag("attachment-audio-duration:${attachment.draftId}"),
                    ) {
                        Text(
                            text = formatVoiceDuration(duration),
                            style = AppTextStyles.MonoSmall,
                            modifier = Modifier.padding(horizontal = Dimensions.SpaceSmall, vertical = 2.dp),
                        )
                    }
                }
            }
        }
        AttachmentAvailability(attachment, onDownload, metadata)
    }
}

/**
 * 图片附件：不再显示文件名与列表内下载按钮。
 *
 * 图片按比例完整显示（ContentScale.Fit），宽高受 [Dimensions.AttachmentImageMaxHeight]
 * 约束；点击进入 [AttachmentLightbox]，下载入口在预览操作栏与长按菜单中。
 */
@Composable
private fun ImageAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    onRequestOriginal: ((String) -> Unit)?,
    onOpenPreview: ((String) -> Unit)?,
    showCaption: Boolean,
) {
    // 宿主提供了预览打开回调时，Dialog 由宿主级 AttachmentPreviewHost 持有：
    // 列表项滚动回收/折叠换 key 不会销毁用户正在看的大图。
    var localPreviewVisible by rememberSaveable(attachment.draftId) { mutableStateOf(false) }
    val openPreview: () -> Unit = {
        if (onOpenPreview != null) onOpenPreview(attachment.draftId) else localPreviewVisible = true
    }
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        if (showCaption) {
            AttachmentFallbackChip(attachment.filename.ifBlank { stringResource(UiR.string.conv_timeline_image_default_name) }, isImage = true)
        }
        AttachmentThumbnail(attachment, openPreview)
        ImageStorageStatus(attachment.localState)
        if (showCaption) ImageLibraryDownload(attachment, onDownload)

        if (onOpenPreview == null && localPreviewVisible) {
            AttachmentLightbox(
                attachment = attachment,
                onDismiss = { localPreviewVisible = false },
                onDownload = onDownload,
                onRequestOriginal = onRequestOriginal,
            )
        }
    }
}

@Composable
private fun AttachmentThumbnail(attachment: TimelineAttachment, openPreview: () -> Unit) {
    // 缩略图解码放到 IO 线程并交给 ImageDecoder 处理 EXIF 方向；失败时保留可点的
    // 占位，用户仍可进入 Lightbox 尝试加载原图，而不是得到一张空白。
    val imageState = rememberImagePreviewState(attachment.previewBytes, attachment.draftId)
    val onPreviewDrawn = rememberFirstPreviewDraw(attachment.draftId)
    val image = when (imageState) {
        is ImagePreviewState.Ready -> imageState.bitmap
        is ImagePreviewState.Pending -> imageState.lastGood
        ImagePreviewState.Failed, ImagePreviewState.Missing -> null
    }
    val canOpen = image != null || attachment.localState != AttachmentLocalState.UNAVAILABLE

    if (image != null) {
        ImagePreviewTarget(attachment, image, onPreviewDrawn, openPreview)
    } else {
        ImagePreviewPlaceholder(
            attachment = attachment,
            canOpen = canOpen,
            onOpen = openPreview,
            loading = imageState is ImagePreviewState.Pending ||
                (imageState is ImagePreviewState.Missing && attachment.localState == AttachmentLocalState.PENDING),
        )
    }
}

@Composable
private fun rememberFirstPreviewDraw(draftId: String): () -> Unit {
    val scope = LocalImagePreviewScope.current
    return remember(scope, draftId) {
        val started = System.nanoTime()
        val drawn = java.util.concurrent.atomic.AtomicBoolean(false)
        val report: () -> Unit = {
            if (drawn.compareAndSet(false, true)) {
                GatewayLog.protocolEvidence(
                    "preview.first_draw",
                    mapOf("attachmentId" to draftId, "elapsedNs" to System.nanoTime() - started),
                )
            }
        }
        report
    }
}

@Composable
private fun ImagePreviewTarget(
    attachment: TimelineAttachment,
    image: ImageBitmap,
    onDrawn: () -> Unit,
    onOpen: () -> Unit,
) {
    val action = stringResource(UiR.string.conv_timeline_image_view_large_action)
    val description = imageDescription(attachment)
    BoxWithConstraints {
        val ratio = image.width.toFloat() / image.height
        val imageWidth = minOf(maxWidth, Dimensions.MessageWidth, Dimensions.AttachmentImageMaxHeight * ratio)
        // 透明的 Card 负责交互和最小热区，图片按实际比例显示。
        Card(
            onClick = onOpen,
            colors = CardDefaults.cardColors(containerColor = Color.Transparent),
            modifier = Modifier.testTag("attachment-image-target:${attachment.draftId}")
                .sizeIn(minWidth = Dimensions.MinimumTouchTarget, minHeight = Dimensions.MinimumTouchTarget)
                .semantics {
                    role = Role.Button
                    contentDescription = description
                    onClick(action, null)
                },
        ) {
            Box(
                modifier = Modifier.sizeIn(minWidth = Dimensions.MinimumTouchTarget, minHeight = Dimensions.MinimumTouchTarget),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = image,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .testTag("attachment-image:${attachment.draftId}")
                        .drawWithContent {
                            drawContent()
                            onDrawn()
                        }
                        .size(width = imageWidth, height = imageWidth / ratio)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.surfaceContainerLow),
                )
            }
        }
    }
}

@Composable
private fun imageDescription(attachment: TimelineAttachment): String {
    val name = attachment.filename.ifBlank { stringResource(UiR.string.conv_timeline_image_fallback_name) }
    return stringResource(UiR.string.conv_timeline_image_view_large_cd, name)
}

@Composable
private fun ImageStorageStatus(state: AttachmentLocalState) {
    val message = when (state) {
        AttachmentLocalState.PENDING -> UiR.string.conv_timeline_image_reading
        AttachmentLocalState.UNAVAILABLE -> UiR.string.conv_timeline_image_unavailable_preview
        AttachmentLocalState.FAILED -> UiR.string.conv_timeline_voice_save_failed
        AttachmentLocalState.SAVED -> return
    }
    AttachmentStatus(message, state == AttachmentLocalState.FAILED)
}

@Composable
private fun AttachmentStatus(message: Int, error: Boolean = false) {
    Text(
        text = stringResource(message),
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DownloadStatus(state: AttachmentDownloadState) {
    when (state) {
        AttachmentDownloadState.SAVED -> AttachmentStatus(UiR.string.conv_timeline_saved_to_downloads)
        AttachmentDownloadState.FAILED -> AttachmentStatus(UiR.string.conv_timeline_download_failed, error = true)
        else -> Unit
    }
}

/** 图片只在附件库直接提供保存，气泡内下载仍由大图预览负责。 */
@Composable
private fun ImageLibraryDownload(attachment: TimelineAttachment, onDownload: ((String) -> Unit)?) {
    DownloadStatus(attachment.downloadState)
    if (onDownload == null) return
    val canDownload = attachment.localState != AttachmentLocalState.UNAVAILABLE &&
        attachment.downloadState in setOf(AttachmentDownloadState.IDLE, AttachmentDownloadState.FAILED)
    TextButton(
        onClick = { onDownload(attachment.draftId) },
        shapes = ButtonDefaults.shapes(),
        enabled = canDownload,
    ) {
        val label = when (attachment.downloadState) {
            AttachmentDownloadState.DOWNLOADING -> UiR.string.conv_timeline_downloading
            AttachmentDownloadState.SAVED -> UiR.string.conv_timeline_saved
            AttachmentDownloadState.FAILED -> UiR.string.conv_timeline_download_retry
            AttachmentDownloadState.IDLE -> UiR.string.conv_timeline_download
        }
        Text(stringResource(label))
    }
}

@Composable
private fun ImagePreviewPlaceholder(
    attachment: TimelineAttachment,
    canOpen: Boolean,
    onOpen: () -> Unit,
    loading: Boolean,
) {
    val action = stringResource(UiR.string.conv_timeline_image_view_large_action)
    val preview = imageDescription(attachment)
    val missing = stringResource(
        if (loading) UiR.string.conv_timeline_image_loading_preview else UiR.string.conv_timeline_image_preview_unavailable,
    )
    val progress = stringResource(UiR.string.common_status_loading_title)
    val colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    val modifier = Modifier.fillMaxWidth().heightIn(
        min = Dimensions.AttachmentImageMaxHeight / 2,
        max = Dimensions.AttachmentImageMaxHeight,
    )
    if (canOpen) {
        OutlinedCard(
            onClick = onOpen,
            colors = colors,
            modifier = modifier.semantics {
                role = Role.Button
                contentDescription = preview
                if (loading) stateDescription = progress
                onClick(action, null)
            },
        ) { ImagePlaceholderBody(attachment, loading) }
    } else {
        OutlinedCard(
            colors = colors,
            modifier = modifier.semantics {
                contentDescription = missing
                disabled()
            },
        ) { ImagePlaceholderBody(attachment, loading) }
    }
}

@Composable
private fun ImagePlaceholderBody(attachment: TimelineAttachment, loading: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().heightIn(min = Dimensions.AttachmentImageMaxHeight / 2)
            .padding(Dimensions.SpaceMedium),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (loading) {
            AppLoadingIndicator(Modifier.size(Dimensions.Icon))
        } else {
            Icon(
                imageVector = Icons.Default.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.Icon),
            )
            AttachmentStatus(
                if (attachment.localState == AttachmentLocalState.UNAVAILABLE) UiR.string.conv_timeline_image_unavailable_general
                else UiR.string.conv_timeline_image_preview_unavailable,
            )
        }
    }
}

/** 普通文件附件：文件名是唯一身份，因此保留文件名与下载按钮。 */
@Composable
private fun FileAttachmentCard(
    attachment: TimelineAttachment,
    modifier: Modifier,
    onDownload: ((String) -> Unit)?,
    metadata: (@Composable () -> Unit)?,
) {
    Column(modifier.widthIn(max = Dimensions.MessageWidth), verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny)) {
        AttachmentFallbackChip(attachment.filename.ifBlank { stringResource(UiR.string.conv_timeline_file_default_name) }, isImage = false)
        AttachmentAvailability(attachment, onDownload, metadata)
    }
}

@Composable
private fun AttachmentAvailability(
    attachment: TimelineAttachment,
    onDownload: ((String) -> Unit)?,
    metadata: (@Composable () -> Unit)?,
) {
    when (attachment.localState) {
        AttachmentLocalState.PENDING -> AttachmentStatus(
            if (attachment.isAudio) UiR.string.conv_timeline_voice_reading else UiR.string.conv_timeline_file_saving,
        )
        AttachmentLocalState.UNAVAILABLE -> AttachmentStatus(UiR.string.conv_timeline_voice_unavailable)
        AttachmentLocalState.FAILED -> AttachmentStatus(UiR.string.conv_timeline_voice_save_failed, error = true)
        AttachmentLocalState.SAVED -> Unit
    }
    DownloadStatus(attachment.downloadState)
    val downloading = attachment.downloadState == AttachmentDownloadState.DOWNLOADING
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        TextButton(
            onClick = { onDownload?.invoke(attachment.draftId) },
            shapes = ButtonDefaults.shapes(),
            enabled = onDownload != null && attachment.localState != AttachmentLocalState.UNAVAILABLE && !downloading,
        ) {
            Text(stringResource(if (downloading) UiR.string.conv_timeline_downloading else UiR.string.conv_timeline_download))
        }
        Spacer(Modifier.weight(1f))
        metadata?.invoke()
    }
}
