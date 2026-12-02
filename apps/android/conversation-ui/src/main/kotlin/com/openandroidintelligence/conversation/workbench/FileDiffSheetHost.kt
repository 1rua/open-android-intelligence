package com.openandroidintelligence.conversation.workbench

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import com.openandroidintelligence.conversation.model.TurnFileChangeAggregator
import com.openandroidintelligence.conversation.model.TurnFileChangeSummary
import com.openandroidintelligence.conversation.motion.MotionSpecs
import com.openandroidintelligence.conversation.theme.AppRadius
import com.openandroidintelligence.conversation.theme.AppTextStyles
import com.openandroidintelligence.conversation.theme.Dimensions
import com.openandroidintelligence.conversation.theme.LocalAppStateColors
import com.openandroidintelligence.ui.design.LocalMotionPolicy
import com.openandroidintelligence.ui.design.isReduced
import com.openandroidintelligence.ui.resources.R as UiR
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Diff 查看器宿主与内容测试标签。 */
object FileDiffSheetTags {
    const val MODAL_SHEET = "file_diff_modal_sheet"
    const val OVERLAY_SHEET = "file_diff_overlay_sheet"
    const val OVERLAY_SCRIM = "file_diff_overlay_scrim"
    const val DETAIL_CONTENT = "file_diff_detail_content"
    const val SELECTED_PATH = "file_diff_selected_path"
    const val COPY_BUTTON = "file_diff_copy_button"
    const val CLOSE_BUTTON = "file_diff_close_button"
    const val EMPTY_DIFF = "file_diff_empty_state"
    const val DIFF_LIST = "file_diff_lines_list"
    const val FILE_CHIP_ROW = "file_diff_chip_row"
    fun fileChip(index: Int): String = "file_diff_chip_$index"
    fun diffLine(index: Int): String = "file_diff_line_$index"
}

/**
 * 宿主级 Diff 查看器状态，遵循 [AttachmentPreviewHost] 范式置于 LazyColumn 外侧，
 * 避免列表回收或流式刷新导致正在查看的差异弹窗被意外关闭。
 */
@Stable
class FileDiffSheetState(
    initialSummary: TurnFileChangeSummary? = null,
    initialFileIndex: Int = 0,
) {
    var activeSummary by mutableStateOf(initialSummary?.takeIf { it.files.isNotEmpty() })
        private set

    var selectedIndex by mutableIntStateOf(
        initialSummary?.files?.takeIf { it.isNotEmpty() }?.let { initialFileIndex.coerceIn(0, it.lastIndex) } ?: 0,
    )
        private set

    val isOpen: Boolean get() = activeSummary != null

    fun open(summary: TurnFileChangeSummary, initialFileIndex: Int = 0) {
        if (summary.files.isEmpty()) return
        activeSummary = summary
        selectedIndex = initialFileIndex.coerceIn(0, summary.files.lastIndex)
    }

    fun selectFile(index: Int) {
        val files = activeSummary?.files ?: return
        if (files.isEmpty()) return
        selectedIndex = index.coerceIn(0, files.lastIndex)
    }

    fun dismiss() {
        activeSummary = null
        selectedIndex = 0
    }
}

@Composable
fun rememberFileDiffSheetState(): FileDiffSheetState = remember { FileDiffSheetState() }

/**
 * 文件变动 Diff 详情宿主容器：
 * - [useModalBottomSheet] = `true`（主聊天 / 气泡窗）：使用 MD3 [ModalBottomSheet]；
 * - [useModalBottomSheet] = `false`（数字助手 `VoiceInteractionSession` 专用）：渲染同窗口底部浮层 Overlay，
 *   避免创建 `TYPE_APPLICATION` Dialog 触发 `Window type mismatch` 崩溃。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileDiffSheetHost(
    state: FileDiffSheetState = rememberFileDiffSheetState(),
    useModalBottomSheet: Boolean = true,
    modifier: Modifier = Modifier,
    content: @Composable (openFileDiff: (TurnFileChangeSummary, Int) -> Unit) -> Unit,
) {
    val activeSummary = state.activeSummary
    Box(modifier = modifier) {
        content { summary, index -> state.open(summary, index) }

        if (activeSummary != null && !useModalBottomSheet) {
            FileDiffOverlaySheet(
                summary = activeSummary,
                selectedIndex = state.selectedIndex,
                onSelectFile = state::selectFile,
                onDismiss = state::dismiss,
            )
        }
    }

    if (activeSummary != null && useModalBottomSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = state::dismiss,
            sheetState = sheetState,
            shape = RoundedCornerShape(topStart = AppRadius.Bubble, topEnd = AppRadius.Bubble),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag(FileDiffSheetTags.MODAL_SHEET),
        ) {
            FileDiffDetailContent(
                summary = activeSummary,
                selectedIndex = state.selectedIndex,
                onSelectFile = state::selectFile,
                onDismiss = state::dismiss,
                modifier = Modifier.fillMaxHeight(0.85f),
            )
        }
    }
}

@Composable
private fun FileDiffOverlaySheet(
    summary: TurnFileChangeSummary,
    selectedIndex: Int,
    onSelectFile: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val reduceMotion = LocalMotionPolicy.current.isReduced
    val density = LocalDensity.current
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val alpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = MotionSpecs.effectsFast(reduceMotion),
        label = "file-diff-overlay-alpha",
    )
    val slideProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = MotionSpecs.spatialDefault(reduceMotion),
        label = "file-diff-overlay-slide",
    )
    val shiftPx = with(density) { OverlaySheetTravel.toPx() }
    val dismissLabel = stringResource(UiR.string.conv_file_changes_scrim_dismiss_cd)

    BackHandler(onBack = onDismiss)

    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { this.alpha = alpha.coerceIn(0f, 1f) }
                .background(MaterialTheme.colorScheme.scrim.copy(alpha = OverlayScrimAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = dismissLabel,
                    onClick = onDismiss,
                )
                .testTag(FileDiffSheetTags.OVERLAY_SCRIM),
        )
        Surface(
            shape = RoundedCornerShape(topStart = AppRadius.Bubble, topEnd = AppRadius.Bubble),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .graphicsLayer {
                    translationY = if (reduceMotion) 0f else shiftPx * (1f - slideProgress)
                    this.alpha = alpha.coerceIn(0f, 1f)
                }
                // 拦截弹层内部未消费的点击事件，避免穿透到底层遮罩触发误关闭。
                .pointerInput(Unit) { detectTapGestures { } }
                .testTag(FileDiffSheetTags.OVERLAY_SHEET),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Dimensions.SpaceSmall),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .width(32.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)),
                    )
                }
                FileDiffDetailContent(
                    summary = summary,
                    selectedIndex = selectedIndex,
                    onSelectFile = onSelectFile,
                    onDismiss = onDismiss,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 轮次文件改动与 Unified Diff 详情内容视图：
 * 顶部汇总条与可横向切换的同轮文件 Chip 条、选中文件完整路径（含重命名来源）、
 * 复制 Diff 操作按钮以及逐行着色的 Unified Diff 视图。
 */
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
        // 顶部标题行：文件总数汇总 + 总增删行数 + 关闭按钮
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

        // 同轮文件横向切换 Chip 条
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(FileDiffSheetTags.FILE_CHIP_ROW),
            contentPadding = PaddingValues(horizontal = Dimensions.SpaceMedium),
            horizontalArrangement = Arrangement.spacedBy(Dimensions.SpaceSmall),
        ) {
            itemsIndexed(summary.files, key = { index, file -> "${file.path}#$index" }) { index, entry ->
                val isSelected = index == safeIndex
                Surface(
                    shape = RoundedCornerShape(AppRadius.Compact),
                    color = if (isSelected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                    contentColor = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    border = BorderStroke(
                        Dimensions.StrokeHairline,
                        if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(AppRadius.Compact))
                        .semantics { selected = isSelected }
                        .clickable(role = Role.Tab) { onSelectFile(index) }
                        .testTag(FileDiffSheetTags.fileChip(index)),
                ) {
                    Row(
                        modifier = Modifier.padding(
                            horizontal = Dimensions.SpaceCompact,
                            vertical = Dimensions.SpaceSmall,
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = fileChangeKindIcon(entry.kind),
                            contentDescription = null,
                            tint = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                fileChangeKindTint(entry.kind)
                            },
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = fileChangeBasename(entry.path),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FileDiffLineCounts(
                            addedLines = entry.addedLines,
                            removedLines = entry.removedLines,
                        )
                    }
                }
            }
        }

        // 选中文件完整路径栏（含重命名 oldPath -> path）与复制 Diff 按钮
        val oldPath = selectedEntry.oldPath
        val fullPathDisplay = if (selectedEntry.kind == FileChangeKind.RENAME && !oldPath.isNullOrBlank()) {
            stringResource(UiR.string.conv_file_changes_rename_arrow, oldPath, selectedEntry.path)
        } else {
            selectedEntry.path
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
                FileChangeKindBadge(kind = selectedEntry.kind, showForModify = true)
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
                    CopyDiffButton(diffText = resolvedDiff)
                }
            }
        }

        HorizontalDivider(
            thickness = Dimensions.StrokeHairline,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )

        // 主体 Diff 区域
        if (diffLines.isEmpty()) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceMedium)
                    .testTag(FileDiffSheetTags.EMPTY_DIFF),
                shape = RoundedCornerShape(AppRadius.Medium),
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
            Spacer(modifier = Modifier.weight(1f))
        } else {
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = Dimensions.SpaceMedium),
                shape = RoundedCornerShape(AppRadius.Medium),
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
    }
}

@Composable
private fun CopyDiffButton(diffText: String) {
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()
    var copied by remember(diffText) { mutableStateOf(false) }

    val copyLabel = stringResource(UiR.string.conv_file_changes_copy_diff)
    val copiedLabel = stringResource(UiR.string.conv_file_changes_copied_diff)
    val announced = stringResource(UiR.string.conv_file_changes_copy_diff_announced)
    val toast = stringResource(UiR.string.conv_file_changes_copy_diff_toast)

    Row(
        modifier = Modifier
            .defaultMinSize(minHeight = 36.dp)
            .clip(RoundedCornerShape(AppRadius.Small))
            .clickable(role = Role.Button, onClickLabel = copyLabel) {
                clipboardManager.setText(AnnotatedString(diffText))
                copied = true
                runCatching { view.announceForAccessibility(announced) }
                runCatching { Toast.makeText(context, toast, Toast.LENGTH_SHORT).show() }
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
            tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = if (copied) copiedLabel else copyLabel,
            style = MaterialTheme.typography.labelSmall,
            color = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

internal enum class DiffLineKind {
    ADDED,
    REMOVED,
    HUNK,
    HEADER,
    CONTEXT,
}

internal data class DiffDisplayLine(
    val text: String,
    val kind: DiffLineKind,
)

private val DIFF_HUNK_HEADER_REGEX = Regex("""@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@.*""")

internal fun resolveDisplayDiff(entry: FileChangeEntry): String? {
    entry.unifiedDiff?.takeIf { it.isNotBlank() }?.let { return it }
    if (entry.oldText != null || entry.newText != null) {
        return TurnFileChangeAggregator.buildUnifiedDiff(
            path = entry.path,
            oldText = entry.oldText,
            newText = entry.newText,
            kind = entry.kind,
            oldPath = entry.oldPath,
        )?.takeIf { it.isNotBlank() }
    }
    return null
}

internal fun parseDiffDisplayLines(diff: String): List<DiffDisplayLine> {
    if (diff.isBlank()) return emptyList()
    var oldRemaining = 0L
    var newRemaining = 0L
    return diff.lines().map { line ->
        val inHunk = oldRemaining > 0L || newRemaining > 0L
        val kind = when {
            line.startsWith("@@ ") -> {
                val match = DIFF_HUNK_HEADER_REGEX.matchEntire(line)
                if (match != null) {
                    oldRemaining = match.groupValues[1].ifEmpty { "1" }.toLongOrNull() ?: 0L
                    newRemaining = match.groupValues[2].ifEmpty { "1" }.toLongOrNull() ?: 0L
                }
                DiffLineKind.HUNK
            }
            inHunk && line == "\\ No newline at end of file" -> DiffLineKind.CONTEXT
            inHunk && line.startsWith('+') && newRemaining > 0L -> {
                newRemaining--
                DiffLineKind.ADDED
            }
            inHunk && line.startsWith('-') && oldRemaining > 0L -> {
                oldRemaining--
                DiffLineKind.REMOVED
            }
            inHunk && line.startsWith(' ') && oldRemaining > 0L && newRemaining > 0L -> {
                oldRemaining--
                newRemaining--
                DiffLineKind.CONTEXT
            }
            line.startsWith("diff --git ") ||
                line.startsWith("--- ") ||
                line.startsWith("+++ ") ||
                line.startsWith("index ") ||
                line.startsWith("new file mode ") ||
                line.startsWith("deleted file mode ") ||
                line.startsWith("rename from ") ||
                line.startsWith("rename to ") ||
                line.startsWith("similarity index ") ||
                line.startsWith("Binary files ") -> {
                oldRemaining = 0L
                newRemaining = 0L
                DiffLineKind.HEADER
            }
            line.startsWith('+') -> DiffLineKind.ADDED
            line.startsWith('-') -> DiffLineKind.REMOVED
            else -> DiffLineKind.CONTEXT
        }
        DiffDisplayLine(text = line, kind = kind)
    }
}

@Composable
private fun DiffLineRow(
    line: DiffDisplayLine,
    modifier: Modifier = Modifier,
) {
    val stateColors = LocalAppStateColors.current
    val (backgroundColor, textColor, weight) = when (line.kind) {
        DiffLineKind.ADDED -> Triple(
            stateColors.successContainer,
            stateColors.onSuccessContainer,
            FontWeight.Normal,
        )
        DiffLineKind.REMOVED -> Triple(
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
            FontWeight.Normal,
        )
        DiffLineKind.HUNK -> Triple(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.primary,
            FontWeight.Medium,
        )
        DiffLineKind.HEADER -> Triple(
            MaterialTheme.colorScheme.surfaceContainer,
            MaterialTheme.colorScheme.onSurfaceVariant,
            FontWeight.Medium,
        )
        DiffLineKind.CONTEXT -> Triple(
            MaterialTheme.colorScheme.surfaceContainerLowest,
            MaterialTheme.colorScheme.onSurface,
            FontWeight.Normal,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(backgroundColor)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimensions.SpaceCompact, vertical = 2.dp),
    ) {
        Text(
            text = line.text.ifEmpty { " " },
            style = AppTextStyles.Mono.copy(fontWeight = weight),
            color = textColor,
            softWrap = false,
            maxLines = 1,
        )
    }
}

private val OverlaySheetTravel = 48.dp
private const val OverlayScrimAlpha = 0.32f
