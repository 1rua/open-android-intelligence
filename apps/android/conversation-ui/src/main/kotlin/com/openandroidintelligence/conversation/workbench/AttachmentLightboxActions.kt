package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import com.openandroidintelligence.conversation.model.AttachmentDownloadState
import com.openandroidintelligence.conversation.model.TimelineAttachment
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.ui.resources.R as UiR

@Composable
internal fun BoxScope.LightboxActions(
    attachment: TimelineAttachment,
    open: Boolean,
    inWindow: Boolean,
    onMenuDismiss: () -> Unit,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
) {
    val items: @Composable () -> Unit = { LightboxActionItems(attachment, onMenuDismiss, onDismiss, onDownload) }
    if (!inWindow) {
        DropdownMenu(expanded = open, onDismissRequest = onMenuDismiss) { items() }
    } else if (open) {
        Box(Modifier.matchParentSize().pointerInput(onMenuDismiss) { detectTapGestures { onMenuDismiss() } })
        Surface(
            shape = RoundedCornerShape(AppRadius.Compact),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.Center),
        ) {
            Column(Modifier.padding(vertical = Dimensions.SpaceTiny)) { items() }
        }
    }
}

@Composable
private fun LightboxActionItems(
    attachment: TimelineAttachment,
    onMenuDismiss: () -> Unit,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
) {
    if (onDownload != null) {
        val canSave = attachment.downloadState == AttachmentDownloadState.IDLE ||
            attachment.downloadState == AttachmentDownloadState.FAILED
        DropdownMenuItem(
            text = { Text(saveActionLabel(attachment.downloadState)) },
            onClick = {
                onMenuDismiss()
                onDownload(attachment.draftId)
            },
            enabled = canSave,
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Download,
                    contentDescription = null,
                    modifier = Modifier.size(Dimensions.SmallIcon),
                )
            },
        )
    }
    DropdownMenuItem(
        text = { Text(stringResource(UiR.string.conv_lightbox_close_action)) },
        onClick = {
            onMenuDismiss()
            onDismiss()
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = null,
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
        },
    )
}
