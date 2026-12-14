package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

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
            shapes = IconButtonDefaults.shapes(),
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
    // 保留懒加载与按序号滚动能力，文件名和行数共同组成一个标签。
    LazyRow(
        modifier = Modifier.selectableGroup()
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
    Tab(
        selected = selected,
        onClick = onClick,
        modifier = modifier.heightIn(min = Dimensions.MinimumTouchTarget),
        selectedContentColor = MaterialTheme.colorScheme.primary,
        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimensions.SpaceCompact, vertical = Dimensions.SpaceSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Icon(
                imageVector = fileChangeKindIcon(entry.kind),
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else fileChangeKindTint(entry.kind),
                modifier = Modifier.size(Dimensions.SmallIcon),
            )
            Text(
                text = fileChangeBasename(entry.path),
                style = MaterialTheme.typography.titleSmall,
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
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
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
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium)
            .testTag(FileDiffSheetTags.EMPTY_DIFF),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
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
    OutlinedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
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

@Composable
private fun CopyDiffButton(diffText: String, enabled: Boolean) {
    ConversationCopyButton(
        text = diffText,
        enabled = enabled,
        copyLabel = stringResource(UiR.string.conv_file_changes_copy_diff),
        copiedLabel = stringResource(UiR.string.conv_file_changes_copied_diff),
        announcement = stringResource(UiR.string.conv_file_changes_copy_diff_announced),
        toast = stringResource(UiR.string.conv_file_changes_copy_diff_toast),
        modifier = Modifier.testTag(FileDiffSheetTags.COPY_BUTTON),
    )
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
