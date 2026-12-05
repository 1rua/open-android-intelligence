package com.openandroidintelligence.conversation.workbench

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Difference
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.NoteAdd
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openandroidintelligence.conversation.components.bouncyClickable
import com.openandroidintelligence.conversation.model.FileChangeEntry
import com.openandroidintelligence.conversation.model.FileChangeKind
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.resources.R as UiR

/** 文件变动汇总卡片测试标签。 */
object TurnFileChangesCardTags {
    const val CARD = "turn_file_changes_card"
    const val HEADER = "turn_file_changes_header"
    const val FOOTER = "turn_file_changes_footer"
    const val MORE_COUNT = "turn_file_changes_more_count"
    fun fileRow(index: Int): String = "turn_file_changes_row_$index"
}

private const val MAX_PREVIEW_FILES = 3

/** 轮次结束“文件变动列表”汇总卡片，最多预览前 3 个文件，点击后打开 Diff 查看器。 */
@Composable
fun TurnFileChangesCard(
    summary: TurnFileChangeSummary,
    onOpenDiff: (TurnFileChangeSummary, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (summary.files.isEmpty()) return

    val previewFiles = summary.files.take(MAX_PREVIEW_FILES)
    val remainingCount = (summary.files.size - previewFiles.size).coerceAtLeast(0)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(TurnFileChangesCardTags.CARD),
        shape = RoundedCornerShape(AppRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(Dimensions.StrokeHairline, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            TurnFileChangesCardHeader(summary = summary)
            TurnFileChangesSectionDivider()
            TurnFileChangesPreviewList(
                previewFiles = previewFiles,
                onClickFile = { index -> onOpenDiff(summary, index) },
            )
            TurnFileChangesSectionDivider()
            TurnFileChangesCardFooter(
                remainingCount = remainingCount,
                onClick = { onOpenDiff(summary, 0) },
            )
        }
    }
}

@Composable
private fun TurnFileChangesSectionDivider() {
    HorizontalDivider(
        thickness = Dimensions.StrokeHairline,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f),
    )
}

@Composable
private fun TurnFileChangesCardHeader(summary: TurnFileChangeSummary) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact)
            .testTag(TurnFileChangesCardTags.HEADER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
    ) {
        Icon(
            imageVector = Icons.Outlined.Difference,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        Text(
            text = pluralStringResource(
                UiR.plurals.conv_file_changes_summary_title,
                summary.files.size,
                summary.files.size,
            ),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        FileDiffLineCounts(
            addedLines = summary.totalAddedLines,
            removedLines = summary.totalRemovedLines,
        )
    }
}

@Composable
private fun TurnFileChangesPreviewList(
    previewFiles: List<FileChangeEntry>,
    onClickFile: (Int) -> Unit,
) {
    previewFiles.forEachIndexed { index, entry ->
        TurnFileChangePreviewRow(
            entry = entry,
            onClick = { onClickFile(index) },
            modifier = Modifier.testTag(TurnFileChangesCardTags.fileRow(index)),
        )
        if (index < previewFiles.lastIndex) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = Dimensions.SpaceMedium),
                thickness = Dimensions.StrokeHairline,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
            )
        }
    }
}

@Composable
private fun TurnFileChangesCardFooter(
    remainingCount: Int,
    onClick: () -> Unit,
) {
    val viewChangesLabel = stringResource(UiR.string.conv_file_changes_view_action)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .bouncyClickable(role = Role.Button, onClickLabel = viewChangesLabel, onClick = onClick)
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceCompact)
            .testTag(TurnFileChangesCardTags.FOOTER),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        Text(
            text = viewChangesLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.weight(1f))
        if (remainingCount > 0) {
            Text(
                text = pluralStringResource(
                    UiR.plurals.conv_file_changes_more_files,
                    remainingCount,
                    remainingCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag(TurnFileChangesCardTags.MORE_COUNT),
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
    }
}

@Composable
private fun TurnFileChangePreviewRow(
    entry: FileChangeEntry,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val basename = fileChangeBasename(entry.path)
    val parentPath = fileChangeSubtitlePath(entry)
    val openLabel = stringResource(UiR.string.conv_file_changes_open_file_cd, basename)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .bouncyClickable(role = Role.Button, onClickLabel = openLabel, onClick = onClick)
            .padding(horizontal = Dimensions.SpaceMedium, vertical = Dimensions.SpaceSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceCompact),
    ) {
        Icon(
            imageVector = fileChangeKindIcon(entry.kind),
            contentDescription = null,
            tint = fileChangeKindTint(entry.kind),
            modifier = Modifier.size(Dimensions.SmallIcon),
        )
        TurnFileChangeRowTitle(
            basename = basename,
            kind = entry.kind,
            parentPath = parentPath,
            modifier = Modifier.weight(1f),
        )
        FileDiffLineCounts(addedLines = entry.addedLines, removedLines = entry.removedLines)
    }
}

@Composable
private fun TurnFileChangeRowTitle(
    basename: String,
    kind: FileChangeKind,
    parentPath: String?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            Text(
                text = basename,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            FileChangeKindBadge(kind = kind, showForModify = false)
        }
        if (parentPath != null) {
            Text(
                text = parentPath,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun FileDiffLineCounts(
    addedLines: Int?,
    removedLines: Int?,
    modifier: Modifier = Modifier,
) {
    if (addedLines == null && removedLines == null) return
    val stateColors = LocalAppStateColors.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceTiny),
    ) {
        if (addedLines != null) {
            Text(
                text = stringResource(UiR.string.conv_file_changes_added_lines, addedLines),
                style = AppTextStyles.Mono.copy(fontWeight = FontWeight.Medium),
                color = stateColors.success,
                maxLines = 1,
            )
        }
        if (removedLines != null) {
            Text(
                text = stringResource(UiR.string.conv_file_changes_removed_lines, removedLines),
                style = AppTextStyles.Mono.copy(fontWeight = FontWeight.Medium),
                color = MaterialTheme.colorScheme.error,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun FileChangeKindBadge(
    kind: FileChangeKind,
    showForModify: Boolean,
    modifier: Modifier = Modifier,
) {
    val spec = fileChangeKindBadgeSpec(kind = kind, showForModify = showForModify) ?: return
    val (labelRes, containerColor, contentColor) = spec
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(AppRadius.ExtraSmall),
        color = containerColor,
        contentColor = contentColor,
    ) {
        Text(
            text = stringResource(labelRes),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun fileChangeKindBadgeSpec(
    kind: FileChangeKind,
    showForModify: Boolean,
): Triple<Int, Color, Color>? {
    val stateColors = LocalAppStateColors.current
    val neutralBg = MaterialTheme.colorScheme.surfaceContainerHigh
    val neutralFg = MaterialTheme.colorScheme.onSurfaceVariant
    return when (kind) {
        FileChangeKind.CREATE -> Triple(UiR.string.conv_file_changes_kind_create, stateColors.successContainer, stateColors.onSuccessContainer)
        FileChangeKind.DELETE -> Triple(UiR.string.conv_file_changes_kind_delete, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        FileChangeKind.RENAME -> Triple(UiR.string.conv_file_changes_kind_rename, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        FileChangeKind.MODIFY -> if (showForModify) Triple(UiR.string.conv_file_changes_kind_modify, neutralBg, neutralFg) else null
        FileChangeKind.UNKNOWN -> if (showForModify) Triple(UiR.string.conv_file_changes_kind_unknown, neutralBg, neutralFg) else null
    }
}

internal fun fileChangeKindIcon(kind: FileChangeKind): ImageVector = when (kind) {
    FileChangeKind.CREATE -> Icons.Outlined.NoteAdd
    FileChangeKind.MODIFY -> Icons.Outlined.EditNote
    FileChangeKind.DELETE -> Icons.Outlined.DeleteOutline
    FileChangeKind.RENAME -> Icons.AutoMirrored.Outlined.DriveFileMove
    FileChangeKind.UNKNOWN -> Icons.Outlined.Description
}

@Composable
internal fun fileChangeKindTint(kind: FileChangeKind): Color {
    val stateColors = LocalAppStateColors.current
    return when (kind) {
        FileChangeKind.CREATE -> stateColors.success
        FileChangeKind.DELETE -> MaterialTheme.colorScheme.error
        FileChangeKind.RENAME -> MaterialTheme.colorScheme.primary
        FileChangeKind.MODIFY, FileChangeKind.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

internal fun fileChangeBasename(path: String): String {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return if (slash >= 0 && slash < trimmed.lastIndex) trimmed.substring(slash + 1) else trimmed.ifBlank { path }
}

internal fun fileChangeParentDirectory(path: String): String? {
    val trimmed = path.trimEnd('/')
    val slash = trimmed.lastIndexOf('/')
    return if (slash > 0) trimmed.substring(0, slash) else null
}

@Composable
internal fun fileChangeSubtitlePath(entry: FileChangeEntry): String? {
    val oldPath = entry.oldPath
    if (entry.kind == FileChangeKind.RENAME && !oldPath.isNullOrBlank()) {
        return stringResource(UiR.string.conv_file_changes_rename_arrow, oldPath, entry.path)
    }
    return fileChangeParentDirectory(entry.path)
}
