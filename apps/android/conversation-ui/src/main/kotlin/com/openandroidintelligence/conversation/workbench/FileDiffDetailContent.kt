package com.openandroidintelligence.conversation.workbench

import android.content.Context
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 轮次文件改动与 Unified Diff 详情内容视图。 */
@Composable
fun FileDiffDetailContent(
    summary: TurnFileChangeSummary,
    selectedIndex: Int,
    onSelectFile: (Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (summary.files.isEmpty()) return
    val safeIndex = selectedIndex.coerceIn(0, summary.files.lastIndex)
    val selectedEntry = summary.files[safeIndex]
    val resolvedDiff = remember(selectedEntry) { resolveDisplayDiff(selectedEntry) }
    val diffLines = remember(resolvedDiff) { resolvedDiff?.let(::parseDiffDisplayLines).orEmpty() }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = Dimensions.SpaceMedium)
            .testTag(FileDiffSheetTags.DETAIL_CONTENT),
        verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        FileDiffDetailHeader(summary = summary, onDismiss = onDismiss)
        FileDiffChipRow(files = summary.files, selectedIndex = safeIndex, onSelectFile = onSelectFile)
        FileDiffSelectedPathBar(entry = selectedEntry, resolvedDiff = resolvedDiff)
        HorizontalDivider(
            thickness = Dimensions.StrokeHairline,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        if (diffLines.isEmpty()) {
            FileDiffEmptyStateCard()
            Spacer(modifier = Modifier.weight(1f))
        } else {
            FileDiffLinesCard(diffLines = diffLines, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun FileDiffDetailHeader(
    summary: TurnFileChangeSummary,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(UiR.string.conv_file_changes_diff_sheet_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
            ) {
                Text(
                    text = pluralStringResource(
                        UiR.plurals.conv_file_changes_summary_title,
                        summary.files.size,
                        summary.files.size,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FileDiffLineCounts(
                    addedLines = summary.totalAddedLines,
                    removedLines = summary.totalRemovedLines,
                )
            }
        }
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.testTag(FileDiffSheetTags.CLOSE_BUTTON),
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(UiR.string.conv_file_changes_close),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FileDiffChipRow(
    files: List<FileChangeEntry>,
    selectedIndex: Int,
    onSelectFile: (Int) -> Unit,
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(FileDiffSheetTags.FILE_CHIP_ROW),
        contentPadding = PaddingValues(horizontal = Dimensions.SpaceMedium),
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        itemsIndexed(files, key = { index, file -> "${file.path}#$index" }) { index, entry ->
            FileDiffChip(
                entry = entry,
                selected = index == selectedIndex,
                onClick = { onSelectFile(index) },
                modifier = Modifier.testTag(FileDiffSheetTags.fileChip(index)),
            )
        }
    }
}

@Composable
private fun FileDiffChip(
    entry: FileChangeEntry,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(AppRadius.Compact),
        color = containerColor,
        contentColor = contentColor,
        border = BorderStroke(Dimensions.StrokeHairline, borderColor),
        modifier = modifier
            .clip(RoundedCornerShape(AppRadius.Compact))
            .semantics { this.selected = selected }
            .clickable(role = Role.Tab, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = fileChangeKindIcon(entry.kind),
                contentDescription = null,
                tint = if (selected) contentColor else fileChangeKindTint(entry.kind),
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = fileChangeBasename(entry.path),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FileDiffLineCounts(addedLines = entry.addedLines, removedLines = entry.removedLines)
        }
    }
}

@Composable
private fun FileDiffSelectedPathBar(
    entry: FileChangeEntry,
    resolvedDiff: String?,
) {
    val oldPath = entry.oldPath
    val fullPathDisplay = if (entry.kind == FileChangeKind.RENAME && !oldPath.isNullOrBlank()) {
        stringResource(UiR.string.conv_file_changes_rename_arrow, oldPath, entry.path)
    } else {
        entry.path
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        shape = RoundedCornerShape(AppRadius.Compact),
        color = MaterialTheme.colorScheme.surfaceContainer,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            FileChangeKindBadge(kind = entry.kind, showForModify = true)
            Text(
                text = fullPathDisplay,
                style = AppTextStyles.Mono,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .testTag(FileDiffSheetTags.SELECTED_PATH),
            )
            if (resolvedDiff != null) {
                CopyDiffButton(diffText = resolvedDiff, enabled = !entry.diffBodyTruncated)
            }
        }
    }
}

@Composable
private fun FileDiffEmptyStateCard() {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium)
            .testTag(FileDiffSheetTags.EMPTY_DIFF),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimensions.SpaceLarge),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = Icons.Outlined.Description,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(Dimensions.Icon),
            )
            Text(
                text = stringResource(UiR.string.conv_file_changes_no_diff),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun FileDiffLinesCard(
    diffLines: List<DiffDisplayLine>,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag(FileDiffSheetTags.DIFF_LIST),
            contentPadding = PaddingValues(vertical = Dimensions.SpaceSmall),
        ) {
            itemsIndexed(diffLines, key = { index, _ -> index }) { index, line ->
                DiffLineRow(
                    line = line,
                    modifier = Modifier.testTag(FileDiffSheetTags.diffLine(index)),
                )
            }
        }
    }
}

// 复制已完成。某一种系统反馈不可用时仍尝试另一种反馈。
private fun announceDiffCopied(view: View, context: Context, announcement: String, toast: String) {
    try {
        view.announceForAccessibility(announcement)
    } catch (failure: IllegalStateException) {
        Log.w("FileDiffCopy", "DIFF_COPY_ACCESSIBILITY_FAILED", failure)
    }
    try {
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    } catch (failure: WindowManager.BadTokenException) {
        Log.w("FileDiffCopy", "DIFF_COPY_TOAST_FAILED", failure)
    } catch (failure: IllegalStateException) {
        Log.w("FileDiffCopy", "DIFF_COPY_TOAST_FAILED", failure)
    }
}

@Composable
private fun CopyDiffButton(diffText: String, enabled: Boolean) {
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    var copied by remember(diffText, enabled) { mutableStateOf(false) }

    val copyLabel = stringResource(UiR.string.conv_file_changes_copy_diff)
    val copiedLabel = stringResource(UiR.string.conv_file_changes_copied_diff)
    val announced = stringResource(UiR.string.conv_file_changes_copy_diff_announced)
    val toast = stringResource(UiR.string.conv_file_changes_copy_diff_toast)
    val activeTint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant

    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = 36.dp)
            .clip(RoundedCornerShape(AppRadius.Small))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = copyLabel) {
                if (!enabled) return@clickable
                clipboardManager.setText(AnnotatedString(diffText))
                copied = true
                announceDiffCopied(view, context, announced, toast)
                coroutineScope.launch {
                    delay(1500)
                    copied = false
                }
            }
            .padding(horizontal = Dimensions.SpaceSmall, vertical = 6.dp)
            .testTag(FileDiffSheetTags.COPY_BUTTON),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Icon(
            imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
            contentDescription = null,
            tint = activeTint,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = if (copied) copiedLabel else copyLabel,
            style = MaterialTheme.typography.labelSmall,
            color = activeTint,
        )
    }
}

private data class DiffLineStyle(
    val background: Color,
    val text: Color,
    val weight: FontWeight,
)

@Composable
private fun diffLineStyle(kind: DiffLineKind): DiffLineStyle {
    val stateColors = LocalAppStateColors.current
    return when (kind) {
        DiffLineKind.ADDED -> DiffLineStyle(stateColors.successContainer, stateColors.onSuccessContainer, FontWeight.Normal)
        DiffLineKind.REMOVED -> DiffLineStyle(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, FontWeight.Normal)
        DiffLineKind.HUNK -> DiffLineStyle(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.primary, FontWeight.Medium)
        DiffLineKind.HEADER -> DiffLineStyle(MaterialTheme.colorScheme.surfaceContainer, MaterialTheme.colorScheme.onSurfaceVariant, FontWeight.Medium)
        DiffLineKind.CONTEXT -> DiffLineStyle(MaterialTheme.colorScheme.surfaceContainerLowest, MaterialTheme.colorScheme.onSurface, FontWeight.Normal)
    }
}

@Composable
private fun DiffLineRow(
    line: DiffDisplayLine,
    modifier: Modifier = Modifier,
) {
    val style = diffLineStyle(line.kind)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(style.background)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.SpaceCompact, vertical = 2.dp),
    ) {
        Text(
            text = line.text.ifEmpty { " " },
            style = AppTextStyles.Mono.copy(fontWeight = style.weight),
            color = style.text,
            softWrap = false,
            maxLines = 1,
        )
    }
}
