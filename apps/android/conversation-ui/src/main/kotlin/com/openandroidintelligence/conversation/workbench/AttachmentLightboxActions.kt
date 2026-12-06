package com.openandroidintelligence.conversation.workbench

import androidx.annotation.StringRes
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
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
    if (!inWindow) {
        DropdownMenu(expanded = open, onDismissRequest = onMenuDismiss) {
            LightboxActionItems(attachment, onMenuDismiss, onDismiss, onDownload)
        }
    } else if (open) {
        val menuFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { menuFocus.requestFocus() }
        Box(Modifier.matchParentSize().pointerInput(onMenuDismiss) { detectTapGestures { onMenuDismiss() } })
        Surface(
            shape = RoundedCornerShape(AppRadius.Compact),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.Center),
        ) {
            Column(Modifier.keepLightboxFocus().padding(vertical = Dimensions.SpaceTiny)) {
                LightboxActionItems(attachment, onMenuDismiss, onDismiss, onDownload, menuFocus)
            }
        }
    }
}

@Composable
private fun LightboxActionItems(
    attachment: TimelineAttachment,
    onMenuDismiss: () -> Unit,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
    menuFocus: FocusRequester? = null,
) {
    val canSave = onDownload != null && (attachment.downloadState == AttachmentDownloadState.IDLE ||
        attachment.downloadState == AttachmentDownloadState.FAILED)
    if (onDownload != null) {
        DropdownMenuItem(
            text = { Text(stringResource(saveActionLabelResource(attachment.downloadState))) },
            modifier = lightboxActionFocus(menuFocus.takeIf { canSave }),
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
        modifier = lightboxActionFocus(menuFocus.takeUnless { canSave }),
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

/** 从触摸打开同窗浮层时，允许 Compose 将键盘焦点交给首个操作。 */
internal fun lightboxActionFocus(requester: FocusRequester?): Modifier =
    if (requester == null) Modifier else Modifier.focusRequester(requester).focusProperties { canFocus = true }

/** 同窗预览与其菜单各自保留焦点，键盘遍历不会落到背后的控件。 */
@OptIn(ExperimentalComposeUiApi::class)
private fun Modifier.keepLightboxFocus(): Modifier =
    focusProperties { exit = { FocusRequester.Cancel } }.focusGroup()

internal fun Modifier.lightboxWindowFocus(onEscape: () -> Unit): Modifier =
    semantics { paneTitle = LightboxPreviewContentDescription }
        .onPreviewKeyEvent { event ->
            if (event.key != Key.Escape) return@onPreviewKeyEvent false
            if (event.type == KeyEventType.KeyUp) onEscape()
            true
        }
        .keepLightboxFocus()

internal fun Modifier.lightboxMenuKey(onMenuOpen: () -> Unit): Modifier = onKeyEvent { event ->
    if (event.key != Key.Enter && event.key != Key.NumPadEnter && event.key != Key.Spacebar) return@onKeyEvent false
    if (event.type == KeyEventType.KeyUp) onMenuOpen()
    true
}

@Composable
internal fun rememberLightboxMenuImageFocus(inWindow: Boolean, menuOpen: Boolean): FocusRequester? {
    if (!inWindow) return null
    val imageFocus = remember { FocusRequester() }
    var hadOpenMenu by remember { mutableStateOf(false) }
    LaunchedEffect(menuOpen) {
        if (!menuOpen && hadOpenMenu) imageFocus.requestFocus()
        hadOpenMenu = menuOpen
    }
    return imageFocus
}

/** 顶栏：关闭、文件名、「保存至本地」。下载状态就地反馈，不依赖会被遮住的 Snackbar。 */
@Composable
internal fun LightboxTopBar(
    attachment: TimelineAttachment,
    onDismiss: () -> Unit,
    onDownload: ((String) -> Unit)?,
    saveActionVisible: Boolean,
    closeModifier: Modifier,
) {
    // 顶栏用主题表面色，而不是在半透明遮罩上直接写字：M3 没有 onScrim 角色，
    // 深浅两套主题里唯一都保证正文对比度的做法就是一块真正的 surface。
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .heightIn(min = Dimensions.TopBarContentHeight)
                .padding(horizontal = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onDismiss,
                modifier = closeModifier.size(Dimensions.MinimumTouchTarget),
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = LightboxCloseContentDescription,
                    modifier = Modifier.size(Dimensions.Icon),
                )
            }
            Text(
                text = attachment.filename.ifBlank { stringResource(UiR.string.conv_timeline_image_fallback_name) },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Dimensions.SpaceSmall),
            )
            if (onDownload != null && saveActionVisible) {
                SaveActionButton(attachment = attachment, onDownload = onDownload)
            }
        }
    }
}

/**
 * 「保存至本地」按钮。
 *
 * 下载中禁用并显示「保存中…」，成功后变成「已保存到下载目录」，失败则给出可重试
 * 的文案：Dialog 会盖住宿主的 Snackbar，保存结果必须在这里就地说明。
 */
@Composable
private fun SaveActionButton(
    attachment: TimelineAttachment,
    onDownload: (String) -> Unit,
) {
    val canSave = attachment.downloadState == AttachmentDownloadState.IDLE ||
        attachment.downloadState == AttachmentDownloadState.FAILED
    TextButton(
        onClick = { onDownload(attachment.draftId) },
        enabled = canSave,
        modifier = Modifier.heightIn(min = Dimensions.MinimumTouchTarget),
    ) {
        Icon(
            imageVector = Icons.Default.Download,
            contentDescription = null,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Spacer(Modifier.width(Dimensions.SpaceTiny))
        Text(
            text = stringResource(saveActionLabelResource(attachment.downloadState)),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

@StringRes
private fun saveActionLabelResource(state: AttachmentDownloadState): Int = when (state) {
    AttachmentDownloadState.IDLE -> UiR.string.conv_lightbox_save_to_local
    AttachmentDownloadState.DOWNLOADING -> UiR.string.conv_lightbox_saving
    AttachmentDownloadState.SAVED -> UiR.string.conv_lightbox_saved
    AttachmentDownloadState.FAILED -> UiR.string.conv_lightbox_save_failed_retry
}
