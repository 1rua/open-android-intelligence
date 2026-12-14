package com.openandroidintelligence.conversation.composer

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.AttachmentDraft
import com.openandroidintelligence.conversation.model.AttachmentState
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.conversation.workbench.attachmentStateLabel
import com.openandroidintelligence.conversation.workbench.formatAttachmentSize
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR

/** 附件状态与可用操作始终由真实上传结果决定。 */
@Composable
internal fun AttachmentDraftCard(
    draft: AttachmentDraft,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier,
    removeEnabled: Boolean,
) {
    val reduced = LocalMotionPolicy.current.isReduced
    val style = rememberAttachmentChipStyle(draft.state)
    Card(
        colors = CardDefaults.cardColors(containerColor = style.container, contentColor = style.content),
        modifier = modifier.animateContentSize(MotionSpecs.morph(reduced)),
    ) {
        AttachmentDraftChipRow(draft, style, onRemove, onRetry, removeEnabled)
    }
}

private data class AttachmentChipStyle(
    val container: Color,
    val content: Color,
    val stateTint: Color,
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
): Triple<Color, Color, Color> {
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
): Color {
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
private fun AttachmentDraftChipLabels(draft: AttachmentDraft, content: Color) {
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
        ComposerBusyIndicator(color = style.stateTint)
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
        IconButton(onClick = onRetry, shapes = IconButtonDefaults.shapes()) {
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
    IconButton(onClick = onRemove, enabled = removeEnabled, shapes = IconButtonDefaults.shapes()) {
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

@Composable
private fun attachmentProgressLabel(draft: AttachmentDraft): String {
    val totalBytes = draft.totalBytes
    return when {
        draft.state == AttachmentState.LOCAL_PREPARING && draft.transferredBytes > 0L ->
            stringResource(UiR.string.conv_composer_attachment_preparing_with_size, formatAttachmentSize(draft.transferredBytes))
        draft.state == AttachmentState.UPLOADING && totalBytes != null ->
            stringResource(
                UiR.string.conv_composer_attachment_uploading_progress,
                formatAttachmentSize(draft.transferredBytes),
                formatAttachmentSize(totalBytes),
            )
        else -> attachmentStateLabel(draft.state)
    }
}

@Composable
private fun attachmentErrorLabel(code: String): String = when {
    code.contains("ATTACHMENT_STORAGE_UNAVAILABLE") -> stringResource(UiR.string.conv_composer_attachment_err_storage)
    code.contains("ATTACHMENT_READ_FAILED") -> stringResource(UiR.string.conv_composer_attachment_err_read)
    code.contains("ATTACHMENT_DIGEST_MISMATCH") || code.contains("DIGEST_MISMATCH") -> stringResource(UiR.string.conv_composer_attachment_err_digest)
    else -> stringResource(UiR.string.conv_composer_attachment_err_code, code.take(80))
}

/** 附件名称占用上限为操作按钮预留空间。 */
private val AttachmentNameWidth = 150.dp
